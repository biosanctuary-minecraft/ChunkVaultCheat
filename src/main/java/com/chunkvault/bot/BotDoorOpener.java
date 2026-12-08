package com.chunkvault.bot;

import com.chunkvault.autopilot.BaritoneBridge;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.ClipContext;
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
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Opens closed wooden/copper doors, fence gates, and redstone-activated iron doors
 * (buttons, levers, pressure plates), and walks the player through already-open iron doors
 * (which Baritone refuses to path through) when pathfinding stalls.
 *
 * Uses local flood-fill region checks to avoid entering dead-end rooms/cellars when already
 * outdoors and to reject doors behind solid walls.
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
        boolean alreadyOpen,
        BlockPos entrySide,
        BlockPos exitSide,
        BlockPos passThroughPos
    ) {}

    private record RegionInfo(
        int visitedCount,
        boolean reachesSky,
        boolean containsGoal,
        boolean containsPlayer
    ) {}

    private record Candidate(BlockPos pos, double cheapScore) {}

    private record Scored(DoorPlan plan, double score) {}

    private static final long DOOR_COOLDOWN_MS = 8_000L;
    private static final long FAILED_DOOR_COOLDOWN_MS = 16_000L;
    private static final long IRON_RETRY_COOLDOWN_MS = 1_000L;
    private static final long BAD_ACTIVATOR_MS = 60_000L;

    private static final int CORRIDOR_HALF_WIDTH = 24;
    private static final int MAX_DOOR_EVALS = 14;
    private static final int ACTIVATOR_RADIUS = 4;
    private static final int REGION_PROBE_LIMIT = 96;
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
        reopenAttempts = 0;
        holdRetries = 0;
        pathIssued = false;
        directWalkFailed = false;
        alignedToDoorCenter = false;
        baritoneIssues = 0;
        lastBaritoneIssueTick = -1000;
        resetStraightTracker();
        recentDoors.clear();
        badActivators.clear();
    }

    public void clearCooldowns() {
        recentDoors.clear();
        badActivators.clear();
    }

    public boolean tryEngage(Minecraft mc, BlockPos finalGoal) {
        return tryStart(mc, finalGoal, renderDistanceBlocks(mc));
    }

    public boolean tryEngage(Minecraft mc, BlockPos finalGoal, int searchRadius) {
        return tryStart(mc, finalGoal, searchRadius);
    }

    /** Returns the player's effective render distance in blocks (clamped to 32..192). */
    public static int renderDistanceBlocks(Minecraft mc) {
        if (mc == null || mc.options == null) return 96;
        int chunks = mc.options.getEffectiveRenderDistance();
        return Math.max(32, Math.min(192, chunks * 16));
    }

    public boolean tryStart(Minecraft mc, BlockPos finalGoal, int searchRadius) {
        if (mc == null || mc.player == null || mc.level == null) return false;
        if (state != State.IDLE) return true;

        long nowMs = System.currentTimeMillis();
        recentDoors.entrySet().removeIf(e -> e.getValue() <= nowMs);
        badActivators.entrySet().removeIf(e -> e.getValue() <= nowMs);

        ClientLevel level = mc.level;
        BlockPos playerPos = mc.player.blockPosition();
        int r = Math.max(8, Math.min(192, searchRadius));

        int minX, maxX, minZ, maxZ, minY, maxY;
        if (finalGoal != null) {
            minX = Math.max(playerPos.getX() - r, Math.min(playerPos.getX(), finalGoal.getX()) - CORRIDOR_HALF_WIDTH);
            maxX = Math.min(playerPos.getX() + r, Math.max(playerPos.getX(), finalGoal.getX()) + CORRIDOR_HALF_WIDTH);
            minZ = Math.max(playerPos.getZ() - r, Math.min(playerPos.getZ(), finalGoal.getZ()) - CORRIDOR_HALF_WIDTH);
            maxZ = Math.min(playerPos.getZ() + r, Math.max(playerPos.getZ(), finalGoal.getZ()) + CORRIDOR_HALF_WIDTH);
            minY = Math.max(playerPos.getY() - 12, Math.min(playerPos.getY(), finalGoal.getY()) - 6);
            maxY = Math.min(playerPos.getY() + 12, Math.max(playerPos.getY(), finalGoal.getY()) + 6);
        } else {
            int capped = Math.min(r, 32);
            minX = playerPos.getX() - capped;
            maxX = playerPos.getX() + capped;
            minZ = playerPos.getZ() - capped;
            maxZ = playerPos.getZ() + capped;
            minY = playerPos.getY() - 8;
            maxY = playerPos.getY() + 8;
        }

        // Probe player's connected walkable region (treating iron doors as blocked, matching Baritone)
        RegionInfo playerRegion = probeRegion(level, playerPos, null, playerPos, finalGoal, REGION_PROBE_LIMIT);

        // Pass 1: fast geometry scan for closed doors/gates AND already-open iron doors
        List<Candidate> rawCandidates = new ArrayList<>();
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                if (!level.hasChunk(x >> 4, z >> 4)) continue;
                for (int y = minY; y <= maxY; y++) {
                    m.set(x, y, z);
                    BlockState st = level.getBlockState(m);
                    Block block = st.getBlock();
                    boolean isDoor = block instanceof DoorBlock;
                    boolean isGate = block instanceof FenceGateBlock;
                    if (!isDoor && !isGate) continue;
                    if (isDoor && st.hasProperty(DoorBlock.HALF) && st.getValue(DoorBlock.HALF) == DoubleBlockHalf.UPPER) {
                        continue;
                    }
                    boolean open = isOpen(st);
                    // Baritone can walk through open wooden doors/gates, but NOT open iron doors
                    if (open && block != Blocks.IRON_DOOR) continue;

                    BlockPos doorPos = m.immutable();
                    if (recentDoors.containsKey(doorPos)) continue;

                    double dp = Math.sqrt(doorPos.distSqr(playerPos));
                    double cheap;
                    if (finalGoal != null) {
                        double dg = Math.sqrt(doorPos.distSqr(finalGoal));
                        cheap = dp * 1.4 + dg * 0.6 + Math.abs(doorPos.getY() - playerPos.getY()) * 2.0;
                    } else {
                        cheap = dp + Math.abs(doorPos.getY() - playerPos.getY()) * 2.0;
                    }
                    if (open) cheap -= 4.0;
                    rawCandidates.add(new Candidate(doorPos, cheap));
                }
            }
        }

        if (rawCandidates.isEmpty()) return false;
        rawCandidates.sort(Comparator.comparingDouble(Candidate::cheapScore));

        // Pass 2: detailed evaluation only on the top candidates
        DoorPlan best = null;
        double bestScore = Double.MAX_VALUE;
        int limit = Math.min(rawCandidates.size(), MAX_DOOR_EVALS);
        for (int i = 0; i < limit; i++) {
            BlockPos doorPos = rawCandidates.get(i).pos();
            BlockState st = level.getBlockState(doorPos);
            Scored scored = evaluateDoor(mc, level, doorPos, st, playerPos, finalGoal, playerRegion);
            if (scored != null && scored.score() < bestScore) {
                bestScore = scored.score();
                best = scored.plan();
            }
        }

        if (best == null) return false;

        activePlan = best;
        state = State.APPROACH_ACTIVATOR;
        stateTicks = 0;
        reopenAttempts = 0;
        holdRetries = 0;
        pathIssued = false;
        directWalkFailed = false;
        alignedToDoorCenter = false;
        baritoneIssues = 0;
        lastBaritoneIssueTick = -1000;
        resetStraightTracker();

        double distToStand = Math.sqrt(playerPos.distSqr(best.standPos()));
        approachTimeoutTicks = Math.max(160, Math.min(480, (int) (distToStand * 8.0) + 120));

        BaritoneBridge.stop();
        BotDirectWalker.stop();

        if (best.alreadyOpen()) {
            chat(mc, "§7[ChunkVault] Прохожу через открытую дверь " + fmt(best.doorPos()) + "...");
        } else {
            String actDesc = best.interactPos().equals(best.doorPos())
                ? "дверь"
                : (best.activatorIsPlate()
                    ? "пластина " + fmt(best.interactPos())
                    : (level.getBlockState(best.interactPos()).getBlock() instanceof LeverBlock
                        ? "рычаг " + fmt(best.interactPos())
                        : "кнопка " + fmt(best.interactPos())));
            chat(mc, "§7[ChunkVault] Открываю дверь " + fmt(best.doorPos()) + " -> " + actDesc + "...");
        }
        return true;
    }

    public Result tick(Minecraft mc) {
        if (state == State.IDLE || activePlan == null) return Result.IDLE;
        if (mc == null || mc.player == null || mc.level == null) {
            finish(false);
            return Result.FAILED;
        }
        stateTicks++;

        return switch (state) {
            case APPROACH_ACTIVATOR -> tickApproachActivator(mc);
            case ACTIVATE -> tickActivate(mc);
            case WAIT_OPEN -> tickWaitOpen(mc);
            case HOLD_PLATE -> tickHoldPlate(mc);
            case PASS_THROUGH -> tickPassThrough(mc);
            default -> Result.IDLE;
        };
    }

    private Result tickApproachActivator(Minecraft mc) {
        ClientLevel level = mc.level;
        BlockState doorState = level.getBlockState(activePlan.doorPos());

        // If the door is already open (e.g., open iron door or opened by teammate)
        if (isOpen(doorState)) {
            double distToEntrySq = horizontalDistSq(mc.player.position(), Vec3.atBottomCenterOf(activePlan.entrySide()));
            double distToDoorSq = horizontalDistSq(mc.player.position(), Vec3.atBottomCenterOf(activePlan.doorPos()));
            if (distToEntrySq <= 1.2 * 1.2 || distToDoorSq <= 1.6 * 1.6) {
                BaritoneBridge.stop();
                BotDirectWalker.stop();
                state = State.PASS_THROUGH;
                stateTicks = 0;
                alignedToDoorCenter = false;
                return Result.RUNNING;
            }
        }

        // Plate: player must physically step ONTO the pressure plate
        if (activePlan.activatorIsPlate()) {
            if (isOnPlate(mc, activePlan.interactPos())) {
                BaritoneBridge.stop();
                BotDirectWalker.stop();
                state = State.HOLD_PLATE;
                stateTicks = 0;
                return Result.RUNNING;
            }
            return walkToTarget(mc, activePlan.interactPos(), 0.35, true);
        }

        // Button / lever / wooden door / approaching entrySide of an open iron door
        Vec3 standCenter = Vec3.atBottomCenterOf(activePlan.standPos());
        Vec3 actCenter = Vec3.atCenterOf(activePlan.interactPos());
        double distToStandSq = mc.player.distanceToSqr(standCenter);
        double distToActSq = mc.player.getEyePosition().distanceToSqr(actCenter);

        if (!activePlan.alreadyOpen() && distToActSq <= 3.8 * 3.8
            && (distToStandSq <= 2.4 * 2.4 || hasClearLineToBlock(mc, activePlan.interactPos()))) {
            BaritoneBridge.stop();
            BotDirectWalker.stop();
            state = State.ACTIVATE;
            stateTicks = 0;
            return Result.RUNNING;
        }

        return walkToTarget(mc, activePlan.standPos(), 1.2, false);
    }

    private Result walkToTarget(Minecraft mc, BlockPos targetPos, double arrivalRadius, boolean isPlate) {
        Vec3 targetVec = Vec3.atBottomCenterOf(targetPos);

        // Stage 1: local A* direct walker (up to 32 blocks)
        if (!directWalkFailed) {
            BotDirectWalker.WalkResult wr = BotDirectWalker.walkToward(mc.player, mc.level, targetVec, arrivalRadius, 32);
            if (wr == BotDirectWalker.WalkResult.ARRIVED) {
                BotDirectWalker.stop();
                if (activePlan.alreadyOpen()) {
                    state = State.PASS_THROUGH;
                } else {
                    state = isPlate ? State.HOLD_PLATE : State.ACTIVATE;
                }
                stateTicks = 0;
                alignedToDoorCenter = false;
                return Result.RUNNING;
            }
            if (wr == BotDirectWalker.WalkResult.STUCK) {
                BotDirectWalker.stop();
                directWalkFailed = true;
            }
        }

        // Stage 2: Baritone (throttled — never spam every tick)
        if (directWalkFailed && !straightFailed) {
            if (baritoneIssues < MAX_BARITONE_ISSUES) {
                if (!BaritoneBridge.isBusy() && (stateTicks - lastBaritoneIssueTick >= BARITONE_REISSUE_TICKS)) {
                    BaritoneBridge.gotoNear(targetPos, isPlate ? 0 : 1);
                    baritoneIssues++;
                    lastBaritoneIssueTick = stateTicks;
                    pathIssued = true;
                }
            } else if (!BaritoneBridge.isBusy()) {
                // Stage 3: straight-walk fallback for nearby targets (plates/doors right in front of us)
                double distSq = horizontalDistSq(mc.player.position(), targetVec);
                if (distSq <= 10.0 * 10.0) {
                    if (BotDirectWalker.driveStraightToward(mc.player, targetVec, arrivalRadius)
                        == BotDirectWalker.WalkResult.ARRIVED) {
                        BotDirectWalker.stop();
                        if (activePlan.alreadyOpen()) {
                            state = State.PASS_THROUGH;
                        } else {
                            state = isPlate ? State.HOLD_PLATE : State.ACTIVATE;
                        }
                        stateTicks = 0;
                        alignedToDoorCenter = false;
                        return Result.RUNNING;
                    }
                    if (updateStraightStuck(mc)) {
                        BotDirectWalker.stop();
                        straightFailed = true;
                    }
                } else {
                    straightFailed = true;
                }
            }
        }

        if (straightFailed || stateTicks > approachTimeoutTicks) {
            if (!activePlan.alreadyOpen() && !activePlan.interactPos().equals(activePlan.doorPos())) {
                badActivators.put(activePlan.interactPos(), System.currentTimeMillis() + BAD_ACTIVATOR_MS);
            }
            chat(mc, "§e[ChunkVault] Дверь " + fmt(activePlan.doorPos())
                + ": нет пути до " + (activePlan.alreadyOpen() ? "прохода" : (isPlate ? "пластины" : "активатора"))
                + " — пробую другой вариант");
            finish(false);
            return Result.FAILED;
        }
        return Result.RUNNING;
    }

    private Result tickActivate(Minecraft mc) {
        BlockState doorState = mc.level.getBlockState(activePlan.doorPos());
        if (isOpen(doorState)) {
            state = State.PASS_THROUGH;
            stateTicks = 0;
            alignedToDoorCenter = false;
            return Result.RUNNING;
        }

        Vec3 hitPos = Vec3.atCenterOf(activePlan.interactPos());
        BotInventoryHelper.lookAt(mc.player, hitPos);

        if (stateTicks == 2 || stateTicks == 10) {
            Direction clickFace = pickClickFace(mc, activePlan.interactPos());
            mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND,
                new BlockHitResult(hitPos, clickFace, activePlan.interactPos(), false));
        }
        if (stateTicks >= 4 && isOpen(mc.level.getBlockState(activePlan.doorPos()))) {
            state = State.PASS_THROUGH;
            stateTicks = 0;
            alignedToDoorCenter = false;
            return Result.RUNNING;
        }
        if (stateTicks >= 16) {
            state = State.WAIT_OPEN;
            stateTicks = 0;
        }
        return Result.RUNNING;
    }

    private Result tickWaitOpen(Minecraft mc) {
        if (isOpen(mc.level.getBlockState(activePlan.doorPos()))) {
            state = State.PASS_THROUGH;
            stateTicks = 0;
            alignedToDoorCenter = false;
            return Result.RUNNING;
        }
        if (stateTicks > 30) {
            if (!activePlan.interactPos().equals(activePlan.doorPos())) {
                badActivators.put(activePlan.interactPos(), System.currentTimeMillis() + BAD_ACTIVATOR_MS);
            }
            chat(mc, "§e[ChunkVault] Дверь " + fmt(activePlan.doorPos()) + " не открылась — пробую другой активатор");
            finish(false);
            return Result.FAILED;
        }
        return Result.RUNNING;
    }

    private Result tickHoldPlate(Minecraft mc) {
        if (isOpen(mc.level.getBlockState(activePlan.doorPos()))) {
            BotDirectWalker.stop();
            state = State.PASS_THROUGH;
            stateTicks = 0;
            alignedToDoorCenter = false;
            return Result.RUNNING;
        }
        Vec3 plateCenter = Vec3.atBottomCenterOf(activePlan.interactPos());
        if (!isOnPlate(mc, activePlan.interactPos())) {
            BotDirectWalker.driveStraightToward(mc.player, plateCenter, 0.25);
        } else {
            BotDirectWalker.stop();
        }
        if (stateTicks > HOLD_PLATE_TIMEOUT_TICKS) {
            BotDirectWalker.stop();
            holdRetries++;
            if (holdRetries > MAX_HOLD_RETRIES) {
                badActivators.put(activePlan.interactPos(), System.currentTimeMillis() + BAD_ACTIVATOR_MS);
                chat(mc, "§e[ChunkVault] Пластина " + fmt(activePlan.interactPos()) + " не открыла дверь");
                finish(false);
                return Result.FAILED;
            }
            state = State.APPROACH_ACTIVATOR;
            stateTicks = 0;
            directWalkFailed = false;
            straightFailed = false;
            baritoneIssues = 0;
            lastBaritoneIssueTick = -1000;
            resetStraightTracker();
        }
        return Result.RUNNING;
    }

    private Result tickPassThrough(Minecraft mc) {
        BlockState doorState = mc.level.getBlockState(activePlan.doorPos());
        Vec3 playerPos = mc.player.position();
        Vec3 doorCenter = Vec3.atBottomCenterOf(activePlan.doorPos());
        Vec3 exitCenter = Vec3.atBottomCenterOf(activePlan.exitSide());
        Vec3 targetCenter = Vec3.atBottomCenterOf(activePlan.passThroughPos());

        boolean crossedDoor = hasCrossedDoor(playerPos, activePlan.entrySide(), activePlan.exitSide(), activePlan.doorPos());
        if (crossedDoor
            && (horizontalDistSq(playerPos, targetCenter) <= 1.2 * 1.2
                || horizontalDistSq(playerPos, exitCenter) <= 0.85 * 0.85)) {
            BotDirectWalker.stop();
            finish(true);
            return Result.DONE;
        }

        // If the door closed before we crossed it, re-activate (or re-step on plate)
        if (!isOpen(doorState) && !crossedDoor) {
            BotDirectWalker.stop();
            if (activePlan.alreadyOpen()) {
                // Iron door closed on us — fail so next tick can pick an activator
                finish(false);
                return Result.FAILED;
            }
            reopenAttempts++;
            if (reopenAttempts <= MAX_PLATE_REOPENS) {
                state = State.APPROACH_ACTIVATOR;
                stateTicks = 0;
                directWalkFailed = false;
                straightFailed = false;
                baritoneIssues = 0;
                lastBaritoneIssueTick = -1000;
                resetStraightTracker();
                return Result.RUNNING;
            }
            finish(false);
            return Result.FAILED;
        }

        // Two-step straight walk: align to doorway center, then walk cleanly past exitSide
        Vec3 walkGoal;
        if (!alignedToDoorCenter && !crossedDoor) {
            if (horizontalDistSq(playerPos, doorCenter) <= 0.55 * 0.55) {
                alignedToDoorCenter = true;
                walkGoal = targetCenter;
            } else {
                walkGoal = doorCenter;
            }
        } else {
            walkGoal = targetCenter;
        }

        BotDirectWalker.driveStraightToward(mc.player, walkGoal, 0.4);

        if (stateTicks > 90) {
            BotDirectWalker.stop();
            finish(crossedDoor);
            return crossedDoor ? Result.DONE : Result.FAILED;
        }
        return Result.RUNNING;
    }

    private void finish(boolean success) {
        if (activePlan != null) {
            long now = System.currentTimeMillis();
            long cd = success
                ? DOOR_COOLDOWN_MS
                : (activePlan.interactPos().equals(activePlan.doorPos())
                    ? FAILED_DOOR_COOLDOWN_MS
                    : IRON_RETRY_COOLDOWN_MS);
            recentDoors.put(activePlan.doorPos(), now + cd);
        }
        BotDirectWalker.stop();
        BaritoneBridge.stop();
        state = State.IDLE;
        activePlan = null;
        stateTicks = 0;
        pathIssued = false;
        directWalkFailed = false;
        alignedToDoorCenter = false;
        baritoneIssues = 0;
        lastBaritoneIssueTick = -1000;
        resetStraightTracker();
    }

    // --- Door & region evaluation ---

    private Scored evaluateDoor(Minecraft mc, ClientLevel level, BlockPos doorPos, BlockState doorState,
                                BlockPos playerPos, BlockPos finalGoal, RegionInfo playerRegion) {
        boolean alreadyOpen = isOpen(doorState);
        Direction facing = doorState.hasProperty(BlockStateProperties.HORIZONTAL_FACING)
            ? doorState.getValue(BlockStateProperties.HORIZONTAL_FACING)
            : Direction.NORTH;

        BlockPos sideA = doorPos.relative(facing);
        BlockPos sideB = doorPos.relative(facing.getOpposite());
        if (!isSideStandable(level, sideA) || !isSideStandable(level, sideB)) {
            Direction perp = facing.getClockWise();
            BlockPos altA = doorPos.relative(perp);
            BlockPos altB = doorPos.relative(perp.getOpposite());
            if (isSideStandable(level, altA) && isSideStandable(level, altB)) {
                sideA = altA;
                sideB = altB;
            }
        }

        // Determine which side is actually reachable from the player
        boolean aFromPlayer = isLocallyReachable(mc, level, playerPos, sideA);
        boolean bFromPlayer = isLocallyReachable(mc, level, playerPos, sideB);

        BlockPos entrySide;
        BlockPos exitSide;
        if (aFromPlayer && !bFromPlayer) {
            entrySide = sideA;
            exitSide = sideB;
        } else if (bFromPlayer && !aFromPlayer) {
            entrySide = sideB;
            exitSide = sideA;
        } else if (aFromPlayer && bFromPlayer) {
            // Both sides reachable locally — pick closer to player as entry
            if (sideA.distSqr(playerPos) <= sideB.distSqr(playerPos)) {
                entrySide = sideA;
                exitSide = sideB;
            } else {
                entrySide = sideB;
                exitSide = sideA;
            }
        } else {
            // Neither side reachable from player (behind a solid wall) — reject!
            return null;
        }

        // Probe the region behind the door (treating this door & all iron doors as blocked)
        RegionInfo exitRegion = probeRegion(level, exitSide, doorPos, playerPos, finalGoal, REGION_PROBE_LIMIT);

        // If player can already walk to exitSide without using this door, skip it
        if (exitRegion.containsPlayer()) {
            return null;
        }

        // If player is ALREADY outdoors under open sky:
        // NEVER enter an indoor/underground room unless finalGoal is actually inside it,
        // OR it's a perimeter gate leading to another outdoor area closer to finalGoal.
        if (playerRegion.reachesSky()) {
            boolean goalInside = exitRegion.containsGoal();
            boolean outdoorProgress = exitRegion.reachesSky()
                && finalGoal != null
                && exitSide.distSqr(finalGoal) < entrySide.distSqr(finalGoal);
            if (!goalInside && !outdoorProgress) {
                return null;
            }
        }

        // Never walk into a tiny dead-end room (< 8 blocks, no sky) unless our goal is inside it
        if (!exitRegion.containsGoal() && !exitRegion.reachesSky() && exitRegion.visitedCount() < 8) {
            return null;
        }

        Direction passDir = directionFromTo(entrySide, exitSide);
        BlockPos passThrough = doorPos.relative(passDir, 2);
        if (!isSideStandable(level, passThrough)) {
            passThrough = exitSide;
        }

        BlockPos interactPos;
        BlockPos standPos;
        boolean isPlate = false;

        if (alreadyOpen) {
            interactPos = doorPos;
            standPos = entrySide;
        } else if (doorState.getBlock() == Blocks.IRON_DOOR) {
            BlockPos activator = findActivatorOnSide(mc, level, doorPos, entrySide, exitSide, playerPos);
            if (activator == null) return null;
            interactPos = activator;
            BlockState actState = level.getBlockState(activator);
            isPlate = actState.getBlock() instanceof BasePressurePlateBlock;
            standPos = isPlate ? activator : findBestStandPosNear(level, activator, entrySide, playerPos);
            if (standPos == null) standPos = entrySide;
        } else {
            interactPos = doorPos;
            standPos = entrySide;
        }

        DoorPlan plan = new DoorPlan(
            doorPos, interactPos, standPos, isPlate, alreadyOpen, entrySide, exitSide, passThrough
        );

        double score = Math.sqrt(playerPos.distSqr(standPos));
        if (finalGoal != null) {
            double goalDist = Math.sqrt(exitSide.distSqr(finalGoal));
            double entryGoalDist = Math.sqrt(entrySide.distSqr(finalGoal));
            score += goalDist * 0.55;
            if (goalDist < entryGoalDist) score -= 25.0;
        }
        if (exitRegion.containsGoal()) score -= 500.0;
        if (!playerRegion.reachesSky() && exitRegion.reachesSky()) score -= 350.0;
        if (alreadyOpen) score -= 150.0;
        score -= Math.min(80, exitRegion.visitedCount()) * 1.2;

        return new Scored(plan, score);
    }

    /**
     * Fast bounded BFS flood-fill from startPos to classify the connected walkable area.
     * Treats blockedDoor AND all iron doors (even open ones, matching Baritone) as impassable.
     */
    private static RegionInfo probeRegion(ClientLevel level, BlockPos start, BlockPos blockedDoor,
                                          BlockPos playerPos, BlockPos finalGoal, int maxNodes) {
        BlockPos origin = snapToWalkable(level, start);
        if (origin == null) {
            return new RegionInfo(0, level.canSeeSky(start.above()), false, false);
        }

        ArrayDeque<BlockPos> queue = new ArrayDeque<>();
        Set<BlockPos> visited = new HashSet<>();
        queue.add(origin);
        visited.add(origin);

        boolean reachesSky = false;
        boolean containsGoal = false;
        boolean containsPlayer = false;

        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        while (!queue.isEmpty() && visited.size() < maxNodes) {
            BlockPos cur = queue.poll();
            if (!reachesSky && (level.canSeeSky(cur) || level.canSeeSky(cur.above()))) {
                reachesSky = true;
            }
            if (!containsGoal && finalGoal != null && cur.distSqr(finalGoal) <= 16.0) {
                containsGoal = true;
            }
            if (!containsPlayer && playerPos != null && cur.distSqr(playerPos) <= 2.25) {
                containsPlayer = true;
            }

            for (int[] d : dirs) {
                int nx = cur.getX() + d[0];
                int nz = cur.getZ() + d[1];
                for (int dy = -1; dy <= 1; dy++) {
                    BlockPos next = new BlockPos(nx, cur.getY() + dy, nz);
                    if (visited.contains(next)) continue;
                    if (isBlockedForProbe(level, next, blockedDoor)) continue;
                    if (!isWalkableForProbe(level, next)) continue;
                    visited.add(next);
                    queue.add(next);
                    break;
                }
            }
        }
        return new RegionInfo(visited.size(), reachesSky, containsGoal, containsPlayer);
    }

    private static BlockPos snapToWalkable(ClientLevel level, BlockPos pos) {
        if (isWalkableForProbe(level, pos)) return pos;
        if (isWalkableForProbe(level, pos.below())) return pos.below();
        if (isWalkableForProbe(level, pos.above())) return pos.above();
        return null;
    }

    private static boolean isBlockedForProbe(ClientLevel level, BlockPos feet, BlockPos blockedDoor) {
        if (blockedDoor != null) {
            if (feet.equals(blockedDoor) || feet.equals(blockedDoor.above()) || feet.above().equals(blockedDoor)) {
                return true;
            }
        }
        Block bFeet = level.getBlockState(feet).getBlock();
        Block bHead = level.getBlockState(feet.above()).getBlock();
        return bFeet == Blocks.IRON_DOOR || bHead == Blocks.IRON_DOOR;
    }

    private static boolean isWalkableForProbe(ClientLevel level, BlockPos feet) {
        return LocalPathfinder.isSafeSolidFloor(level, feet.below())
            && LocalPathfinder.isSafePassable(level, feet)
            && LocalPathfinder.isSafePassable(level, feet.above());
    }

    private BlockPos findActivatorOnSide(Minecraft mc, ClientLevel level, BlockPos doorPos,
                                         BlockPos entrySide, BlockPos exitSide, BlockPos playerPos) {
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();

        for (int dx = -ACTIVATOR_RADIUS; dx <= ACTIVATOR_RADIUS; dx++) {
            for (int dz = -ACTIVATOR_RADIUS; dz <= ACTIVATOR_RADIUS; dz++) {
                for (int dy = -1; dy <= 2; dy++) {
                    m.set(doorPos.getX() + dx, doorPos.getY() + dy, doorPos.getZ() + dz);
                    Block b = level.getBlockState(m).getBlock();
                    if (!(b instanceof ButtonBlock) && !(b instanceof LeverBlock) && !(b instanceof BasePressurePlateBlock)) {
                        continue;
                    }
                    BlockPos pos = m.immutable();
                    if (badActivators.containsKey(pos)) continue;

                    double dEntry = pos.distSqr(entrySide);
                    double dExit = pos.distSqr(exitSide);
                    if (dExit + 0.5 < dEntry) continue;

                    boolean isPlate = b instanceof BasePressurePlateBlock;
                    BlockPos checkStand = isPlate ? pos : findBestStandPosNear(level, pos, entrySide, playerPos);
                    if (checkStand == null) continue;

                    boolean reachable = isLocallyReachable(mc, level, playerPos, checkStand);
                    if (!reachable && playerPos.distSqr(checkStand) > 16.0) continue;

                    double score = dEntry + Math.sqrt(pos.distSqr(doorPos)) * 0.5;
                    if (!reachable) score += 25.0;
                    if (b instanceof LeverBlock) score -= 2.0;
                    else if (isPlate) score -= 1.5;

                    if (score < bestScore) {
                        bestScore = score;
                        best = pos;
                    }
                }
            }
        }
        return best;
    }

    private static boolean isLocallyReachable(Minecraft mc, ClientLevel level, BlockPos from, BlockPos to) {
        if (from == null || to == null) return false;
        double distSq = from.distSqr(to);
        if (distSq <= 2.25) return true;
        if (distSq <= 32.0 * 32.0 && LocalPathfinder.findPath(level, from, to, 32, 1) != null) {
            return true;
        }
        return distSq <= 16.0 * 16.0 && hasClearLineToBlock(mc, to);
    }

    private static boolean hasClearLineToBlock(Minecraft mc, BlockPos targetPos) {
        if (mc == null || mc.player == null || mc.level == null) return false;
        Vec3 eye = mc.player.getEyePosition();
        Vec3 target = Vec3.atCenterOf(targetPos);
        BlockHitResult hit = mc.level.clip(new ClipContext(
            eye, target, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, mc.player));
        return hit.getType() == HitResult.Type.MISS || hit.getBlockPos().equals(targetPos);
    }

    private static BlockPos findBestStandPosNear(ClientLevel level, BlockPos target, BlockPos entrySide, BlockPos playerPos) {
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                for (int dy = -2; dy <= 1; dy++) {
                    BlockPos p = target.offset(dx, dy, dz);
                    if (!isSideStandable(level, p)) continue;
                    if (p.distSqr(target) > 9.0) continue;
                    double s = p.distSqr(entrySide) + p.distSqr(playerPos) * 0.05;
                    if (s < bestScore) {
                        bestScore = s;
                        best = p;
                    }
                }
            }
        }
        return best;
    }

    private static boolean isSideStandable(ClientLevel level, BlockPos feet) {
        return LocalPathfinder.isSafeSolidFloor(level, feet.below())
            && LocalPathfinder.isSafePassable(level, feet)
            && LocalPathfinder.isSafePassable(level, feet.above());
    }

    private static boolean isOpen(BlockState state) {
        if (state.hasProperty(BlockStateProperties.OPEN)) {
            return state.getValue(BlockStateProperties.OPEN);
        }
        return false;
    }

    private static boolean isOnPlate(Minecraft mc, BlockPos platePos) {
        if (mc.player.blockPosition().equals(platePos)) return true;
        double dx = mc.player.getX() - (platePos.getX() + 0.5);
        double dz = mc.player.getZ() - (platePos.getZ() + 0.5);
        double dy = Math.abs(mc.player.getY() - platePos.getY());
        return dy <= 0.6 && (dx * dx + dz * dz) <= 0.55 * 0.55;
    }

    private boolean updateStraightStuck(Minecraft mc) {
        double x = mc.player.getX();
        double z = mc.player.getZ();
        if (Double.isNaN(straightLastX)) {
            straightLastX = x;
            straightLastZ = z;
            straightStillTicks = 0;
            return false;
        }
        double movedSq = (x - straightLastX) * (x - straightLastX) + (z - straightLastZ) * (z - straightLastZ);
        if (movedSq > 0.02 * 0.02) {
            straightLastX = x;
            straightLastZ = z;
            straightStillTicks = 0;
            return false;
        }
        straightStillTicks++;
        return straightStillTicks >= STRAIGHT_STUCK_TICKS;
    }

    private void resetStraightTracker() {
        straightFailed = false;
        straightStillTicks = 0;
        straightLastX = Double.NaN;
        straightLastZ = Double.NaN;
    }

    private static Direction directionFromTo(BlockPos from, BlockPos to) {
        int dx = to.getX() - from.getX();
        int dz = to.getZ() - from.getZ();
        if (Math.abs(dx) >= Math.abs(dz)) {
            return dx >= 0 ? Direction.EAST : Direction.WEST;
        }
        return dz >= 0 ? Direction.SOUTH : Direction.NORTH;
    }

    private static boolean hasCrossedDoor(Vec3 playerPos, BlockPos entrySide, BlockPos exitSide, BlockPos doorPos) {
        double vx = exitSide.getX() - entrySide.getX();
        double vz = exitSide.getZ() - entrySide.getZ();
        double px = playerPos.x - (doorPos.getX() + 0.5);
        double pz = playerPos.z - (doorPos.getZ() + 0.5);
        return (px * vx + pz * vz) > 0.35;
    }

    private static double horizontalDistSq(Vec3 a, Vec3 b) {
        double dx = a.x - b.x;
        double dz = a.z - b.z;
        return dx * dx + dz * dz;
    }

    private static Direction pickClickFace(Minecraft mc, BlockPos pos) {
        Vec3 diff = mc.player.getEyePosition().subtract(Vec3.atCenterOf(pos));
        return Direction.getApproximateNearest(diff.x, diff.y, diff.z);
    }

    private static String fmt(BlockPos p) {
        return "(" + p.getX() + ", " + p.getY() + ", " + p.getZ() + ")";
    }

    private static void chat(Minecraft mc, String msg) {
        if (mc != null && mc.player != null) {
            mc.player.sendSystemMessage(Component.literal(msg));
        }
    }
}
