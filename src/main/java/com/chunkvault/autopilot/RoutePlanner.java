package com.chunkvault.autopilot;

import com.chunkvault.gui.MapCache;
import com.chunkvault.gui.ProjectMap;
import com.chunkvault.state.AreaPlan;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.border.WorldBorder;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

public final class RoutePlanner {

    public static final double BORDER_MARGIN = 8.0;
    private static final double REACH_DIST_SQ = 10.0 * 10.0;
    private static final int MAX_BUFFERED_POINTS = 160;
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
        int effR = Math.max(2, mc.options.getEffectiveRenderDistance());
        int stride = Math.max(2, effR * 2 - overlapChunks);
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
            if (activePhase != RouteMode.GAPS && isWaypointSwathCovered(cache, wp.getX() >> 4, wp.getZ() >> 4, effR)) {
                cursor++;
                continue;
            }
            if (activePhase == RouteMode.GAPS && cache.containsKey(MapCache.key(wp.getX() >> 4, wp.getZ() >> 4))) {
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

        queue.clear();
        cursor = 0;
        completed = false;
        activePhase = mode;

        int pcx = (int) Math.floor(px / 16.0);
        int pcz = (int) Math.floor(pz / 16.0);
        if (hasValidBounds && pcx >= effMinCx && pcx <= effMaxCx && pcz >= effMinCz && pcz <= effMaxCz) {
            spiralCenterCx = pcx;
            spiralCenterCz = pcz;
        } else {
            spiralCenterCx = (effMinCx + effMaxCx) / 2;
            spiralCenterCz = (effMinCz + effMaxCz) / 2;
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
        fillGapTarget(wb, pcx, pcz, targetY);
    }

    private void fillSpiral(Map<Long, MapCache.ChunkColors> cache, WorldBorder wb,
                            int effR, int stride, int targetY) {
        int halfBand = Math.max(1, effR - Math.max(1, overlapChunks));
        int budget = MAX_SCAN_STEPS_PER_BUILD;

        while (queue.size() < MAX_BUFFERED_POINTS && budget > 0) {
            if (spiralRing == 0) {
                spiralRing = 1;
                spiralSide = 0;
                if (!isWaypointSwathCovered(cache, spiralCenterCx, spiralCenterCz, effR)) {
                    addClampedChunkWaypoint(wb, spiralCenterCx, spiralCenterCz, targetY);
                }
                continue;
            }

            long dist = (long) spiralRing * stride;
            long rx0 = spiralCenterCx - dist;
            long rx1 = spiralCenterCx + dist;
            long rz0 = spiralCenterCz - dist;
            long rz1 = spiralCenterCz + dist;

            boolean outsideAll = rx0 < effMinCx - stride && rx1 > effMaxCx + stride
                    && rz0 < effMinCz - stride && rz1 > effMaxCz + stride;
            if (outsideAll) {
                spiralExhausted = true;
                return;
            }

            int x0 = (int) Math.max(effMinCx, Math.min(effMaxCx, rx0));
            int x1 = (int) Math.max(effMinCx, Math.min(effMaxCx, rx1));
            int z0 = (int) Math.max(effMinCz, Math.min(effMaxCz, rz0));
            int z1 = (int) Math.max(effMinCz, Math.min(effMaxCz, rz1));

            int side = spiralSide;
            spiralSide++;
            if (spiralSide >= 4) {
                spiralSide = 0;
                spiralRing++;
            }

            if (side == 0) {
                if (rz0 >= effMinCz - halfBand && rz0 <= effMaxCz + halfBand) {
                    int laneZ = (int) Math.max(effMinCz, Math.min(effMaxCz, rz0));
                    budget -= emitHorizontalSegment(cache, wb, x0, x1, laneZ, true, halfBand, targetY);
                }
            } else if (side == 1) {
                if (rx1 >= effMinCx - halfBand && rx1 <= effMaxCx + halfBand) {
                    int laneX = (int) Math.max(effMinCx, Math.min(effMaxCx, rx1));
                    budget -= emitVerticalSegment(cache, wb, z0, z1, laneX, true, halfBand, targetY);
                }
            } else if (side == 2) {
                if (rz1 >= effMinCz - halfBand && rz1 <= effMaxCz + halfBand) {
                    int laneZ = (int) Math.max(effMinCz, Math.min(effMaxCz, rz1));
                    budget -= emitHorizontalSegment(cache, wb, x0, x1, laneZ, false, halfBand, targetY);
                }
            } else {
                if (rx0 >= effMinCx - halfBand && rx0 <= effMaxCx + halfBand) {
                    int laneX = (int) Math.max(effMinCx, Math.min(effMaxCx, rx0));
                    budget -= emitVerticalSegment(cache, wb, z0, z1, laneX, false, halfBand, targetY);
                }
            }
        }
    }

    private void fillSnake(Map<Long, MapCache.ChunkColors> cache, WorldBorder wb,
                           int effR, int stride, int targetY) {
        int halfBand = Math.max(1, effR - Math.max(1, overlapChunks));
        int inset = Math.max(0, Math.min(halfBand, (snakeAlongX ? (effMaxCz - effMinCz) : (effMaxCx - effMinCx)) / 2));
        int budget = MAX_SCAN_STEPS_PER_BUILD;

        while (queue.size() < MAX_BUFFERED_POINTS && budget > 0) {
            if (snakeAlongX) {
                long lanePos = (long) effMinCz + inset + (long) snakeLaneIndex * stride;
                if (lanePos > effMaxCz) {
                    if (snakeLaneIndex > 0 && lanePos - stride < effMaxCz - halfBand) {
                        lanePos = effMaxCz;
                        snakeExhausted = true;
                    } else {
                        snakeExhausted = true;
                        return;
                    }
                }
                boolean forward = (snakeLaneIndex & 1) == 0;
                snakeLaneIndex++;
                budget -= emitHorizontalSegment(cache, wb, effMinCx, effMaxCx, (int) lanePos, forward, halfBand, targetY);
                if (snakeExhausted) {
                    return;
                }
            } else {
                long lanePos = (long) effMinCx + inset + (long) snakeLaneIndex * stride;
                if (lanePos > effMaxCx) {
                    if (snakeLaneIndex > 0 && lanePos - stride < effMaxCx - halfBand) {
                        lanePos = effMaxCx;
                        snakeExhausted = true;
                    } else {
                        snakeExhausted = true;
                        return;
                    }
                }
                boolean forward = (snakeLaneIndex & 1) == 0;
                snakeLaneIndex++;
                budget -= emitVerticalSegment(cache, wb, effMinCz, effMaxCz, (int) lanePos, forward, halfBand, targetY);
                if (snakeExhausted) {
                    return;
                }
            }
        }
    }

    private int emitHorizontalSegment(Map<Long, MapCache.ChunkColors> cache, WorldBorder wb,
                                      int x0, int x1, int laneZ, boolean leftToRight,
                                      int halfBand, int targetY) {
        int bandZ0 = Math.max(effMinCz, laneZ - halfBand);
        int bandZ1 = Math.min(effMaxCz, laneZ + halfBand);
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
        while (true) {
            addClampedChunkWaypoint(wb, pos, laneZ, targetY);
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
                                    int halfBand, int targetY) {
        int bandX0 = Math.max(effMinCx, laneX - halfBand);
        int bandX1 = Math.min(effMaxCx, laneX + halfBand);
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
        while (true) {
            addClampedChunkWaypoint(wb, laneX, pos, targetY);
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

    private void fillGapTarget(WorldBorder wb, int pcx, int pcz, int targetY) {
        AreaPlan.Progress prog = AreaPlan.computeProgress(pcx, pcz);
        if (!prog.hasMissing() || prog.remaining() <= 0) {
            return;
        }
        int cx = Math.max(effMinCx, Math.min(effMaxCx, prog.nearestCx()));
        int cz = Math.max(effMinCz, Math.min(effMaxCz, prog.nearestCz()));
        addClampedChunkWaypoint(wb, cx, cz, targetY);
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
        int r = Math.max(1, effR - Math.max(1, overlapChunks));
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
