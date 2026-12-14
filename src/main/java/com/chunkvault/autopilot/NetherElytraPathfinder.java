package com.chunkvault.autopilot;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.EmptyLevelChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 3D Nether Elytra Pathfinder combining:
 * - exact 1-block bitset snapshots for loaded chunks (Y=32..127) prioritized ahead of flight
 * - predictive RandomState terrain for unloaded chunks when Nether seed is known
 * - adaptive fine-to-coarse (2m near, 4m macro) weighted 3D A* with dead-end memory & 360-deg escape
 * - exact-block string-pulling smoothing and lookahead steering
 */
public final class NetherElytraPathfinder {

    public static final int GRID_STEP = 4;
    public static final int FINE_STEP = 2;
    public static final int MIN_GY = 17; // (17 << 1) + 1 = 35
    public static final int MAX_GY = 59; // (59 << 1) + 1 = 119
    private static final int SUMMARY_MIN_Y = 32;
    private static final int SUMMARY_Y_COUNT = 96; // Y = 32..127
    private static final int MAX_CACHED_CHUNKS = 1536;
    private static final double HORIZON_DIST = 480.0;
    private static final int DEFAULT_MAX_NODES = 48_000;
    private static final long DEAD_END_TTL_MS = 45_000L;
    private static final int MAX_DEAD_END_ZONES = 8;

    public record DeadEndZone(double x, double z, long expireMs) {}

    /**
     * Thread-safe voxel query abstraction (shared between live pathfinder & unit tests).
     */
    public interface VoxelSource {
        boolean isLoaded(int wx, int wy, int wz);

        boolean isBlocked(int wx, int wy, int wz);

        boolean isLavaBelow(int wx, int wy, int wz);

        int biomePenalty(int wx, int wy, int wz);

        default boolean isSolidBlock(int wx, int wy, int wz) {
            return isBlocked(wx, wy, wz);
        }

        default boolean isCellPassable(int wx, int wy, int wz) {
            return !isBlocked(wx, wy, wz);
        }

        default int wallClearance(int wx, int wy, int wz) {
            int c1 = countBlockedCardinal(this, wx, wy, wz, 4);
            if (c1 >= 3) {
                return 1;
            }
            if (c1 >= 1) {
                return 2;
            }
            int c2 = countBlockedCardinal(this, wx, wy, wz, 8);
            return c2 >= 2 ? 3 : 4;
        }
    }

    /**
     * Exact 1-block-resolution chunk occupancy bitset covering Y=32..127 (3 KB per chunk) + Y=31 lava sea.
     */
    private static final class ChunkVoxelSummary {
        final long[] solidBits = new long[(16 * 16 * SUMMARY_Y_COUNT) / 64]; // 384 longs
        final long[] lavaSeaBits = new long[4]; // 256 bits

        void setSolid(int lx, int yOff, int lz) {
            int bit = (yOff << 8) | (lz << 4) | lx;
            solidBits[bit >>> 6] |= (1L << (bit & 63));
        }

        boolean isSolid(int wx, int wy, int wz) {
            int yOff = wy - SUMMARY_MIN_Y;
            if (yOff < 0 || yOff >= SUMMARY_Y_COUNT) {
                return true;
            }
            int bit = (yOff << 8) | ((wz & 15) << 4) | (wx & 15);
            return (solidBits[bit >>> 6] & (1L << (bit & 63))) != 0L;
        }

        void setLava(int lx, int lz) {
            int bit = (lz << 4) | lx;
            lavaSeaBits[bit >>> 6] |= (1L << (bit & 63));
        }

        boolean isLava(int wx, int wz) {
            int bit = ((wz & 15) << 4) | (wx & 15);
            return (lavaSeaBits[bit >>> 6] & (1L << (bit & 63))) != 0L;
        }
    }

    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "chunkvault-nether-path");
        t.setDaemon(true);
        return t;
    });

    private final Map<Long, ChunkVoxelSummary> chunkSummaries = new ConcurrentHashMap<>();
    private final Set<Long> dirtyChunks = ConcurrentHashMap.newKeySet();
    private final CopyOnWriteArrayList<DeadEndZone> deadEndZones = new CopyOnWriteArrayList<>();

    private volatile List<Vec3> activePath = List.of();
    private volatile BlockPos lastGoalPos;
    private volatile long lastPlanMs;
    private final AtomicBoolean planningInFlight = new AtomicBoolean(false);
    private volatile boolean pathDirty = true;

    private volatile Vec3 progressAnchorPos;
    private volatile long progressAnchorMs;

    public List<Vec3> activePath() {
        return activePath;
    }

    public void resetPath() {
        activePath = List.of();
        lastGoalPos = null;
        pathDirty = true;
        progressAnchorPos = null;
        progressAnchorMs = 0L;
        deadEndZones.clear();
    }

    public void invalidateChunk(int cx, int cz) {
        long key = chunkKey(cx, cz);
        chunkSummaries.remove(key);
        dirtyChunks.add(key);
        pathDirty = true;
    }

    public void clearAll() {
        chunkSummaries.clear();
        dirtyChunks.clear();
        resetPath();
    }

    private static long chunkKey(int cx, int cz) {
        return ((long) cx << 32) | (cz & 0xFFFFFFFFL);
    }

    public void tickClientCache(ClientLevel level, Vec3 playerPos) {
        tickClientCache(level, playerPos, null);
    }

    /**
     * Must be called ONLY on the Minecraft client thread.
     * Builds exact 1-block voxel bitsets prioritizing close chunks and the forward flight cone (budget 16/tick).
     */
    public void tickClientCache(ClientLevel level, Vec3 playerPos, Vec3 forwardDir) {
        if (level == null || playerPos == null) {
            return;
        }
        int pcx = Mth.floor(playerPos.x) >> 4;
        int pcz = Mth.floor(playerPos.z) >> 4;
        int built = 0;

        if (chunkSummaries.size() > MAX_CACHED_CHUNKS) {
            chunkSummaries.clear();
        }

        double fx = 0.0;
        double fz = 0.0;
        boolean hasFwd = false;
        if (forwardDir != null) {
            double fl = Math.hypot(forwardDir.x, forwardDir.z);
            if (fl > 1e-4) {
                fx = forwardDir.x / fl;
                fz = forwardDir.z / fl;
                hasFwd = true;
            }
        }

        // Phase 1: Immediate vicinity (r=0..3)
        for (int r = 0; r <= 3 && built < 16; r++) {
            built = scanRing(level, pcx, pcz, r, false, fx, fz, built, 16);
        }
        // Phase 2: Forward flight cone (r=4..10)
        if (hasFwd && built < 16) {
            for (int r = 4; r <= 10 && built < 16; r++) {
                built = scanRing(level, pcx, pcz, r, true, fx, fz, built, 16);
            }
        }
        // Phase 3: Fill remaining surrounding chunks (r=4..8)
        for (int r = 4; r <= 8 && built < 16; r++) {
            built = scanRing(level, pcx, pcz, r, false, fx, fz, built, 16);
        }
    }

    private int scanRing(ClientLevel level, int pcx, int pcz, int r, boolean forwardOnly,
                         double fx, double fz, int built, int budget) {
        for (int dx = -r; dx <= r && built < budget; dx++) {
            for (int dz = -r; dz <= r && built < budget; dz++) {
                if (Math.max(Math.abs(dx), Math.abs(dz)) != r) {
                    continue;
                }
                if (forwardOnly && r > 0) {
                    double len = Math.hypot(dx, dz);
                    double dot = (dx * fx + dz * fz) / len;
                    if (dot < -0.25) {
                        continue;
                    }
                }
                int cx = pcx + dx;
                int cz = pcz + dz;
                long key = chunkKey(cx, cz);
                boolean isDirty = dirtyChunks.remove(key);
                if (!isDirty && chunkSummaries.containsKey(key)) {
                    continue;
                }
                LevelChunk chunk = level.getChunkSource().getChunk(cx, cz, false);
                if (chunk == null || chunk instanceof EmptyLevelChunk) {
                    continue;
                }
                chunkSummaries.put(key, summarizeChunk(chunk));
                built++;
            }
        }
        return built;
    }

    private static ChunkVoxelSummary summarizeChunk(LevelChunk chunk) {
        ChunkVoxelSummary summary = new ChunkVoxelSummary();
        int minSec = chunk.getMinSectionY();
        LevelChunkSection[] sections = chunk.getSections();

        int lavaSecIdx = 1 - minSec; // Y=16..31 -> dy=15 is Y=31
        if (lavaSecIdx >= 0 && lavaSecIdx < sections.length) {
            LevelChunkSection lavaSec = sections[lavaSecIdx];
            if (lavaSec != null && !lavaSec.hasOnlyAir()) {
                for (int lx = 0; lx < 16; lx++) {
                    for (int lz = 0; lz < 16; lz++) {
                        if (lavaSec.getBlockState(lx, 15, lz).getFluidState().is(FluidTags.LAVA)) {
                            summary.setLava(lx, lz);
                        }
                    }
                }
            }
        }

        for (int sY = 2; sY <= 7; sY++) { // Y = 32..127
            int secIdx = sY - minSec;
            if (secIdx < 0 || secIdx >= sections.length) {
                continue;
            }
            LevelChunkSection sec = sections[secIdx];
            if (sec == null || sec.hasOnlyAir()) {
                continue;
            }
            int secBaseY = (sY << 4) - SUMMARY_MIN_Y;
            for (int dy = 0; dy < 16; dy++) {
                int yOff = secBaseY + dy;
                for (int lz = 0; lz < 16; lz++) {
                    for (int lx = 0; lx < 16; lx++) {
                        if (isHazardOrSolid(sec.getBlockState(lx, dy, lz))) {
                            summary.setSolid(lx, yOff, lz);
                        }
                    }
                }
            }
        }
        return summary;
    }

    private static boolean isHazardOrSolid(BlockState bs) {
        if (bs.isAir()) {
            return false;
        }
        if (!bs.getFluidState().isEmpty()) {
            return true;
        }
        if (bs.is(Blocks.FIRE) || bs.is(Blocks.SOUL_FIRE) || bs.is(Blocks.MAGMA_BLOCK)
                || bs.is(Blocks.COBWEB) || bs.is(Blocks.POWDER_SNOW)) {
            return true;
        }
        return !bs.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty();
    }

    public VoxelSource createSource(boolean hasSeed, long seed) {
        return new HybridVoxelSource(hasSeed, seed);
    }

    private final class HybridVoxelSource implements VoxelSource {
        private final boolean hasSeed;
        private final long seed;

        HybridVoxelSource(boolean hasSeed, long seed) {
            this.hasSeed = hasSeed;
            this.seed = seed;
        }

        @Override
        public boolean isLoaded(int wx, int wy, int wz) {
            return chunkSummaries.containsKey(chunkKey(wx >> 4, wz >> 4));
        }

        @Override
        public boolean isSolidBlock(int wx, int wy, int wz) {
            if (wy < 32 || wy > 122) {
                return true;
            }
            ChunkVoxelSummary summary = chunkSummaries.get(chunkKey(wx >> 4, wz >> 4));
            if (summary != null) {
                return summary.isSolid(wx, wy, wz);
            }
            if (hasSeed) {
                return !NetherSeedTerrain.isPassable(seed, wx, wy, wz);
            }
            return wy < 42 || wy > 106;
        }

        @Override
        public boolean isBlocked(int wx, int wy, int wz) {
            if (wy < 32 || wy > 122) {
                return true;
            }
            ChunkVoxelSummary summary = chunkSummaries.get(chunkKey(wx >> 4, wz >> 4));
            if (summary != null) {
                return !isCellPassable(wx, wy, wz);
            }
            if (hasSeed) {
                return !NetherSeedTerrain.isPassable(seed, wx, wy, wz);
            }
            return wy < 42 || wy > 106;
        }

        @Override
        public boolean isCellPassable(int wx, int wy, int wz) {
            if (wy < 34 || wy > 121) {
                return false;
            }
            ChunkVoxelSummary summary = chunkSummaries.get(chunkKey(wx >> 4, wz >> 4));
            if (summary == null) {
                if (hasSeed) {
                    return NetherSeedTerrain.isPassable(seed, wx, wy, wz);
                }
                return wy >= 42 && wy <= 106;
            }
            if (isSolidBlock(wx, wy - 1, wz)) {
                return false;
            }
            for (int oy = 0; oy <= 1; oy++) {
                for (int ox = -1; ox <= 1; ox++) {
                    for (int oz = -1; oz <= 1; oz++) {
                        if (isSolidBlock(wx + ox, wy + oy, wz + oz)) {
                            return false;
                        }
                    }
                }
            }
            return true;
        }

        @Override
        public int wallClearance(int wx, int wy, int wz) {
            ChunkVoxelSummary summary = chunkSummaries.get(chunkKey(wx >> 4, wz >> 4));
            if (summary == null) {
                int c1 = countBlockedCardinal(this, wx, wy, wz, 4);
                if (c1 >= 3) return 1;
                if (c1 >= 1) return 2;
                int c2 = countBlockedCardinal(this, wx, wy, wz, 8);
                return c2 >= 2 ? 3 : 4;
            }
            for (int r = 1; r <= 4; r++) {
                if (isSolidBlock(wx + r, wy, wz)
                        || isSolidBlock(wx - r, wy, wz)
                        || isSolidBlock(wx, wy, wz + r)
                        || isSolidBlock(wx, wy, wz - r)
                        || isSolidBlock(wx, wy + r, wz)
                        || isSolidBlock(wx, wy - r, wz)) {
                    return r - 1;
                }
            }
            return 4;
        }

        @Override
        public boolean isLavaBelow(int wx, int wy, int wz) {
            if (wy > 42) {
                return false;
            }
            ChunkVoxelSummary summary = chunkSummaries.get(chunkKey(wx >> 4, wz >> 4));
            if (summary != null) {
                return summary.isLava(wx, wz);
            }
            if (hasSeed) {
                return NetherSeedTerrain.isLavaHazard(seed, wx, wy, wz);
            }
            return wy <= 38;
        }

        @Override
        public int biomePenalty(int wx, int wy, int wz) {
            if (!hasSeed) {
                return 0;
            }
            return NetherSeedTerrain.isBasaltDelta(seed, wx, wy, wz) ? 65 : 0;
        }
    }

    private void addDeadEndZone(double x, double z, long now) {
        deadEndZones.removeIf(zEntry -> now > zEntry.expireMs());
        for (DeadEndZone existing : deadEndZones) {
            double dx = existing.x - x;
            double dz = existing.z - z;
            if (dx * dx + dz * dz < 42.0 * 42.0) {
                return;
            }
        }
        while (deadEndZones.size() >= MAX_DEAD_END_ZONES) {
            deadEndZones.remove(0);
        }
        deadEndZones.add(new DeadEndZone(x, z, now + DEAD_END_TTL_MS));
    }

    /**
     * Triggers background async replanning without stalling the render thread.
     */
    public void requestPathIfNeeded(Vec3 start, BlockPos goal, boolean fixedGoalY,
                                      boolean hasSeed, long seed, boolean forceImmediate) {
        if (start == null || goal == null) {
            return;
        }
        long now = System.currentTimeMillis();
        deadEndZones.removeIf(zEntry -> now > zEntry.expireMs());

        boolean stuckReplan = false;
        if (progressAnchorPos == null || lastGoalPos == null || lastGoalPos.distSqr(goal) > 256.0) {
            progressAnchorPos = start;
            progressAnchorMs = now;
        } else if (now - progressAnchorMs > 5500L) {
            double oldGoalDist = Math.hypot(goal.getX() + 0.5 - progressAnchorPos.x, goal.getZ() + 0.5 - progressAnchorPos.z);
            double newGoalDist = Math.hypot(goal.getX() + 0.5 - start.x, goal.getZ() + 0.5 - start.z);
            if (oldGoalDist - newGoalDist < 24.0 && newGoalDist > 72.0) {
                List<Vec3> curSnap = activePath;
                if (curSnap.size() >= 2) {
                    Vec3 tip = curSnap.get(curSnap.size() - 1);
                    addDeadEndZone(tip.x, tip.z, now);
                } else {
                    double dx = goal.getX() + 0.5 - start.x;
                    double dz = goal.getZ() + 0.5 - start.z;
                    double len = Math.max(1.0, Math.hypot(dx, dz));
                    addDeadEndZone(start.x + dx / len * 32.0, start.z + dz / len * 32.0, now);
                }
                stuckReplan = true;
            }
            progressAnchorPos = start;
            progressAnchorMs = now;
        }

        VoxelSource src = createSource(hasSeed, seed);
        List<Vec3> cur = activePath;

        boolean goalMoved = lastGoalPos == null || lastGoalPos.distSqr(goal) > 256.0;
        boolean invalid = !cur.isEmpty() && !isActivePathValid(src, cur, start);
        boolean offPath = !cur.isEmpty() && distanceToPathSq(cur, start) > 16.0 * 16.0;
        boolean nearEnd = !cur.isEmpty() && cur.get(cur.size() - 1).distanceToSqr(start) < 110.0 * 110.0
                && goal.distToCenterSqr(start.x, start.y, start.z) > 80.0 * 80.0;
        boolean shortStub = !cur.isEmpty() && (now - lastPlanMs) > 3500L && pathLength(cur) < 180.0;
        boolean urgent = forceImmediate && (now - lastPlanMs) > 650L;

        if (!(cur.isEmpty() || goalMoved || pathDirty || invalid || offPath || nearEnd || stuckReplan || shortStub || urgent)) {
            return;
        }
        if (!planningInFlight.compareAndSet(false, true)) {
            return;
        }

        lastPlanMs = now;
        lastGoalPos = goal;
        pathDirty = false;

        Vec3 goalVec = new Vec3(goal.getX() + 0.5, Mth.clamp(goal.getY() + 0.5, 36.0, 114.0), goal.getZ() + 0.5);
        List<DeadEndZone> zonesCopy = deadEndZones.isEmpty() ? List.of() : new ArrayList<>(deadEndZones);
        EXECUTOR.execute(() -> {
            try {
                PathOutcome outcome = findPathInternal(src, start, goalVec, fixedGoalY, DEFAULT_MAX_NODES, zonesCopy);
                if (!outcome.path().isEmpty()) {
                    activePath = Collections.unmodifiableList(outcome.path());
                }
                if (outcome.stalledTip() != null) {
                    addDeadEndZone(outcome.stalledTip().x, outcome.stalledTip().z, System.currentTimeMillis());
                }
            } catch (Exception ignored) {
                // Keep previous path on transient error
            } finally {
                planningInFlight.set(false);
            }
        });
    }

    private record NodeKey(int gx, int gy, int gz) {}

    private record PathOutcome(List<Vec3> path, Vec3 stalledTip) {}

    private static final class SearchNode {
        final int gx;
        final int gy;
        final int gz;
        double gCost;
        double fCost;
        double hCost;
        SearchNode parent;
        boolean closed;

        SearchNode(int gx, int gy, int gz) {
            this.gx = gx;
            this.gy = gy;
            this.gz = gz;
        }
    }

    public static List<Vec3> findPath(VoxelSource src, Vec3 start, Vec3 goal, int maxNodes) {
        return findPath(src, start, goal, true, maxNodes);
    }

    public static List<Vec3> findPath(VoxelSource src, Vec3 start, Vec3 goal, boolean fixedGoalY, int maxNodes) {
        return findPath(src, start, goal, fixedGoalY, maxNodes, List.of());
    }

    /**
     * Adaptive fine-to-coarse weighted 3D A* with 1-block exact cave threading, wall clearance,
     * floor-hugging penalty, Basalt Delta penalty, dead-end exclusion zones, and 360-deg escape detours.
     */
    public static List<Vec3> findPath(VoxelSource src, Vec3 start, Vec3 goal, boolean fixedGoalY,
                                      int maxNodes, List<DeadEndZone> zones) {
        return findPathInternal(src, start, goal, fixedGoalY, maxNodes, zones).path();
    }

    private static PathOutcome findPathInternal(VoxelSource src, Vec3 start, Vec3 goal, boolean fixedGoalY,
                                                int maxNodes, List<DeadEndZone> zones) {
        if (src == null || start == null || goal == null) {
            return new PathOutcome(List.of(), null);
        }
        double hDx = goal.x - start.x;
        double hDz = goal.z - start.z;
        double hDist = Math.hypot(hDx, hDz);
        boolean effectiveFixedY = fixedGoalY && hDist <= HORIZON_DIST;
        Vec3 localGoal;
        if (!effectiveFixedY && hDist > HORIZON_DIST && hDist > 1e-4) {
            double scale = HORIZON_DIST / hDist;
            localGoal = new Vec3(start.x + hDx * scale, goal.y, start.z + hDz * scale);
        } else {
            localGoal = goal;
        }

        List<Vec3> primary = findPathSingle(src, start, localGoal, effectiveFixedY, maxNodes, zones);
        if (effectiveFixedY) {
            boolean reached3D = !primary.isEmpty() && primary.get(primary.size() - 1).distanceTo(localGoal) <= 14.0;
            if (!reached3D) {
                List<Vec3> autoAlt = findPathSingle(src, start, localGoal, false, maxNodes, zones);
                if (!autoAlt.isEmpty()) {
                    double primaryHDist = primary.isEmpty()
                            ? Double.MAX_VALUE
                            : Math.hypot(primary.get(primary.size() - 1).x - localGoal.x,
                            primary.get(primary.size() - 1).z - localGoal.z);
                    double autoHDist = Math.hypot(autoAlt.get(autoAlt.size() - 1).x - localGoal.x,
                            autoAlt.get(autoAlt.size() - 1).z - localGoal.z);
                    if (primary.isEmpty() || autoHDist <= primaryHDist + 8.0) {
                        primary = autoAlt;
                    }
                }
            }
        }
        if (hDist <= 64.0) {
            return new PathOutcome(primary, null);
        }

        double targetAdvance = Math.min(hDist, HORIZON_DIST);
        Vec3 primaryEnd = primary.isEmpty() ? null : primary.get(primary.size() - 1);
        double primaryAdvance = primaryEnd == null
                ? 0.0
                : targetAdvance - Math.hypot(primaryEnd.x - localGoal.x, primaryEnd.z - localGoal.z);

        // If direct path got stuck in a cavern pocket (< 50% of target advance), test 360-deg escape detours
        if (primaryAdvance < targetAdvance * 0.50 && hDist > 1e-4) {
            double ux = hDx / hDist;
            double uz = hDz / hDist;
            double reach = Math.min(340.0, Math.max(200.0, hDist));
            List<Vec3> bestDetour = primary;
            double bestScore = primary.isEmpty() ? -Double.MAX_VALUE : scoreDetourPath(primary, start, ux, uz);
            boolean foundBetterDetour = false;

            for (double angleDeg : new double[]{55.0, -55.0, 95.0, -95.0, 135.0, -135.0, 180.0}) {
                double rad = Math.toRadians(angleDeg);
                double cos = Math.cos(rad);
                double sin = Math.sin(rad);
                double rx = ux * cos - uz * sin;
                double rz = ux * sin + uz * cos;
                Vec3 detourGoal = new Vec3(start.x + rx * reach, goal.y, start.z + rz * reach);
                List<Vec3> cand = findPathSingle(src, start, detourGoal, false, Math.max(12_000, maxNodes / 2), zones);
                if (cand.size() >= 2) {
                    double s = scoreDetourPath(cand, start, ux, uz);
                    if (s > bestScore) {
                        bestScore = s;
                        bestDetour = cand;
                        foundBetterDetour = true;
                    }
                }
            }
            Vec3 tip = foundBetterDetour && primaryEnd != null ? primaryEnd : null;
            return new PathOutcome(bestDetour, tip);
        }
        return new PathOutcome(primary, null);
    }

    private static double scoreDetourPath(List<Vec3> path, Vec3 start, double ux, double uz) {
        Vec3 end = path.get(path.size() - 1);
        double ex = end.x - start.x;
        double ez = end.z - start.z;
        double total = Math.hypot(ex, ez);
        double proj = ex * ux + ez * uz;
        return total * 0.75 + proj * 0.90;
    }

    private static List<Vec3> findPathSingle(VoxelSource src, Vec3 start, Vec3 localGoal,
                                             boolean fixedGoalY, int maxNodes, List<DeadEndZone> zones) {
        int sx = Mth.floor(start.x) >> 1;
        int sy = Mth.clamp(Mth.floor(start.y) >> 1, MIN_GY, MAX_GY);
        int sz = Mth.floor(start.z) >> 1;

        int tx = Mth.floor(localGoal.x) >> 1;
        int ty = Mth.clamp(Mth.floor(localGoal.y) >> 1, MIN_GY, MAX_GY);
        int tz = Mth.floor(localGoal.z) >> 1;

        NodeKey snappedStart = snapToOpenNode(src, sx, sy, sz);
        if (snappedStart != null) {
            sx = snappedStart.gx;
            sy = snappedStart.gy;
            sz = snappedStart.gz;
        }

        boolean enforceGoalY = fixedGoalY;
        if (enforceGoalY) {
            NodeKey snappedGoal = snapToOpenNode(src, tx, ty, tz);
            if (snappedGoal != null) {
                tx = snappedGoal.gx;
                ty = snappedGoal.gy;
                tz = snappedGoal.gz;
            } else {
                enforceGoalY = false;
            }
        }

        double segDx = localGoal.x - start.x;
        double segDz = localGoal.z - start.z;
        double segLenSq = Math.max(1.0, segDx * segDx + segDz * segDz);
        double maxCorridorDistSq = 420.0 * 420.0;

        Map<NodeKey, SearchNode> nodes = new HashMap<>(4096);
        PriorityQueue<SearchNode> open = new PriorityQueue<>(Comparator.comparingDouble(n -> n.fCost));

        SearchNode startNode = new SearchNode(sx, sy, sz);
        startNode.gCost = 0.0;
        startNode.hCost = heuristic(sx, sy, sz, tx, ty, tz, enforceGoalY);
        startNode.fCost = startNode.hCost * 1.30;
        nodes.put(new NodeKey(sx, sy, sz), startNode);
        open.add(startNode);

        SearchNode bestPartial = startNode;
        int expanded = 0;

        while (!open.isEmpty() && expanded < maxNodes) {
            SearchNode cur = open.poll();
            if (cur.closed) {
                continue;
            }
            cur.closed = true;
            expanded++;

            if (cur.hCost < bestPartial.hCost) {
                bestPartial = cur;
            }

            boolean reached = enforceGoalY
                    ? (Math.abs(cur.gx - tx) <= 2 && Math.abs(cur.gy - ty) <= 2 && Math.abs(cur.gz - tz) <= 2)
                    : (Math.abs(cur.gx - tx) <= 2 && Math.abs(cur.gz - tz) <= 2);
            if (reached) {
                bestPartial = cur;
                break;
            }

            int cwx = (cur.gx << 1) + 1;
            int cwy = (cur.gy << 1) + 1;
            int cwz = (cur.gz << 1) + 1;

            double dStartSq = (cwx - start.x) * (cwx - start.x) + (cwz - start.z) * (cwz - start.z);
            double dGoalSq = (cwx - localGoal.x) * (cwx - localGoal.x) + (cwz - localGoal.z) * (cwz - localGoal.z);
            boolean useFine = (dStartSq <= 48.0 * 48.0 || dGoalSq <= 32.0 * 32.0) && src.isLoaded(cwx, cwy, cwz);

            boolean needParitySnap = !useFine && (((cur.gx & 1) != 0) || ((cur.gy & 1) != 0) || ((cur.gz & 1) != 0));
            if (needParitySnap) {
                int stepX = (cur.gx & 1) != 0 ? (localGoal.x >= cwx ? 1 : -1) : 0;
                int stepY = (cur.gy & 1) != 0 ? -1 : 0;
                int stepZ = (cur.gz & 1) != 0 ? (localGoal.z >= cwz ? 1 : -1) : 0;
                int[] dxs = stepX == 0 ? new int[]{0} : new int[]{stepX, -stepX};
                int[] dys = stepY == 0 ? new int[]{0} : new int[]{1, -1};
                int[] dzs = stepZ == 0 ? new int[]{0} : new int[]{stepZ, -stepZ};
                for (int dx : dxs) {
                    for (int dy : dys) {
                        for (int dz : dzs) {
                            if (dx == 0 && dy == 0 && dz == 0) {
                                continue;
                            }
                            expandNeighbor(src, start, localGoal, segLenSq, maxCorridorDistSq,
                                    tx, ty, tz, enforceGoalY, zones, nodes, open, cur, dx, dy, dz);
                        }
                    }
                }
            } else {
                int step = useFine ? 1 : 2;
                for (int dx = -step; dx <= step; dx += step) {
                    for (int dy = -step; dy <= step; dy += step) {
                        for (int dz = -step; dz <= step; dz += step) {
                            if (dx == 0 && dy == 0 && dz == 0) {
                                continue;
                            }
                            expandNeighbor(src, start, localGoal, segLenSq, maxCorridorDistSq,
                                    tx, ty, tz, enforceGoalY, zones, nodes, open, cur, dx, dy, dz);
                        }
                    }
                }
            }
        }

        List<Vec3> raw = new ArrayList<>();
        for (SearchNode n = bestPartial; n != null; n = n.parent) {
            Vec3 nodePt = new Vec3((n.gx << 1) + 1.0, (n.gy << 1) + 1.0, (n.gz << 1) + 1.0);
            raw.add(centerWaypointInCave(src, nodePt));
        }
        Collections.reverse(raw);
        if (raw.size() <= 1) {
            return raw;
        }
        return smoothPath(src, raw);
    }

    private static Vec3 centerWaypointInCave(VoxelSource src, Vec3 p) {
        int wx = Mth.floor(p.x);
        int wy = Mth.floor(p.y);
        int wz = Mth.floor(p.z);
        if (!src.isLoaded(wx, wy, wz)) {
            return p;
        }
        double dx = axisCenterBias(src, wx, wy, wz, 1, 0, 0);
        double dy = axisCenterBias(src, wx, wy, wz, 0, 1, 0);
        double dz = axisCenterBias(src, wx, wy, wz, 0, 0, 1);
        Vec3 centered = new Vec3(p.x + dx, p.y + dy, p.z + dz);
        int cx = Mth.floor(centered.x);
        int cy = Mth.floor(centered.y);
        int cz = Mth.floor(centered.z);
        if (src.isSolidBlock(cx, cy, cz)) {
            return p;
        }
        return centered;
    }

    private static double axisCenterBias(VoxelSource src, int wx, int wy, int wz, int dx, int dy, int dz) {
        int posClear = 0;
        int negClear = 0;
        for (int r = 1; r <= 3; r++) {
            if (!src.isSolidBlock(wx + dx * r, wy + dy * r, wz + dz * r)) {
                posClear++;
            } else {
                break;
            }
        }
        for (int r = 1; r <= 3; r++) {
            if (!src.isSolidBlock(wx - dx * r, wy - dy * r, wz - dz * r)) {
                negClear++;
            } else {
                break;
            }
        }
        return Mth.clamp((posClear - negClear) * 0.5, -1.0, 1.0);
    }

    private static void expandNeighbor(VoxelSource src, Vec3 start, Vec3 localGoal,
                                       double segLenSq, double maxCorridorDistSq,
                                       int tx, int ty, int tz, boolean enforceGoalY,
                                       List<DeadEndZone> zones,
                                       Map<NodeKey, SearchNode> nodes, PriorityQueue<SearchNode> open,
                                       SearchNode cur, int dx, int dy, int dz) {
        int nx = cur.gx + dx;
        int ny = cur.gy + dy;
        int nz = cur.gz + dz;
        if (ny < MIN_GY || ny > MAX_GY) {
            return;
        }

        int nwx = (nx << 1) + 1;
        int nwy = (ny << 1) + 1;
        int nwz = (nz << 1) + 1;

        if (distToSegmentSq(nwx, nwz, start.x, start.z, localGoal.x, localGoal.z, segLenSq) > maxCorridorDistSq) {
            return;
        }

        if (!src.isCellPassable(nwx, nwy, nwz)) {
            return;
        }

        int axesUsed = (dx != 0 ? 1 : 0) + (dy != 0 ? 1 : 0) + (dz != 0 ? 1 : 0);
        if (axesUsed >= 2) {
            if (dx != 0 && !src.isCellPassable(nwx, (cur.gy << 1) + 1, (cur.gz << 1) + 1)) {
                return;
            }
            if (dz != 0 && !src.isCellPassable((cur.gx << 1) + 1, (cur.gy << 1) + 1, nwz)) {
                return;
            }
            if (dy != 0 && !src.isCellPassable((cur.gx << 1) + 1, nwy, (cur.gz << 1) + 1)) {
                return;
            }
        }

        double stepLen = Math.sqrt(dx * dx + dy * dy + dz * dz) * FINE_STEP;
        double moveCost = stepLen + Math.abs(dy) * 0.9;

        if (src.isLoaded(nwx, nwy, nwz)) {
            int clr = src.wallClearance(nwx, nwy, nwz);
            if (clr <= 1) {
                moveCost += 55.0;
            } else if (clr == 2) {
                moveCost += 22.0;
            } else if (clr == 3) {
                moveCost += 6.0;
            }
            if (src.isSolidBlock(nwx, nwy - 2, nwz)) {
                moveCost += 40.0;
            } else if (src.isSolidBlock(nwx, nwy - 3, nwz)) {
                moveCost += 16.0;
            }
        } else {
            int c1 = countBlockedCardinal(src, nwx, nwy, nwz, 4);
            int c2 = countBlockedCardinal(src, nwx, nwy, nwz, 8);
            moveCost += (c1 >= 3 ? 90.0 : c1 * 28.0) + c2 * 6.0;
            if (src.isBlocked(nwx, nwy - 4, nwz)) {
                moveCost += 32.0;
            }
        }

        if (nwy <= 40 || src.isLavaBelow(nwx, nwy, nwz)) {
            moveCost += 24.0;
        } else if (nwy <= 44) {
            moveCost += 10.0;
        }
        if (nwy >= 106) {
            moveCost += 45.0;
        } else if (nwy >= 98) {
            moveCost += 18.0;
        }
        moveCost += src.biomePenalty(nwx, nwy, nwz);

        if (zones != null && !zones.isEmpty()) {
            double ds = (nwx - start.x) * (nwx - start.x) + (nwz - start.z) * (nwz - start.z);
            if (ds > 24.0 * 24.0) {
                for (DeadEndZone z : zones) {
                    double dzx = nwx - z.x;
                    double dzz = nwz - z.z;
                    if (dzx * dzx + dzz * dzz < 56.0 * 56.0) {
                        moveCost += 180.0;
                        break;
                    }
                }
            }
        }

        double tentativeG = cur.gCost + moveCost;
        NodeKey nk = new NodeKey(nx, ny, nz);
        SearchNode neighbor = nodes.get(nk);
        if (neighbor == null) {
            neighbor = new SearchNode(nx, ny, nz);
            neighbor.gCost = tentativeG;
            neighbor.hCost = heuristic(nx, ny, nz, tx, ty, tz, enforceGoalY);
            neighbor.fCost = tentativeG + neighbor.hCost * 1.30;
            neighbor.parent = cur;
            nodes.put(nk, neighbor);
            open.add(neighbor);
        } else if (!neighbor.closed && tentativeG < neighbor.gCost) {
            neighbor.gCost = tentativeG;
            neighbor.fCost = tentativeG + neighbor.hCost * 1.30;
            neighbor.parent = cur;
            open.add(neighbor);
        }
    }

    private static NodeKey snapToOpenNode(VoxelSource src, int gx, int gy, int gz) {
        if (src.isCellPassable((gx << 1) + 1, (gy << 1) + 1, (gz << 1) + 1)) {
            return new NodeKey(gx, gy, gz);
        }
        for (int r = 1; r <= 6; r++) {
            for (int dy = 0; dy <= r; dy++) {
                int[] ySigns = dy == 0 ? new int[]{0} : new int[]{dy, -dy};
                for (int sy : ySigns) {
                    int ny = Mth.clamp(gy + sy, MIN_GY, MAX_GY);
                    for (int dx = -r; dx <= r; dx++) {
                        for (int dz = -r; dz <= r; dz++) {
                            if (src.isCellPassable(((gx + dx) << 1) + 1, (ny << 1) + 1, ((gz + dz) << 1) + 1)) {
                                return new NodeKey(gx + dx, ny, gz + dz);
                            }
                        }
                    }
                }
            }
        }
        return null;
    }

    private static double heuristic(int gx, int gy, int gz, int tx, int ty, int tz, boolean fixedGoalY) {
        double dx = (tx - gx) * FINE_STEP;
        double dz = (tz - gz) * FINE_STEP;
        if (!fixedGoalY) {
            return Math.hypot(dx, dz);
        }
        double dy = (ty - gy) * FINE_STEP * 1.2;
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private static int countBlockedCardinal(VoxelSource src, int wx, int wy, int wz, int step) {
        int c = 0;
        if (src.isBlocked(wx + step, wy, wz)) c++;
        if (src.isBlocked(wx - step, wy, wz)) c++;
        if (src.isBlocked(wx, wy, wz + step)) c++;
        if (src.isBlocked(wx, wy, wz - step)) c++;
        if (src.isBlocked(wx, wy + step, wz)) c++;
        if (src.isBlocked(wx, wy - step, wz)) c++;
        return c;
    }

    private static double distToSegmentSq(double px, double pz, double ax, double az,
                                          double bx, double bz, double abLenSq) {
        double t = ((px - ax) * (bx - ax) + (pz - az) * (bz - az)) / abLenSq;
        t = Mth.clamp(t, 0.0, 1.0);
        double cx = ax + (bx - ax) * t;
        double cz = az + (bz - az) * t;
        double dx = px - cx;
        double dz = pz - cz;
        return dx * dx + dz * dz;
    }

    /**
     * String-pulling path smoother with exact-block tube checks so wide caverns stay smooth and caves stay clip-free.
     */
    public static List<Vec3> smoothPath(VoxelSource src, List<Vec3> raw) {
        if (raw == null || raw.size() <= 2) {
            return raw == null ? List.of() : new ArrayList<>(raw);
        }
        List<Vec3> out = new ArrayList<>();
        int anchor = 0;
        out.add(raw.get(0));
        while (anchor < raw.size() - 1) {
            int farthest = anchor + 1;
            for (int probe = raw.size() - 1; probe > anchor + 1; probe--) {
                if (hasClearTube(src, raw.get(anchor), raw.get(probe), 1.6)) {
                    farthest = probe;
                    break;
                }
            }
            if (farthest == anchor + 1) {
                for (int probe = Math.min(raw.size() - 1, anchor + 8); probe > anchor + 1; probe--) {
                    if (hasClearTube(src, raw.get(anchor), raw.get(probe), 1.0)) {
                        farthest = probe;
                        break;
                    }
                }
            }
            out.add(raw.get(farthest));
            anchor = farthest;
        }
        return out;
    }

    public static boolean hasClearTube(VoxelSource src, Vec3 a, Vec3 b, double radius) {
        double dist = a.distanceTo(b);
        if (dist < 0.5) {
            return true;
        }
        int steps = Math.max(2, (int) Math.ceil(dist / 1.25));
        double[] off = radius <= 0.5 ? new double[]{0.0} : new double[]{0.0, -radius, radius};
        for (int i = 1; i < steps; i++) {
            double t = (double) i / steps;
            double x = Mth.lerp(t, a.x, b.x);
            double y = Mth.lerp(t, a.y, b.y);
            double z = Mth.lerp(t, a.z, b.z);
            for (double ox : off) {
                for (double oz : off) {
                    if (Math.abs(ox) + Math.abs(oz) > radius * 1.5) {
                        continue;
                    }
                    int wx = Mth.floor(x + ox);
                    int wy = Mth.floor(y);
                    int wz = Mth.floor(z + oz);
                    if (src.isSolidBlock(wx, wy, wz)
                            || (radius > 0.5 && src.isSolidBlock(wx, wy + 1, wz))
                            || (radius >= 1.5 && (src.isSolidBlock(wx, wy + 2, wz) || src.isSolidBlock(wx, wy - 1, wz)))
                            || (radius >= 2.0 && src.isSolidBlock(wx, wy - 2, wz))) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    public static boolean isActivePathValid(VoxelSource src, List<Vec3> path, Vec3 playerPos) {
        if (path == null || path.size() < 2 || playerPos == null) {
            return false;
        }
        int closestIdx = closestSegmentIndex(path, playerPos);
        double checkedDist = 0.0;
        for (int i = closestIdx; i < path.size() - 1 && checkedDist < 56.0; i++) {
            Vec3 a = i == closestIdx ? playerPos : path.get(i);
            Vec3 b = path.get(i + 1);
            if (!hasClearTube(src, a, b, 0.9)) {
                return false;
            }
            checkedDist += a.distanceTo(b);
        }
        return true;
    }

    private static double distanceToPathSq(List<Vec3> path, Vec3 pos) {
        if (path == null || path.size() < 2 || pos == null) {
            return 0.0;
        }
        int idx = closestSegmentIndex(path, pos);
        Vec3 proj = projectOntoSegment(pos, path.get(idx), path.get(idx + 1));
        return proj.distanceToSqr(pos);
    }

    private static double pathLength(List<Vec3> path) {
        if (path == null || path.size() < 2) {
            return 0.0;
        }
        double total = 0.0;
        for (int i = 0; i < path.size() - 1; i++) {
            total += path.get(i).distanceTo(path.get(i + 1));
        }
        return total;
    }

    public static Vec3 computePursuitPoint(List<Vec3> path, Vec3 playerPos, double lookahead) {
        if (path == null || path.isEmpty()) {
            return playerPos;
        }
        if (path.size() == 1) {
            return path.get(0);
        }
        int segIdx = closestSegmentIndex(path, playerPos);
        Vec3 a = path.get(segIdx);
        Vec3 b = path.get(segIdx + 1);
        Vec3 proj = projectOntoSegment(playerPos, a, b);

        double remaining = lookahead;
        Vec3 cur = proj;
        for (int i = segIdx; i < path.size() - 1; i++) {
            Vec3 next = path.get(i + 1);
            double d = cur.distanceTo(next);
            if (d >= remaining && d > 1e-4) {
                return cur.add(next.subtract(cur).scale(remaining / d));
            }
            remaining -= d;
            cur = next;
        }
        return path.get(path.size() - 1);
    }

    /**
     * Measures max upcoming bend angle (degrees) in the next {@code lookDist} blocks of {@code path}.
     */
    public static double computeUpcomingTurnDeg(List<Vec3> path, Vec3 pos, Vec3 forwardDir, double lookDist) {
        if (path == null || path.size() < 2 || pos == null) {
            return 0.0;
        }
        int segIdx = closestSegmentIndex(path, pos);
        Vec3 curDir = forwardDir != null && forwardDir.lengthSqr() > 1e-4
                ? forwardDir.normalize()
                : path.get(segIdx + 1).subtract(path.get(segIdx)).normalize();
        if (curDir.lengthSqr() < 1e-6) {
            return 0.0;
        }
        double maxAngle = 0.0;
        double walked = 0.0;
        for (int i = segIdx; i < path.size() - 1 && walked < lookDist; i++) {
            Vec3 seg = path.get(i + 1).subtract(path.get(i));
            double len = seg.length();
            if (len < 1e-4) {
                continue;
            }
            Vec3 unit = seg.scale(1.0 / len);
            double dot = Mth.clamp(curDir.dot(unit), -1.0, 1.0);
            double deg = Math.toDegrees(Math.acos(dot));
            if (deg > maxAngle) {
                maxAngle = deg;
            }
            walked += len;
        }
        return maxAngle;
    }

    private static int closestSegmentIndex(List<Vec3> path, Vec3 pos) {
        int bestIdx = 0;
        double bestDistSq = Double.MAX_VALUE;
        for (int i = 0; i < path.size() - 1; i++) {
            Vec3 proj = projectOntoSegment(pos, path.get(i), path.get(i + 1));
            double d2 = proj.distanceToSqr(pos);
            if (d2 < bestDistSq) {
                bestDistSq = d2;
                bestIdx = i;
            }
        }
        return bestIdx;
    }

    private static Vec3 projectOntoSegment(Vec3 p, Vec3 a, Vec3 b) {
        Vec3 ab = b.subtract(a);
        double lenSq = ab.lengthSqr();
        if (lenSq < 1e-6) {
            return a;
        }
        double t = Mth.clamp(p.subtract(a).dot(ab) / lenSq, 0.0, 1.0);
        return a.add(ab.scale(t));
    }
}
