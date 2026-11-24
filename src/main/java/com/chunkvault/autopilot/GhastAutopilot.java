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
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.animal.happyghast.HappyGhast;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.EmptyLevelChunk;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.List;

public final class GhastAutopilot {

    public enum State {
        IDLE,
        FLYING,
        AVOIDING,
        WAITING_CHUNK,
        LANDING,
        PAUSED_ALERT
    }

    private static final GhastAutopilot INSTANCE = new GhastAutopilot();

    private volatile State state = State.IDLE;
    private volatile String alertReason = "";
    private volatile BlockPos currentTarget;
    private volatile boolean forwardInput;
    private volatile boolean leftInput;
    private volatile boolean rightInput;

    private boolean savedPauseValid;
    private boolean savedPauseOnLostFocus;
    private boolean ecoFpsApplied;

    private int avoidTicks;
    private int avoidStrafeDir;
    private int stuckTicks;
    private int blockedStuckTicks;
    private double anchorX;
    private double anchorZ;
    private boolean anchorInit;

    private BlockPos overrideTarget;
    private boolean landingMode;

    private GhastAutopilot() {}

    public static GhastAutopilot get() {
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

    public boolean isActive() {
        return state == State.FLYING
                || state == State.AVOIDING
                || state == State.WAITING_CHUNK
                || state == State.LANDING;
    }

    public boolean isFlying() {
        return isActive();
    }

    public boolean forwardInput() {
        return forwardInput;
    }

    public boolean leftInput() {
        return leftInput;
    }

    public boolean rightInput() {
        return rightInput;
    }

    public static HappyGhast activeGhast(LocalPlayer player) {
        if (player == null) {
            return null;
        }
        Entity vehicle = player.getVehicle();
        if (vehicle instanceof HappyGhast ghast) {
            return ghast;
        }
        return null;
    }

    public boolean start() {
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer player = mc.player;
        ClientLevel level = mc.level;
        if (player == null || level == null) {
            return false;
        }
        if (activeGhast(player) == null) {
            player.sendSystemMessage(Component.literal("§c[ChunkVault] " + Lang.s("autopilot.need_ghast")));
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
        RoutePlanner.get().configure(s.autopilotRouteMode(), s.autopilotOverlap());
        RoutePlanner.get().reset();

        alertReason = "";
        overrideTarget = null;
        landingMode = false;
        avoidTicks = 0;
        avoidStrafeDir = 0;
        stuckTicks = 0;
        blockedStuckTicks = 0;
        anchorInit = false;
        forwardInput = false;
        leftInput = false;
        rightInput = false;

        if (s.autopilotNoPauseBg() && !savedPauseValid) {
            savedPauseOnLostFocus = mc.options.pauseOnLostFocus;
            savedPauseValid = true;
            mc.options.pauseOnLostFocus = false;
        }

        state = State.FLYING;
        player.sendSystemMessage(Component.literal("§a[ChunkVault] "
                + Lang.s("autopilot.started", Lang.s("autopilot.mode." + s.autopilotRouteMode().id()), s.autopilotTargetY(dim))));
        return true;
    }

    public void stop() {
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

    public void toggle() {
        if (isActive()) {
            stop();
        } else {
            start();
        }
    }

    public void beginLanding(BlockPos landingSpot) {
        if (landingSpot == null) {
            return;
        }
        overrideTarget = landingSpot;
        landingMode = true;
        avoidTicks = 0;
        avoidStrafeDir = 0;
        state = State.LANDING;
    }

    public void abortLandingToHover() {
        overrideTarget = null;
        landingMode = false;
        forwardInput = false;
        leftInput = false;
        rightInput = false;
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
        overrideTarget = null;
        landingMode = false;
        forwardInput = false;
        leftInput = false;
        rightInput = false;
        avoidTicks = 0;
        avoidStrafeDir = 0;
        stuckTicks = 0;
        blockedStuckTicks = 0;
        anchorInit = false;

        Minecraft mc = Minecraft.getInstance();
        restoreBackgroundOptions(mc);

        if (notify && wasActive && nextState == State.IDLE && mc.player != null) {
            mc.player.sendSystemMessage(Component.literal("§e[ChunkVault] " + Lang.s("autopilot.stopped")));
        }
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

        HappyGhast ghast = activeGhast(player);
        if (ghast == null) {
            stopInternal(State.IDLE, "", true);
            return;
        }

        String dim = level.dimension().identifier().toString();
        double px = ghast.getX();
        double py = ghast.getY();
        double pz = ghast.getZ();

        BlockPos target;
        int targetY;
        if (landingMode && overrideTarget != null) {
            target = overrideTarget;
            targetY = overrideTarget.getY();
            state = State.LANDING;
        } else {
            targetY = s.autopilotTargetY(dim);
            RoutePlanner planner = RoutePlanner.get();
            planner.configure(s.autopilotRouteMode(), s.autopilotOverlap());
            target = planner.currentTarget(mc, level, px, pz, targetY);
            if (target == null) {
                if (planner.isCompleted()) {
                    stopInternal(State.IDLE, "", false);
                    player.sendSystemMessage(Component.literal("§a[ChunkVault] " + Lang.s("autopilot.completed")));
                    if (AreaPlan.isAutoStop() && RecordingState.get().isActive()) {
                        ChunkVaultClient.stopRecording();
                    }
                    SafetyMonitor.flashWindow(mc);
                } else {
                    stop();
                }
                return;
            }
        }

        currentTarget = target;

        double dx = target.getX() + 0.5 - px;
        double dz = target.getZ() + 0.5 - pz;
        double horizDist = Math.hypot(dx, dz);

        float desiredYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float curYaw = player.getYRot();
        float yawDiff = Mth.wrapDegrees(desiredYaw - curYaw);
        float maxTurn = s.autopilotMaxTurnDeg();
        float nextYaw = curYaw + Mth.clamp(yawDiff, -maxTurn, maxTurn);
        player.setYRot(nextYaw);

        double rad = Math.toRadians(nextYaw);
        double dirX = -Math.sin(rad);
        double dirZ = Math.cos(rad);

        if (!landingMode && !isAheadChunksLoaded(level, px, pz, dirX, dirZ)) {
            state = State.WAITING_CHUNK;
            forwardInput = false;
            leftInput = false;
            rightInput = false;
            smoothPitch(player, 0.0f);
            return;
        }

        if (!landingMode && !RoutePlanner.isInsideSafeBorder(level, px + dirX * 6.0, pz + dirZ * 6.0, 2.0)) {
            WorldBorder wb = level.getWorldBorder();
            double safeX = RoutePlanner.clampXToBorder(wb, px, RoutePlanner.BORDER_MARGIN);
            double safeZ = RoutePlanner.clampZToBorder(wb, pz, RoutePlanner.BORDER_MARGIN);
            float borderYaw = (float) Math.toDegrees(Math.atan2(-(safeX - px), safeZ - pz));
            float bDiff = Mth.wrapDegrees(borderYaw - curYaw);
            player.setYRot(curYaw + Mth.clamp(bDiff, -maxTurn, maxTurn));
            forwardInput = Math.abs(bDiff) < 45.0f;
            leftInput = false;
            rightInput = false;
            smoothPitch(player, 0.0f);
            state = State.AVOIDING;
            return;
        }

        boolean obstacleAhead = !landingMode && scanCorridorBlocked(level, px, py, pz, dirX, dirZ, 4.0, 14.0, 2.5, -1, 4);
        boolean closeObstacle = !landingMode && scanCorridorBlocked(level, px, py, pz, dirX, dirZ, 2.0, 5.5, 2.5, -1, 4);

        updateStuckTracking(px, pz, obstacleAhead);
        if (blockedStuckTicks >= 160) {
            stopWithAlert(Lang.s("autopilot.alert.stuck"));
            return;
        }

        if (obstacleAhead || avoidTicks > 0 || blockedStuckTicks >= 60) {
            handleObstacleAvoidance(level, player, dim, px, py, pz, dirX, dirZ, closeObstacle);
            return;
        }

        if (!landingMode) {
            state = State.FLYING;
        }

        boolean shouldBrakeForTurn = false;
        if (!landingMode && horizDist < 5.0) {
            List<BlockPos> preview = RoutePlanner.get().previewWaypoints(2);
            if (preview.size() < 2) {
                shouldBrakeForTurn = true;
            } else {
                BlockPos nextWp = preview.get(1);
                double ndx = nextWp.getX() - target.getX();
                double ndz = nextWp.getZ() - target.getZ();
                if (ndx * ndx + ndz * ndz > 1.0) {
                    float nextSegYaw = (float) Math.toDegrees(Math.atan2(-ndx, ndz));
                    if (Math.abs(Mth.wrapDegrees(nextSegYaw - desiredYaw)) > 45.0f) {
                        shouldBrakeForTurn = true;
                    }
                }
            }
        }

        boolean isOverworld = Level.OVERWORLD.identifier().toString().equals(dim);
        double dy = targetY - py;
        float desiredPitch = 0.0f;
        if (dy > 1.5 && !isSpaceBlocked(level, px, py + 4.0, pz, 2.2, 2)) {
            if (isOverworld && py < 180.0) {
                desiredPitch = (float) -Mth.clamp(dy * 0.45, 4.0, 22.0);
            } else {
                desiredPitch = (float) -Mth.clamp(dy * 0.35, 2.0, 10.0);
            }
        } else if (dy < -1.5 && !isSpaceBlocked(level, px, py - 2.0, pz, 2.2, 1)) {
            desiredPitch = (float) Mth.clamp((-dy) * 0.35, 2.0, 10.0);
        }
        smoothPitch(player, desiredPitch);

        boolean aligned = Math.abs(yawDiff) <= 55.0f;
        if (landingMode && horizDist <= 2.5) {
            forwardInput = false;
            if (Math.abs(dy) > 1.0) {
                smoothPitch(player, dy < 0 ? 45.0f : -35.0f);
                forwardInput = true;
            }
        } else {
            forwardInput = aligned && !shouldBrakeForTurn;
        }
        leftInput = false;
        rightInput = false;
    }

    private void handleObstacleAvoidance(ClientLevel level, LocalPlayer player, String dim,
                                         double px, double py, double pz, double dirX, double dirZ,
                                         boolean closeObstacle) {
        state = State.AVOIDING;
        boolean isNether = Level.NETHER.identifier().toString().equals(dim);
        double maxSafeY = Level.END.identifier().toString().equals(dim) ? 245.0 : (isNether ? 120.0 : 316.0);
        boolean canClimb = !isNether && py < maxSafeY && !isSpaceBlocked(level, px, py + 4.0, pz, 2.5, 3);

        if (canClimb) {
            smoothPitch(player, closeObstacle ? -65.0f : -55.0f);
            forwardInput = true;
            leftInput = false;
            rightInput = false;
            avoidTicks = Math.max(avoidTicks, 12);
        } else {
            if (avoidStrafeDir == 0) {
                double leftX = -dirZ;
                double leftZ = dirX;
                boolean leftClear = !scanCorridorBlocked(level, px + leftX * 4.0, py, pz + leftZ * 4.0,
                        dirX, dirZ, 2.0, 12.0, 2.2, -1, 4);
                boolean rightClear = !scanCorridorBlocked(level, px - leftX * 4.0, py, pz - leftZ * 4.0,
                        dirX, dirZ, 2.0, 12.0, 2.2, -1, 4);
                if (leftClear && !rightClear) {
                    avoidStrafeDir = 1;
                } else if (rightClear && !leftClear) {
                    avoidStrafeDir = -1;
                } else {
                    avoidStrafeDir = (avoidTicks & 1) == 0 ? 1 : -1;
                }
            }
            smoothPitch(player, 0.0f);
            forwardInput = !closeObstacle;
            leftInput = avoidStrafeDir > 0;
            rightInput = avoidStrafeDir < 0;
            avoidTicks = Math.max(avoidTicks, 18);
        }

        if (avoidTicks > 0) {
            avoidTicks--;
            if (avoidTicks == 0) {
                avoidStrafeDir = 0;
            }
        }
    }

    private void updateStuckTracking(double px, double pz, boolean obstacleAhead) {
        if (!forwardInput) {
            anchorInit = false;
            stuckTicks = 0;
            blockedStuckTicks = 0;
            return;
        }
        if (!anchorInit) {
            anchorX = px;
            anchorZ = pz;
            anchorInit = true;
            stuckTicks = 0;
            blockedStuckTicks = 0;
            return;
        }
        double movedSq = (px - anchorX) * (px - anchorX) + (pz - anchorZ) * (pz - anchorZ);
        if (movedSq >= 1.5 * 1.5) {
            anchorX = px;
            anchorZ = pz;
            stuckTicks = 0;
            blockedStuckTicks = 0;
            return;
        }
        stuckTicks++;
        if (stuckTicks >= 60) {
            if (obstacleAhead) {
                blockedStuckTicks++;
            } else {
                blockedStuckTicks = 0;
            }
        }
    }

    private static void smoothPitch(LocalPlayer player, float targetPitch) {
        float cur = player.getXRot();
        float diff = targetPitch - cur;
        float next = cur + Mth.clamp(diff, -8.0f, 8.0f);
        player.setXRot(Mth.clamp(next, -85.0f, 85.0f));
    }

    private static boolean isAheadChunksLoaded(ClientLevel level, double px, double pz, double dirX, double dirZ) {
        for (int dist = 16; dist <= 32; dist += 16) {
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
            for (double w = -halfWidth; w <= halfWidth; w += 1.25) {
                int bx = (int) Math.floor(px + dirX * d + sideX * w);
                int bz = (int) Math.floor(pz + dirZ * d + sideZ * w);
                for (int dy = yMinOff; dy <= yMaxOff; dy++) {
                    int by = baseY + dy;
                    mpos.set(bx, by, bz);
                    if (isObstacleOrHazard(level, mpos)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean isSpaceBlocked(ClientLevel level, double cx, double cy, double cz,
                                          double halfWidth, int height) {
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        int baseY = (int) Math.floor(cy);
        for (double ox = -halfWidth; ox <= halfWidth; ox += 1.25) {
            for (double oz = -halfWidth; oz <= halfWidth; oz += 1.25) {
                int bx = (int) Math.floor(cx + ox);
                int bz = (int) Math.floor(cz + oz);
                for (int dy = 0; dy <= height; dy++) {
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
                || b == Blocks.CAMPFIRE
                || b == Blocks.SOUL_CAMPFIRE
                || b == Blocks.NETHER_PORTAL
                || b == Blocks.END_PORTAL
                || b == Blocks.WITHER_ROSE
                || b == Blocks.SWEET_BERRY_BUSH
                || b == Blocks.CACTUS
                || b == Blocks.POWDER_SNOW;
    }
}
