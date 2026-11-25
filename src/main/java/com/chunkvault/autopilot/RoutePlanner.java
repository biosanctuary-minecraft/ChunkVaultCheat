package com.chunkvault.autopilot;

import com.chunkvault.gui.MapCache;
import com.chunkvault.gui.ProjectMap;
import com.chunkvault.state.AreaPlan;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.EmptyLevelChunk;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

public final class RoutePlanner {

    public static final double BORDER_MARGIN = 8.0;
    private static final double REACH_DIST_SQ = 10.0 * 10.0;
    private static final int MAX_BUFFERED_POINTS = 64;
    private static final int SEGMENT_STEP_CHUNKS = 8;
    private static final int MAX_SCAN_STEPS_PER_BUILD = 24000;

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
    private int peakMeasuredR;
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

    private boolean completed;
    private int lastTargetY = 300;
    private final List<BlockPos> queue = new ArrayList<>();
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

    public synchronized void reset() {
        queue.clear();
        cursor = 0;
        completed = false;
        hasValidBounds = false;
        spiralRing = 0;
        spiralSide = 0;
        spiralExhausted = false;
        snakeLaneIndex = 0;
        snakeExhausted = false;
        lastMode = null;
        lastEffR = 0;
        peakMeasuredR = 0;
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

    private int computeReach(int effR) {
        return Math.max(1, effR - overlapChunks);
    }

    private static boolean isChunkLoaded(ClientLevel level, int cx, int cz) {
        var chunk = level.getChunk(cx, cz);
        return chunk instanceof LevelChunk && !(chunk instanceof EmptyLevelChunk);
    }

    private static int measureLoadedRadius(ClientLevel level, int pcx, int pcz) {
        int n = 0;
        while (n < 32 && isChunkLoaded(level, pcx, pcz - n - 1)) {
            n++;
        }
        int s = 0;
        while (s < 32 && isChunkLoaded(level, pcx, pcz + s + 1)) {
            s++;
        }
        int w = 0;
        while (w < 32 && isChunkLoaded(level, pcx - w - 1, pcz)) {
            w++;
        }
        int e = 0;
        while (e < 32 && isChunkLoaded(level, pcx + e + 1, pcz)) {
            e++;
        }
        return Math.max(Math.min(n, s), Math.min(w, e));
    }

    public synchronized BlockPos currentTarget(Minecraft mc, ClientLevel level, double px, double pz, int targetY) {
        if (mc == null || level == null || !ProjectMap.isOpen() || !AreaPlan.isActive()) {
            completed = false;
            queue.clear();
            cursor = 0;
            return null;
        }
        String dim = level.dimension().identifier().toString();
        if (!dim.equals(AreaPlan.dimension())) {
            completed = false;
            queue.clear();
            cursor = 0;
            return null;
        }

        lastTargetY = targetY;
        int pcxNow = (int) Math.floor(px / 16.0);
        int pczNow = (int) Math.floor(pz / 16.0);
        if (!dim.equals(lastDim)) {
            peakMeasuredR = 0;
        }
        int measuredR = measureLoadedRadius(level, pcxNow, pczNow);
        if (measuredR > peakMeasuredR) {
            peakMeasuredR = measuredR;
        }
        int effR = Math.max(Math.max(2, mc.options.getEffectiveRenderDistance()), peakMeasuredR);
        int stride = Math.max(2, effR * 2 + 1 - overlapChunks);
        WorldBorder wb = level.getWorldBorder();

        boolean needsRebuild = lastMode != mode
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

        if (needsRebuild) {
            rebuildState(dim, effR, stride, wb, px, pz);
        }

        if (!hasValidBounds) {
            completed = true;
            queue.clear();
            cursor = 0;
            return null;
        }

        Map<Long, MapCache.ChunkColors> cache = ProjectMap.forDimension(dim);

        while (cursor < queue.size()) {
            BlockPos wp = queue.get(cursor);
            double dx = wp.getX() + 0.5 - px;
            double dz = wp.getZ() + 0.5 - pz;
            if (dx * dx + dz * dz <= REACH_DIST_SQ) {
                cursor++;
                continue;
            }
            if (isWaypointSwathCovered(cache, wp.getX() >> 4, wp.getZ() >> 4, effR)) {
                cursor++;
                continue;
            }
            return new BlockPos(wp.getX(), targetY, wp.getZ());
        }

        queue.clear();
        cursor = 0;
        refillQueue(cache, wb, effR, stride, (int) Math.floor(px / 16.0), (int) Math.floor(pz / 16.0), targetY);

        if (cursor < queue.size()) {
            completed = false;
            BlockPos wp = queue.get(cursor);
            return new BlockPos(wp.getX(), targetY, wp.getZ());
        }
        completed = true;
        return null;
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

        int reach = computeReach(effR);
        if ((long) effMaxCx - effMinCx <= (long) reach * 2L) {
            flyMinCx = (effMinCx + effMaxCx) / 2;
            flyMaxCx = flyMinCx;
        } else {
            flyMinCx = effMinCx + reach;
            flyMaxCx = effMaxCx - reach;
        }
        if ((long) effMaxCz - effMinCz <= (long) reach * 2L) {
            flyMinCz = (effMinCz + effMaxCz) / 2;
            flyMaxCz = flyMinCz;
        } else {
            flyMinCz = effMinCz + reach;
            flyMaxCz = effMaxCz - reach;
        }

        queue.clear();
        cursor = 0;
        completed = false;
        activePhase = mode;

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
    }

    private void refillQueue(Map<Long, MapCache.ChunkColors> cache, WorldBorder wb,
                             int effR, int stride, int pcx, int pcz, int targetY) {
        if (mode == RouteMode.SPIRAL && !spiralExhausted) {
            activePhase = RouteMode.SPIRAL;
            fillSpiral(cache, wb, effR, stride, targetY);
            if (!queue.isEmpty()) {
                return;
            }
            spiralExhausted = true;
        } else if (mode == RouteMode.SNAKE && !snakeExhausted) {
            activePhase = RouteMode.SNAKE;
            fillSnake(cache, wb, effR, stride, targetY);
            if (!queue.isEmpty()) {
                return;
            }
            snakeExhausted = true;
        }

        activePhase = RouteMode.GAPS;
        fillGapTarget(cache, wb, effR, pcx, pcz, targetY);
    }

    private void fillSpiral(Map<Long, MapCache.ChunkColors> cache, WorldBorder wb,
                            int effR, int stride, int targetY) {
        int reach = computeReach(effR);
        int budget = MAX_SCAN_STEPS_PER_BUILD;

        while (queue.size() < MAX_BUFFERED_POINTS && budget > 0) {
            if (spiralRing == 0) {
                spiralRing = 1;
                spiralSide = 0;
                if (!isWaypointSwathCovered(cache, spiralCenterCx, spiralCenterCz, effR)) {
                    long anchor = findFirstMissingNear(cache, spiralCenterCx, spiralCenterCz, reach);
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

            int scanX0 = Math.max(effMinCx, x0 - reach);
            int scanX1 = Math.min(effMaxCx, x1 + reach);
            int scanZ0 = Math.max(effMinCz, z0 - reach);
            int scanZ1 = Math.min(effMaxCz, z1 + reach);

            int side = spiralSide;
            spiralSide++;
            if (spiralSide >= 4) {
                spiralSide = 0;
                spiralRing++;
            }

            int beforeSize = queue.size();
            if (side == 0) {
                if (needTop) {
                    int laneZ = (int) Math.max(flyMinCz, Math.min(flyMaxCz, rz0));
                    budget -= emitHorizontalSegment(cache, wb, scanX0, scanX1, laneZ, true, -1, effR, reach, targetY);
                }
            } else if (side == 1) {
                if (needRight) {
                    int laneX = (int) Math.max(flyMinCx, Math.min(flyMaxCx, rx1));
                    budget -= emitVerticalSegment(cache, wb, scanZ0, scanZ1, laneX, true, 1, effR, reach, targetY);
                }
            } else if (side == 2) {
                if (needBottom) {
                    int laneZ = (int) Math.max(flyMinCz, Math.min(flyMaxCz, rz1));
                    budget -= emitHorizontalSegment(cache, wb, scanX0, scanX1, laneZ, false, 1, effR, reach, targetY);
                }
            } else {
                if (needLeft) {
                    int laneX = (int) Math.max(flyMinCx, Math.min(flyMaxCx, rx0));
                    budget -= emitVerticalSegment(cache, wb, scanZ0, scanZ1, laneX, false, -1, effR, reach, targetY);
                }
            }
            if (beforeSize == 0 && !queue.isEmpty()) {
                return;
            }
        }
    }

    private void fillSnake(Map<Long, MapCache.ChunkColors> cache, WorldBorder wb,
                           int effR, int stride, int targetY) {
        int reach = computeReach(effR);
        int budget = MAX_SCAN_STEPS_PER_BUILD;

        while (queue.size() < MAX_BUFFERED_POINTS && budget > 0) {
            int beforeSize = queue.size();
            if (snakeAlongX) {
                long lanePos = (long) flyMinCz + (long) snakeLaneIndex * stride;
                if (lanePos > flyMaxCz) {
                    if (snakeLaneIndex > 0 && lanePos - stride < flyMaxCz) {
                        lanePos = flyMaxCz;
                        snakeExhausted = true;
                    } else {
                        snakeExhausted = true;
                        return;
                    }
                }
                boolean forward = (snakeLaneIndex & 1) == 0;
                snakeLaneIndex++;
                budget -= emitHorizontalSegment(cache, wb, effMinCx, effMaxCx, (int) lanePos, forward, 1, effR, reach, targetY);
                if (snakeExhausted || (beforeSize == 0 && !queue.isEmpty())) {
                    return;
                }
            } else {
                long lanePos = (long) flyMinCx + (long) snakeLaneIndex * stride;
                if (lanePos > flyMaxCx) {
                    if (snakeLaneIndex > 0 && lanePos - stride < flyMaxCx) {
                        lanePos = flyMaxCx;
                        snakeExhausted = true;
                    } else {
                        snakeExhausted = true;
                        return;
                    }
                }
                boolean forward = (snakeLaneIndex & 1) == 0;
                snakeLaneIndex++;
                budget -= emitVerticalSegment(cache, wb, effMinCz, effMaxCz, (int) lanePos, forward, 1, effR, reach, targetY);
                if (snakeExhausted || (beforeSize == 0 && !queue.isEmpty())) {
                    return;
                }
            }
        }
    }

    private int emitHorizontalSegment(Map<Long, MapCache.ChunkColors> cache, WorldBorder wb,
                                      int x0, int x1, int laneZ, boolean leftToRight,
                                      int outwardDir, int effR, int reach, int targetY) {
        int clampedLaneZ = clampInt(laneZ, flyMinCz, flyMaxCz);
        int bandZ0 = Math.max(effMinCz, clampedLaneZ - reach);
        int bandZ1 = Math.min(effMaxCz, clampedLaneZ + reach);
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

        int start = leftToRight ? firstMissing : lastMissing;
        int end = leftToRight ? lastMissing : firstMissing;
        int dir = end >= start ? 1 : -1;
        int pos = start;
        int emitted = 0;
        int emptyRun = 0;
        while (true) {
            int frontierZ = findFrontierZ(cache, pos, bandZ0, bandZ1, outwardDir);
            if (frontierZ != Integer.MIN_VALUE) {
                emptyRun = 0;
                int targetLaneZ = clampInt(frontierZ + outwardDir * reach, flyMinCz, flyMaxCz);
                long opt = optimizeWaypointIntoUnrecorded(cache, pos, frontierZ, effR);
                int optX = MapCache.keyX(opt);
                int optZ = (int) opt;
                int shiftedX = clampInt(pos, flyMinCx, flyMaxCx);
                if (Math.abs(targetLaneZ - frontierZ) <= reach && Math.abs(shiftedX - pos) <= reach) {
                    int optScore = countMissingInSwath(cache, optX, optZ, effR);
                    int shiftScore = countMissingInSwath(cache, shiftedX, targetLaneZ, effR);
                    if (shiftScore >= optScore) {
                        optX = shiftedX;
                        optZ = targetLaneZ;
                    }
                }
                if (!isWaypointSwathCovered(cache, optX, optZ, effR)) {
                    addClampedChunkWaypoint(wb, optX, optZ, targetY);
                    emitted++;
                }
            } else if (emitted > 0) {
                emptyRun++;
                if (emptyRun >= 4) {
                    break;
                }
            }
            if (pos == end || queue.size() >= MAX_BUFFERED_POINTS) {
                break;
            }
            int next = pos + dir * SEGMENT_STEP_CHUNKS;
            if ((dir > 0 && next >= end) || (dir < 0 && next <= end)) {
                pos = end;
            } else {
                pos = next;
            }
        }
        return steps;
    }

    private int emitVerticalSegment(Map<Long, MapCache.ChunkColors> cache, WorldBorder wb,
                                    int z0, int z1, int laneX, boolean topToBottom,
                                    int outwardDir, int effR, int reach, int targetY) {
        int clampedLaneX = clampInt(laneX, flyMinCx, flyMaxCx);
        int bandX0 = Math.max(effMinCx, clampedLaneX - reach);
        int bandX1 = Math.min(effMaxCx, clampedLaneX + reach);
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

        int start = topToBottom ? firstMissing : lastMissing;
        int end = topToBottom ? lastMissing : firstMissing;
        int dir = end >= start ? 1 : -1;
        int pos = start;
        int emitted = 0;
        int emptyRun = 0;
        while (true) {
            int frontierX = findFrontierX(cache, pos, bandX0, bandX1, outwardDir);
            if (frontierX != Integer.MIN_VALUE) {
                emptyRun = 0;
                int targetLaneX = clampInt(frontierX + outwardDir * reach, flyMinCx, flyMaxCx);
                long opt = optimizeWaypointIntoUnrecorded(cache, frontierX, pos, effR);
                int optX = MapCache.keyX(opt);
                int optZ = (int) opt;
                int shiftedZ = clampInt(pos, flyMinCz, flyMaxCz);
                if (Math.abs(targetLaneX - frontierX) <= reach && Math.abs(shiftedZ - pos) <= reach) {
                    int optScore = countMissingInSwath(cache, optX, optZ, effR);
                    int shiftScore = countMissingInSwath(cache, targetLaneX, shiftedZ, effR);
                    if (shiftScore >= optScore) {
                        optX = targetLaneX;
                        optZ = shiftedZ;
                    }
                }
                if (!isWaypointSwathCovered(cache, optX, optZ, effR)) {
                    addClampedChunkWaypoint(wb, optX, optZ, targetY);
                    emitted++;
                }
            } else if (emitted > 0) {
                emptyRun++;
                if (emptyRun >= 4) {
                    break;
                }
            }
            if (pos == end || queue.size() >= MAX_BUFFERED_POINTS) {
                break;
            }
            int next = pos + dir * SEGMENT_STEP_CHUNKS;
            if ((dir > 0 && next >= end) || (dir < 0 && next <= end)) {
                pos = end;
            } else {
                pos = next;
            }
        }
        return steps;
    }

    private int findFrontierZ(Map<Long, MapCache.ChunkColors> cache, int cx, int z0, int z1, int outwardDir) {
        if (outwardDir >= 0) {
            for (int cz = z0; cz <= z1; cz++) {
                if (!cache.containsKey(MapCache.key(cx, cz))) {
                    return cz;
                }
            }
        } else {
            for (int cz = z1; cz >= z0; cz--) {
                if (!cache.containsKey(MapCache.key(cx, cz))) {
                    return cz;
                }
            }
        }
        return Integer.MIN_VALUE;
    }

    private int findFrontierX(Map<Long, MapCache.ChunkColors> cache, int cz, int x0, int x1, int outwardDir) {
        if (outwardDir >= 0) {
            for (int cx = x0; cx <= x1; cx++) {
                if (!cache.containsKey(MapCache.key(cx, cz))) {
                    return cx;
                }
            }
        } else {
            for (int cx = x1; cx >= x0; cx--) {
                if (!cache.containsKey(MapCache.key(cx, cz))) {
                    return cx;
                }
            }
        }
        return Integer.MIN_VALUE;
    }

    private long findFirstMissingNear(Map<Long, MapCache.ChunkColors> cache, int cx, int cz, int r) {
        int x0 = Math.max(effMinCx, cx - r);
        int x1 = Math.min(effMaxCx, cx + r);
        int z0 = Math.max(effMinCz, cz - r);
        int z1 = Math.min(effMaxCz, cz + r);
        int bestX = cx;
        int bestZ = cz;
        int bestD = Integer.MAX_VALUE;
        for (int z = z0; z <= z1; z++) {
            for (int x = x0; x <= x1; x++) {
                if (!cache.containsKey(MapCache.key(x, z))) {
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

    private long optimizeWaypointIntoUnrecorded(Map<Long, MapCache.ChunkColors> cache,
                                                int mustCoverCx, int mustCoverCz, int effR) {
        int reach = computeReach(effR);
        int minCandX = clampInt(mustCoverCx - reach, flyMinCx, flyMaxCx);
        int maxCandX = clampInt(mustCoverCx + reach, flyMinCx, flyMaxCx);
        int minCandZ = clampInt(mustCoverCz - reach, flyMinCz, flyMaxCz);
        int maxCandZ = clampInt(mustCoverCz + reach, flyMinCz, flyMaxCz);

        int bestX = clampInt(mustCoverCx, flyMinCx, flyMaxCx);
        int bestZ = clampInt(mustCoverCz, flyMinCz, flyMaxCz);
        int bestScore = countMissingInSwath(cache, bestX, bestZ, effR);
        int bestDistSq = (bestX - mustCoverCx) * (bestX - mustCoverCx)
                + (bestZ - mustCoverCz) * (bestZ - mustCoverCz);

        for (int candX = minCandX; ; candX = (candX == maxCandX ? maxCandX + 1 : Math.min(maxCandX, candX + 2))) {
            if (candX > maxCandX) {
                break;
            }
            if (Math.abs(candX - mustCoverCx) > reach) {
                continue;
            }
            for (int candZ = minCandZ; ; candZ = (candZ == maxCandZ ? maxCandZ + 1 : Math.min(maxCandZ, candZ + 2))) {
                if (candZ > maxCandZ) {
                    break;
                }
                if (Math.abs(candZ - mustCoverCz) > reach) {
                    continue;
                }
                int score = countMissingInSwath(cache, candX, candZ, effR);
                int distSq = (candX - mustCoverCx) * (candX - mustCoverCx)
                        + (candZ - mustCoverCz) * (candZ - mustCoverCz);
                if (score > bestScore || (score == bestScore && distSq < bestDistSq)) {
                    bestScore = score;
                    bestDistSq = distSq;
                    bestX = candX;
                    bestZ = candZ;
                }
            }
        }
        return MapCache.key(bestX, bestZ);
    }

    private int countMissingInSwath(Map<Long, MapCache.ChunkColors> cache, int cx, int cz, int effR) {
        int x0 = Math.max(effMinCx, cx - effR);
        int x1 = Math.min(effMaxCx, cx + effR);
        int z0 = Math.max(effMinCz, cz - effR);
        int z1 = Math.min(effMaxCz, cz + effR);
        int step = effR > 10 ? 2 : 1;
        int missing = 0;
        for (int z = z0; z <= z1; z += step) {
            for (int x = x0; x <= x1; x += step) {
                if (!cache.containsKey(MapCache.key(x, z))) {
                    missing++;
                }
            }
        }
        return missing;
    }

    private void fillGapTarget(Map<Long, MapCache.ChunkColors> cache, WorldBorder wb,
                               int effR, int pcx, int pcz, int targetY) {
        AreaPlan.Progress prog = AreaPlan.computeProgress(pcx, pcz);
        if (!prog.hasMissing() || prog.remaining() <= 0) {
            return;
        }
        long opt = optimizeWaypointIntoUnrecorded(cache, prog.nearestCx(), prog.nearestCz(), effR);
        addClampedChunkWaypoint(wb, MapCache.keyX(opt), (int) opt, targetY);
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
    }

    private boolean hasMissingInColumn(Map<Long, MapCache.ChunkColors> cache, int cx, int z0, int z1) {
        for (int cz = z0; cz <= z1; cz++) {
            if (!cache.containsKey(MapCache.key(cx, cz))) {
                return true;
            }
        }
        return false;
    }

    private boolean hasMissingInRow(Map<Long, MapCache.ChunkColors> cache, int cz, int x0, int x1) {
        for (int cx = x0; cx <= x1; cx++) {
            if (!cache.containsKey(MapCache.key(cx, cz))) {
                return true;
            }
        }
        return false;
    }

    private boolean isWaypointSwathCovered(Map<Long, MapCache.ChunkColors> cache, int cx, int cz, int effR) {
        int r = computeReach(effR);
        int x0 = Math.max(effMinCx, cx - r);
        int x1 = Math.min(effMaxCx, cx + r);
        int z0 = Math.max(effMinCz, cz - r);
        int z1 = Math.min(effMaxCz, cz + r);
        for (int z = z0; z <= z1; z++) {
            for (int x = x0; x <= x1; x++) {
                if (!cache.containsKey(MapCache.key(x, z))) {
                    return false;
                }
            }
        }
        return true;
    }
}
