package com.chunkvault.autopilot;

import com.chunkvault.gui.MapCache;
import com.chunkvault.gui.ProjectMap;
import com.chunkvault.state.AreaPlan;
import com.chunkvault.state.ChunkVaultSettings;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.border.WorldBorder;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.io.InputStream;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.function.LongPredicate;

public final class RoutePlanner {

    public static final double BORDER_MARGIN = 8.0;
    private static final double REACH_DIST_SQ = 10.0 * 10.0;
    private static final double ELYTRA_REACH_DIST_SQ = 28.0 * 28.0;
    private static final double ELYTRA_BORDER_REACH_DIST_SQ = 12.0 * 12.0;
    private static final int MAX_BUFFERED_POINTS = 64;
    private static final int SEGMENT_STEP_CHUNKS = 8;
    private static final int MAX_SCAN_STEPS_PER_BUILD = 600000;
    private static final int MIN_MISSING_PER_LINE = 3;
    private static final double LEAD_IN_BLOCKS = 256.0;
    private static final double LEAD_IN_LATERAL_TOL = 24.0;
    private static final int DEFER_SHORT_CHUNKS = 24;
    private static final int DEFER_FAR_CHUNKS = 64;
    private static final int RUN_MERGE_GAP_CHUNKS = 12;
    private static final int BEHIND_TOLERANCE_CHUNKS = 3;
    private static final int MAX_GAPS_QUEUE = 16;
    private static final long GAPS_BUILD_BUDGET_NS = 15_000_000L;
    private static final int MAX_SKIPPED_GAPS = 1024;

    private static final RoutePlanner INSTANCE = new RoutePlanner();

    private RouteMode mode = RouteMode.SPIRAL;
    private RouteMode activePhase = RouteMode.SPIRAL;
    private int overlapChunks = 1;

    private String lastDim = "";
    private int lastMinCx;
    private int lastMaxCx;
    private int lastMinCz;
    private int lastMaxCz;
    private int lastEffR;
    private int lastStride = 4;
    private int lastOverlap = -1;
    private RouteMode lastMode;
    private double lastBorderMinX = Double.NaN;
    private double lastBorderMaxX = Double.NaN;
    private double lastBorderMinZ = Double.NaN;
    private double lastBorderMaxZ = Double.NaN;

    private int effMinCx;
    private int effMaxCx;
    private int effMinCz;
    private int effMaxCz;
    private int flyMinCx;
    private int flyMaxCx;
    private int flyMinCz;
    private int flyMaxCz;
    private boolean hasValidBounds;

    private int spiralCenterCx;
    private int spiralCenterCz;
    private int spiralRing;
    private int spiralSide;
    private boolean spiralExhausted;

    private boolean snakeAlongX;
    private int snakeLaneIndex;
    private boolean snakeExhausted;
    private int snakeDir;
    private boolean laneHasWork;

    private boolean segmentResumeActive;
    private int segmentResumePos;
    private boolean segmentForward = true;
    private boolean lastSegmentFinished = true;
    private boolean segmentPartial;
    private int segmentPartialEnd;

    private boolean completed;
    private boolean waitingForStructures;
    private boolean structuresBuilt;
    private int structuresTotal;
    private int structuresAlreadyVisited;
    private long lastStructSeed;
    private int lastStructSalt;
    private StructureTargetType lastStructType;
    private int lastTargetY = 300;
    private record SavedSnake(int minCx, int maxCx, int minCz, int maxCz, boolean alongX,
                              int laneCoord, int dir, boolean exhausted) {}
    private final Map<String, SavedSnake> savedSnakes = new HashMap<>();
    private String lastSavedProject = "";
    private int lastPersistedLane = -1;
    private boolean lastPersistedExhausted;

    private final List<BlockPos> queue = new ArrayList<>();
    private final List<Long> queueGapAnchors = new ArrayList<>();
    private final Set<Long> temporarilySkippedGaps = new HashSet<>();
    private int lastGapAnchorCx = Integer.MIN_VALUE;
    private int lastGapAnchorCz = Integer.MIN_VALUE;
    private int sameGapAttempts;
    private int cursor;

    private RoutePlanner() {}

    public static RoutePlanner get() {
        return INSTANCE;
    }

    public synchronized void configure(RouteMode mode, int overlapChunks) {
        this.mode = mode == null ? RouteMode.SPIRAL : mode;
        this.overlapChunks = Math.max(0, Math.min(4, overlapChunks));
    }

    public synchronized RouteMode mode() {
        return mode;
    }

    public synchronized RouteMode activePhase() {
        return activePhase;
    }

    public synchronized int overlapChunks() {
        return overlapChunks;
    }

    public synchronized int currentStrideChunks() {
        return lastStride;
    }

    public synchronized int lastEffectiveRadius() {
        return lastEffR;
    }

    public synchronized boolean isCompleted() {
        return completed;
    }

    public synchronized boolean isWaitingForStructures() {
        return waitingForStructures;
    }

    public synchronized int structuresTotal() {
        return structuresTotal;
    }

    public synchronized int structuresVisited() {
        return Math.min(structuresTotal, structuresAlreadyVisited + cursor);
    }

    public synchronized BlockPos peekNextTarget() {
        return cursor < queue.size() ? queue.get(cursor) : null;
    }

    public synchronized void ensureStructureRoute(Minecraft mc, ClientLevel level, double px, double pz, int targetY) {
        ChunkVaultSettings s = ChunkVaultSettings.get();
        if (s.autopilotRouteMode() != RouteMode.STRUCTURES) {
            return;
        }
        if (this.mode != RouteMode.STRUCTURES) {
            this.mode = RouteMode.STRUCTURES;
            this.overlapChunks = Math.max(0, Math.min(4, s.autopilotOverlap()));
        }
        currentTarget(mc, level, px, pz, targetY);
    }

    public synchronized double remainingStructureDistance(double px, double pz) {
        if (mode != RouteMode.STRUCTURES || cursor >= queue.size()) {
            return 0.0;
        }
        double dist = 0.0;
        double curX = px;
        double curZ = pz;
        for (int i = cursor; i < queue.size(); i++) {
            BlockPos wp = queue.get(i);
            double wx = wp.getX() + 0.5;
            double wz = wp.getZ() + 0.5;
            dist += Math.hypot(wx - curX, wz - curZ);
            curX = wx;
            curZ = wz;
        }
        return dist;
    }

    public synchronized void reset() {
        if (lastMode == RouteMode.SNAKE && hasValidBounds && !lastDim.isEmpty()
                && (snakeLaneIndex > 0 || snakeExhausted)) {
            saveSnakeProgress(true);
        }
        queue.clear();
        queueGapAnchors.clear();
        temporarilySkippedGaps.clear();
        lastGapAnchorCx = Integer.MIN_VALUE;
        lastGapAnchorCz = Integer.MIN_VALUE;
        sameGapAttempts = 0;
        cursor = 0;
        completed = false;
        waitingForStructures = false;
        structuresBuilt = false;
        structuresTotal = 0;
        structuresAlreadyVisited = 0;
        hasValidBounds = false;
        spiralRing = 0;
        spiralSide = 0;
        spiralExhausted = false;
        snakeLaneIndex = 0;
        snakeExhausted = false;
        snakeDir = 0;
        laneHasWork = false;
        segmentResumeActive = false;
        segmentResumePos = 0;
        segmentForward = true;
        lastSegmentFinished = true;
        segmentPartial = false;
        lastMode = null;
        lastEffR = 0;
        lastOverlap = -1;
        lastDim = "";
        activePhase = mode;
    }

    public static boolean isInsideSafeBorder(ClientLevel level, double x, double z, double margin) {
        if (level == null) {
            return true;
        }
        WorldBorder wb = level.getWorldBorder();
        return x >= wb.getMinX() + margin
                && x <= wb.getMaxX() - margin
                && z >= wb.getMinZ() + margin
                && z <= wb.getMaxZ() - margin;
    }

    public static double clampXToBorder(WorldBorder wb, double x, double margin) {
        double lo = wb.getMinX() + margin;
        double hi = wb.getMaxX() - margin;
        if (lo > hi) {
            return (wb.getMinX() + wb.getMaxX()) * 0.5;
        }
        return Math.max(lo, Math.min(hi, x));
    }

    public static double clampZToBorder(WorldBorder wb, double z, double margin) {
        double lo = wb.getMinZ() + margin;
        double hi = wb.getMaxZ() - margin;
        if (lo > hi) {
            return (wb.getMinZ() + wb.getMaxZ()) * 0.5;
        }
        return Math.max(lo, Math.min(hi, z));
    }

    private static int clampInt(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static boolean isInServerOctagon(int dx, int dz, int effR) {
        long lx = Math.max(0, Math.abs(dx) - 2);
        long lz = Math.max(0, Math.abs(dz) - 2);
        return lx * lx + lz * lz < (long) effR * effR;
    }

    private int computeLineReach(int effR) {
        return Math.max(1, effR + 1 - overlapChunks);
    }

    private int computeCornerReach(int effR) {
        return Math.max(1, Math.min(effR - Math.max(1, overlapChunks) - 1, (int) Math.floor(effR * 0.62)));
    }

    private boolean isNearFlyEdge(int wcx, int wcz) {
        return wcx <= flyMinCx + 1 || wcx >= flyMaxCx - 1 || wcz <= flyMinCz + 1 || wcz >= flyMaxCz - 1;
    }

    public synchronized BlockPos currentTarget(Minecraft mc, ClientLevel level, double px, double pz, int targetY) {
        if (mc == null || level == null || !ProjectMap.isOpen() || !AreaPlan.isActive()) {
            completed = false;
            queue.clear();
            queueGapAnchors.clear();
            cursor = 0;
            return null;
        }
        String dim = level.dimension().identifier().toString();
        if (!dim.equals(AreaPlan.dimension())) {
            completed = false;
            queue.clear();
            queueGapAnchors.clear();
            cursor = 0;
            return null;
        }

        lastTargetY = targetY;
        int effR = Math.max(2, mc.options.getEffectiveRenderDistance());
        int stride = Math.max(2, (effR + 1) * 2 + 1 - overlapChunks * 2);
        WorldBorder wb = level.getWorldBorder();

        ChunkVaultSettings settings = ChunkVaultSettings.get();
        boolean structChanged = mode == RouteMode.STRUCTURES
                && (lastStructSeed != settings.autopilotStructureSeed()
                || lastStructSalt != settings.autopilotEndCitySalt()
                || lastStructType != settings.autopilotStructureType());

        boolean needsRebuild;
        if (mode == RouteMode.STRUCTURES) {
            needsRebuild = lastMode != mode
                    || !dim.equals(lastDim)
                    || lastMinCx != AreaPlan.minCx()
                    || lastMaxCx != AreaPlan.maxCx()
                    || lastMinCz != AreaPlan.minCz()
                    || lastMaxCz != AreaPlan.maxCz()
                    || structChanged;
        } else {
            needsRebuild = lastMode != mode
                    || lastEffR != effR
                    || lastOverlap != overlapChunks
                    || !dim.equals(lastDim)
                    || lastMinCx != AreaPlan.minCx()
                    || lastMaxCx != AreaPlan.maxCx()
                    || lastMinCz != AreaPlan.minCz()
                    || lastMaxCz != AreaPlan.maxCz()
                    || Math.abs(wb.getMinX() - lastBorderMinX) > 1.0
                    || Math.abs(wb.getMaxX() - lastBorderMaxX) > 1.0
                    || Math.abs(wb.getMinZ() - lastBorderMinZ) > 1.0
                    || Math.abs(wb.getMaxZ() - lastBorderMaxZ) > 1.0;
        }

        if (needsRebuild) {
            if (lastMode == RouteMode.SNAKE && hasValidBounds && dim.equals(lastDim)
                    && (snakeLaneIndex > 0 || snakeExhausted)) {
                saveSnakeProgress(false);
            }
            rebuildState(dim, effR, stride, wb, px, pz);
        }

        if (!hasValidBounds) {
            completed = true;
            waitingForStructures = false;
            queue.clear();
            queueGapAnchors.clear();
            cursor = 0;
            return null;
        }

        ProjectMap.ChunkLookup cache = ProjectMap.lookup(dim);

        if (mode == RouteMode.STRUCTURES) {
            return currentStructureTarget(level, wb, cache, settings, dim, px, pz, targetY);
        }

        while (cursor < queue.size()) {
            BlockPos wp = queue.get(cursor);
            long anchorKey = (activePhase == RouteMode.GAPS && cursor < queueGapAnchors.size())
                    ? queueGapAnchors.get(cursor)
                    : Long.MIN_VALUE;
            double dx = wp.getX() + 0.5 - px;
            double dz = wp.getZ() + 0.5 - pz;
            boolean nearEdge = isNearFlyEdge(wp.getX() >> 4, wp.getZ() >> 4);
            boolean directGapRetry = anchorKey != Long.MIN_VALUE
                    && MapCache.keyX(anchorKey) == lastGapAnchorCx
                    && MapCache.keyZ(anchorKey) == lastGapAnchorCz
                    && sameGapAttempts >= 1;
            double reachSq = ElytraAutopilot.get().isActive()
                    ? ((nearEdge || directGapRetry) ? ELYTRA_BORDER_REACH_DIST_SQ : ELYTRA_REACH_DIST_SQ)
                    : REACH_DIST_SQ;
            if (dx * dx + dz * dz <= reachSq) {
                if (anchorKey != Long.MIN_VALUE) {
                    int ax = MapCache.keyX(anchorKey);
                    int az = MapCache.keyZ(anchorKey);
                    if (!cache.has(ax, az)) {
                        if (ax == lastGapAnchorCx && az == lastGapAnchorCz) {
                            sameGapAttempts++;
                            if (sameGapAttempts >= 2 && temporarilySkippedGaps.size() < MAX_SKIPPED_GAPS) {
                                temporarilySkippedGaps.add(anchorKey);
                                lastGapAnchorCx = Integer.MIN_VALUE;
                                lastGapAnchorCz = Integer.MIN_VALUE;
                                sameGapAttempts = 0;
                            }
                        } else {
                            lastGapAnchorCx = ax;
                            lastGapAnchorCz = az;
                            sameGapAttempts = 1;
                            queue.clear();
                            queueGapAnchors.clear();
                            cursor = 0;
                            break;
                        }
                    } else if (ax == lastGapAnchorCx && az == lastGapAnchorCz) {
                        lastGapAnchorCx = Integer.MIN_VALUE;
                        lastGapAnchorCz = Integer.MIN_VALUE;
                        sameGapAttempts = 0;
                    }
                }
                cursor++;
                continue;
            }
            if (anchorKey != Long.MIN_VALUE) {
                int safeR = Math.max(1, effR - Math.max(1, overlapChunks) - 1);
                if (cache.has(MapCache.keyX(anchorKey), MapCache.keyZ(anchorKey))
                        && isWaypointSwathCovered(cache, wp.getX() >> 4, wp.getZ() >> 4, safeR)) {
                    cursor++;
                    continue;
                }
            } else if (isWaypointSwathCovered(cache, wp.getX() >> 4, wp.getZ() >> 4, effR)) {
                cursor++;
                continue;
            }
            return approachTarget(wp, px, pz, targetY);
        }

        queue.clear();
        queueGapAnchors.clear();
        cursor = 0;
        refillQueue(cache, wb, effR, stride, (int) Math.floor(px / 16.0), (int) Math.floor(pz / 16.0), targetY);

        if (cursor < queue.size()) {
            completed = false;
            BlockPos wp = queue.get(cursor);
            return approachTarget(wp, px, pz, targetY);
        }
        completed = true;
        return null;
    }

    private BlockPos approachTarget(BlockPos wp, double px, double pz, int targetY) {
        if (mode == RouteMode.SNAKE && activePhase == RouteMode.SNAKE
                && ElytraAutopilot.get().isActive()) {
            double wx = wp.getX() + 0.5;
            double wz = wp.getZ() + 0.5;
            if (snakeAlongX) {
                double along = wx - px;
                if (Math.abs(along) > LEAD_IN_LATERAL_TOL * 2.0 && Math.abs(wz - pz) > LEAD_IN_LATERAL_TOL) {
                    int minX = (flyMinCx << 4) + 8;
                    int maxX = (flyMaxCx << 4) + 8;
                    int tx = clampInt((int) Math.round(px), Math.min(minX, maxX), Math.max(minX, maxX));
                    return new BlockPos(tx, targetY, wp.getZ());
                }
            } else {
                double along = wz - pz;
                if (Math.abs(along) > LEAD_IN_LATERAL_TOL * 2.0 && Math.abs(wx - px) > LEAD_IN_LATERAL_TOL) {
                    int minZ = (flyMinCz << 4) + 8;
                    int maxZ = (flyMaxCz << 4) + 8;
                    int tz = clampInt((int) Math.round(pz), Math.min(minZ, maxZ), Math.max(minZ, maxZ));
                    return new BlockPos(wp.getX(), targetY, tz);
                }
            }
        }
        return new BlockPos(wp.getX(), targetY, wp.getZ());
    }

    public synchronized List<BlockPos> previewWaypoints(int maxCount) {
        if (maxCount <= 0 || cursor >= queue.size()) {
            return Collections.emptyList();
        }
        int end = Math.min(queue.size(), cursor + maxCount);
        List<BlockPos> out = new ArrayList<>(end - cursor);
        for (int i = cursor; i < end; i++) {
            BlockPos p = queue.get(i);
            out.add(new BlockPos(p.getX(), lastTargetY, p.getZ()));
        }
        return out;
    }

    private void rebuildState(String dim, int effR, int stride, WorldBorder wb, double px, double pz) {
        RouteMode prevMode = lastMode;
        String prevDim = lastDim;
        int prevMinCx = lastMinCx;
        int prevMaxCx = lastMaxCx;
        int prevMinCz = lastMinCz;
        int prevMaxCz = lastMaxCz;
        int prevSnakeDir = snakeDir;

        lastDim = dim;
        lastMode = mode;
        lastEffR = effR;
        lastStride = stride;
        lastOverlap = overlapChunks;
        lastMinCx = AreaPlan.minCx();
        lastMaxCx = AreaPlan.maxCx();
        lastMinCz = AreaPlan.minCz();
        lastMaxCz = AreaPlan.maxCz();
        lastBorderMinX = wb.getMinX();
        lastBorderMaxX = wb.getMaxX();
        lastBorderMinZ = wb.getMinZ();
        lastBorderMaxZ = wb.getMaxZ();

        int wbMinCx = (int) Math.floor((wb.getMinX() + BORDER_MARGIN) / 16.0);
        int wbMaxCx = (int) Math.floor((wb.getMaxX() - BORDER_MARGIN) / 16.0);
        int wbMinCz = (int) Math.floor((wb.getMinZ() + BORDER_MARGIN) / 16.0);
        int wbMaxCz = (int) Math.floor((wb.getMaxZ() - BORDER_MARGIN) / 16.0);

        effMinCx = Math.max(lastMinCx, wbMinCx);
        effMaxCx = Math.min(lastMaxCx, wbMaxCx);
        effMinCz = Math.max(lastMinCz, wbMinCz);
        effMaxCz = Math.min(lastMaxCz, wbMaxCz);
        hasValidBounds = effMinCx <= effMaxCx && effMinCz <= effMaxCz;

        int cornerReach = computeCornerReach(effR);
        if ((long) effMaxCx - effMinCx <= (long) cornerReach * 2L) {
            flyMinCx = (effMinCx + effMaxCx) / 2;
            flyMaxCx = flyMinCx;
        } else {
            flyMinCx = effMinCx + cornerReach;
            flyMaxCx = effMaxCx - cornerReach;
        }
        if ((long) effMaxCz - effMinCz <= (long) cornerReach * 2L) {
            flyMinCz = (effMinCz + effMaxCz) / 2;
            flyMaxCz = flyMinCz;
        } else {
            flyMinCz = effMinCz + cornerReach;
            flyMaxCz = effMaxCz - cornerReach;
        }

        queue.clear();
        queueGapAnchors.clear();
        temporarilySkippedGaps.clear();
        lastGapAnchorCx = Integer.MIN_VALUE;
        lastGapAnchorCz = Integer.MIN_VALUE;
        sameGapAttempts = 0;
        cursor = 0;
        completed = false;
        waitingForStructures = false;
        structuresBuilt = false;
        structuresTotal = 0;
        structuresAlreadyVisited = 0;
        ChunkVaultSettings s = ChunkVaultSettings.get();
        lastStructSeed = s.autopilotStructureSeed();
        lastStructSalt = s.autopilotEndCitySalt();
        lastStructType = s.autopilotStructureType();
        activePhase = mode;
        segmentResumeActive = false;
        segmentResumePos = 0;
        segmentForward = true;
        lastSegmentFinished = true;
        segmentPartial = false;

        int pcx = (int) Math.floor(px / 16.0);
        int pcz = (int) Math.floor(pz / 16.0);
        if (hasValidBounds && pcx >= effMinCx && pcx <= effMaxCx && pcz >= effMinCz && pcz <= effMaxCz) {
            spiralCenterCx = clampInt(pcx, flyMinCx, flyMaxCx);
            spiralCenterCz = clampInt(pcz, flyMinCz, flyMaxCz);
        } else {
            spiralCenterCx = (flyMinCx + flyMaxCx) / 2;
            spiralCenterCz = (flyMinCz + flyMaxCz) / 2;
        }
        spiralRing = 0;
        spiralSide = 0;
        spiralExhausted = false;

        long spanX = (long) effMaxCx - effMinCx + 1L;
        long spanZ = (long) effMaxCz - effMinCz + 1L;
        snakeAlongX = spanX >= spanZ;
        snakeLaneIndex = 0;
        snakeExhausted = false;
        boolean keepSnakeDir = prevMode == RouteMode.SNAKE && mode == RouteMode.SNAKE
                && dim.equals(prevDim)
                && prevMinCx == AreaPlan.minCx() && prevMaxCx == AreaPlan.maxCx()
                && prevMinCz == AreaPlan.minCz() && prevMaxCz == AreaPlan.maxCz();
        snakeDir = keepSnakeDir ? prevSnakeDir : 0;
        laneHasWork = false;
        if (mode == RouteMode.SNAKE && hasValidBounds) {
            restoreSnakeProgress(dim, lastMinCx, lastMaxCx, lastMinCz, lastMaxCz, lastStride, snakeAlongX);
        }
    }

    private BlockPos currentStructureTarget(ClientLevel level, WorldBorder wb,
                                            ProjectMap.ChunkLookup cache,
                                            ChunkVaultSettings settings, String dim,
                                            double px, double pz, int targetY) {
        activePhase = RouteMode.STRUCTURES;
        if (!structuresBuilt) {
            if (!settings.autopilotStructureSeedSet() || !settings.autopilotStructureType().requiredDimension().equals(dim)) {
                waitingForStructures = false;
                completed = true;
                return null;
            }
            List<SeedStructureLocator.PredictedStructure> found = SeedStructureLocator.get().queryExact(
                    settings.autopilotStructureSeed(),
                    settings.autopilotEndCitySalt(),
                    dim,
                    AreaPlan.minCx(), AreaPlan.maxCx(), AreaPlan.minCz(), AreaPlan.maxCz(),
                    settings.autopilotStructureType());
            if (found == null) {
                waitingForStructures = true;
                completed = false;
                return null;
            }
            if (found.isEmpty() && !SeedStructureLocator.get().lastError().isEmpty()) {
                waitingForStructures = false;
                completed = false;
                return null;
            }
            waitingForStructures = false;
            structuresBuilt = true;
            buildStructureRoute(level, wb, cache, found, px, pz, targetY);
        }

        while (cursor < queue.size()) {
            BlockPos wp = queue.get(cursor);
            double dx = wp.getX() + 0.5 - px;
            double dz = wp.getZ() + 0.5 - pz;
            double reachSq = ElytraAutopilot.get().isActive() ? ELYTRA_REACH_DIST_SQ : REACH_DIST_SQ;
            if (dx * dx + dz * dz <= reachSq) {
                cursor++;
                continue;
            }
            completed = false;
            return new BlockPos(wp.getX(), targetY, wp.getZ());
        }

        completed = true;
        return null;
    }

    private void buildStructureRoute(ClientLevel level, WorldBorder wb,
                                     ProjectMap.ChunkLookup cache,
                                     List<SeedStructureLocator.PredictedStructure> found,
                                     double px, double pz, int targetY) {
        queue.clear();
        queueGapAnchors.clear();
        temporarilySkippedGaps.clear();
        lastGapAnchorCx = Integer.MIN_VALUE;
        lastGapAnchorCz = Integer.MIN_VALUE;
        sameGapAttempts = 0;
        cursor = 0;
        List<SeedStructureLocator.PredictedStructure> unvisited = new ArrayList<>();
        int totalInBounds = 0;
        for (int i = 0; i < found.size(); i++) {
            SeedStructureLocator.PredictedStructure st = found.get(i);
            if (!isInsideSafeBorder(level, st.blockX() + 0.5, st.blockZ() + 0.5, BORDER_MARGIN)) {
                continue;
            }
            totalInBounds++;
            boolean visited = cache.has(st.blockX() >> 4, st.blockZ() >> 4);
            if (!visited) {
                unvisited.add(st);
            }
        }
        structuresTotal = totalInBounds;
        structuresAlreadyVisited = totalInBounds - unvisited.size();

        int n = unvisited.size();
        if (n == 0) {
            return;
        }

        int[] order = new int[n];
        boolean[] used = new boolean[n];
        double curX = px;
        double curZ = pz;
        for (int step = 0; step < n; step++) {
            int bestIdx = -1;
            double bestDistSq = Double.MAX_VALUE;
            for (int i = 0; i < n; i++) {
                if (used[i]) {
                    continue;
                }
                SeedStructureLocator.PredictedStructure st = unvisited.get(i);
                double dx = st.blockX() + 0.5 - curX;
                double dz = st.blockZ() + 0.5 - curZ;
                double d2 = dx * dx + dz * dz;
                if (d2 < bestDistSq) {
                    bestDistSq = d2;
                    bestIdx = i;
                }
            }
            order[step] = bestIdx;
            used[bestIdx] = true;
            SeedStructureLocator.PredictedStructure chosen = unvisited.get(bestIdx);
            curX = chosen.blockX() + 0.5;
            curZ = chosen.blockZ() + 0.5;
        }

        if (n >= 3) {
            double[] xs = new double[n];
            double[] zs = new double[n];
            for (int i = 0; i < n; i++) {
                SeedStructureLocator.PredictedStructure st = unvisited.get(i);
                xs[i] = st.blockX() + 0.5;
                zs[i] = st.blockZ() + 0.5;
            }
            long deadlineNs = System.nanoTime() + 40_000_000L;
            int maxIter = n > 500 ? 30 : 200;
            for (int iter = 0; iter < maxIter; iter++) {
                boolean improved = false;
                for (int i = 0; i < n - 1; i++) {
                    if ((i & 31) == 0 && System.nanoTime() > deadlineNs) {
                        improved = false;
                        break;
                    }
                    double prevX = i == 0 ? px : xs[order[i - 1]];
                    double prevZ = i == 0 ? pz : zs[order[i - 1]];
                    int a = order[i];
                    for (int k = i + 1; k < n; k++) {
                        int b = order[k];
                        double before = Math.hypot(xs[a] - prevX, zs[a] - prevZ);
                        double after = Math.hypot(xs[b] - prevX, zs[b] - prevZ);
                        if (k + 1 < n) {
                            int c = order[k + 1];
                            before += Math.hypot(xs[c] - xs[b], zs[c] - zs[b]);
                            after += Math.hypot(xs[c] - xs[a], zs[c] - zs[a]);
                        }
                        if (after + 1e-3 < before) {
                            int lo = i;
                            int hi = k;
                            while (lo < hi) {
                                int tmp = order[lo];
                                order[lo] = order[hi];
                                order[hi] = tmp;
                                lo++;
                                hi--;
                            }
                            a = order[i];
                            improved = true;
                        }
                    }
                }
                if (!improved) {
                    break;
                }
            }
        }

        for (int i = 0; i < n; i++) {
            SeedStructureLocator.PredictedStructure st = unvisited.get(order[i]);
            int bx = (int) Math.round(clampXToBorder(wb, st.blockX() + 0.5, BORDER_MARGIN));
            int bz = (int) Math.round(clampZToBorder(wb, st.blockZ() + 0.5, BORDER_MARGIN));
            queue.add(new BlockPos(bx, targetY, bz));
        }
    }

    private void refillQueue(ProjectMap.ChunkLookup cache, WorldBorder wb,
                             int effR, int stride, int pcx, int pcz, int targetY) {
        if (mode == RouteMode.SPIRAL && !spiralExhausted) {
            activePhase = RouteMode.SPIRAL;
            for (int tries = 0; tries < 8 && !spiralExhausted && queue.isEmpty(); tries++) {
                fillSpiral(cache, wb, effR, stride, targetY);
            }
            if (!queue.isEmpty()) {
                return;
            }
            if (!spiralExhausted) {
                return;
            }
        } else if (mode == RouteMode.SNAKE && !snakeExhausted) {
            activePhase = RouteMode.SNAKE;
            for (int tries = 0; tries < 8 && !snakeExhausted && queue.isEmpty(); tries++) {
                fillSnake(cache, wb, effR, stride, pcx, pcz, targetY);
            }
            if (!queue.isEmpty()) {
                return;
            }
            if (!snakeExhausted) {
                return;
            }
        }

        activePhase = RouteMode.GAPS;
        fillGapTarget(cache, wb, effR, pcx, pcz, targetY);
    }

    private void fillSpiral(ProjectMap.ChunkLookup cache, WorldBorder wb,
                            int effR, int stride, int targetY) {
        int lineReach = computeLineReach(effR);
        int budget = MAX_SCAN_STEPS_PER_BUILD;

        while (queue.size() < MAX_BUFFERED_POINTS && budget > 0) {
            if (spiralRing == 0) {
                spiralRing = 1;
                spiralSide = 0;
                if (!isWaypointSwathCovered(cache, spiralCenterCx, spiralCenterCz, effR)) {
                    long anchor = findFirstMissingNear(cache, spiralCenterCx, spiralCenterCz, lineReach);
                    int ax = MapCache.keyX(anchor);
                    int az = (int) anchor;
                    long opt = optimizeWaypointIntoUnrecorded(cache, ax, az, effR);
                    addClampedChunkWaypoint(wb, MapCache.keyX(opt), (int) opt, targetY);
                }
                continue;
            }

            long prevDist = (long) (spiralRing - 1) * stride;
            boolean needTop = spiralCenterCz - prevDist > flyMinCz;
            boolean needRight = spiralCenterCx + prevDist < flyMaxCx;
            boolean needBottom = spiralCenterCz + prevDist < flyMaxCz;
            boolean needLeft = spiralCenterCx - prevDist > flyMinCx;

            if (!needTop && !needRight && !needBottom && !needLeft) {
                segmentResumeActive = false;
                spiralExhausted = true;
                return;
            }

            long dist = (long) spiralRing * stride;
            long rx0 = spiralCenterCx - dist;
            long rx1 = spiralCenterCx + dist;
            long rz0 = spiralCenterCz - dist;
            long rz1 = spiralCenterCz + dist;

            int x0 = (int) Math.max(flyMinCx, Math.min(flyMaxCx, rx0));
            int x1 = (int) Math.max(flyMinCx, Math.min(flyMaxCx, rx1));
            int z0 = (int) Math.max(flyMinCz, Math.min(flyMaxCz, rz0));
            int z1 = (int) Math.max(flyMinCz, Math.min(flyMaxCz, rz1));

            int scanX0 = Math.max(effMinCx, x0 - lineReach);
            int scanX1 = Math.min(effMaxCx, x1 + lineReach);
            int scanZ0 = Math.max(effMinCz, z0 - lineReach);
            int scanZ1 = Math.min(effMaxCz, z1 + lineReach);

            int side = spiralSide;
            int beforeSize = queue.size();
            lastSegmentFinished = true;

            if (side == 0) {
                if (needTop) {
                    int laneZ = (int) Math.max(flyMinCz, Math.min(flyMaxCz, rz0));
                    budget -= emitHorizontalSegment(cache, wb, scanX0, scanX1, laneZ, true, false, 0, -1, effR, lineReach, targetY);
                }
            } else if (side == 1) {
                if (needRight) {
                    int laneX = (int) Math.max(flyMinCx, Math.min(flyMaxCx, rx1));
                    budget -= emitVerticalSegment(cache, wb, scanZ0, scanZ1, laneX, true, false, 0, 1, effR, lineReach, targetY);
                }
            } else if (side == 2) {
                if (needBottom) {
                    int laneZ = (int) Math.max(flyMinCz, Math.min(flyMaxCz, rz1));
                    budget -= emitHorizontalSegment(cache, wb, scanX0, scanX1, laneZ, false, false, 0, 1, effR, lineReach, targetY);
                }
            } else {
                if (needLeft) {
                    int laneX = (int) Math.max(flyMinCx, Math.min(flyMaxCx, rx0));
                    budget -= emitVerticalSegment(cache, wb, scanZ0, scanZ1, laneX, false, false, 0, -1, effR, lineReach, targetY);
                }
            }

            if (!lastSegmentFinished) {
                return;
            }
            spiralSide++;
            if (spiralSide >= 4) {
                spiralSide = 0;
                spiralRing++;
            }
            if (beforeSize == 0 && !queue.isEmpty()) {
                return;
            }
        }
    }

    private void fillSnake(ProjectMap.ChunkLookup cache, WorldBorder wb,
                           int effR, int stride, int pcx, int pcz, int targetY) {
        int lineReach = computeLineReach(effR);
        int budget = MAX_SCAN_STEPS_PER_BUILD;

        while (queue.size() < MAX_BUFFERED_POINTS && budget > 0) {
            int beforeSize = queue.size();
            boolean finalLane = false;
            lastSegmentFinished = true;
            if (snakeAlongX) {
                long lanePos = (long) flyMinCz + (long) snakeLaneIndex * stride;
                if (lanePos > flyMaxCz) {
                    if (snakeLaneIndex > 0 && lanePos - stride < flyMaxCz) {
                        lanePos = flyMaxCz;
                        finalLane = true;
                    } else {
                        segmentResumeActive = false;
                        snakeExhausted = true;
                        saveSnakeProgress(true);
                        return;
                    }
                }
                budget -= emitHorizontalSegment(cache, wb, effMinCx, effMaxCx, (int) lanePos, true, true, pcx, 1, effR, lineReach, targetY);
                if (queue.size() > beforeSize) {
                    laneHasWork = true;
                }
                if (!lastSegmentFinished) {
                    return;
                }
                if (segmentPartial && queue.size() > beforeSize) {
                    return;
                }
                finishSnakeLane();
                snakeLaneIndex++;
                if (finalLane) {
                    snakeExhausted = true;
                    saveSnakeProgress(true);
                    return;
                }
                saveSnakeProgress(false);
                if (beforeSize == 0 && !queue.isEmpty()) {
                    return;
                }
            } else {
                long lanePos = (long) flyMinCx + (long) snakeLaneIndex * stride;
                if (lanePos > flyMaxCx) {
                    if (snakeLaneIndex > 0 && lanePos - stride < flyMaxCx) {
                        lanePos = flyMaxCx;
                        finalLane = true;
                    } else {
                        segmentResumeActive = false;
                        snakeExhausted = true;
                        saveSnakeProgress(true);
                        return;
                    }
                }
                budget -= emitVerticalSegment(cache, wb, effMinCz, effMaxCz, (int) lanePos, true, true, pcz, 1, effR, lineReach, targetY);
                if (queue.size() > beforeSize) {
                    laneHasWork = true;
                }
                if (!lastSegmentFinished) {
                    return;
                }
                if (segmentPartial && queue.size() > beforeSize) {
                    return;
                }
                finishSnakeLane();
                snakeLaneIndex++;
                if (finalLane) {
                    snakeExhausted = true;
                    saveSnakeProgress(true);
                    return;
                }
                saveSnakeProgress(false);
                if (beforeSize == 0 && !queue.isEmpty()) {
                    return;
                }
            }
        }
    }

    private int emitHorizontalSegment(ProjectMap.ChunkLookup cache, WorldBorder wb,
                                      int x0, int x1, int laneZ, boolean defaultForward,
                                      boolean pickNearest, int playerCx, int outwardDir,
                                      int effR, int lineReach, int targetY) {
        lastSegmentFinished = true;
        if (!segmentResumeActive) {
            segmentPartial = false;
        }
        int clampedLaneZ = clampInt(laneZ, flyMinCz, flyMaxCz);
        int bandZ0 = Math.max(effMinCz, clampedLaneZ - lineReach);
        int bandZ1 = Math.min(effMaxCz, clampedLaneZ + lineReach);
        int firstMissing = Integer.MAX_VALUE;
        int lastMissing = Integer.MIN_VALUE;
        int steps = 0;

        int span = x1 - x0 + 1;
        int step = span > 4096 ? Math.max(1, span / 2048) : 1;

        for (int cx = x0; cx <= x1; cx += step) {
            steps++;
            if (hasMissingInColumn(cache, cx, bandZ0, bandZ1)) {
                firstMissing = cx;
                break;
            }
        }
        if (firstMissing == Integer.MAX_VALUE) {
            segmentResumeActive = false;
            return steps;
        }
        for (int cx = x1; cx >= firstMissing; cx -= step) {
            steps++;
            if (hasMissingInColumn(cache, cx, bandZ0, bandZ1)) {
                lastMissing = cx;
                break;
            }
        }
        if (lastMissing < firstMissing) {
            lastMissing = firstMissing;
        }

        boolean forward;
        int start;
        int end;
        if (segmentResumeActive) {
            forward = segmentForward;
            end = segmentPartial
                    ? clampInt(segmentPartialEnd, firstMissing, lastMissing)
                    : (forward ? lastMissing : firstMissing);
            if ((forward && segmentResumePos > end) || (!forward && segmentResumePos < end)) {
                segmentResumeActive = false;
                return steps;
            }
            start = clampInt(segmentResumePos, firstMissing, lastMissing);
        } else {
            if (pickNearest) {
                steps += (lastMissing - firstMissing) / Math.max(1, step) + 1;
                final int fBandZ0 = bandZ0;
                final int fBandZ1 = bandZ1;
                int[] chosen = chooseSnakeSpan(c -> hasMissingInColumn(cache, c, fBandZ0, fBandZ1),
                        firstMissing, lastMissing, playerCx, step);
                if (chosen == null) {
                    segmentResumeActive = false;
                    return steps;
                }
                start = chosen[0];
                end = chosen[1];
                forward = chosen[2] > 0;
            } else {
                forward = defaultForward;
                start = forward ? firstMissing : lastMissing;
                end = forward ? lastMissing : firstMissing;
            }
            segmentForward = forward;
        }

        int dir = forward ? 1 : -1;
        int pos = start;
        int segStartQueueSize = queue.size();
        boolean hasLastWz = false;
        int lastEmittedWz = clampedLaneZ;
        while (true) {
            int frontierZ = findSmoothedFrontierZ(cache, pos, x0, x1, bandZ0, bandZ1, outwardDir);
            if (frontierZ != Integer.MIN_VALUE) {
                int wx = clampInt(pos, flyMinCx, flyMaxCx);
                int rawWz = clampInt(frontierZ + outwardDir * lineReach, flyMinCz, flyMaxCz);
                int wz;
                if (!hasLastWz) {
                    wz = rawWz;
                } else if (outwardDir > 0) {
                    wz = clampInt(rawWz, lastEmittedWz - 4, lastEmittedWz + 1);
                } else {
                    wz = clampInt(rawWz, lastEmittedWz - 1, lastEmittedWz + 4);
                }
                int minOut = Math.max(1, lineReach - 1);
                if (outwardDir > 0) {
                    wz = Math.max(wz, clampInt(frontierZ + minOut, flyMinCz, flyMaxCz));
                } else if (outwardDir < 0) {
                    wz = Math.min(wz, clampInt(frontierZ - minOut, flyMinCz, flyMaxCz));
                }
                if (!isWaypointSwathCovered(cache, wx, wz, effR)) {
                    if (addMonotonicHorizontalWaypoint(wb, wx, wz, targetY, dir, segStartQueueSize)) {
                        lastEmittedWz = wz;
                        hasLastWz = true;
                    }
                }
            }
            if (pos == end) {
                segmentResumeActive = false;
                lastSegmentFinished = true;
                break;
            }
            int next = pos + dir * SEGMENT_STEP_CHUNKS;
            if ((dir > 0 && next >= end) || (dir < 0 && next <= end)) {
                next = end;
            }
            if (queue.size() >= MAX_BUFFERED_POINTS) {
                segmentResumeActive = true;
                segmentResumePos = next;
                lastSegmentFinished = false;
                break;
            }
            pos = next;
        }
        return steps;
    }

    private int emitVerticalSegment(ProjectMap.ChunkLookup cache, WorldBorder wb,
                                    int z0, int z1, int laneX, boolean defaultForward,
                                    boolean pickNearest, int playerCz, int outwardDir,
                                    int effR, int lineReach, int targetY) {
        lastSegmentFinished = true;
        if (!segmentResumeActive) {
            segmentPartial = false;
        }
        int clampedLaneX = clampInt(laneX, flyMinCx, flyMaxCx);
        int bandX0 = Math.max(effMinCx, clampedLaneX - lineReach);
        int bandX1 = Math.min(effMaxCx, clampedLaneX + lineReach);
        int firstMissing = Integer.MAX_VALUE;
        int lastMissing = Integer.MIN_VALUE;
        int steps = 0;

        int span = z1 - z0 + 1;
        int step = span > 4096 ? Math.max(1, span / 2048) : 1;

        for (int cz = z0; cz <= z1; cz += step) {
            steps++;
            if (hasMissingInRow(cache, cz, bandX0, bandX1)) {
                firstMissing = cz;
                break;
            }
        }
        if (firstMissing == Integer.MAX_VALUE) {
            segmentResumeActive = false;
            return steps;
        }
        for (int cz = z1; cz >= firstMissing; cz -= step) {
            steps++;
            if (hasMissingInRow(cache, cz, bandX0, bandX1)) {
                lastMissing = cz;
                break;
            }
        }
        if (lastMissing < firstMissing) {
            lastMissing = firstMissing;
        }

        boolean forward;
        int start;
        int end;
        if (segmentResumeActive) {
            forward = segmentForward;
            end = segmentPartial
                    ? clampInt(segmentPartialEnd, firstMissing, lastMissing)
                    : (forward ? lastMissing : firstMissing);
            if ((forward && segmentResumePos > end) || (!forward && segmentResumePos < end)) {
                segmentResumeActive = false;
                return steps;
            }
            start = clampInt(segmentResumePos, firstMissing, lastMissing);
        } else {
            if (pickNearest) {
                steps += (lastMissing - firstMissing) / Math.max(1, step) + 1;
                final int fBandX0 = bandX0;
                final int fBandX1 = bandX1;
                int[] chosen = chooseSnakeSpan(c -> hasMissingInRow(cache, c, fBandX0, fBandX1),
                        firstMissing, lastMissing, playerCz, step);
                if (chosen == null) {
                    segmentResumeActive = false;
                    return steps;
                }
                start = chosen[0];
                end = chosen[1];
                forward = chosen[2] > 0;
            } else {
                forward = defaultForward;
                start = forward ? firstMissing : lastMissing;
                end = forward ? lastMissing : firstMissing;
            }
            segmentForward = forward;
        }

        int dir = forward ? 1 : -1;
        int pos = start;
        int segStartQueueSize = queue.size();
        boolean hasLastWx = false;
        int lastEmittedWx = clampedLaneX;
        while (true) {
            int frontierX = findSmoothedFrontierX(cache, pos, z0, z1, bandX0, bandX1, outwardDir);
            if (frontierX != Integer.MIN_VALUE) {
                int wz = clampInt(pos, flyMinCz, flyMaxCz);
                int rawWx = clampInt(frontierX + outwardDir * lineReach, flyMinCx, flyMaxCx);
                int wx;
                if (!hasLastWx) {
                    wx = rawWx;
                } else if (outwardDir > 0) {
                    wx = clampInt(rawWx, lastEmittedWx - 4, lastEmittedWx + 1);
                } else {
                    wx = clampInt(rawWx, lastEmittedWx - 1, lastEmittedWx + 4);
                }
                int minOut = Math.max(1, lineReach - 1);
                if (outwardDir > 0) {
                    wx = Math.max(wx, clampInt(frontierX + minOut, flyMinCx, flyMaxCx));
                } else if (outwardDir < 0) {
                    wx = Math.min(wx, clampInt(frontierX - minOut, flyMinCx, flyMaxCx));
                }
                if (!isWaypointSwathCovered(cache, wx, wz, effR)) {
                    if (addMonotonicVerticalWaypoint(wb, wx, wz, targetY, dir, segStartQueueSize)) {
                        lastEmittedWx = wx;
                        hasLastWx = true;
                    }
                }
            }
            if (pos == end) {
                segmentResumeActive = false;
                lastSegmentFinished = true;
                break;
            }
            int next = pos + dir * SEGMENT_STEP_CHUNKS;
            if ((dir > 0 && next >= end) || (dir < 0 && next <= end)) {
                next = end;
            }
            if (queue.size() >= MAX_BUFFERED_POINTS) {
                segmentResumeActive = true;
                segmentResumePos = next;
                lastSegmentFinished = false;
                break;
            }
            pos = next;
        }
        return steps;
    }

    private void finishSnakeLane() {
        if (laneHasWork) {
            snakeDir = -snakeDir;
            laneHasWork = false;
        }
    }

    private int[] chooseSnakeSpan(java.util.function.IntPredicate missing, int first, int last,
                                  int p, int step) {
        int stepSafe = Math.max(1, step);
        List<int[]> runs = new ArrayList<>();
        int runStart = Integer.MIN_VALUE;
        int runLast = Integer.MIN_VALUE;
        for (int c = first; c <= last; c += stepSafe) {
            if (!missing.test(c)) {
                continue;
            }
            if (runStart != Integer.MIN_VALUE && c - runLast <= RUN_MERGE_GAP_CHUNKS + stepSafe) {
                runLast = c;
            } else {
                if (runStart != Integer.MIN_VALUE) {
                    runs.add(new int[] {runStart, runLast});
                }
                runStart = c;
                runLast = c;
            }
        }
        if (runStart != Integer.MIN_VALUE) {
            runs.add(new int[] {runStart, runLast});
        }
        if (runs.isEmpty()) {
            return null;
        }

        int[] fwd = spanAhead(runs, 1, p);
        int[] bwd = spanAhead(runs, -1, p);
        int[] pick;
        if (snakeDir > 0) {
            pick = fwd != null ? fwd : bwd;
        } else if (snakeDir < 0) {
            pick = bwd != null ? bwd : fwd;
        } else {
            pick = pickInitialSpan(runs, p, fwd, bwd);
        }
        if (pick == null) {
            return null;
        }
        snakeDir = pick[2];
        return pick;
    }

    private static boolean worthChasing(int lo, int hi, int distToNearest) {
        return !(hi - lo <= DEFER_SHORT_CHUNKS && distToNearest > DEFER_FAR_CHUNKS);
    }

    private int[] spanAhead(List<int[]> runs, int dir, int p) {
        int n = runs.size();
        int lead = SEGMENT_STEP_CHUNKS;
        if (dir > 0) {
            int i = 0;
            while (i < n && runs.get(i)[1] < p - BEHIND_TOLERANCE_CHUNKS) {
                i++;
            }
            if (i >= n) {
                return null;
            }
            int startRaw = runs.get(i)[0];
            int endV = runs.get(n - 1)[1];
            if (!worthChasing(startRaw, endV, startRaw - p)) {
                return null;
            }
            int start = Math.min(Math.max(startRaw, p + lead), endV);
            return new int[] {start, endV, 1};
        }
        int j = n - 1;
        while (j >= 0 && runs.get(j)[0] > p + BEHIND_TOLERANCE_CHUNKS) {
            j--;
        }
        if (j < 0) {
            return null;
        }
        int startRaw = runs.get(j)[1];
        int endV = runs.get(0)[0];
        if (!worthChasing(endV, startRaw, p - startRaw)) {
            return null;
        }
        int start = Math.max(Math.min(startRaw, p - lead), endV);
        return new int[] {start, endV, -1};
    }

    private int[] pickInitialSpan(List<int[]> runs, int p, int[] fwd, int[] bwd) {
        if (fwd == null) {
            return bwd;
        }
        if (bwd == null) {
            return fwd;
        }
        long ahead = 0;
        long behind = 0;
        boolean inside = false;
        int distF = Integer.MAX_VALUE;
        int distB = Integer.MAX_VALUE;
        for (int[] r : runs) {
            if (r[0] <= p && p <= r[1]) {
                inside = true;
            }
            ahead += Math.max(0, r[1] - Math.max(r[0], p) + 1);
            behind += Math.max(0, Math.min(r[1], p) - r[0] + 1);
            if (r[0] > p) {
                distF = Math.min(distF, r[0] - p);
            }
            if (r[1] < p) {
                distB = Math.min(distB, p - r[1]);
            }
        }
        if (inside) {
            return ahead >= behind ? fwd : bwd;
        }
        return distF <= distB ? fwd : bwd;
    }

    private int findSmoothedFrontierZ(ProjectMap.ChunkLookup cache, int cx, int x0, int x1,
                                      int z0, int z1, int outwardDir) {
        int[] vals = new int[5];
        int count = 0;
        for (int dx = -2; dx <= 2; dx++) {
            int sx = cx + dx;
            if (sx < x0 || sx > x1) {
                continue;
            }
            int fz = findFrontierZ(cache, sx, z0, z1, outwardDir);
            if (fz != Integer.MIN_VALUE) {
                vals[count++] = fz;
            }
        }
        if (count == 0) {
            return Integer.MIN_VALUE;
        }
        java.util.Arrays.sort(vals, 0, count);
        return vals[count / 2];
    }

    private int findSmoothedFrontierX(ProjectMap.ChunkLookup cache, int cz, int z0, int z1,
                                      int x0, int x1, int outwardDir) {
        int[] vals = new int[5];
        int count = 0;
        for (int dz = -2; dz <= 2; dz++) {
            int sz = cz + dz;
            if (sz < z0 || sz > z1) {
                continue;
            }
            int fx = findFrontierX(cache, sz, x0, x1, outwardDir);
            if (fx != Integer.MIN_VALUE) {
                vals[count++] = fx;
            }
        }
        if (count == 0) {
            return Integer.MIN_VALUE;
        }
        java.util.Arrays.sort(vals, 0, count);
        return vals[count / 2];
    }

    private int optimizeLateralZ(ProjectMap.ChunkLookup cache, int fixedX, int frontierZ,
                                 int outwardDir, int lineReach, int effR, int fallbackZ) {
        int lo = outwardDir >= 0
                ? clampInt(frontierZ, flyMinCz, flyMaxCz)
                : clampInt(frontierZ - lineReach, flyMinCz, flyMaxCz);
        int hi = outwardDir >= 0
                ? clampInt(frontierZ + lineReach, flyMinCz, flyMaxCz)
                : clampInt(frontierZ, flyMinCz, flyMaxCz);
        int bestZ = outwardDir >= 0 ? hi : lo;
        int bestScore = Integer.MIN_VALUE;
        int bestRec = Integer.MAX_VALUE;
        for (int cz = lo; cz <= hi; cz++) {
            if (!isInServerOctagon(0, frontierZ - cz, effR)) {
                continue;
            }
            int sc = scoreWaypoint(cache, fixedX, cz, effR);
            int rec = countRecordedInOctagon(cache, fixedX, cz, effR);
            if (sc > bestScore || (sc == bestScore && rec < bestRec)) {
                bestScore = sc;
                bestRec = rec;
                bestZ = cz;
            }
        }
        return bestScore == Integer.MIN_VALUE ? fallbackZ : bestZ;
    }

    private int optimizeLateralX(ProjectMap.ChunkLookup cache, int fixedZ, int frontierX,
                                 int outwardDir, int lineReach, int effR, int fallbackX) {
        int lo = outwardDir >= 0
                ? clampInt(frontierX, flyMinCx, flyMaxCx)
                : clampInt(frontierX - lineReach, flyMinCx, flyMaxCx);
        int hi = outwardDir >= 0
                ? clampInt(frontierX + lineReach, flyMinCx, flyMaxCx)
                : clampInt(frontierX, flyMinCx, flyMaxCx);
        int bestX = outwardDir >= 0 ? hi : lo;
        int bestScore = Integer.MIN_VALUE;
        int bestRec = Integer.MAX_VALUE;
        for (int cx = lo; cx <= hi; cx++) {
            if (!isInServerOctagon(frontierX - cx, 0, effR)) {
                continue;
            }
            int sc = scoreWaypoint(cache, cx, fixedZ, effR);
            int rec = countRecordedInOctagon(cache, cx, fixedZ, effR);
            if (sc > bestScore || (sc == bestScore && rec < bestRec)) {
                bestScore = sc;
                bestRec = rec;
                bestX = cx;
            }
        }
        return bestScore == Integer.MIN_VALUE ? fallbackX : bestX;
    }

    private boolean addMonotonicHorizontalWaypoint(WorldBorder wb, int cx, int cz, int targetY,
                                                   int dir, int segStartQueueSize) {
        int bx = (int) Math.round(clampXToBorder(wb, cx * 16.0 + 8.0, BORDER_MARGIN));
        if (queue.size() > segStartQueueSize) {
            int prevX = queue.get(queue.size() - 1).getX();
            if ((dir > 0 && bx <= prevX) || (dir < 0 && bx >= prevX)) {
                return false;
            }
        }
        int before = queue.size();
        addClampedChunkWaypoint(wb, cx, cz, targetY);
        return queue.size() > before;
    }

    private boolean addMonotonicVerticalWaypoint(WorldBorder wb, int cx, int cz, int targetY,
                                                 int dir, int segStartQueueSize) {
        int bz = (int) Math.round(clampZToBorder(wb, cz * 16.0 + 8.0, BORDER_MARGIN));
        if (queue.size() > segStartQueueSize) {
            int prevZ = queue.get(queue.size() - 1).getZ();
            if ((dir > 0 && bz <= prevZ) || (dir < 0 && bz >= prevZ)) {
                return false;
            }
        }
        int before = queue.size();
        addClampedChunkWaypoint(wb, cx, cz, targetY);
        return queue.size() > before;
    }

    private int findFrontierZ(ProjectMap.ChunkLookup cache, int cx, int z0, int z1, int outwardDir) {
        if (outwardDir >= 0) {
            int scanEnd = Math.min(effMaxCz, z1 + 4);
            if (cache.has(cx, scanEnd)) {
                return Integer.MIN_VALUE;
            }
            for (int cz = scanEnd; cz >= z0; cz--) {
                if (cache.has(cx, cz)) {
                    return cz + 1;
                }
            }
            return z0;
        }
        int scanStart = Math.max(effMinCz, z0 - 4);
        if (cache.has(cx, scanStart)) {
            return Integer.MIN_VALUE;
        }
        for (int cz = scanStart; cz <= z1; cz++) {
            if (cache.has(cx, cz)) {
                return cz - 1;
            }
        }
        return z1;
    }

    private int findFrontierX(ProjectMap.ChunkLookup cache, int cz, int x0, int x1, int outwardDir) {
        if (outwardDir >= 0) {
            int scanEnd = Math.min(effMaxCx, x1 + 4);
            if (cache.has(scanEnd, cz)) {
                return Integer.MIN_VALUE;
            }
            for (int cx = scanEnd; cx >= x0; cx--) {
                if (cache.has(cx, cz)) {
                    return cx + 1;
                }
            }
            return x0;
        }
        int scanStart = Math.max(effMinCx, x0 - 4);
        if (cache.has(scanStart, cz)) {
            return Integer.MIN_VALUE;
        }
        for (int cx = scanStart; cx <= x1; cx++) {
            if (cache.has(cx, cz)) {
                return cx - 1;
            }
        }
        return x1;
    }

    private long findFirstMissingNear(ProjectMap.ChunkLookup cache, int cx, int cz, int r) {
        int x0 = Math.max(effMinCx, cx - r);
        int x1 = Math.min(effMaxCx, cx + r);
        int z0 = Math.max(effMinCz, cz - r);
        int z1 = Math.min(effMaxCz, cz + r);
        int bestX = cx;
        int bestZ = cz;
        int bestD = Integer.MAX_VALUE;
        for (int z = z0; z <= z1; z++) {
            for (int x = x0; x <= x1; x++) {
                if (!cache.has(x, z)) {
                    int d = (x - cx) * (x - cx) + (z - cz) * (z - cz);
                    if (d < bestD) {
                        bestD = d;
                        bestX = x;
                        bestZ = z;
                    }
                }
            }
        }
        return MapCache.key(bestX, bestZ);
    }

    private long optimizeWaypointIntoUnrecorded(ProjectMap.ChunkLookup cache,
                                                int mustCoverCx, int mustCoverCz, int effR) {
        int lineReach = computeLineReach(effR);
        int minCandX = clampInt(mustCoverCx - lineReach, flyMinCx, flyMaxCx);
        int maxCandX = clampInt(mustCoverCx + lineReach, flyMinCx, flyMaxCx);
        int minCandZ = clampInt(mustCoverCz - lineReach, flyMinCz, flyMaxCz);
        int maxCandZ = clampInt(mustCoverCz + lineReach, flyMinCz, flyMaxCz);

        int bestX = clampInt(mustCoverCx, flyMinCx, flyMaxCx);
        int bestZ = clampInt(mustCoverCz, flyMinCz, flyMaxCz);
        int bestScore = Integer.MIN_VALUE;
        int bestDistSq = -1;

        for (int candX = minCandX; ; candX = (candX == maxCandX ? maxCandX + 1 : Math.min(maxCandX, candX + 2))) {
            if (candX > maxCandX) {
                break;
            }
            if (overlapChunks > 0 && Math.abs(candX - mustCoverCx) > lineReach) {
                continue;
            }
            for (int candZ = minCandZ; ; candZ = (candZ == maxCandZ ? maxCandZ + 1 : Math.min(maxCandZ, candZ + 2))) {
                if (candZ > maxCandZ) {
                    break;
                }
                if (overlapChunks > 0 && Math.abs(candZ - mustCoverCz) > lineReach) {
                    continue;
                }
                if (!isInServerOctagon(mustCoverCx - candX, mustCoverCz - candZ, effR)) {
                    continue;
                }
                int score = scoreWaypoint(cache, candX, candZ, effR);
                int distSq = (candX - mustCoverCx) * (candX - mustCoverCx)
                        + (candZ - mustCoverCz) * (candZ - mustCoverCz);
                if (score > bestScore || (score == bestScore && distSq > bestDistSq)) {
                    bestScore = score;
                    bestDistSq = distSq;
                    bestX = candX;
                    bestZ = candZ;
                }
            }
        }
        return MapCache.key(bestX, bestZ);
    }

    private int scoreWaypoint(ProjectMap.ChunkLookup cache, int cx, int cz, int effR) {
        int r = effR + 1;
        int missingInside = 0;
        int recordedInside = 0;
        for (int dz = -r; dz <= r; dz++) {
            int z = cz + dz;
            for (int dx = -r; dx <= r; dx++) {
                if (!isInServerOctagon(dx, dz, effR)) {
                    continue;
                }
                int x = cx + dx;
                if (cache.has(x, z)) {
                    recordedInside++;
                } else if (x >= effMinCx && x <= effMaxCx && z >= effMinCz && z <= effMaxCz) {
                    missingInside++;
                }
            }
        }
        return missingInside * 4 - recordedInside;
    }

    private int countRecordedInOctagon(ProjectMap.ChunkLookup cache, int cx, int cz, int effR) {
        int r = effR + 1;
        int recorded = 0;
        for (int dz = -r; dz <= r; dz++) {
            int z = cz + dz;
            for (int dx = -r; dx <= r; dx++) {
                if (!isInServerOctagon(dx, dz, effR)) {
                    continue;
                }
                if (cache.has(cx + dx, z)) {
                    recorded++;
                }
            }
        }
        return recorded;
    }

    private long optimizeGapWaypoint(ProjectMap.ChunkLookup cache,
                                     int mustCoverCx, int mustCoverCz, int effR) {
        int safeR = Math.max(1, effR - Math.max(1, overlapChunks) - 1);
        int searchR = Math.max(0, safeR - 1);
        int bestX = clampInt(mustCoverCx, effMinCx, effMaxCx);
        int bestZ = clampInt(mustCoverCz, effMinCz, effMaxCz);
        if (searchR <= 0) {
            return MapCache.key(bestX, bestZ);
        }

        int minCandX = clampInt(mustCoverCx - searchR, effMinCx, effMaxCx);
        int maxCandX = clampInt(mustCoverCx + searchR, effMinCx, effMaxCx);
        int minCandZ = clampInt(mustCoverCz - searchR, effMinCz, effMaxCz);
        int maxCandZ = clampInt(mustCoverCz + searchR, effMinCz, effMaxCz);
        int step = searchR <= 4 ? 1 : 2;

        int bestAdjScore = Integer.MIN_VALUE;
        int bestDistSq = Integer.MAX_VALUE;
        for (int candX = minCandX; ; candX = (candX == maxCandX ? maxCandX + 1 : Math.min(maxCandX, candX + step))) {
            if (candX > maxCandX) {
                break;
            }
            for (int candZ = minCandZ; ; candZ = (candZ == maxCandZ ? maxCandZ + 1 : Math.min(maxCandZ, candZ + step))) {
                if (candZ > maxCandZ) {
                    break;
                }
                if (!isInServerOctagon(mustCoverCx - candX, mustCoverCz - candZ, safeR)) {
                    continue;
                }
                int score = scoreWaypoint(cache, candX, candZ, safeR);
                int manhattan = Math.abs(candX - mustCoverCx) + Math.abs(candZ - mustCoverCz);
                int adjScore = score * 2 - manhattan;
                int distSq = (candX - mustCoverCx) * (candX - mustCoverCx)
                        + (candZ - mustCoverCz) * (candZ - mustCoverCz);
                if (adjScore > bestAdjScore || (adjScore == bestAdjScore && distSq < bestDistSq)) {
                    bestAdjScore = adjScore;
                    bestDistSq = distSq;
                    bestX = candX;
                    bestZ = candZ;
                }
            }
        }
        return MapCache.key(bestX, bestZ);
    }

    private void fillGapTarget(ProjectMap.ChunkLookup cache, WorldBorder wb,
                               int effR, int pcx, int pcz, int targetY) {
        if (!hasValidBounds || effMinCx > effMaxCx || effMinCz > effMaxCz) {
            return;
        }
        int safeR = Math.max(1, effR - Math.max(1, overlapChunks) - 1);
        List<Long> plannedCenters = new ArrayList<>(MAX_GAPS_QUEUE);
        int curCx = clampInt(pcx, effMinCx, effMaxCx);
        int curCz = clampInt(pcz, effMinCz, effMaxCz);
        long deadlineNs = System.nanoTime() + GAPS_BUILD_BUDGET_NS;

        LongPredicate skipPred = key -> {
            if (temporarilySkippedGaps.contains(key)) {
                return true;
            }
            if (plannedCenters.isEmpty()) {
                return false;
            }
            int kx = MapCache.keyX(key);
            int kz = MapCache.keyZ(key);
            for (int i = 0; i < plannedCenters.size(); i++) {
                long pc = plannedCenters.get(i);
                int wx = MapCache.keyX(pc);
                int wz = MapCache.keyZ(pc);
                if (isInServerOctagon(kx - wx, kz - wz, safeR)) {
                    return true;
                }
            }
            return false;
        };

        for (int i = 0; i < MAX_GAPS_QUEUE; i++) {
            if (i > 0 && System.nanoTime() > deadlineNs) {
                break;
            }
            long missing = ProjectMap.findNearestMissingInBounds(
                    lastDim, effMinCx, effMaxCx, effMinCz, effMaxCz, curCx, curCz, skipPred);
            if (missing == Long.MIN_VALUE) {
                break;
            }
            int mx = MapCache.keyX(missing);
            int mz = MapCache.keyZ(missing);
            int wx;
            int wz;
            if (i == 0 && mx == lastGapAnchorCx && mz == lastGapAnchorCz && sameGapAttempts >= 1) {
                wx = clampInt(mx, effMinCx, effMaxCx);
                wz = clampInt(mz, effMinCz, effMaxCz);
            } else {
                long opt = optimizeGapWaypoint(cache, mx, mz, effR);
                wx = MapCache.keyX(opt);
                wz = MapCache.keyZ(opt);
            }
            addClampedGapWaypoint(wb, wx, wz, missing, targetY);
            plannedCenters.add(MapCache.key(wx, wz));
            curCx = wx;
            curCz = wz;
        }
    }

    private void addClampedGapWaypoint(WorldBorder wb, int cx, int cz, long anchorKey, int targetY) {
        int bx = (int) Math.round(clampXToBorder(wb, cx * 16.0 + 8.0, BORDER_MARGIN));
        int bz = (int) Math.round(clampZToBorder(wb, cz * 16.0 + 8.0, BORDER_MARGIN));
        BlockPos wp = new BlockPos(bx, targetY, bz);
        if (!queue.isEmpty()) {
            BlockPos prev = queue.get(queue.size() - 1);
            if (prev.getX() == wp.getX() && prev.getZ() == wp.getZ()) {
                return;
            }
        }
        queue.add(wp);
        queueGapAnchors.add(anchorKey);
    }

    private void addClampedChunkWaypoint(WorldBorder wb, int cx, int cz, int targetY) {
        int bx = (int) Math.round(clampXToBorder(wb, cx * 16.0 + 8.0, BORDER_MARGIN));
        int bz = (int) Math.round(clampZToBorder(wb, cz * 16.0 + 8.0, BORDER_MARGIN));
        BlockPos wp = new BlockPos(bx, targetY, bz);
        if (!queue.isEmpty()) {
            BlockPos prev = queue.get(queue.size() - 1);
            if (prev.getX() == wp.getX() && prev.getZ() == wp.getZ()) {
                return;
            }
        }
        queue.add(wp);
        queueGapAnchors.add(Long.MIN_VALUE);
    }

    private boolean hasMissingInColumn(ProjectMap.ChunkLookup cache, int cx, int z0, int z1) {
        int need = Math.max(1, Math.min(MIN_MISSING_PER_LINE, z1 - z0 + 1));
        int missing = 0;
        for (int cz = z0; cz <= z1; cz++) {
            if (!cache.has(cx, cz)) {
                if (++missing >= need) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean hasMissingInRow(ProjectMap.ChunkLookup cache, int cz, int x0, int x1) {
        int need = Math.max(1, Math.min(MIN_MISSING_PER_LINE, x1 - x0 + 1));
        int missing = 0;
        for (int cx = x0; cx <= x1; cx++) {
            if (!cache.has(cx, cz)) {
                if (++missing >= need) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean isWaypointSwathCovered(ProjectMap.ChunkLookup cache, int cx, int cz, int effR) {
        int r = computeLineReach(effR);
        for (int dz = -r; dz <= r; dz++) {
            int z = cz + dz;
            if (z < effMinCz || z > effMaxCz) {
                continue;
            }
            for (int dx = -r; dx <= r; dx++) {
                int x = cx + dx;
                if (x < effMinCx || x > effMaxCx) {
                    continue;
                }
                if (!isInServerOctagon(dx, dz, effR)) {
                    continue;
                }
                if (!cache.has(x, z)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static Path progressFile() {
        if (!ProjectMap.isOpen()) {
            return null;
        }
        String proj = ProjectMap.name();
        if (proj == null || proj.isEmpty()) {
            return null;
        }
        return FabricLoader.getInstance().getGameDir()
                .resolve("chunkvault").resolve(proj).resolve("chunkvault_route.properties");
    }

    private static String dimKey(String dim) {
        return dim.replace(':', '_').replace('/', '_');
    }

    private void syncProjectCache() {
        String proj = ProjectMap.isOpen() && ProjectMap.name() != null ? ProjectMap.name() : "";
        if (!proj.equals(lastSavedProject)) {
            savedSnakes.clear();
            lastSavedProject = proj;
            lastPersistedLane = -1;
            lastPersistedExhausted = false;
        }
    }

    private int currentSnakeLaneCoord() {
        int base = snakeAlongX ? flyMinCz : flyMinCx;
        int limit = snakeAlongX ? flyMaxCz : flyMaxCx;
        long pos = (long) base + (long) snakeLaneIndex * Math.max(1, lastStride);
        return (int) Math.max(base, Math.min(limit, pos));
    }

    private void saveSnakeProgress(boolean forceDisk) {
        if (!hasValidBounds || lastDim == null || lastDim.isEmpty()) {
            return;
        }
        syncProjectCache();
        int laneCoord = currentSnakeLaneCoord();
        SavedSnake snap = new SavedSnake(
                lastMinCx, lastMaxCx, lastMinCz, lastMaxCz, snakeAlongX,
                laneCoord, snakeDir, snakeExhausted
        );
        savedSnakes.put(lastDim, snap);
        if (!forceDisk && laneCoord == lastPersistedLane && snakeExhausted == lastPersistedExhausted) {
            return;
        }
        lastPersistedLane = laneCoord;
        lastPersistedExhausted = snakeExhausted;
        Path file = progressFile();
        if (file == null) {
            return;
        }
        try {
            Properties props = new Properties();
            if (Files.isRegularFile(file)) {
                try (InputStream in = Files.newInputStream(file)) {
                    props.load(in);
                }
            }
            String pfx = "snake." + dimKey(lastDim) + ".";
            props.setProperty(pfx + "minCx", Integer.toString(snap.minCx()));
            props.setProperty(pfx + "maxCx", Integer.toString(snap.maxCx()));
            props.setProperty(pfx + "minCz", Integer.toString(snap.minCz()));
            props.setProperty(pfx + "maxCz", Integer.toString(snap.maxCz()));
            props.setProperty(pfx + "alongX", Boolean.toString(snap.alongX()));
            props.setProperty(pfx + "laneCoord", Integer.toString(snap.laneCoord()));
            props.setProperty(pfx + "dir", Integer.toString(snap.dir()));
            props.setProperty(pfx + "exhausted", Boolean.toString(snap.exhausted()));
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Path bak = file.resolveSibling(file.getFileName() + ".bak");
            try (FileOutputStream fos = new FileOutputStream(tmp.toFile())) {
                props.store(fos, "ChunkVault route progress");
                fos.flush();
                fos.getFD().sync();
            }
            if (Files.isRegularFile(file)) {
                try {
                    Files.move(file, bak, StandardCopyOption.REPLACE_EXISTING);
                } catch (Exception ignored) {
                }
            }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception ignored) {
        }
    }

    private void restoreSnakeProgress(String dim, int minCx, int maxCx, int minCz, int maxCz,
                                      int stride, boolean alongX) {
        syncProjectCache();
        SavedSnake saved = savedSnakes.get(dim);
        if (saved == null) {
            Path file = progressFile();
            if (file != null) {
                Path srcFile = Files.isRegularFile(file) ? file : file.resolveSibling(file.getFileName() + ".bak");
                if (Files.isRegularFile(srcFile)) {
                try (InputStream in = Files.newInputStream(srcFile)) {
                    Properties props = new Properties();
                    props.load(in);
                    String pfx = "snake." + dimKey(dim) + ".";
                    if (props.containsKey(pfx + "laneCoord")) {
                        saved = new SavedSnake(
                                Integer.parseInt(props.getProperty(pfx + "minCx", "0")),
                                Integer.parseInt(props.getProperty(pfx + "maxCx", "0")),
                                Integer.parseInt(props.getProperty(pfx + "minCz", "0")),
                                Integer.parseInt(props.getProperty(pfx + "maxCz", "0")),
                                Boolean.parseBoolean(props.getProperty(pfx + "alongX", "true")),
                                Integer.parseInt(props.getProperty(pfx + "laneCoord", "0")),
                                Integer.parseInt(props.getProperty(pfx + "dir", "0")),
                                Boolean.parseBoolean(props.getProperty(pfx + "exhausted", "false"))
                        );
                        savedSnakes.put(dim, saved);
                    }
                } catch (Exception ignored) {
                }
            }
                }
        }
        if (saved != null
                && saved.minCx() == minCx && saved.maxCx() == maxCx
                && saved.minCz() == minCz && saved.maxCz() == maxCz
                && saved.alongX() == alongX) {
            int base = alongX ? flyMinCz : flyMinCx;
            snakeLaneIndex = Math.max(0, (saved.laneCoord() - base) / Math.max(1, stride));
            snakeDir = saved.dir();
            snakeExhausted = saved.exhausted();
            lastPersistedLane = saved.laneCoord();
            lastPersistedExhausted = snakeExhausted;
        }
    }
}
