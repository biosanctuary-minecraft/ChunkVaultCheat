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
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Opens closed wooden/copper doors, fence gates, and redstone-activated iron doors
 * (buttons, levers, pressure plates) when pathfinding stalls on the way to a base target.
 * Uses local reachability checks to distinguish the outside (player-reachable) side from
 * the inside (goal-connected) side, avoiding wrong-room doors and inside-only activators.
 *
 * Fixes over the previous version:
 *  - cooldowns use wall-clock time (the old tick clock only advanced while the opener was active,
 *    so a failed door stayed blocked forever and the bot could not leave the room);
 *  - pressure plates: the bot now really steps ON the plate, holds it until the door opens,
 *    and falls back to a straight walk if A* / Baritone cannot path onto the plate;
 *  - Baritone is no longer re-issued every tick (that spammed path calculations and caused lag);
 *  - a failed activator is blacklisted so the next attempt tries another button/lever/plate;
 *  - activator search radius is larger (a plate is often 3-4 blocks before the door);
 *  - only the most promising doors get the expensive A* reachability checks.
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
        HOLD_PLATE,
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

    private record Candidate(BlockPos pos, double cheapScore) {}

    private record Scored(DoorPlan plan, double score) {}

    private static final long DOOR_COOLDOWN_MS = 8_000L;
    private static final long FAILED_DOOR_COOLDOWN_MS = 16_000L;
    private static final long IRON_RETRY_COOLDOWN_MS = 1_000L;
    private static final long BAD_ACTIVATOR_MS = 60_000L;

    private static final int CORRIDOR_HALF_WIDTH = 24;
    private static final int MAX_DOOR_EVALS = 10;
    private static final int ACTIVATOR_RADIUS = 4;
    private static final int BARITONE_REISSUE_TICKS = 40;
    private static final int MAX_BARITONE_ISSUES = 2;
    private static final int HOLD_PLATE_TIMEOUT_TICKS = 30;
    private static final int STRAIGHT_STUCK_TICKS = 25;
    private static final int MAX_PLATE_REOPENS = 3;
    private static final int MAX_HOLD_RETRIES = 4;

    private final Map<BlockPos, Long> recentDoors = new HashMap<>();
    private final Map<BlockPos, Long> badActivators = new HashMap<>();
    private State state = State.IDLE;
    private DoorPlan activePlan;
    private int stateTicks;
    private int approachTimeoutTicks = 280;
    private int reopenAttempts;
    private int holdRetries;
    private boolean pathIssued;
    private boolean directWalkFailed;
    private boolean alignedToDoorCenter;
    private int baritoneIssues;
    private int lastBaritoneIssueTick = -1000;
    private boolean straightFailed;
    private int straightStillTicks;
    private double straightLastX = Double.NaN;
    private double straightLastZ = Double.NaN;

    public boolean isActive() {
        return state != State.IDLE;
    }

    public void reset() {
        state = State.IDLE;
        activePlan = null;
        stateTicks = 0;
        approachTimeoutTicks = 280;
        reopenAttempts = 0;
        holdRetries = 0;
        pathIssued = false;
        directWalkFailed = false;
        alignedToDoorCenter = false;
        baritoneIssues = 0;
        lastBaritoneIssueTick = -1000;
        straightFailed = false;
        straightStillTicks = 0;
        straightLastX = Double.NaN;
        straightLastZ = Double.NaN;
    }

    public void clearCooldowns() {
        recentDoors.clear();
        badActivators.clear();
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
        this.holdRetries = 0;
        this.pathIssued = false;
        this.directWalkFailed = false;
        this.alignedToDoorCenter = false;
        this.baritoneIssues = 0;
        this.lastBaritoneIssueTick = -1000;
        this.straightFailed = false;
        this.straightStillTicks = 0;
        this.straightLastX = Double.NaN;
        this.straightLastZ = Double.NaN;
        chat(mc, "§7[ChunkVault] Открываю дверь (" + found.doorPos().getX() + ", "
            + found.doorPos().getY() + ", " + found.doorPos().getZ()
            + ") -> " + activatorLabel(mc.level, found) + " (" + found.interactPos().getX() + ", "
            + found.interactPos().getY() + ", " + found.interactPos().getZ() + ")...");
        return true;
    }

    public Result tick(Minecraft mc) {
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
            case HOLD_PLATE -> tickHoldPlate(mc);
            case PASS_THROUGH -> tickPassThrough(mc);
            default -> Result.IDLE;
        };
    }

    // ------------------------------------------------------------------ approach

    private Result tickApproach(Minecraft mc) {
        if (isDoorOpen(mc.level, activePlan.doorPos())
                && mc.player.distanceToSqr(Vec3.atCenterOf(activePlan.doorPos())) <= 16.0) {
            BotDirectWalker.stop();
            BaritoneBridge.stop();
            alignedToDoorCenter = false;
            transition(State.PASS_THROUGH);
            return Result.RUNNING;
        }

        Result r = activePlan.activatorIsPlate() ? tickApproachPlate(mc) : tickApproachInteract(mc);
        if (r != null) {
            return r;
        }

        if (stateTicks > approachTimeoutTicks) {
            return failApproach(mc, "не дошёл до активатора за отведённое время");
        }
        return Result.RUNNING;
    }

    /** Pressure plate: the bot has to stand ON the plate. Returns non-null only when the state changed. */
    private Result tickApproachPlate(Minecraft mc) {
        BlockPos plate = activePlan.interactPos();
        Vec3 plateCenter = Vec3.atBottomCenterOf(plate);

        if (isOnPlate(mc, plate)) {
            BotDirectWalker.stop();
            BaritoneBridge.stop();
            transition(State.HOLD_PLATE);
            return Result.RUNNING;
        }

        double distH = Math.hypot(plateCenter.x - mc.player.getX(), plateCenter.z - mc.player.getZ());
        double distV = Math.abs(plateCenter.y - mc.player.getY());

        // 1) Local A* walker.
        if (!directWalkFailed && distH <= 28.0) {
            BotDirectWalker.WalkResult wr = BotDirectWalker.walkToward(mc.player, mc.level, plateCenter, 0.3, 30);
            if (wr == BotDirectWalker.WalkResult.STUCK) {
                BotDirectWalker.stop();
                directWalkFailed = true;
            } else if (wr == BotDirectWalker.WalkResult.ARRIVED && !isOnPlate(mc, plate)) {
                // A* thinks we are there but we are not physically on the plate (height / offset mismatch).
                BotDirectWalker.stop();
                directWalkFailed = true;
            }
            return null;
        }

        // 2) Plates have no collision: when close, just walk straight onto it.
        if (!straightFailed && distH <= 8.0 && distV <= 3.0) {
            double px = mc.player.getX();
            double pz = mc.player.getZ();
            if (!Double.isNaN(straightLastX) && Math.hypot(px - straightLastX, pz - straightLastZ) < 0.03) {
                straightStillTicks++;
            } else {
                straightStillTicks = 0;
            }
            straightLastX = px;
            straightLastZ = pz;

            BotDirectWalker.WalkResult sr = BotDirectWalker.driveStraightToward(mc.player, plateCenter, 0.2);
            if (sr == BotDirectWalker.WalkResult.ARRIVED && !isOnPlate(mc, plate)) {
                BotDirectWalker.stop();
                straightFailed = true;
            } else if (straightStillTicks >= STRAIGHT_STUCK_TICKS) {
                BotDirectWalker.stop();
                straightFailed = true;
            }
            return null;
        }

        // 3) Baritone, throttled (never every tick).
        issueBaritone(plate, 0);
        if (baritoneGaveUp()) {
            return failApproach(mc, "нет пути до пластины");
        }
        return null;
    }

    /** Button / lever / wooden door / gate. Returns non-null only when the state changed. */
    private Result tickApproachInteract(Minecraft mc) {
        BlockPos interact = activePlan.interactPos();
        BlockPos stand = activePlan.standPos();
        Vec3 interactCenter = Vec3.atCenterOf(interact);
        Vec3 standCenter = Vec3.atBottomCenterOf(stand);

        double distToInteractSq = mc.player.distanceToSqr(interactCenter);
        double distToStandHoriz = Math.hypot(standCenter.x - mc.player.getX(), standCenter.z - mc.player.getZ());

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
            }
            return null;
        }

        issueBaritone(stand, 1);
        if (baritoneGaveUp()) {
            return failApproach(mc, "нет пути до активатора");
        }
        return null;
    }

    private void issueBaritone(BlockPos target, int radius) {
        if (baritoneIssues >= MAX_BARITONE_ISSUES) return;
        if (stateTicks - lastBaritoneIssueTick < BARITONE_REISSUE_TICKS) return;
        BotDirectWalker.stop();
        BaritoneBridge.gotoNear(target, radius);
        lastBaritoneIssueTick = stateTicks;
        baritoneIssues++;
        pathIssued = true;
    }

    /** True when Baritone was asked enough times, is idle again, and we are still not there. */
    private boolean baritoneGaveUp() {
        return baritoneIssues >= MAX_BARITONE_ISSUES
            && stateTicks - lastBaritoneIssueTick >= 12
            && !BaritoneBridge.isBusy();
    }

    private Result failApproach(Minecraft mc, String reason) {
        BotDirectWalker.stop();
        BaritoneBridge.stop();
        if (mc != null && mc.player != null && activePlan != null) {
            BlockPos d = activePlan.doorPos();
            chat(mc, "§e[ChunkVault] Дверь (" + d.getX() + ", " + d.getY() + ", " + d.getZ() + "): "
                + reason + " — пробую другой вариант");
        }
        finishAndCooldown(false);
        return Result.FAILED;
    }

    // ------------------------------------------------------------------ activate / wait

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
        // Second click only if the activator did not register (a lever would be toggled back off otherwise).
        if (stateTicks == 6 && !isActivatorPowered(mc.level, activePlan.interactPos())) {
            interactWithBlock(mc, activePlan.interactPos());
        }
        if (stateTicks > 24) {
            return failApproach(mc, "активатор не открыл дверь");
        }
        return Result.RUNNING;
    }

    /** Standing on the plate: stay still until the door opens. */
    private Result tickHoldPlate(Minecraft mc) {
        if (isDoorOpen(mc.level, activePlan.doorPos())) {
            alignedToDoorCenter = false;
            transition(State.PASS_THROUGH);
            return Result.RUNNING;
        }
        BlockPos plate = activePlan.interactPos();
        if (!isOnPlate(mc, plate)) {
            holdRetries++;
            if (holdRetries > MAX_HOLD_RETRIES) {
                return failApproach(mc, "не удаётся удержаться на пластине");
            }
            transition(State.APPROACH_ACTIVATOR);
            return Result.RUNNING;
        }
        BotDirectWalker.stop();
        if (stateTicks > HOLD_PLATE_TIMEOUT_TICKS) {
            return failApproach(mc, "пластина не открыла эту дверь");
        }
        return Result.RUNNING;
    }

    // ------------------------------------------------------------------ pass through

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

        // If the door closed before we crossed from the entry side, press / step on the activator again.
        if (!isDoorOpen(mc.level, activePlan.doorPos()) && distToEntry < distToExit && stateTicks > 4) {
            BotDirectWalker.stop();
            int maxReopen = activePlan.activatorIsPlate() ? MAX_PLATE_REOPENS : 1;
            if (reopenAttempts < maxReopen) {
                reopenAttempts++;
                transition(activePlan.activatorIsPlate() ? State.APPROACH_ACTIVATOR : State.ACTIVATE);
                return Result.RUNNING;
            }
            return failApproach(mc, "дверь закрылась раньше, чем бот прошёл");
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
            boolean crossed = distToExit < distToEntry;
            finishAndCooldown(crossed);
            return crossed ? Result.DONE : Result.FAILED;
        }
        return Result.RUNNING;
    }

    // ------------------------------------------------------------------ interaction helpers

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

    /** True when the player's feet are really on the plate (plate trigger area is ~0.75 x 0.75). */
    private static boolean isOnPlate(Minecraft mc, BlockPos plate) {
        double px = mc.player.getX();
        double py = mc.player.getY();
        double pz = mc.player.getZ();
        return Math.abs(px - (plate.getX() + 0.5)) <= 0.42
            && Math.abs(pz - (plate.getZ() + 0.5)) <= 0.42
            && py >= plate.getY() - 0.2
            && py <= plate.getY() + 0.9;
    }

    private static boolean isActivatorPowered(ClientLevel level, BlockPos pos) {
        BlockState st = level.getBlockState(pos);
        return st.hasProperty(BlockStateProperties.POWERED) && st.getValue(BlockStateProperties.POWERED);
    }

    private static String activatorLabel(ClientLevel level, DoorPlan plan) {
        if (plan.interactPos().equals(plan.doorPos())) return "дверь";
        Block b = level.getBlockState(plan.interactPos()).getBlock();
        if (b instanceof BasePressurePlateBlock) return "пластина";
        if (b instanceof LeverBlock) return "рычаг";
        return "кнопка";
    }

    private static void chat(Minecraft mc, String msg) {
        if (mc != null && mc.player != null) {
            mc.player.sendSystemMessage(Component.literal(msg));
        }
    }

    // ------------------------------------------------------------------ door search

    private DoorPlan findBestDoor(Minecraft mc, BlockPos finalGoal) {
        ClientLevel level = mc.level;
        BlockPos playerPos = mc.player.blockPosition();
        int renderBlocks = renderDistanceBlocks(mc);
        long now = System.currentTimeMillis();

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

        // Pass 1: cheap scan, no pathfinding.
        List<Candidate> candidates = new ArrayList<>();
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
                    if (cdUntil != null && now < cdUntil) continue;

                    double cheap = Math.sqrt(playerPos.distSqr(doorPos)) + Math.sqrt(doorPos.distSqr(finalGoal));
                    candidates.add(new Candidate(doorPos, cheap));
                }
            }
        }

        if (candidates.isEmpty()) {
            return null;
        }
        candidates.sort(Comparator.comparingDouble(Candidate::cheapScore));

        // Pass 2: expensive reachability checks, only for the most promising doors.
        DoorPlan best = null;
        double bestScore = Double.MAX_VALUE;
        int limit = Math.min(candidates.size(), MAX_DOOR_EVALS);
        for (int i = 0; i < limit; i++) {
            Scored s = evaluateDoor(level, playerPos, finalGoal, candidates.get(i).pos());
            if (s != null && s.score() < bestScore) {
                bestScore = s.score();
                best = s.plan();
            }
        }
        return best;
    }

    private Scored evaluateDoor(ClientLevel level, BlockPos playerPos, BlockPos finalGoal, BlockPos doorPos) {
        BlockState st = level.getBlockState(doorPos);
        Block block = st.getBlock();
        boolean isDoor = block instanceof DoorBlock;
        boolean isGate = block instanceof FenceGateBlock;
        if (!isDoor && !isGate) return null;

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
            if (activator == null) return null;
            interactPos = activator;
            isPlate = level.getBlockState(activator).getBlock() instanceof BasePressurePlateBlock;
        }

        BlockPos standPos = findStandPos(level, entrySide, entryDir, interactPos);
        if (!playerCanReachEntry && playerPos.distSqr(standPos) <= 30.0 * 30.0) {
            playerCanReachEntry = canReachLocally(level, playerPos, standPos, 30, 1);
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
        if (playerCanReachEntry) {
            score -= 100.0;
        } else if (playerPos.distSqr(standPos) <= 28.0 * 28.0) {
            // Local A* says the entry side is not reachable. Do not drop the door completely
            // (A* can be wrong around plates / slabs), just make it the last resort.
            score += 200.0;
        }

        return new Scored(new DoorPlan(doorPos, interactPos, standPos, isPlate, entrySide, exitSide, passThrough), score);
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

    /**
     * Finds the best button / lever / pressure plate for an iron door on the entry (player) side.
     * Looks up to {@link #ACTIVATOR_RADIUS} blocks around the door and skips activators that
     * already failed recently.
     */
    private BlockPos findIronDoorActivator(
            ClientLevel level,
            BlockPos doorPos,
            BlockPos entrySide,
            BlockPos exitSide
    ) {
        long now = System.currentTimeMillis();
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();

        for (int dx = -ACTIVATOR_RADIUS; dx <= ACTIVATOR_RADIUS; dx++) {
            for (int dz = -ACTIVATOR_RADIUS; dz <= ACTIVATOR_RADIUS; dz++) {
                for (int dy = -2; dy <= 2; dy++) {
                    m.set(doorPos.getX() + dx, doorPos.getY() + dy, doorPos.getZ() + dz);
                    if (!level.hasChunkAt(m)) continue;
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

                    BlockPos cand = m.immutable();
                    Long badUntil = badActivators.get(cand);
                    if (badUntil != null && now < badUntil) continue;

                    double typePenalty = isPlate ? 0.0 : (isLever ? 0.5 : 1.0);
                    double score = toEntry + typePenalty;
                    if (score < bestScore) {
                        bestScore = score;
                        best = cand;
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
            long now = System.currentTimeMillis();
            BlockPos door = activePlan.doorPos();
            if (success) {
                recentDoors.put(door, now + DOOR_COOLDOWN_MS);
            } else if (!activePlan.interactPos().equals(door)) {
                // Iron door: blame the activator, keep the door itself available for another activator.
                badActivators.put(activePlan.interactPos(), now + BAD_ACTIVATOR_MS);
                recentDoors.put(door, now + IRON_RETRY_COOLDOWN_MS);
            } else {
                recentDoors.put(door, now + FAILED_DOOR_COOLDOWN_MS);
            }
        }
        reset();
    }

    private void transition(State next) {
        this.state = next;
        this.stateTicks = 0;
        this.pathIssued = false;
        this.directWalkFailed = false;
        this.baritoneIssues = 0;
        this.lastBaritoneIssueTick = -1000;
        this.straightFailed = false;
        this.straightStillTicks = 0;
        this.straightLastX = Double.NaN;
        this.straightLastZ = Double.NaN;
    }
}
