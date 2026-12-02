package com.morphpowers;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.effect.StatusEffect;
import net.minecraft.entity.effect.StatusEffectInstance;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.entity.mob.MobEntity;
import net.minecraft.entity.projectile.ProjectileUtil;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.TypedActionResult;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;

import java.util.*;

public class MorphPowers implements ModInitializer {

    enum Ability { NONE, EXPLODE, TELEPORT, FLY }

    record Fx(StatusEffect effect, int amp) {}

    record Form(String name, Ability ability, Fx... effects) {}

    static final class Morph {
        EntityType<?> type;
        MobEntity disguise;
        Morph(EntityType<?> type, MobEntity disguise) {
            this.type = type;
            this.disguise = disguise;
        }
    }

    static final Map<EntityType<?>, Form> FORMS = new LinkedHashMap<>();
    static final Map<UUID, Morph> ACTIVE = new HashMap<>();
    static final Map<UUID, Long> COOLDOWN = new HashMap<>();
    static final Set<UUID> KNOWN_DISGUISES = new HashSet<>();

    static final String DISGUISE_TAG = "morph_disguise";
    static final int FOREVER = 20000000;

    @Override
    public void onInitialize() {
        FORMS.put(EntityType.CHICKEN, new Form("Chicken", Ability.NONE,
                new Fx(StatusEffects.SLOW_FALLING, 0)));
        FORMS.put(EntityType.SPIDER, new Form("Spider", Ability.NONE,
                new Fx(StatusEffects.JUMP_BOOST, 3), new Fx(StatusEffects.SPEED, 0)));
        FORMS.put(EntityType.COD, new Form("Fish", Ability.NONE,
                new Fx(StatusEffects.WATER_BREATHING, 0), new Fx(StatusEffects.DOLPHINS_GRACE, 0)));
        FORMS.put(EntityType.ZOMBIE, new Form("Zombie", Ability.NONE,
                new Fx(StatusEffects.STRENGTH, 1), new Fx(StatusEffects.HEALTH_BOOST, 1)));
        FORMS.put(EntityType.CREEPER, new Form("Creeper", Ability.EXPLODE));
        FORMS.put(EntityType.ENDERMAN, new Form("Enderman", Ability.TELEPORT,
                new Fx(StatusEffects.SPEED, 0)));
        FORMS.put(EntityType.BEE, new Form("Bee", Ability.FLY,
                new Fx(StatusEffects.SLOW_FALLING, 0), new Fx(StatusEffects.SPEED, 0)));

        // Unlock a form by killing that mob. Dying ends the morph.
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            if (entity instanceof ServerPlayerEntity dead) {
                endMorph(dead);
                return;
            }
            if (!(source.getAttacker() instanceof ServerPlayerEntity killer)) return;
            if (entity.getCommandTags().contains(DISGUISE_TAG)) return;
            Form form = FORMS.get(entity.getType());
            if (form == null) return;
            String tag = unlockTag(entity.getType());
            if (killer.getCommandTags().contains(tag)) return;
            killer.addCommandTag(tag);
            say(killer, "Unlocked: " + form.name() + "! Stick = morph, blaze rod = ability.");
        });

        // Stick = cycle forms, blaze rod = ability
        UseItemCallback.EVENT.register((player, world, hand) -> {
            ItemStack stack = player.getStackInHand(hand);
            if (world.isClient() || hand != Hand.MAIN_HAND
                    || !(player instanceof ServerPlayerEntity sp)) {
                return TypedActionResult.pass(stack);
            }
            if (stack.isOf(Items.STICK)) {
                cycle(sp);
            } else if (stack.isOf(Items.BLAZE_ROD)) {
                useAbility(sp);
            }
            return TypedActionResult.pass(stack);
        });

        // Your own disguise sits inside you and would block your attacks.
        // Redirect the hit to whatever is actually in front of you.
        AttackEntityCallback.EVENT.register((player, world, hand, entity, hit) -> {
            if (world.isClient() || !(player instanceof ServerPlayerEntity sp)) {
                return ActionResult.PASS;
            }
            Morph m = ACTIVE.get(sp.getUuid());
            if (m == null || entity != m.disguise) return ActionResult.PASS;
            Vec3d start = sp.getEyePos();
            Vec3d dir = sp.getRotationVec(1.0f);
            Vec3d end = start.add(dir.multiply(3.0));
            Box box = sp.getBoundingBox().stretch(dir.multiply(3.0)).expand(1.0);
            EntityHitResult r = ProjectileUtil.raycast(sp, start, end, box,
                    e -> !e.isSpectator() && e.canHit() && e != m.disguise && e != sp, 9.0);
            if (r != null) sp.attack(r.getEntity());
            return ActionResult.FAIL;
        });

        // Keep each disguise glued to its player
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
                Morph m = ACTIVE.get(p.getUuid());
                if (m == null) continue;
                MobEntity d = m.disguise;
                if (d.isRemoved() || d.getWorld() != p.getWorld()) {
                    KNOWN_DISGUISES.remove(d.getUuid());
                    d.discard();
                    MobEntity fresh = spawnDisguise(p, m.type);
                    if (fresh == null) continue;
                    m.disguise = fresh;
                    d = fresh;
                }
                d.refreshPositionAndAngles(p.getX(), p.getY(), p.getZ(), p.getYaw(), p.getPitch());
                d.setHeadYaw(p.getHeadYaw());
                d.setBodyYaw(p.getBodyYaw());
                d.setVelocity(Vec3d.ZERO);
                d.extinguish();
            }
        });

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> endMorph(handler.getPlayer()));

        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) endMorph(p);
        });

        // Remove leftover disguises from an earlier session
        ServerEntityEvents.ENTITY_LOAD.register((entity, world) -> {
            if (entity.getCommandTags().contains(DISGUISE_TAG)
                    && !KNOWN_DISGUISES.contains(entity.getUuid())) {
                entity.discard();
            }
        });
    }

    static String unlockTag(EntityType<?> type) {
        return "morph_unlocked_" + EntityType.getId(type).getPath();
    }

    static void say(ServerPlayerEntity p, String text) {
        p.sendMessage(Text.literal(text), true);
    }

    static void cycle(ServerPlayerEntity p) {
        List<EntityType<?>> unlocked = new ArrayList<>();
        for (EntityType<?> t : FORMS.keySet()) {
            if (p.getCommandTags().contains(unlockTag(t))) unlocked.add(t);
        }
        if (unlocked.isEmpty()) {
            say(p, "Kill a mob first (chicken, spider, fish, zombie, creeper, enderman, bee)!");
            return;
        }
        Morph current = ACTIVE.get(p.getUuid());
        int next = (current == null ? -1 : unlocked.indexOf(current.type)) + 1;
        endMorph(p);
        if (next >= unlocked.size()) {
            say(p, "Back to human");
        } else {
            startMorph(p, unlocked.get(next));
        }
    }

    static MobEntity spawnDisguise(ServerPlayerEntity p, EntityType<?> type) {
        ServerWorld world = p.getServerWorld();
        Entity e = type.create(world);
        if (!(e instanceof MobEntity mob)) return null;
        mob.refreshPositionAndAngles(p.getX(), p.getY(), p.getZ(), p.getYaw(), p.getPitch());
        mob.setAiDisabled(true);
        mob.setInvulnerable(true);
        mob.setSilent(true);
        mob.setPersistent();
        mob.setNoGravity(true);
        mob.noClip = true;
        mob.addCommandTag(DISGUISE_TAG);
        KNOWN_DISGUISES.add(mob.getUuid());
        world.spawnEntity(mob);
        return mob;
    }

    static void startMorph(ServerPlayerEntity p, EntityType<?> type) {
        Form form = FORMS.get(type);
        MobEntity disguise = spawnDisguise(p, type);
        if (disguise == null) return;
        p.addStatusEffect(new StatusEffectInstance(StatusEffects.INVISIBILITY, FOREVER, 0, false, false));
        for (Fx fx : form.effects()) {
            p.addStatusEffect(new StatusEffectInstance(fx.effect(), FOREVER, fx.amp(), false, false));
        }
        ACTIVE.put(p.getUuid(), new Morph(type, disguise));
        say(p, "You morphed into a " + form.name() + "!");
    }

    static void endMorph(ServerPlayerEntity p) {
        Morph m = ACTIVE.remove(p.getUuid());
        if (m == null) return;
        KNOWN_DISGUISES.remove(m.disguise.getUuid());
        m.disguise.discard();
        p.removeStatusEffect(StatusEffects.INVISIBILITY);
        for (Fx fx : FORMS.get(m.type).effects()) p.removeStatusEffect(fx.effect());
    }

    static void useAbility(ServerPlayerEntity p) {
        Morph m = ACTIVE.get(p.getUuid());
        if (m == null) {
            say(p, "Morph first with a stick!");
            return;
        }
        Form form = FORMS.get(m.type);
        if (form.ability() == Ability.NONE) {
            say(p, form.name() + " has no special ability");
            return;
        }
        long now = p.getWorld().getTime();
        if (now < COOLDOWN.getOrDefault(p.getUuid(), 0L)) {
            say(p, "Ability not ready yet");
            return;
        }

        switch (form.ability()) {
            case EXPLODE -> {
                ServerWorld world = p.getServerWorld();
                double x = p.getX(), y = p.getY(), z = p.getZ();
                endMorph(p);
                p.addStatusEffect(new StatusEffectInstance(StatusEffects.RESISTANCE, 60, 3, false, false));
                world.createExplosion(null, x, y, z, 3.0f, World.ExplosionSourceType.MOB);
                say(p, "BOOM!");
            }
            case TELEPORT -> {
                Vec3d eye = p.getEyePos();
                Vec3d dir = p.getRotationVec(1.0f);
                double dist = 14;
                HitResult hit = p.raycast(14, 1.0f, false);
                if (hit.getType() == HitResult.Type.BLOCK) {
                    dist = Math.max(1, hit.getPos().distanceTo(eye) - 1.5);
                }
                p.requestTeleport(
                        eye.x + dir.x * dist,
                        eye.y + dir.y * dist - p.getStandingEyeHeight(),
                        eye.z + dir.z * dist);
                COOLDOWN.put(p.getUuid(), now + 20);
            }
            case FLY -> {
                p.addStatusEffect(new StatusEffectInstance(StatusEffects.LEVITATION, 50, 2, false, false));
                COOLDOWN.put(p.getUuid(), now + 60);
                say(p, "Bzzzz!");
            }
            default -> {}
        }
    }
}
