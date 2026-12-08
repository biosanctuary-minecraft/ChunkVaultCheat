package com.chunkvault.bot;

import com.chunkvault.autopilot.BaritoneBridge;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.block.BasePressurePlateBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Opens closed wooden/copper doors, fence gates, and redstone-activated iron doors
 * (buttons, levers, pressure plates) when pathfinding stalls on the way to a base target.
 * Uses local reachability checks to distinguish the outside (player-reachable) side from
 * the inside (goal-connected) side, avoiding wrong-room doors and inside-only activators.
 */
public final class BotDoorOpener {
    public enum Result {
        IDLE,
        RUNNING,
        DONE,
        FAILED
    }

    private enum State {
        IDLE,
        APPROACH_ACTIVATOR,
        ACTIVATE,
        WAIT_OPEN,
        PASS_THROUGH
    }

    private record DoorPlan(
        BlockPos doorPos,
        BlockPos interactPos,
        BlockPos standPos,
        boolean activatorIsPlate,
        BlockPos entrySide,
        BlockPos exitSide,
        BlockPos passThroughPos
    ) {}

    private static final long DOOR_COOLDOWN_TICKS = 160L;
    private static final int CORRIDOR_HALF_WIDTH = 24;

    private final Map<BlockPos, Long> recentDoors = new HashMap<>();
    private State state = State.IDLE;
    private DoorPlan activePlan;
    private int stateTicks;
    private int approachTimeoutTicks = 280;
    private int reopenAttempts;
    private boolean pathIssued;
    private boolean directWalkFailed;
    private boolean alignedToDoorCenter;
    private long localClock;

    public boolean isActive() {
        return state != State.IDLE;
    }

    public void reset() {
        state = State.IDLE;
        activePlan = null;
        stateTicks = 0;
        approachTimeoutTicks = 280;
        reopenAttempts = 0;
        pathIssued = false;
        directWalkFailed = false;
        alignedToDoorCenter = false;
    }

    public void clearCooldowns() {
        recentDoors.clear();
    }

    public static int renderDistanceBlocks(Minecraft mc) {
        if (mc == null || mc.options == null) return 64;
        return Math.max(32, mc.options.getEffectiveRenderDistance() * 16);
    }

    /**
     * Searches closed doors/gates along the corridor between the player and {@code finalGoal}
     * up to the player's effective render distance.
     */
    public boolean tryEngage(Minecraft mc, BlockPos finalGoal) {
        if (mc == null || mc.player == null || mc.level == null || finalGoal == null) {
            return false;
        }
        if (isActive()) return true;

        DoorPlan found = findBestDoor(mc, finalGoal);
        if (found == null) {
            return false;
        }

        BotDirectWalker.stop();
        BaritoneBridge.stop();
        this.activePlan = found;
        this.state = State.APPROACH_ACTIVATOR;
        this.stateTicks = 0;
        double distToStand = Math.sqrt(mc.player.blockPosition().distSqr(found.standPos()));
        this.approachTimeoutTicks = Math.max(240, (int) (distToStand * 14.0) + 100);
        this.reopenAttempts = 0;
        this.pathIssued = false;
        this.directWalkFailed = false;
        this.alignedToDoorCenter = false;
        mc.player.sendSystemMessage(Component.literal(
            "§7[ChunkVault] Открываю дверь (" + found.doorPos().getX() + ", "
                + found.doorPos().getY() + ", " + found.doorPos().getZ()
                + ") -> кнопка (" + found.interactPos().getX() + ", "
                + found.interactPos().getY() + ", " + found.interactPos().getZ() + ")..."));
        return true;
    }

    public Result tick(Minecraft mc) {
        localClock++;
        if (state == State.IDLE || activePlan == null) {
            return Result.IDLE;
        }
        if (mc == null || mc.player == null || mc.level == null || mc.gameMode == null) {
            finishAndCooldown(false);
            return Result.FAILED;
        }

        stateTicks++;
        return switch (state) {
            case APPROACH_ACTIVATOR -> tickApproach(mc);
            case ACTIVATE -> tickActivate(mc);
            case WAIT_OPEN -> tickWaitOpen(mc);
            case PASS_THROUGH -> tickPassThrough(mc);
            default -> Result.IDLE;
        };
    }

    private Result tickApproach(Minecraft mc) {
        if (isDoorOpen(mc.level, activePlan.doorPos())
                && mc.player.distanceToSqr(Vec3.atCenterOf(activePlan.doorPos())) <= 16.0) {
            BotDirectWalker.stop();
            BaritoneBridge.stop();
            alignedToDoorCenter = false;
            transition(State.PASS_THROUGH);
            return Result.RUNNING;
        }

        BlockPos interact = activePlan.interactPos();
        BlockPos stand = activePlan.standPos();
        Vec3 interactCenter = activePlan.activatorIsPlate()
            ? Vec3.atBottomCenterOf(interact)
            : Vec3.atCenterOf(interact);
        Vec3 standCenter = Vec3.atBottomCenterOf(stand);

        double distToInteractSq = mc.player.distanceToSqr(interactCenter);
        double distToStandHoriz = Math.hypot(standCenter.x - mc.player.getX(), standCenter.z - mc.player.getZ());

        if (activePlan.activatorIsPlate()) {
            if (distToInteractSq <= 1.0) {
                BotDirectWalker.stop();
                BaritoneBridge.stop();
                alignedToDoorCenter = false;
                transition(State.PASS_THROUGH);
                return Result.RUNNING;
            }
            if (!directWalkFailed && distToStandHoriz <= 28.0) {
                if (BotDirectWalker.walkToward(mc.player, mc.level, interactCenter, 0.5, 30)
                        == BotDirectWalker.WalkResult.STUCK) {
                    BotDirectWalker.stop();
                    directWalkFailed = true;
                    BaritoneBridge.gotoNear(interact, 0);
                    pathIssued = true;
                }
            } else if (!pathIssued || !BaritoneBridge.isBusy()) {
                BotDirectWalker.stop();
                BaritoneBridge.gotoNear(interact, 0);
                pathIssued = true;
            }
        } else {
            if (distToInteractSq <= 11.5) { // <= ~3.4 blocks reach
                BotDirectWalker.stop();
                BaritoneBridge.stop();
                transition(State.ACTIVATE);
                return Result.RUNNING;
            }
            // Prefer LocalPathfinder A* directly to standPos within 28 blocks (avoids Baritone stalling on base porches).
            if (!directWalkFailed && distToStandHoriz <= 28.0) {
                BotDirectWalker.WalkResult wr = BotDirectWalker.walkToward(mc.player, mc.level, standCenter, 1.2, 30);
                if (wr == BotDirectWalker.WalkResult.ARRIVED) {
                    BotDirectWalker.stop();
                    transition(State.ACTIVATE);
                    return Result.RUNNING;
                }
                if (wr == BotDirectWalker.WalkResult.STUCK) {
                    BotDirectWalker.stop();
                    directWalkFailed = true;
                    BaritoneBridge.gotoNear(stand, 1);
                    pathIssued = true;
                }
            } else if (!pathIssued || !BaritoneBridge.isBusy()) {
                BotDirectWalker.stop();
                BaritoneBridge.gotoNear(stand, 1);
                pathIssued = true;
            }
        }

        if (stateTicks > approachTimeoutTicks) {
            BotDirectWalker.stop();
            BaritoneBridge.stop();
            finishAndCooldown(false);
            return Result.FAILED;
        }
        return Result.RUNNING;
    }

    private Result tickActivate(Minecraft mc) {
        if (isDoorOpen(mc.level, activePlan.doorPos())) {
            alignedToDoorCenter = false;
            transition(State.PASS_THROUGH);
            return Result.RUNNING;
        }
        if (mc.player.containerMenu != mc.player.inventoryMenu) {
            mc.player.closeContainer();
            return Result.RUNNING;
        }

        interactWithBlock(mc, activePlan.interactPos());
        transition(State.WAIT_OPEN);
        return Result.RUNNING;
    }

    private Result tickWaitOpen(Minecraft mc) {
        if (isDoorOpen(mc.level, activePlan.doorPos())) {
            alignedToDoorCenter = false;
            transition(State.PASS_THROUGH);
            return Result.RUNNING;
        }
        if (stateTicks == 6) {
            interactWithBlock(mc, activePlan.interactPos());
        }
        if (stateTicks > 18) {
            finishAndCooldown(false);
            return Result.FAILED;
        }
        return Result.RUNNING;
    }

    private Result tickPassThrough(Minecraft mc) {
        Vec3 doorVec = Vec3.atBottomCenterOf(activePlan.doorPos());
        Vec3 passTarget = Vec3.atBottomCenterOf(activePlan.passThroughPos());
        Vec3 entryVec = Vec3.atBottomCenterOf(activePlan.entrySide());
        Vec3 exitVec = Vec3.atBottomCenterOf(activePlan.exitSide());

        double distToPass = Math.hypot(passTarget.x - mc.player.getX(), passTarget.z - mc.player.getZ());
        double distToEntry = Math.hypot(entryVec.x - mc.player.getX(), entryVec.z - mc.player.getZ());
        double distToExit = Math.hypot(exitVec.x - mc.player.getX(), exitVec.z - mc.player.getZ());
        double distToDoor = Math.hypot(doorVec.x - mc.player.getX(), doorVec.z - mc.player.getZ());

        if (distToPass <= 0.75 || (distToExit + 0.45 < distToEntry && distToDoor > 0.85)) {
            BotDirectWalker.stop();
            finishAndCooldown(true);
            return Result.DONE;
        }

        // If the door closed before we crossed from the entry side, try pressing once more.
        if (!isDoorOpen(mc.level, activePlan.doorPos()) && distToEntry < distToExit && stateTicks > 4) {
            BotDirectWalker.stop();
            if (reopenAttempts < 1) {
                reopenAttempts++;
                transition(activePlan.activatorIsPlate() ? State.APPROACH_ACTIVATOR : State.ACTIVATE);
                return Result.RUNNING;
            }
            finishAndCooldown(false);
            return Result.FAILED;
        }

        // Stage 1: align cleanly with the doorway center so we don't snag the doorframe after clicking a side button.
        if (!alignedToDoorCenter && distToDoor <= 0.65) {
            alignedToDoorCenter = true;
        }
        Vec3 steerTarget = alignedToDoorCenter ? passTarget : doorVec;
        BotDirectWalker.WalkResult wr = BotDirectWalker.driveStraightToward(mc.player, steerTarget, 0.55);
        if (wr == BotDirectWalker.WalkResult.ARRIVED) {
            if (!alignedToDoorCenter) {
                alignedToDoorCenter = true;
            } else {
                BotDirectWalker.stop();
                finishAndCooldown(true);
                return Result.DONE;
            }
        }

        if (stateTicks > 45) {
            BotDirectWalker.stop();
            finishAndCooldown(distToExit < distToEntry);
            return distToExit < distToEntry ? Result.DONE : Result.FAILED;
        }
        return Result.RUNNING;
    }

    private void interactWithBlock(Minecraft mc, BlockPos pos) {
        Vec3 hitVec = Vec3.atCenterOf(pos);
        BotInventoryHelper.lookAt(mc.player, hitVec);
        Direction face = Direction.getApproximateNearest(
            mc.player.getX() - hitVec.x,
            mc.player.getEyeY() - hitVec.y,
            mc.player.getZ() - hitVec.z
        );
        mc.gameMode.useItemOn(
            mc.player,
            InteractionHand.MAIN_HAND,
            new BlockHitResult(hitVec, face, pos, false)
        );
    }

    private DoorPlan findBestDoor(Minecraft mc, BlockPos finalGoal) {
        ClientLevel level = mc.level;
        BlockPos playerPos = mc.player.blockPosition();
        int renderBlocks = renderDistanceBlocks(mc);

        int px = playerPos.getX();
        int pz = playerPos.getZ();
        int gx = finalGoal.getX();
        int gz = finalGoal.getZ();

        int minX = Math.max(px - renderBlocks, Math.min(px, gx) - CORRIDOR_HALF_WIDTH);
        int maxX = Math.min(px + renderBlocks, Math.max(px, gx) + CORRIDOR_HALF_WIDTH);
        int minZ = Math.max(pz - renderBlocks, Math.min(pz, gz) - CORRIDOR_HALF_WIDTH);
        int maxZ = Math.min(pz + renderBlocks, Math.max(pz, gz) + CORRIDOR_HALF_WIDTH);
        int minY = Math.max(-64, Math.min(playerPos.getY(), finalGoal.getY()) - 8);
        int maxY = Math.min(319, Math.max(playerPos.getY(), finalGoal.getY()) + 8);

        double corridorSq = (double) CORRIDOR_HALF_WIDTH * CORRIDOR_HALF_WIDTH;
        double renderSq = (double) renderBlocks * renderBlocks;

        DoorPlan best = null;
        double bestScore = Double.MAX_VALUE;
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();

        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                double dxp = x - px;
                double dzp = z - pz;
                if (dxp * dxp + dzp * dzp > renderSq) continue;
                if (pointToSegmentDistSq(x, z, px, pz, gx, gz) > corridorSq) continue;
                if (!level.hasChunk(x >> 4, z >> 4)) continue;

                for (int y = minY; y <= maxY; y++) {
                    m.set(x, y, z);
                    BlockState st = level.getBlockState(m);
                    Block block = st.getBlock();

                    boolean isDoor = block instanceof DoorBlock;
                    boolean isGate = block instanceof FenceGateBlock;
                    if (!isDoor && !isGate) continue;

                    if (isDoor) {
                        if (st.getValue(DoorBlock.HALF) != DoubleBlockHalf.LOWER) continue;
                        if (st.getValue(DoorBlock.OPEN)) continue;
                    } else if (st.getValue(FenceGateBlock.OPEN)) {
                        continue;
                    }

                    BlockPos doorPos = m.immutable();
                    Long cdUntil = recentDoors.get(doorPos);
                    if (cdUntil != null && localClock < cdUntil) continue;

                    Direction facing = isDoor
                        ? st.getValue(DoorBlock.FACING)
                        : st.getValue(FenceGateBlock.FACING);

                    BlockPos sideA = doorPos.relative(facing);
                    BlockPos sideB = doorPos.relative(facing.getOpposite());

                    // Determine which side actually connects to the goal (inside) vs. player (outside)
                    // instead of relying on raw Euclidean distance through walls.
                    boolean aReachesGoal = canReachLocally(level, sideA, finalGoal, 24, 2);
                    boolean bReachesGoal = canReachLocally(level, sideB, finalGoal, 24, 2);

                    boolean aFromPlayer = canReachLocally(level, playerPos, sideA, 30, 2);
                    boolean bFromPlayer = canReachLocally(level, playerPos, sideB, 30, 2);

                    BlockPos entrySide;
                    BlockPos exitSide;
                    Direction entryDir;
                    boolean leadsToGoal;
                    boolean playerCanReachEntry;

                    if (aReachesGoal && !bReachesGoal) {
                        exitSide = sideA;
                        entrySide = sideB;
                        entryDir = facing.getOpposite();
                        leadsToGoal = true;
                        playerCanReachEntry = bFromPlayer;
                    } else if (bReachesGoal && !aReachesGoal) {
                        exitSide = sideB;
                        entrySide = sideA;
                        entryDir = facing;
                        leadsToGoal = true;
                        playerCanReachEntry = aFromPlayer;
                    } else if (aFromPlayer && !bFromPlayer) {
                        entrySide = sideA;
                        exitSide = sideB;
                        entryDir = facing;
                        leadsToGoal = bReachesGoal;
                        playerCanReachEntry = true;
                    } else if (bFromPlayer && !aFromPlayer) {
                        entrySide = sideB;
                        exitSide = sideA;
                        entryDir = facing.getOpposite();
                        leadsToGoal = aReachesGoal;
                        playerCanReachEntry = true;
                    } else {
                        // Fallback when both or neither are within local A* range: pick side closer to goal as exit.
                        boolean aCloserToGoal = sideA.distSqr(finalGoal) <= sideB.distSqr(finalGoal);
                        exitSide = aCloserToGoal ? sideA : sideB;
                        entrySide = aCloserToGoal ? sideB : sideA;
                        entryDir = aCloserToGoal ? facing.getOpposite() : facing;
                        leadsToGoal = aReachesGoal || bReachesGoal;
                        playerCanReachEntry = aFromPlayer || bFromPlayer;
                    }
                    Direction exitDir = entryDir.getOpposite();

                    BlockPos interactPos = doorPos;
                    boolean isPlate = false;
                    if (st.is(Blocks.IRON_DOOR)) {
                        BlockPos activator = findIronDoorActivator(level, doorPos, entrySide, exitSide);
                        if (activator == null) continue;
                        interactPos = activator;
                        isPlate = level.getBlockState(activator).getBlock() instanceof BasePressurePlateBlock;
                    }

                    BlockPos standPos = findStandPos(level, entrySide, entryDir, interactPos);
                    if (!playerCanReachEntry && playerPos.distSqr(standPos) <= 30.0 * 30.0) {
                        playerCanReachEntry = canReachLocally(level, playerPos, standPos, 30, 1);
                    }
                    // If the door is within 30 blocks and the player cannot walk to its entry side at all, skip it.
                    if (!playerCanReachEntry && playerPos.distSqr(standPos) <= 28.0 * 28.0) {
                        continue;
                    }

                    BlockPos farExit = exitSide.relative(exitDir);
                    BlockPos passThrough = isClearStep(level, farExit) ? farExit : exitSide;

                    double distPlayerToDoor = Math.sqrt(playerPos.distSqr(doorPos));
                    double entryToGoal = Math.sqrt(entrySide.distSqr(finalGoal));
                    double exitToGoal = Math.sqrt(exitSide.distSqr(finalGoal));
                    double progressTowardGoal = entryToGoal - exitToGoal;

                    // Massive priority for doors proven to connect directly to the goal room AND reachable by player.
                    double score = distPlayerToDoor + exitToGoal * 0.65 - progressTowardGoal * 6.0;
                    if (leadsToGoal) score -= 500.0;
                    if (playerCanReachEntry) score -= 100.0;

                    if (score < bestScore) {
                        bestScore = score;
                        best = new DoorPlan(doorPos, interactPos, standPos, isPlate, entrySide, exitSide, passThrough);
                    }
                }
            }
        }
        return best;
    }

    private static boolean canReachLocally(ClientLevel level, BlockPos from, BlockPos to, int maxRadius, int tol) {
        if (from == null || to == null) return false;
        if (Math.abs(from.getX() - to.getX()) > maxRadius || Math.abs(from.getZ() - to.getZ()) > maxRadius) {
            return false;
        }
        if (Math.abs(from.getY() - to.getY()) > 8) {
            return false;
        }
        List<BlockPos> path = LocalPathfinder.findPath(level, from, to, maxRadius, tol);
        return path != null;
    }

    private static BlockPos findStandPos(ClientLevel level, BlockPos entrySide, Direction entryDir, BlockPos interactPos) {
        BlockPos[] candidates = {
            entrySide,
            entrySide.below(),
            entrySide.relative(entryDir),
            entrySide.relative(entryDir).below(),
            interactPos,
            interactPos.below(),
            interactPos.relative(entryDir),
            interactPos.relative(entryDir).below()
        };
        for (BlockPos c : candidates) {
            if (isClearStep(level, c)) {
                return c;
            }
        }
        return entrySide;
    }

    private static double pointToSegmentDistSq(double x, double z, double ax, double az, double bx, double bz) {
        double abx = bx - ax;
        double abz = bz - az;
        double lenSq = abx * abx + abz * abz;
        if (lenSq < 1e-6) {
            double dx = x - ax;
            double dz = z - az;
            return dx * dx + dz * dz;
        }
        double t = ((x - ax) * abx + (z - az) * abz) / lenSq;
        if (t < 0.0) t = 0.0;
        else if (t > 1.0) t = 1.0;
        double cx = ax + t * abx;
        double cz = az + t * abz;
        double dx = x - cx;
        double dz = z - cz;
        return dx * dx + dz * dz;
    }

    private static BlockPos findIronDoorActivator(
            ClientLevel level,
            BlockPos doorPos,
            BlockPos entrySide,
            BlockPos exitSide
    ) {
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();

        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                for (int dy = -1; dy <= 2; dy++) {
                    m.set(doorPos.getX() + dx, doorPos.getY() + dy, doorPos.getZ() + dz);
                    BlockState st = level.getBlockState(m);
                    Block b = st.getBlock();
                    boolean isPlate = b instanceof BasePressurePlateBlock;
                    boolean isButton = b instanceof ButtonBlock;
                    boolean isLever = b instanceof LeverBlock;
                    if (!isPlate && !isButton && !isLever) continue;

                    double toEntry = m.distSqr(entrySide);
                    double toExit = m.distSqr(exitSide);
                    // Only accept activators on the player's (entry) side of the iron door.
                    if (toEntry > toExit + 0.5) continue;

                    double typePenalty = isPlate ? 0.0 : (isLever ? 0.5 : 1.0);
                    double score = toEntry + typePenalty;
                    if (score < bestScore) {
                        bestScore = score;
                        best = m.immutable();
                    }
                }
            }
        }
        return best;
    }

    private static boolean isDoorOpen(ClientLevel level, BlockPos doorPos) {
        BlockState st = level.getBlockState(doorPos);
        Block b = st.getBlock();
        if (b instanceof DoorBlock) return st.getValue(DoorBlock.OPEN);
        if (b instanceof FenceGateBlock) return st.getValue(FenceGateBlock.OPEN);
        return st.getCollisionShape(level, doorPos).isEmpty();
    }

    private static boolean isClearStep(ClientLevel level, BlockPos pos) {
        return LocalPathfinder.isSafeSolidFloor(level, pos.below())
            && LocalPathfinder.isSafePassable(level, pos)
            && LocalPathfinder.isSafePassable(level, pos.above());
    }

    private void finishAndCooldown(boolean success) {
        if (activePlan != null) {
            recentDoors.put(activePlan.doorPos(), localClock + (success ? DOOR_COOLDOWN_TICKS : DOOR_COOLDOWN_TICKS * 2));
        }
        reset();
    }

    private void transition(State next) {
        this.state = next;
        this.stateTicks = 0;
        this.pathIssued = false;
        this.directWalkFailed = false;
    }
}
