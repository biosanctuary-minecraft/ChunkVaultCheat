package com.chunkvault.bot;

import com.chunkvault.autopilot.MeteorKillAuraBridge;
import com.chunkvault.state.ChunkVaultSettings;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.NeutralMob;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.piglin.Piglin;
import net.minecraft.world.phys.AABB;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collection;

/**
 * Universal KillAura and melee combat pause guard.
 * Integrates directly with Meteor {@code KillAura} and custom {@code ApexAura} ({@code apex-crystal}),
 * and falls back to universal hostile-mob proximity detection so bots never fight KillAura for rotations/slots.
 */
public final class CombatGuard {
    public static final int DEFAULT_HOLD_TICKS = 15;

    /** Stateful hysteresis helper so brief target switches do not flicker pause on/off. */
    public static final class PauseTracker {
        private final int holdTicks;
        private int remainingHoldTicks;

        public PauseTracker(int holdTicks) {
            this.holdTicks = Math.max(0, holdTicks);
        }

        public boolean tick(boolean threatNow) {
            if (threatNow) {
                remainingHoldTicks = holdTicks;
                return true;
            }
            if (remainingHoldTicks > 0) {
                remainingHoldTicks--;
                return true;
            }
            return false;
        }

        public void reset() {
            remainingHoldTicks = 0;
        }
    }

    private static final PauseTracker TRACKER = new PauseTracker(DEFAULT_HOLD_TICKS);

    private static volatile boolean apexInitAttempted;
    private static volatile boolean apexAvailable;
    private static Method modulesGetMethod;
    private static Method modulesGetByClassMethod;
    private static Method moduleIsActiveMethod;
    private static Class<?> apexAuraClass;
    private static Field apexTargetsField;

    private CombatGuard() {}

    private static void ensureApexInit() {
        if (apexInitAttempted) return;
        synchronized (CombatGuard.class) {
            if (apexInitAttempted) return;
            try {
                Class<?> modulesCls = Class.forName("meteordevelopment.meteorclient.systems.modules.Modules");
                Class<?> moduleCls = Class.forName("meteordevelopment.meteorclient.systems.modules.Module");
                Class<?> apexCls = Class.forName("com.apexcrystal.modules.ApexAura");

                Method mGet = modulesCls.getMethod("get");
                Method mGetByCls = modulesCls.getMethod("get", Class.class);
                Method mIsActive = moduleCls.getMethod("isActive");
                Field fTargets = apexCls.getDeclaredField("currentTargets");
                fTargets.setAccessible(true);

                modulesGetMethod = mGet;
                modulesGetByClassMethod = mGetByCls;
                moduleIsActiveMethod = mIsActive;
                apexAuraClass = apexCls;
                apexTargetsField = fTargets;
                apexAvailable = true;
            } catch (Throwable ignored) {
                apexAvailable = false;
            } finally {
                apexInitAttempted = true;
            }
        }
    }

    /** Direct reflection probe for {@code com.apexcrystal.modules.ApexAura}. */
    public static boolean isApexAuraEngaged() {
        ensureApexInit();
        if (!apexAvailable) return false;
        try {
            Object modules = modulesGetMethod.invoke(null);
            if (modules == null) return false;
            Object apex = modulesGetByClassMethod.invoke(modules, apexAuraClass);
            if (apex == null || !Boolean.TRUE.equals(moduleIsActiveMethod.invoke(apex))) {
                return false;
            }
            Object targets = apexTargetsField.get(apex);
            return targets instanceof Collection<?> col && !col.isEmpty();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isAnyKillAuraEngaged() {
        return isApexAuraEngaged() || MeteorKillAuraBridge.isKillAuraEngaged();
    }

    public static boolean hasNearbyHostileMob(ClientLevel level, LocalPlayer player, double range) {
        if (level == null || player == null || range <= 0.0) return false;
        double rSq = range * range;
        AABB box = player.getBoundingBox().inflate(range, 3.5, range);
        for (LivingEntity entity : level.getEntitiesOfClass(LivingEntity.class, box)) {
            if (entity == player || !entity.isAlive() || entity.isRemoved()) continue;
            if (player.distanceToSqr(entity) > rSq) continue;
            if (isThreatMob(entity, player)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isThreatMob(LivingEntity entity, LocalPlayer player) {
        if (entity instanceof Piglin piglin) {
            return piglin.isAggressive() || piglin.getTarget() == player;
        }
        if (entity instanceof NeutralMob nm) {
            return nm.isAngry() || nm.getTarget() == player || (entity instanceof Mob m && m.isAggressive());
        }
        return entity instanceof Enemy;
    }

    public static boolean isCombatPaused(Minecraft mc, ChunkVaultSettings cfg) {
        if (mc == null || mc.player == null || mc.level == null || cfg == null || !cfg.botPauseForCombat()) {
            TRACKER.reset();
            return false;
        }
        boolean threatNow = isAnyKillAuraEngaged()
                || hasNearbyHostileMob(mc.level, mc.player, cfg.botCombatPauseRange());
        return TRACKER.tick(threatNow);
    }

    public static void reset() {
        TRACKER.reset();
    }
}
