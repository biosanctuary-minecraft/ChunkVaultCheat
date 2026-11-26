package com.chunkvault.autopilot;

import com.chunkvault.ChunkVaultClient;
import com.chunkvault.Lang;
import com.chunkvault.gui.ProjectMap;
import com.chunkvault.state.AreaPlan;
import com.chunkvault.state.ChunkVaultSettings;
import com.chunkvault.state.RecordingState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.tags.ItemTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.projectile.FireworkRocketEntity;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.Fireworks;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.EmptyLevelChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.Vec3;

import java.util.List;

public final class ElytraAutopilot {

    public enum State {
        IDLE,
        FLYING,
        AVOIDING,
        ORBIT_WAIT,
        EMERGENCY_LAND,
        PAUSED_ALERT
    }

    public static final double BORDER_MARGIN_ELYTRA = 32.0;
    public static final int MIN_DURABILITY_START = 20;

    private static final float MAX_YAW_STEP = 8.0f;
    private static final float MAX_PITCH_STEP = 5.0f;
    private static final int ROCKET_COOLDOWN_TICKS = 20;

    private static final ElytraAutopilot INSTANCE = new ElytraAutopilot();

    private volatile State state = State.IDLE;
    private volatile String alertReason = "";
    private volatile BlockPos currentTarget;
    private volatile double smoothedSpeedBps;

    private boolean savedPauseValid;
    private boolean savedPauseOnLostFocus;
    private boolean ecoFpsApplied;

    private int rocketCooldown;
    private int deployCooldown;
    private int pendingRestoreSlot = -1;
    private boolean glideClimbing;
    private BlockPos landingTarget;
    private boolean orbitAlertActive;
    private int avoidHoldTicks;

    private double lastSpeedX;
    private double lastSpeedZ;
    private boolean hasLastSpeedPos;
    private volatile long flightStartMs;
    private volatile int rocketsFired;

    private ElytraAutopilot() {}

    public static ElytraAutopilot get() {
        return INSTANCE;
    }

    public State state() {
        return state;
    }

    public String alertReason() {
        return alertReason;
    }

    public BlockPos currentTarget() {
        return currentTarget;
    }

    public double smoothedSpeedBps() {
        return smoothedSpeedBps;
    }

    public double estimatedRocketsPerSecond() {
        long start = flightStartMs;
        int fired = rocketsFired;
        if (start > 0L && fired >= 3) {
            double elapsedSec = (System.currentTimeMillis() - start) / 1000.0;
            if (elapsedSec >= 15.0) {
                return Math.max(0.005, Math.min(1.0, fired / elapsedSec));
            }
        }
        return ChunkVaultSettings.get().autopilotElytraMode() == ElytraFlightMode.GLIDE_HYBRID ? 0.04 : 0.25;
    }

    public static String formatRocketEstimate(long count) {
        if (count < 1000L) {
            return "~" + count;
        }
        return String.format(java.util.Locale.ROOT, "~%.1fk", count / 1000.0);
    }

    public boolean isActive() {
        return state == State.FLYING
                || state == State.AVOIDING
                || state == State.ORBIT_WAIT
                || state == State.EMERGENCY_LAND;
    }

    public boolean isFlying() {
        return isActive();
    }

    public static int elytraRemainingDurability(LocalPlayer player) {
        if (player == null) {
            return -1;
        }
        ItemStack chest = player.getItemBySlot(EquipmentSlot.CHEST);
        if (chest.isEmpty() || !chest.is(Items.ELYTRA) || !chest.isDamageableItem()) {
            return -1;
        }
        return Math.max(0, chest.getMaxDamage() - chest.getDamageValue());
    }

    public static int elytraDurabilityPercent(LocalPlayer player) {
        if (player == null) {
            return -1;
        }
        ItemStack chest = player.getItemBySlot(EquipmentSlot.CHEST);
        if (chest.isEmpty() || !chest.is(Items.ELYTRA) || !chest.isDamageableItem() || chest.getMaxDamage() <= 0) {
            return -1;
        }
        int rem = Math.max(0, chest.getMaxDamage() - chest.getDamageValue());
        return (int) Math.round(rem * 100.0 / chest.getMaxDamage());
    }

    public static boolean hasUsableElytra(LocalPlayer player, int minDurability) {
        return elytraRemainingDurability(player) > minDurability;
    }

    public static boolean isSafeFlightRocket(ItemStack stack) {
        if (stack == null || stack.isEmpty() || !stack.is(Items.FIREWORK_ROCKET)) {
            return false;
        }
        Fireworks fw = stack.get(DataComponents.FIREWORKS);
        return fw == null || fw.explosions().isEmpty();
    }

    public static int countSafeRockets(LocalPlayer player) {
        if (player == null) {
            return 0;
        }
        int total = 0;
        ItemStack off = player.getOffhandItem();
        if (isSafeFlightRocket(off)) {
            total += off.getCount();
        }
        for (int i = 0; i < 36; i++) {
            ItemStack st = player.getInventory().getItem(i);
            if (isSafeFlightRocket(st)) {
                total += st.getCount();
            }
        }
        return total;
    }

    public boolean start() {
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer player = mc.player;
        ClientLevel level = mc.level;
        if (player == null || level == null) {
            return false;
        }
        ItemStack chest = player.getItemBySlot(EquipmentSlot.CHEST);
        if (chest.isEmpty() || !chest.is(Items.ELYTRA)) {
            player.sendSystemMessage(Component.literal("§c[ChunkVault] " + Lang.s("autopilot.elytra.need_elytra")));
            return false;
        }
        if (!hasUsableElytra(player, MIN_DURABILITY_START)) {
            player.sendSystemMessage(Component.literal("§c[ChunkVault] " + Lang.s("autopilot.elytra.low_durability")));
            return false;
        }
        if (player.onGround() && !player.isFallFlying()) {
            player.sendSystemMessage(Component.literal("§e[ChunkVault] " + Lang.s("autopilot.elytra.need_air")));
            return false;
        }
        if (!ProjectMap.isOpen() || !AreaPlan.isActive()) {
            player.sendSystemMessage(Component.literal("§c[ChunkVault] " + Lang.s("autopilot.need_area")));
            return false;
        }
        String dim = level.dimension().identifier().toString();
        if (!dim.equals(AreaPlan.dimension())) {
            player.sendSystemMessage(Component.literal("§c[ChunkVault] " + Lang.s("autopilot.wrong_dim")));
            return false;
        }

        ChunkVaultSettings s = ChunkVaultSettings.get();
        if (s.autopilotRouteMode() == RouteMode.STRUCTURES) {
            if (!"minecraft:the_end".equals(dim)) {
                player.sendSystemMessage(Component.literal("§c[ChunkVault] " + Lang.s("autopilot.structures.need_end")));
                return false;
            }
            if (!s.autopilotStructureSeedSet()) {
                player.sendSystemMessage(Component.literal("§c[ChunkVault] " + Lang.s("autopilot.structures.need_seed")));
                return false;
            }
        }

        if (GhastAutopilot.get().isActive()) {
            GhastAutopilot.get().stop();
        }

        RoutePlanner.get().configure(s.autopilotRouteMode(), s.autopilotOverlap());
        RoutePlanner.get().reset();

        alertReason = "";
        currentTarget = null;
        landingTarget = null;
        orbitAlertActive = false;
        avoidHoldTicks = 0;
        rocketCooldown = 0;
        deployCooldown = 0;
        pendingRestoreSlot = -1;
        glideClimbing = false;
        hasLastSpeedPos = false;
        smoothedSpeedBps = 0.0;
        flightStartMs = System.currentTimeMillis();
        rocketsFired = 0;

        if (!player.isFallFlying() && !player.onGround() && player.getDeltaMovement().y < -0.15) {
            sendStartFallFlying(mc, player);
        }

        if (s.autopilotNoPauseBg() && !savedPauseValid) {
            savedPauseOnLostFocus = mc.options.pauseOnLostFocus;
            savedPauseValid = true;
            mc.options.pauseOnLostFocus = false;
        }

        state = State.FLYING;
        player.sendSystemMessage(Component.literal("§a[ChunkVault] "
                + Lang.s("autopilot.elytra.started",
                Lang.s("autopilot.mode." + s.autopilotRouteMode().id()),
                s.autopilotTargetY(dim))));
        return true;
    }

    public void stop() {
        SafetyMonitor.get().disarmMlg();
        stopInternal(State.IDLE, "", true);
    }

    public void stopWithAlert(String reason) {
        stopInternal(State.PAUSED_ALERT, reason == null ? "" : reason, true);
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            mc.player.playSound(SoundEvents.NOTE_BLOCK_PLING.value(), 1.0f, 0.6f);
            mc.player.sendSystemMessage(Component.literal("§c[ChunkVault] " + Lang.s("autopilot.alert", alertReason)));
        }
        SafetyMonitor.flashWindow(mc);
    }

    public void beginOrbitAlert(String reason) {
        if (!isActive()) {
            return;
        }
        orbitAlertActive = true;
        alertReason = reason == null ? "" : reason;
        landingTarget = null;
        state = State.ORBIT_WAIT;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            mc.player.playSound(SoundEvents.NOTE_BLOCK_PLING.value(), 1.0f, 0.6f);
            if (!alertReason.isEmpty()) {
                mc.player.sendSystemMessage(Component.literal("§e[ChunkVault] " + Lang.s("autopilot.alert", alertReason)));
            }
        }
        SafetyMonitor.flashWindow(mc);
    }

    public void beginEmergencyLanding(BlockPos spot, String reason) {
        if (spot == null) {
            beginOrbitAlert(reason);
            return;
        }
        landingTarget = spot;
        orbitAlertActive = false;
        alertReason = reason == null ? "" : reason;
        state = State.EMERGENCY_LAND;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            mc.player.playSound(SoundEvents.NOTE_BLOCK_PLING.value(), 1.0f, 0.7f);
            mc.player.sendSystemMessage(Component.literal("§e[ChunkVault] "
                    + Lang.s("autopilot.landing_start", spot.getX(), spot.getY(), spot.getZ())));
        }
        SafetyMonitor.flashWindow(mc);
    }

    public void toggle() {
        if (isActive()) {
            stop();
        } else {
            start();
        }
    }

    public void onDisconnect() {
        stopInternal(State.IDLE, "", false);
        RoutePlanner.get().reset();
    }

    private void stopInternal(State nextState, String reason, boolean notify) {
        boolean wasActive = isActive();
        state = nextState;
        alertReason = reason;
        currentTarget = null;
        landingTarget = null;
        orbitAlertActive = false;
        avoidHoldTicks = 0;
        glideClimbing = false;

        Minecraft mc = Minecraft.getInstance();
        restorePendingSlot(mc);
        restoreBackgroundOptions(mc);

        if (notify && wasActive && nextState == State.IDLE && mc.player != null) {
            mc.player.sendSystemMessage(Component.literal("§e[ChunkVault] " + Lang.s("autopilot.elytra.stopped")));
        }
    }

    private void restorePendingSlot(Minecraft mc) {
        if (pendingRestoreSlot >= 0 && pendingRestoreSlot < 9 && mc != null && mc.player != null) {
            mc.player.getInventory().setSelectedSlot(pendingRestoreSlot);
        }
        pendingRestoreSlot = -1;
    }

    private void restoreBackgroundOptions(Minecraft mc) {
        if (mc == null) {
            return;
        }
        if (savedPauseValid) {
            mc.options.pauseOnLostFocus = savedPauseOnLostFocus;
            savedPauseValid = false;
        }
        if (ecoFpsApplied) {
            mc.getFramerateLimitTracker().setFramerateLimit(mc.options.framerateLimit().get());
            ecoFpsApplied = false;
        }
    }

    private void updateEcoFps(Minecraft mc, ChunkVaultSettings s) {
        if (s.autopilotEcoFps() && !mc.isWindowActive()) {
            if (!ecoFpsApplied) {
                mc.getFramerateLimitTracker().setFramerateLimit(20);
                ecoFpsApplied = true;
            }
        } else if (ecoFpsApplied) {
            mc.getFramerateLimitTracker().setFramerateLimit(mc.options.framerateLimit().get());
            ecoFpsApplied = false;
        }
    }

    public void tick(Minecraft mc) {
        if (mc == null) {
            return;
        }
        restorePendingSlot(mc);
        if (!isActive()) {
            if (ecoFpsApplied || savedPauseValid) {
                restoreBackgroundOptions(mc);
            }
            return;
        }

        LocalPlayer player = mc.player;
        ClientLevel level = mc.level;
        if (player == null || level == null) {
            stopInternal(State.IDLE, "", false);
            return;
        }

        ChunkVaultSettings s = ChunkVaultSettings.get();
        updateEcoFps(mc, s);

        if (rocketCooldown > 0) {
            rocketCooldown--;
        }
        if (deployCooldown > 0) {
            deployCooldown--;
        }

        if (player.onGround() && !player.isFallFlying()) {
            stopInternal(State.IDLE, "", true);
            return;
        }

        if (!player.isFallFlying()) {
            if (!player.onGround() && player.getDeltaMovement().y < -0.15 && deployCooldown == 0) {
                sendStartFallFlying(mc, player);
                deployCooldown = 6;
            }
            return;
        }

        double px = player.getX();
        double py = player.getY();
        double pz = player.getZ();

        if (hasLastSpeedPos) {
            double stepDist = Math.hypot(px - lastSpeedX, pz - lastSpeedZ);
            if (stepDist < 15.0) {
                double instBps = stepDist * 20.0;
                smoothedSpeedBps = smoothedSpeedBps <= 0.01 ? instBps : (smoothedSpeedBps * 0.85 + instBps * 0.15);
            }
        }
        lastSpeedX = px;
        lastSpeedZ = pz;
        hasLastSpeedPos = true;

        Vec3 vel = player.getDeltaMovement();
        double horizSpeedBps = Math.hypot(vel.x, vel.z) * 20.0;
        String dim = level.dimension().identifier().toString();
        int targetY = s.autopilotTargetY(dim);

        if (state == State.EMERGENCY_LAND && landingTarget != null) {
            tickEmergencyLanding(mc, level, player, px, py, pz, horizSpeedBps);
            return;
        }

        if (orbitAlertActive) {
            tickOrbit(mc, level, player, py, targetY, horizSpeedBps);
            return;
        }

        RoutePlanner planner = RoutePlanner.get();
        planner.configure(s.autopilotRouteMode(), s.autopilotOverlap());
        BlockPos target = planner.currentTarget(mc, level, px, pz, targetY);

        if (target == null) {
            if (planner.isWaitingForStructures()) {
                currentTarget = null;
                state = State.ORBIT_WAIT;
                tickOrbit(mc, level, player, py, targetY, horizSpeedBps);
                return;
            }
            if (planner.isCompleted()) {
                if (AreaPlan.isAutoStop() && RecordingState.get().isActive()) {
                    ChunkVaultClient.stopRecording();
                }
                if (Level.END.identifier().toString().equals(dim)) {
                    beginOrbitAlert(Lang.s("autopilot.completed"));
                } else {
                    stopInternal(State.IDLE, "", false);
                    player.sendSystemMessage(Component.literal("§a[ChunkVault] " + Lang.s("autopilot.completed")));
                    SafetyMonitor.flashWindow(mc);
                }
                return;
            }
            stop();
            return;
        }

        currentTarget = target;

        double dx = target.getX() + 0.5 - px;
        double dz = target.getZ() + 0.5 - pz;
        float desiredYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float curYaw = player.getYRot();

        double curRad = Math.toRadians(curYaw);
        double curDirX = -Math.sin(curRad);
        double curDirZ = Math.cos(curRad);

        if (!RoutePlanner.isInsideSafeBorder(level, px + curDirX * BORDER_MARGIN_ELYTRA,
                pz + curDirZ * BORDER_MARGIN_ELYTRA, BORDER_MARGIN_ELYTRA)) {
            WorldBorder wb = level.getWorldBorder();
            double safeX = RoutePlanner.clampXToBorder(wb, px, BORDER_MARGIN_ELYTRA + 16.0);
            double safeZ = RoutePlanner.clampZToBorder(wb, pz, BORDER_MARGIN_ELYTRA + 16.0);
            float inwardYaw = (float) Math.toDegrees(Math.atan2(-(safeX - px), safeZ - pz));
            turnYawSmooth(player, inwardYaw, MAX_YAW_STEP);
            smoothPitch(player, -4.0f);
            if (horizSpeedBps < 18.0 || targetY - py > 6.0) {
                tryFireSafeRocket(mc, level, player);
            }
            state = State.AVOIDING;
            return;
        }

        float nextYaw = computeSmoothYaw(curYaw, desiredYaw, MAX_YAW_STEP);
        double nextRad = Math.toRadians(nextYaw);
        double dirX = -Math.sin(nextRad);
        double dirZ = Math.cos(nextRad);

        if (!isAheadChunksLoaded(level, px, pz, dirX, dirZ)) {
            state = State.ORBIT_WAIT;
            tickOrbit(mc, level, player, py, targetY, horizSpeedBps);
            return;
        }

        boolean obstacleAhead = scanCorridorBlocked(level, px, py, pz, dirX, dirZ, 10.0, 42.0, 2.0, -2, 3);
        if (obstacleAhead || avoidHoldTicks > 0) {
            if (obstacleAhead) {
                avoidHoldTicks = 8;
            } else {
                avoidHoldTicks--;
            }
            state = State.AVOIDING;
            player.setYRot(nextYaw);
            smoothPitch(player, -40.0f);
            tryFireSafeRocket(mc, level, player);
            return;
        }

        state = State.FLYING;
        player.setYRot(nextYaw);

        double dy = targetY - py;
        ElytraFlightMode flightMode = s.autopilotElytraMode();
        if (flightMode == ElytraFlightMode.GLIDE_HYBRID) {
            tickGlideHybrid(mc, level, player, dy, horizSpeedBps);
        } else {
            tickRocketCruise(mc, level, player, s, dy, horizSpeedBps);
        }
    }

    private void tickRocketCruise(Minecraft mc, ClientLevel level, LocalPlayer player,
                                  ChunkVaultSettings s, double dy, double horizSpeedBps) {
        float desiredPitch;
        if (dy > 4.0) {
            desiredPitch = -Mth.clamp((float) (dy * 1.1), 6.0f, 32.0f);
        } else if (dy < -4.0) {
            desiredPitch = Mth.clamp((float) (-dy * 0.7), 3.0f, 18.0f);
        } else {
            desiredPitch = -1.5f;
        }
        smoothPitch(player, desiredPitch);
        double minCruiseSpeed = s.autopilotElytraSpeed();
        if (horizSpeedBps < minCruiseSpeed || dy > 6.0) {
            tryFireSafeRocket(mc, level, player);
        }
    }

    private void tickGlideHybrid(Minecraft mc, ClientLevel level, LocalPlayer player,
                                 double dy, double horizSpeedBps) {
        if (dy > 28.0 || horizSpeedBps < 12.0) {
            glideClimbing = true;
            smoothPitch(player, -22.0f);
            tryFireSafeRocket(mc, level, player);
            return;
        }
        if (glideClimbing) {
            if (horizSpeedBps <= 16.0 || dy <= -12.0) {
                glideClimbing = false;
            }
        } else {
            if (horizSpeedBps >= 32.0 || dy >= 14.0) {
                glideClimbing = true;
            }
        }
        float desiredPitch = glideClimbing ? -36.0f : 36.0f;
        smoothPitch(player, desiredPitch);
    }

    private void tickOrbit(Minecraft mc, ClientLevel level, LocalPlayer player,
                           double py, int targetY, double horizSpeedBps) {
        player.setYRot(Mth.wrapDegrees(player.getYRot() + 5.0f));
        double dy = targetY - py;
        float desiredPitch;
        if (dy > 4.0) {
            desiredPitch = -Mth.clamp((float) (dy * 1.0), 6.0f, 24.0f);
        } else if (dy < -6.0) {
            desiredPitch = Mth.clamp((float) (-dy * 0.5), 2.0f, 12.0f);
        } else {
            desiredPitch = -2.0f;
        }
        smoothPitch(player, desiredPitch);
        if (horizSpeedBps < 16.0 || dy > 8.0) {
            tryFireSafeRocket(mc, level, player);
        }
    }

    private void tickEmergencyLanding(Minecraft mc, ClientLevel level, LocalPlayer player,
                                      double px, double py, double pz, double horizSpeedBps) {
        if (landingTarget == null) {
            beginOrbitAlert(alertReason);
            return;
        }
        double dx = landingTarget.getX() + 0.5 - px;
        double dz = landingTarget.getZ() + 0.5 - pz;
        double dist = Math.hypot(dx, dz);
        double heightAbove = py - (landingTarget.getY() + 1.0);

        if (dist > 18.0) {
            float desiredYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
            turnYawSmooth(player, desiredYaw, MAX_YAW_STEP);
            float desiredPitch = heightAbove > 20.0 ? 10.0f : 4.0f;
            smoothPitch(player, desiredPitch);
        } else {
            player.setYRot(Mth.wrapDegrees(player.getYRot() + 7.5f));
            float desiredPitch = horizSpeedBps > 10.0 ? -12.0f : (heightAbove > 6.0 ? 8.0f : 3.0f);
            smoothPitch(player, desiredPitch);
        }
    }

    private boolean tryFireSafeRocket(Minecraft mc, ClientLevel level, LocalPlayer player) {
        if (rocketCooldown > 0 || mc.gameMode == null) {
            return false;
        }
        List<FireworkRocketEntity> active = level.getEntitiesOfClass(
                FireworkRocketEntity.class, player.getBoundingBox().inflate(3.0));
        if (!active.isEmpty()) {
            return false;
        }

        if (isSafeFlightRocket(player.getOffhandItem())) {
            mc.gameMode.useItem(player, InteractionHand.OFF_HAND);
            rocketCooldown = ROCKET_COOLDOWN_TICKS;
            rocketsFired++;
            return true;
        }

        int hotbarSlot = findSafeRocketHotbarSlot(player);
        if (hotbarSlot < 0) {
            hotbarSlot = pullSafeRocketToHotbar(mc, player);
        }
        if (hotbarSlot < 0) {
            return false;
        }

        int prev = player.getInventory().getSelectedSlot();
        if (prev != hotbarSlot) {
            player.getInventory().setSelectedSlot(hotbarSlot);
            pendingRestoreSlot = prev;
        }
        mc.gameMode.useItem(player, InteractionHand.MAIN_HAND);
        rocketCooldown = ROCKET_COOLDOWN_TICKS;
            rocketsFired++;
        return true;
    }

    private static int findSafeRocketHotbarSlot(LocalPlayer player) {
        int sel = player.getInventory().getSelectedSlot();
        if (isSafeFlightRocket(player.getInventory().getItem(sel))) {
            return sel;
        }
        for (int i = 0; i < 9; i++) {
            if (isSafeFlightRocket(player.getInventory().getItem(i))) {
                return i;
            }
        }
        return -1;
    }

    private static int pullSafeRocketToHotbar(Minecraft mc, LocalPlayer player) {
        if (mc.gameMode == null) {
            return -1;
        }
        int invSlot = -1;
        for (int slot = 9; slot < 36; slot++) {
            if (isSafeFlightRocket(player.getInventory().getItem(slot))) {
                invSlot = slot;
                break;
            }
        }
        if (invSlot < 0) {
            return -1;
        }
        int targetHotbar = -1;
        for (int i = 0; i < 9; i++) {
            if (player.getInventory().getItem(i).isEmpty()) {
                targetHotbar = i;
                break;
            }
        }
        if (targetHotbar < 0) {
            for (int i = 8; i >= 0; i--) {
                ItemStack st = player.getInventory().getItem(i);
                if (!st.is(ItemTags.SWORDS)
                        && !st.is(Items.WATER_BUCKET)
                        && !st.is(Items.POWDER_SNOW_BUCKET)
                        && !st.is(Items.BUCKET)) {
                    targetHotbar = i;
                    break;
                }
            }
        }
        if (targetHotbar < 0) {
            targetHotbar = 8;
        }
        mc.gameMode.handleContainerInput(
                player.inventoryMenu.containerId,
                invSlot,
                targetHotbar,
                ContainerInput.SWAP,
                player
        );
        return targetHotbar;
    }

    private static void sendStartFallFlying(Minecraft mc, LocalPlayer player) {
        if (mc.getConnection() != null) {
            mc.getConnection().send(new ServerboundPlayerCommandPacket(
                    player, ServerboundPlayerCommandPacket.Action.START_FALL_FLYING));
        }
    }

    private static float computeSmoothYaw(float curYaw, float desiredYaw, float maxStep) {
        float diff = Mth.wrapDegrees(desiredYaw - curYaw);
        return curYaw + Mth.clamp(diff, -maxStep, maxStep);
    }

    private static void turnYawSmooth(LocalPlayer player, float desiredYaw, float maxStep) {
        player.setYRot(computeSmoothYaw(player.getYRot(), desiredYaw, maxStep));
    }

    private static void smoothPitch(LocalPlayer player, float targetPitch) {
        float cur = player.getXRot();
        float diff = targetPitch - cur;
        float next = cur + Mth.clamp(diff, -MAX_PITCH_STEP, MAX_PITCH_STEP);
        player.setXRot(Mth.clamp(next, -85.0f, 85.0f));
    }

    private static boolean isAheadChunksLoaded(ClientLevel level, double px, double pz, double dirX, double dirZ) {
        for (int dist = 32; dist <= 48; dist += 16) {
            int cx = (int) Math.floor((px + dirX * dist) / 16.0);
            int cz = (int) Math.floor((pz + dirZ * dist) / 16.0);
            var chunk = level.getChunk(cx, cz);
            if (!(chunk instanceof LevelChunk) || chunk instanceof EmptyLevelChunk) {
                return false;
            }
        }
        return true;
    }

    private static boolean scanCorridorBlocked(ClientLevel level, double px, double py, double pz,
                                               double dirX, double dirZ, double minDist, double maxDist,
                                               double halfWidth, int yMinOff, int yMaxOff) {
        double sideX = -dirZ;
        double sideZ = dirX;
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        int baseY = (int) Math.floor(py);

        for (double d = minDist; d <= maxDist; d += 2.0) {
            for (double w = -halfWidth; w <= halfWidth; w += 2.0) {
                int bx = (int) Math.floor(px + dirX * d + sideX * w);
                int bz = (int) Math.floor(pz + dirZ * d + sideZ * w);
                for (int dy = yMinOff; dy <= yMaxOff; dy++) {
                    mpos.set(bx, baseY + dy, bz);
                    if (isObstacleOrHazard(level, mpos)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean isObstacleOrHazard(ClientLevel level, BlockPos pos) {
        BlockState st = level.getBlockState(pos);
        if (st.isAir()) {
            return false;
        }
        if (!st.getCollisionShape(level, pos).isEmpty()) {
            return true;
        }
        Block b = st.getBlock();
        return b == Blocks.LAVA
                || b == Blocks.FIRE
                || b == Blocks.SOUL_FIRE
                || b == Blocks.MAGMA_BLOCK
                || b == Blocks.NETHER_PORTAL
                || b == Blocks.END_PORTAL;
    }
}
