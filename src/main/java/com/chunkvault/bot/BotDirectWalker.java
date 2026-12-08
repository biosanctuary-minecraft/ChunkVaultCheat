package com.chunkvault.bot;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

import java.util.List;

/**
 * Local 3D path-following ground-walking controller for short/medium distances (up to 32 blocks).
 * Uses {@link LocalPathfinder} A* waypoints to steer around trunks, walls, low leaves,
 * cliffs, and pits instead of walking blindly into obstacles.
 */
public final class BotDirectWalker {
    public enum WalkResult {
        ARRIVED,
        WALKING,
        STUCK
    }

    public static final int STUCK_TIMEOUT_TICKS = 20;

    private static volatile boolean active;
    private static volatile boolean forward;
    private static volatile boolean jump;
    private static volatile long tickClock;
    private static volatile long lastDriveTick = -100L;

    private static List<BlockPos> activePath;
    private static int pathIndex;
    private static BlockPos plannedGoalBlock;
    private static int replanAttempts;
    private static double lastCheckX;
    private static double lastCheckZ;
    private static int stuckTicks;

    private BotDirectWalker() {}

    public static void onClientTick() {
        tickClock++;
        if (active && (tickClock - lastDriveTick) > 1L) {
            active = false;
            forward = false;
            jump = false;
        }
    }

    public static void stop() {
        active = false;
        forward = false;
        jump = false;
        activePath = null;
        pathIndex = 0;
        plannedGoalBlock = null;
        replanAttempts = 0;
        stuckTicks = 0;
    }

    public static boolean isWalking() {
        return active && (tickClock - lastDriveTick) <= 1L;
    }

    public static boolean forwardInput() {
        return forward;
    }

    public static boolean jumpInput() {
        return jump;
    }

    /**
     * Immediate straight-line movement toward {@code target} without A* planning delay.
     * Used by {@link BotDoorOpener} to clear button-activated doorways before the pulse ends.
     */
    public static WalkResult driveStraightToward(LocalPlayer player, Vec3 target, double stopDist) {
        if (player == null || target == null) {
            stop();
            return WalkResult.STUCK;
        }
        double dx = target.x - player.getX();
        double dz = target.z - player.getZ();
        double distHoriz = Math.hypot(dx, dz);
        if (distHoriz <= stopDist && Math.abs(target.y - player.getY()) <= 2.2) {
            stop();
            return WalkResult.ARRIVED;
        }

        float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        player.setYRot(yaw);
        player.yHeadRot = yaw;

        active = true;
        forward = true;
        jump = player.isInWater() || (player.horizontalCollision && player.onGround());
        lastDriveTick = tickClock;
        return WalkResult.WALKING;
    }

    public static WalkResult walkToward(LocalPlayer player, ClientLevel level, Vec3 target, double stopDist) {
        return walkToward(player, level, target, stopDist, 14);
    }

    public static WalkResult walkToward(LocalPlayer player, ClientLevel level, Vec3 target, double stopDist, int maxRadius) {
        if (player == null || level == null || target == null) {
            stop();
            return WalkResult.STUCK;
        }
        double dx = target.x - player.getX();
        double dz = target.z - player.getZ();
        double distHoriz = Math.hypot(dx, dz);
        if (distHoriz <= stopDist && Math.abs(target.y - player.getY()) <= 2.2) {
            stop();
            return WalkResult.ARRIVED;
        }

        int searchRadius = Mth.clamp(maxRadius, 8, 32);
        BlockPos goalBlock = BlockPos.containing(target.x, target.y + 0.1, target.z);
        if (activePath == null || plannedGoalBlock == null || plannedGoalBlock.distSqr(goalBlock) > 2.25) {
            int tol = stopDist >= 0.7 ? 1 : 0;
            List<BlockPos> found = planWithFallbackTolerance(level, player.blockPosition(), goalBlock, searchRadius, tol);
            if (found == null) {
                active = false;
                forward = false;
                jump = false;
                return WalkResult.STUCK;
            }
            activePath = found;
            pathIndex = 0;
            plannedGoalBlock = goalBlock;
            replanAttempts = 0;
            lastCheckX = player.getX();
            lastCheckZ = player.getZ();
            stuckTicks = 0;
        } else {
            if (Math.hypot(player.getX() - lastCheckX, player.getZ() - lastCheckZ) >= 0.25) {
                lastCheckX = player.getX();
                lastCheckZ = player.getZ();
                stuckTicks = 0;
            } else {
                stuckTicks += player.horizontalCollision ? 2 : 1;
            }

            if (stuckTicks >= 12 && replanAttempts == 0) {
                int tol = stopDist >= 0.7 ? 1 : 0;
                List<BlockPos> replanned = planWithFallbackTolerance(level, player.blockPosition(), goalBlock, searchRadius, tol);
                if (replanned == null) {
                    active = false;
                    forward = false;
                    jump = false;
                    return WalkResult.STUCK;
                }
                activePath = replanned;
                pathIndex = 0;
                replanAttempts = 1;
                stuckTicks = 0;
                lastCheckX = player.getX();
                lastCheckZ = player.getZ();
            } else if (stuckTicks >= STUCK_TIMEOUT_TICKS) {
                active = false;
                forward = false;
                jump = false;
                return WalkResult.STUCK;
            }
        }

        while (pathIndex < activePath.size()) {
            BlockPos wp = activePath.get(pathIndex);
            double wdx = wp.getX() + 0.5 - player.getX();
            double wdz = wp.getZ() + 0.5 - player.getZ();
            if (Math.hypot(wdx, wdz) <= 0.45 && Math.abs(wp.getY() - player.getY()) <= 0.85) {
                pathIndex++;
            } else {
                break;
            }
        }

        Vec3 steerPos;
        boolean stepUp;
        if (pathIndex < activePath.size()) {
            BlockPos wp = activePath.get(pathIndex);
            steerPos = Vec3.atBottomCenterOf(wp);
            stepUp = wp.getY() > player.getY() + 0.35;
        } else {
            steerPos = target;
            stepUp = false;
        }

        double sdx = steerPos.x - player.getX();
        double sdz = steerPos.z - player.getZ();
        double steerHoriz = Math.hypot(sdx, sdz);

        float yaw = (float) Math.toDegrees(Math.atan2(-sdx, sdz));
        player.setYRot(yaw);
        player.yHeadRot = yaw;

        boolean needJump = player.isInWater() || (stepUp && player.onGround() && steerHoriz <= 1.35);

        active = true;
        forward = true;
        jump = needJump;
        lastDriveTick = tickClock;
        return WalkResult.WALKING;
    }

    private static List<BlockPos> planWithFallbackTolerance(ClientLevel level, BlockPos start, BlockPos goal, int radius, int tol) {
        List<BlockPos> found = LocalPathfinder.findPath(level, start, goal, radius, tol);
        if (found == null && tol == 0) {
            found = LocalPathfinder.findPath(level, start, goal, radius, 1);
        }
        return found;
    }

    public static int stuckTicks() {
        return Mth.clamp(stuckTicks, 0, STUCK_TIMEOUT_TICKS);
    }
}
