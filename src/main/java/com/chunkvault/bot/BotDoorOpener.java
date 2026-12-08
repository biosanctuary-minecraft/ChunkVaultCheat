package com.chunkvault.bot;

import com.chunkvault.autopilot.BaritoneBridge;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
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
import java.util.Map;

/**
 * Opens closed wooden/copper doors, fence gates, and redstone-activated iron doors
 * (buttons, levers, pressure plates) when pathfinding stalls near a base entrance,
 * then dashes straight through the doorway before a button pulse expires.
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
        boolean activatorIsPlate,
        BlockPos entrySide,
        BlockPos exitSide,
        BlockPos passThroughPos
    ) {}

    private static final long DOOR_COOLDOWN_TICKS = 160L;

    private final Map<BlockPos, Long> recentDoors = new HashMap<>();
    private State state = State.IDLE;
    private DoorPlan activePlan;
    private int stateTicks;
    private int reopenAttempts;
    private boolean pathIssued;
    private long localClock;

    public boolean isActive() {
        return state != State.IDLE;
    }

    public void reset() {
        state = State.IDLE;
        activePlan = null;
        stateTicks = 0;
        reopenAttempts = 0;
        pathIssued = false;
    }

    public void clearCooldowns() {
        recentDoors.clear();
    }

    /**
     * Searches nearby closed doors/gates that lead toward {@code finalGoal}.
     * Returns {@code true} if a suitable door (and activator for iron doors) was found and engaged.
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
        this.reopenAttempts = 0;
        this.pathIssued = false;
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
        if (isDoorOpen(mc.level, activePlan.doorPos())) {
            BotDirectWalker.stop();
            BaritoneBridge.stop();
            transition(State.PASS_THROUGH);
            return Result.RUNNING;
        }

        BlockPos target = activePlan.interactPos();
        Vec3 targetCenter = activePlan.activatorIsPlate()
            ? Vec3.atBottomCenterOf(target)
            : Vec3.atCenterOf(target);
        double distSq = mc.player.distanceToSqr(targetCenter);

        if (activePlan.activatorIsPlate()) {
            if (distSq <= 1.0) {
                BotDirectWalker.stop();
                BaritoneBridge.stop();
                transition(State.PASS_THROUGH);
                return Result.RUNNING;
            }
            if (distSq <= 100.0 && stateTicks < 50) {
                if (BotDirectWalker.walkToward(mc.player, mc.level, targetCenter, 0.5)
                        == BotDirectWalker.WalkResult.STUCK) {
                    BotDirectWalker.stop();
                    BaritoneBridge.gotoNear(target, 0);
                    pathIssued = true;
                }
            } else if (!pathIssued || !BaritoneBridge.isBusy()) {
                BotDirectWalker.stop();
                BaritoneBridge.gotoNear(target, 0);
                pathIssued = true;
            }
        } else {
            if (distSq <= 10.24) { // <= 3.2 blocks reach
                BotDirectWalker.stop();
                BaritoneBridge.stop();
                transition(State.ACTIVATE);
                return Result.RUNNING;
            }
            if (distSq <= 100.0 && stateTicks < 50) {
                if (BotDirectWalker.walkToward(mc.player, mc.level, targetCenter, 2.4)
                        == BotDirectWalker.WalkResult.STUCK) {
                    BotDirectWalker.stop();
                    BaritoneBridge.gotoNear(target, 2);
                    pathIssued = true;
                }
            } else if (!pathIssued || !BaritoneBridge.isBusy()) {
                BotDirectWalker.stop();
                BaritoneBridge.gotoNear(target, 2);
                pathIssued = true;
            }
        }

        if (stateTicks > 140) {
            BotDirectWalker.stop();
            BaritoneBridge.stop();
            finishAndCooldown(false);
            return Result.FAILED;
        }
        return Result.RUNNING;
    }

    private Result tickActivate(Minecraft mc) {
        if (isDoorOpen(mc.level, activePlan.doorPos())) {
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
        Vec3 passTarget = Vec3.atBottomCenterOf(activePlan.passThroughPos());
        Vec3 entryVec = Vec3.atBottomCenterOf(activePlan.entrySide());
        Vec3 exitVec = Vec3.atBottomCenterOf(activePlan.exitSide());
        Vec3 doorVec = Vec3.atBottomCenterOf(activePlan.doorPos());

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

        BotDirectWalker.WalkResult wr = BotDirectWalker.driveStraightToward(mc.player, passTarget, 0.75);
        if (wr == BotDirectWalker.WalkResult.ARRIVED) {
            BotDirectWalker.stop();
            finishAndCooldown(true);
            return Result.DONE;
        }

        if (stateTicks > 40) {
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
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();

        DoorPlan best = null;
        double bestScore = Double.MAX_VALUE;
        int radius = 18;

        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                for (int dy = -3; dy <= 3; dy++) {
                    m.set(playerPos.getX() + dx, playerPos.getY() + dy, playerPos.getZ() + dz);
                    if (!level.isLoaded(m)) continue;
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
                    double distA = playerPos.distSqr(sideA);
                    double distB = playerPos.distSqr(sideB);

                    BlockPos entrySide = distA <= distB ? sideA : sideB;
                    BlockPos exitSide = distA <= distB ? sideB : sideA;
                    Direction exitDir = distA <= distB ? facing.getOpposite() : facing;

                    // Pick activator: direct click for wooden/copper doors & gates, redstone trigger for iron doors.
                    BlockPos interactPos = doorPos;
                    boolean isPlate = false;
                    if (st.is(Blocks.IRON_DOOR)) {
                        BlockPos activator = findIronDoorActivator(level, doorPos, entrySide, exitSide);
                        if (activator == null) continue;
                        interactPos = activator;
                        isPlate = level.getBlockState(activator).getBlock() instanceof BasePressurePlateBlock;
                    }

                    BlockPos farExit = exitSide.relative(exitDir);
                    BlockPos passThrough = isClearStep(level, farExit) ? farExit : exitSide;

                    double distPlayerToDoor = Math.sqrt(playerPos.distSqr(doorPos));
                    double entryToGoal = Math.sqrt(entrySide.distSqr(finalGoal));
                    double exitToGoal = Math.sqrt(exitSide.distSqr(finalGoal));
                    double progressTowardGoal = entryToGoal - exitToGoal;

                    // Strongly prefer doors whose exit side is closer to the final workstation/chest.
                    double score = distPlayerToDoor + exitToGoal * 0.45 - progressTowardGoal * 6.0;
                    if (score < bestScore) {
                        bestScore = score;
                        best = new DoorPlan(doorPos, interactPos, isPlate, entrySide, exitSide, passThrough);
                    }
                }
            }
        }
        return best;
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
                    // Skip activators clearly on the far (inside) side of the locked iron door.
                    if (toEntry > toExit + 2.5) continue;

                    // Prefer pressure plate > lever > button, and closer to entry side.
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
    }
}
