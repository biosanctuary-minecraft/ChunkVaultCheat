package com.chunkvault.gui;

import com.chunkvault.Lang;
import com.chunkvault.autopilot.BaseFinder;
import com.chunkvault.save.ChunkChangeLog;
import com.chunkvault.save.ContainerDatabase;
import com.chunkvault.save.SimpleRegionFile;
import com.chunkvault.state.AreaPlan;
import com.chunkvault.state.BaseAreaStore;
import com.chunkvault.state.PlayerPlacementTracker;
import com.chunkvault.state.RecordingState;
import com.chunkvault.state.WaypointStore;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.IntConsumer;
import java.util.function.LongPredicate;
import java.util.stream.Stream;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.InflaterInputStream;

public final class ProjectMap {

    private static final int MAGIC_LEGACY_CVM = 0x43564D31;
    private static final int MAGIC_INDEX_V2 = 0x43564932;
    private static final int MAGIC_REGION_V2 = 0x43565232;

    private static final int MAX_CACHED_REGIONS_PER_DIM = 256;
    private static final int EVICT_TARGET_REGIONS = 192;
    private static final int DIRTY_FLUSH_THRESHOLD = 48;
    private static final int MAX_DIRTY_CHUNKS_QUEUE = 4096;
    private static final int MIGRATION_SHARDS = 64;
    private static final int DIRECT_MIGRATION_LIMIT = 65536;

    private static final Object[] REGION_IO_LOCKS = new Object[64];

    static {
        for (int i = 0; i < REGION_IO_LOCKS.length; i++) {
            REGION_IO_LOCKS[i] = new Object();
        }
    }

    static final class RegionPresence {
        volatile long m0;
        volatile long m1;
        volatile long m2;
        volatile long m3;
        volatile int count;

        boolean has(int idx) {
            return switch (idx >>> 6) {
                case 0 -> (m0 & (1L << idx)) != 0L;
                case 1 -> (m1 & (1L << idx)) != 0L;
                case 2 -> (m2 & (1L << idx)) != 0L;
                default -> (m3 & (1L << idx)) != 0L;
            };
        }

        synchronized boolean set(int idx) {
            long bit = 1L << idx;
            switch (idx >>> 6) {
                case 0 -> {
                    if ((m0 & bit) != 0L) return false;
                    m0 |= bit;
                }
                case 1 -> {
                    if ((m1 & bit) != 0L) return false;
                    m1 |= bit;
                }
                case 2 -> {
                    if ((m2 & bit) != 0L) return false;
                    m2 |= bit;
                }
                default -> {
                    if ((m3 & bit) != 0L) return false;
                    m3 |= bit;
                }
            }
            count++;
            return true;
        }

        synchronized boolean clear(int idx) {
            long bit = 1L << idx;
            switch (idx >>> 6) {
                case 0 -> {
                    if ((m0 & bit) == 0L) return false;
                    m0 &= ~bit;
                }
                case 1 -> {
                    if ((m1 & bit) == 0L) return false;
                    m1 &= ~bit;
                }
                case 2 -> {
                    if ((m2 & bit) == 0L) return false;
                    m2 &= ~bit;
                }
                default -> {
                    if ((m3 & bit) == 0L) return false;
                    m3 &= ~bit;
                }
            }
            count--;
            return true;
        }

        synchronized int setMasks(long b0, long b1, long b2, long b3) {
            int prev = count;
            m0 = b0;
            m1 = b1;
            m2 = b2;
            m3 = b3;
            count = Long.bitCount(b0) + Long.bitCount(b1) + Long.bitCount(b2) + Long.bitCount(b3);
            return count - prev;
        }

        int countInRect(int lx0, int lx1, int lz0, int lz1) {
            if (lx0 <= 0 && lx1 >= 15 && lz0 <= 0 && lz1 >= 15) {
                return count;
            }
            int xWidth = lx1 - lx0 + 1;
            long rowBits = ((1L << xWidth) - 1L) << lx0;
            int total = 0;
            long w0 = m0;
            long w1 = m1;
            long w2 = m2;
            long w3 = m3;
            for (int lz = lz0; lz <= lz1; lz++) {
                int shift = (lz & 3) << 4;
                long word = switch (lz >>> 2) {
                    case 0 -> w0;
                    case 1 -> w1;
                    case 2 -> w2;
                    default -> w3;
                };
                total += Long.bitCount((word >>> shift) & rowBits);
            }
            return total;
        }
    }

    public static final class RegionTile {
        final int rx;
        final int rz;
        final AtomicReferenceArray<int[]> chunks = new AtomicReferenceArray<>(256);
        volatile boolean diskLoaded;
        volatile boolean dirty;
        final AtomicInteger dirtyVersion = new AtomicInteger();
        volatile long lastAccessMs;

        RegionTile(int rx, int rz, boolean diskLoaded) {
            this.rx = rx;
            this.rz = rz;
            this.diskLoaded = diskLoaded;
            this.lastAccessMs = System.currentTimeMillis();
        }

        public int[] getChunk(int lx, int lz) {
            return chunks.get(((lz & 15) << 4) | (lx & 15));
        }

        public boolean isDiskLoaded() {
            return diskLoaded;
        }
    }

    private static final class DimensionStore {
        final String dimensionId;
        final Path dimDir;
        final ConcurrentHashMap<Long, RegionPresence> presence = new ConcurrentHashMap<>();
        final AtomicInteger totalChunks = new AtomicInteger();
        final ConcurrentHashMap<Long, RegionTile> loadedRegions = new ConcurrentHashMap<>();
        final Set<Long> dirtyRegionKeys = ConcurrentHashMap.newKeySet();
        final Set<Long> inFlightLoads = ConcurrentHashMap.newKeySet();
        final Set<Long> textureDirtyChunks = ConcurrentHashMap.newKeySet();
        final Set<Long> textureDirtyRegions = ConcurrentHashMap.newKeySet();
        volatile boolean indexDirty;
        volatile long lastEvictMs;

        DimensionStore(String dimensionId, Path dimDir) {
            this.dimensionId = dimensionId;
            this.dimDir = dimDir;
        }

        Path regionFile(int rx, int rz) {
            return dimDir.resolve("r." + rx + "." + rz + ".cvr");
        }

        Path indexFile() {
            return dimDir.resolve("index.cvi");
        }
    }

    private static final class ProjectInstance {
        final String name;
        final Path projectDir;
        final Path mapDir;
        final Path v2Dir;
        final int sessionId;
        final ConcurrentHashMap<String, DimensionStore> dimensions = new ConcurrentHashMap<>();
        final AtomicBoolean saveInProgress = new AtomicBoolean(false);
        volatile boolean loading;
        volatile boolean closed;
        volatile String loadingStageKey = "";
        volatile int loadingPercent = -1;

        ProjectInstance(String name, Path projectDir, int sessionId) {
            this.name = name;
            this.projectDir = projectDir;
            this.mapDir = projectDir.resolve("chunkvault_map");
            this.v2Dir = mapDir.resolve("v2");
            this.sessionId = sessionId;
        }

        DimensionStore storeFor(String dimensionId) {
            return dimensions.computeIfAbsent(dimensionId,
                    dim -> new DimensionStore(dim, v2Dir.resolve(dimFolderName(dim))));
        }

        boolean hasDirtyData() {
            for (DimensionStore store : dimensions.values()) {
                if (store.indexDirty || !store.dirtyRegionKeys.isEmpty()) {
                    return true;
                }
            }
            return false;
        }
    }

    private static volatile ProjectInstance active;
    private static final AtomicInteger CHUNK_REV = new AtomicInteger();
    private static final AtomicInteger SESSION_GEN = new AtomicInteger();
    private static final AtomicBoolean REBUILDING = new AtomicBoolean(false);
    private static int tickCounter;

    private static final ExecutorService LIFECYCLE_IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "chunkvault-project-io");
        t.setDaemon(true);
        return t;
    });

    private static final ExecutorService REGION_IO = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "chunkvault-region-io");
        t.setDaemon(true);
        return t;
    });

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                RecordingState.get().awaitFinished();
                ProjectInstance inst = active;
                if (inst != null) {
                    saveDirtyNow(inst);
                }
                awaitIdle(10_000L);
                ContainerDatabase.flushNow();
                BaseFinder.flushNow();
            } catch (Throwable ignored) {
            }
        }, "chunkvault-shutdown"));
    }

    private ProjectMap() {}

    private static Object regionLock(int rx, int rz) {
        return REGION_IO_LOCKS[((rx * 31) ^ rz) & 63];
    }

    private static String dimFolderName(String dimensionId) {
        return dimensionId.replace(':', '_').replace('/', '_');
    }

    public static Path root() {
        return FabricLoader.getInstance().getGameDir().resolve("chunkvault");
    }

    public static Path activeDir() {
        ProjectInstance inst = active;
        return inst == null ? null : inst.projectDir;
    }

    public static boolean isOpen() {
        return active != null;
    }

    public static boolean isLoading() {
        ProjectInstance inst = active;
        return inst != null && inst.loading;
    }

    public static int loadingPercent() {
        ProjectInstance inst = active;
        return inst == null ? -1 : inst.loadingPercent;
    }

    public static String loadingStatusText() {
        ProjectInstance inst = active;
        if (inst == null || !inst.loading) {
            return "";
        }
        int pct = inst.loadingPercent;
        String key = inst.loadingStageKey;
        if ("migrating".equals(key)) {
            return pct >= 0
                    ? Lang.s("map.loading.migrating_pct", pct)
                    : Lang.s("map.loading.migrating");
        }
        return pct >= 0
                ? Lang.s("map.loading.opening_pct", pct)
                : Lang.s("map.loading.opening");
    }

    public static String name() {
        ProjectInstance inst = active;
        return inst == null ? null : inst.name;
    }

    public static int sessionCounter() {
        return SESSION_GEN.get();
    }

    public static int chunkRevision() {
        return CHUNK_REV.get();
    }

    public static final class ChunkLookup {
        private final DimensionStore store;
        private long lastRKey = Long.MIN_VALUE;
        private RegionPresence lastRp;

        ChunkLookup(DimensionStore store) {
            this.store = store;
        }

        public boolean has(int cx, int cz) {
            if (store == null) {
                return false;
            }
            long rKey = MapCache.key(cx >> 4, cz >> 4);
            RegionPresence rp;
            if (rKey == lastRKey) {
                rp = lastRp;
            } else {
                rp = store.presence.get(rKey);
                lastRKey = rKey;
                lastRp = rp;
            }
            return rp != null && rp.has(((cz & 15) << 4) | (cx & 15));
        }
    }

    public static ChunkLookup lookup(String dimensionId) {
        ProjectInstance inst = active;
        DimensionStore store = (inst == null || dimensionId == null) ? null : inst.dimensions.get(dimensionId);
        return new ChunkLookup(store);
    }

    public static boolean hasChunk(String dimensionId, int cx, int cz) {
        ProjectInstance inst = active;
        if (inst == null || dimensionId == null) {
            return false;
        }
        DimensionStore store = inst.dimensions.get(dimensionId);
        if (store == null) {
            return false;
        }
        RegionPresence rp = store.presence.get(MapCache.key(cx >> 4, cz >> 4));
        return rp != null && rp.has(((cz & 15) << 4) | (cx & 15));
    }

    public static boolean isRegionFullyRecorded(String dimensionId, int rx, int rz) {
        ProjectInstance inst = active;
        if (inst == null || dimensionId == null) {
            return false;
        }
        DimensionStore store = inst.dimensions.get(dimensionId);
        if (store == null) {
            return false;
        }
        RegionPresence rp = store.presence.get(MapCache.key(rx, rz));
        return rp != null && rp.count == 256;
    }

    public static int chunkCount(String dimensionId) {
        ProjectInstance inst = active;
        if (inst == null || dimensionId == null) {
            return 0;
        }
        DimensionStore store = inst.dimensions.get(dimensionId);
        return store == null ? 0 : store.totalChunks.get();
    }

    public static long countChunksInBounds(String dimensionId, int minCx, int maxCx, int minCz, int maxCz) {
        ProjectInstance inst = active;
        if (inst == null || dimensionId == null || minCx > maxCx || minCz > maxCz) {
            return 0L;
        }
        DimensionStore store = inst.dimensions.get(dimensionId);
        if (store == null || store.presence.isEmpty()) {
            return 0L;
        }
        int rMinX = minCx >> 4;
        int rMaxX = maxCx >> 4;
        int rMinZ = minCz >> 4;
        int rMaxZ = maxCz >> 4;
        long regArea = (long) (rMaxX - rMinX + 1) * (long) (rMaxZ - rMinZ + 1);
        long count = 0L;
        if (regArea <= store.presence.size() * 2L) {
            for (int rz = rMinZ; rz <= rMaxZ; rz++) {
                int baseZ = rz << 4;
                int lz0 = Math.max(0, minCz - baseZ);
                int lz1 = Math.min(15, maxCz - baseZ);
                for (int rx = rMinX; rx <= rMaxX; rx++) {
                    RegionPresence rp = store.presence.get(MapCache.key(rx, rz));
                    if (rp == null || rp.count == 0) {
                        continue;
                    }
                    int baseX = rx << 4;
                    int lx0 = Math.max(0, minCx - baseX);
                    int lx1 = Math.min(15, maxCx - baseX);
                    count += rp.countInRect(lx0, lx1, lz0, lz1);
                }
            }
        } else {
            for (var entry : store.presence.entrySet()) {
                long rKey = entry.getKey();
                int rx = MapCache.keyX(rKey);
                int rz = MapCache.keyZ(rKey);
                if (rx < rMinX || rx > rMaxX || rz < rMinZ || rz > rMaxZ) {
                    continue;
                }
                RegionPresence rp = entry.getValue();
                if (rp.count == 0) {
                    continue;
                }
                int baseX = rx << 4;
                int baseZ = rz << 4;
                int lx0 = Math.max(0, minCx - baseX);
                int lx1 = Math.min(15, maxCx - baseX);
                int lz0 = Math.max(0, minCz - baseZ);
                int lz1 = Math.min(15, maxCz - baseZ);
                count += rp.countInRect(lx0, lx1, lz0, lz1);
            }
        }
        return count;
    }

    public static long findNearestMissingInBounds(String dimensionId, int x0, int x1, int z0, int z1,
                                                  int fromCx, int fromCz, LongPredicate skipPredicate) {
        if (x0 > x1 || z0 > z1 || dimensionId == null) {
            return Long.MIN_VALUE;
        }
        ProjectInstance inst = active;
        DimensionStore store = inst == null ? null : inst.dimensions.get(dimensionId);

        int startCx = Math.max(x0, Math.min(x1, fromCx));
        int startCz = Math.max(z0, Math.min(z1, fromCz));
        if (!hasInStore(store, startCx, startCz)) {
            long startKey = MapCache.key(startCx, startCz);
            if (skipPredicate == null || !skipPredicate.test(startKey)) {
                return startKey;
            }
        }

        int rMinX = x0 >> 4;
        int rMaxX = x1 >> 4;
        int rMinZ = z0 >> 4;
        int rMaxZ = z1 >> 4;
        int startRx = startCx >> 4;
        int startRz = startCz >> 4;
        int maxRegRing = Math.max(
                Math.max(startRx - rMinX, rMaxX - startRx),
                Math.max(startRz - rMinZ, rMaxZ - startRz)
        );
        long baseDx = Math.abs((long) startCx - fromCx);
        long baseDz = Math.abs((long) startCz - fromCz);

        NearestMissingSearch search = new NearestMissingSearch();
        for (int rr = 0; rr <= maxRegRing; rr++) {
            if (search.found && rr > 0) {
                long dxPlus = Math.max(0L, (((long) (startRx + rr)) << 4) - fromCx);
                long dxMinus = Math.max(0L, fromCx - ((((long) (startRx - rr)) << 4) + 15L));
                long dzPlus = Math.max(0L, (((long) (startRz + rr)) << 4) - fromCz);
                long dzMinus = Math.max(0L, fromCz - ((((long) (startRz - rr)) << 4) + 15L));
                long minDx = Math.min(dxPlus, dxMinus);
                long minDz = Math.min(dzPlus, dzMinus);
                long minRingDistSq = Math.min(minDx * minDx + baseDz * baseDz, minDz * minDz + baseDx * baseDx);
                if (minRingDistSq >= search.bestDistSq) {
                    break;
                }
            }
            if (rr == 0) {
                scanRegionNearestMissing(store, x0, x1, z0, z1, fromCx, fromCz, startRx, startRz, skipPredicate, search);
                continue;
            }
            int regX0 = Math.max(rMinX, startRx - rr);
            int regX1 = Math.min(rMaxX, startRx + rr);
            int regZ0 = Math.max(rMinZ, startRz - rr + 1);
            int regZ1 = Math.min(rMaxZ, startRz + rr - 1);

            int topRz = startRz - rr;
            if (topRz >= rMinZ && topRz <= rMaxZ) {
                for (int rx = regX0; rx <= regX1; rx++) {
                    scanRegionNearestMissing(store, x0, x1, z0, z1, fromCx, fromCz, rx, topRz, skipPredicate, search);
                }
            }
            int botRz = startRz + rr;
            if (botRz >= rMinZ && botRz <= rMaxZ) {
                for (int rx = regX0; rx <= regX1; rx++) {
                    scanRegionNearestMissing(store, x0, x1, z0, z1, fromCx, fromCz, rx, botRz, skipPredicate, search);
                }
            }
            int leftRx = startRx - rr;
            if (leftRx >= rMinX && leftRx <= rMaxX) {
                for (int rz = regZ0; rz <= regZ1; rz++) {
                    scanRegionNearestMissing(store, x0, x1, z0, z1, fromCx, fromCz, leftRx, rz, skipPredicate, search);
                }
            }
            int rightRx = startRx + rr;
            if (rightRx >= rMinX && rightRx <= rMaxX) {
                for (int rz = regZ0; rz <= regZ1; rz++) {
                    scanRegionNearestMissing(store, x0, x1, z0, z1, fromCx, fromCz, rightRx, rz, skipPredicate, search);
                }
            }
        }
        return search.found ? MapCache.key(search.bestCx, search.bestCz) : Long.MIN_VALUE;
    }

    private static final class NearestMissingSearch {
        boolean found;
        long bestDistSq = Long.MAX_VALUE;
        int bestCx;
        int bestCz;
    }

    private static boolean hasInStore(DimensionStore store, int cx, int cz) {
        if (store == null) {
            return false;
        }
        RegionPresence rp = store.presence.get(MapCache.key(cx >> 4, cz >> 4));
        return rp != null && rp.has(((cz & 15) << 4) | (cx & 15));
    }

    private static void scanRegionNearestMissing(DimensionStore store, int x0, int x1, int z0, int z1,
                                                 int fromCx, int fromCz, int rx, int rz,
                                                 LongPredicate skipPredicate, NearestMissingSearch search) {
        int cx0 = Math.max(x0, rx << 4);
        int cx1 = Math.min(x1, (rx << 4) + 15);
        int cz0 = Math.max(z0, rz << 4);
        int cz1 = Math.min(z1, (rz << 4) + 15);
        if (cx0 > cx1 || cz0 > cz1) {
            return;
        }
        int nearX = Math.max(cx0, Math.min(cx1, fromCx));
        int nearZ = Math.max(cz0, Math.min(cz1, fromCz));
        long regMinD2 = (long) (nearX - fromCx) * (nearX - fromCx)
                + (long) (nearZ - fromCz) * (nearZ - fromCz);
        if (regMinD2 >= search.bestDistSq) {
            return;
        }

        RegionPresence rp = store == null ? null : store.presence.get(MapCache.key(rx, rz));
        if (rp != null && rp.count >= 256) {
            return;
        }
        if ((rp == null || rp.count == 0) && skipPredicate == null) {
            search.bestDistSq = regMinD2;
            search.bestCx = nearX;
            search.bestCz = nearZ;
            search.found = true;
            return;
        }

        long w0 = 0L;
        long w1 = 0L;
        long w2 = 0L;
        long w3 = 0L;
        if (rp != null) {
            synchronized (rp) {
                w0 = rp.m0;
                w1 = rp.m1;
                w2 = rp.m2;
                w3 = rp.m3;
            }
        }
        for (int cz = cz0; cz <= cz1; cz++) {
            long dz = cz - fromCz;
            long dz2 = dz * dz;
            if (dz2 >= search.bestDistSq) {
                continue;
            }
            int rowBase = (cz & 15) << 4;
            long word = switch (rowBase >>> 6) {
                case 0 -> w0;
                case 1 -> w1;
                case 2 -> w2;
                default -> w3;
            };
            for (int cx = cx0; cx <= cx1; cx++) {
                int idx = rowBase | (cx & 15);
                if ((word & (1L << idx)) != 0L) {
                    continue;
                }
                long dx = cx - fromCx;
                long d2 = dx * dx + dz2;
                if (d2 >= search.bestDistSq) {
                    continue;
                }
                if (skipPredicate != null && skipPredicate.test(MapCache.key(cx, cz))) {
                    continue;
                }
                search.bestDistSq = d2;
                search.bestCx = cx;
                search.bestCz = cz;
                search.found = true;
            }
        }
    }

    public static int[] getBounds(String dimensionId) {
        ProjectInstance inst = active;
        if (inst == null || dimensionId == null) {
            return null;
        }
        DimensionStore store = inst.dimensions.get(dimensionId);
        if (store == null || store.presence.isEmpty()) {
            return null;
        }
        int minCx = Integer.MAX_VALUE;
        int maxCx = Integer.MIN_VALUE;
        int minCz = Integer.MAX_VALUE;
        int maxCz = Integer.MIN_VALUE;
        boolean any = false;
        for (var entry : store.presence.entrySet()) {
            RegionPresence rp = entry.getValue();
            if (rp.count == 0) {
                continue;
            }
            int rx = MapCache.keyX(entry.getKey());
            int rz = MapCache.keyZ(entry.getKey());
            int baseX = rx << 4;
            int baseZ = rz << 4;
            long[] words = {rp.m0, rp.m1, rp.m2, rp.m3};
            for (int w = 0; w < 4; w++) {
                long bits = words[w];
                while (bits != 0L) {
                    int bit = Long.numberOfTrailingZeros(bits);
                    bits &= bits - 1L;
                    int idx = (w << 6) | bit;
                    int cx = baseX + (idx & 15);
                    int cz = baseZ + (idx >>> 4);
                    if (cx < minCx) minCx = cx;
                    if (cx > maxCx) maxCx = cx;
                    if (cz < minCz) minCz = cz;
                    if (cz > maxCz) maxCz = cz;
                    any = true;
                }
            }
        }
        return any ? new int[]{minCx, maxCx, minCz, maxCz} : null;
    }

    public static Set<Long> regionKeys(String dimensionId) {
        ProjectInstance inst = active;
        if (inst == null || dimensionId == null) {
            return Collections.emptySet();
        }
        DimensionStore store = inst.dimensions.get(dimensionId);
        return store == null ? Collections.emptySet() : store.presence.keySet();
    }

    public static Set<Long> dirtyChunks(String dimensionId) {
        ProjectInstance inst = active;
        if (inst == null || dimensionId == null) {
            return Collections.emptySet();
        }
        DimensionStore store = inst.dimensions.get(dimensionId);
        return store == null ? Collections.emptySet() : store.textureDirtyChunks;
    }

    public static Set<Long> dirtyRegions(String dimensionId) {
        ProjectInstance inst = active;
        if (inst == null || dimensionId == null) {
            return Collections.emptySet();
        }
        DimensionStore store = inst.dimensions.get(dimensionId);
        return store == null ? Collections.emptySet() : store.textureDirtyRegions;
    }

    public static RegionTile getRegionTile(String dimensionId, int rx, int rz, boolean triggerAsyncLoad) {
        ProjectInstance inst = active;
        if (inst == null || dimensionId == null) {
            return null;
        }
        DimensionStore store = inst.dimensions.get(dimensionId);
        if (store == null) {
            return null;
        }
        long rKey = MapCache.key(rx, rz);
        RegionTile tile = store.loadedRegions.get(rKey);
        if (tile != null) {
            tile.lastAccessMs = System.currentTimeMillis();
            if (!tile.diskLoaded && triggerAsyncLoad) {
                scheduleRegionLoad(inst, store, rx, rz, rKey);
            }
            return tile;
        }
        if (triggerAsyncLoad && store.presence.containsKey(rKey)) {
            scheduleRegionLoad(inst, store, rx, rz, rKey);
        }
        return null;
    }

    public static int[] getChunkPixelsCached(String dimensionId, int cx, int cz, boolean triggerAsyncLoad) {
        RegionTile tile = getRegionTile(dimensionId, cx >> 4, cz >> 4, triggerAsyncLoad);
        return tile == null ? null : tile.getChunk(cx & 15, cz & 15);
    }

    public static int[] getChunkPixelsSync(String dimensionId, int cx, int cz) {
        ProjectInstance inst = active;
        if (inst == null || dimensionId == null) {
            return null;
        }
        DimensionStore store = inst.dimensions.get(dimensionId);
        if (store == null) {
            return null;
        }
        int rx = cx >> 4;
        int rz = cz >> 4;
        long rKey = MapCache.key(rx, rz);
        RegionPresence rp = store.presence.get(rKey);
        int idx = ((cz & 15) << 4) | (cx & 15);
        if (rp == null || !rp.has(idx)) {
            return null;
        }
        RegionTile tile = store.loadedRegions.get(rKey);
        if (tile != null) {
            tile.lastAccessMs = System.currentTimeMillis();
            int[] px = tile.chunks.get(idx);
            if (px != null || tile.diskLoaded) {
                return px;
            }
        }
        tile = loadRegionIntoCache(inst, store, rx, rz, rKey);
        return tile == null ? null : tile.chunks.get(idx);
    }

    public static int[][] readRegionForExport(String dimensionId, int rx, int rz) {
        ProjectInstance inst = active;
        if (inst == null || dimensionId == null) {
            return null;
        }
        DimensionStore store = inst.dimensions.get(dimensionId);
        if (store == null) {
            return null;
        }
        long rKey = MapCache.key(rx, rz);
        RegionTile cached = store.loadedRegions.get(rKey);
        if (cached != null && cached.diskLoaded) {
            int[][] out = new int[256][];
            for (int i = 0; i < 256; i++) {
                out[i] = cached.chunks.get(i);
            }
            return out;
        }
        int[][] disk = readRegionFile(store.regionFile(rx, rz), rx, rz);
        if (cached != null) {
            int[][] merged = disk != null ? disk : new int[256][];
            for (int i = 0; i < 256; i++) {
                int[] live = cached.chunks.get(i);
                if (live != null) {
                    merged[i] = live;
                }
            }
            return merged;
        }
        return disk;
    }

    private static void scheduleRegionLoad(ProjectInstance inst, DimensionStore store, int rx, int rz, long rKey) {
        if (inst.closed || (inst.loading && "migrating".equals(inst.loadingStageKey)) || !store.inFlightLoads.add(rKey)) {
            return;
        }
        REGION_IO.execute(() -> {
            try {
                if (inst.closed || active != inst) {
                    return;
                }
                RegionTile tile = loadRegionIntoCache(inst, store, rx, rz, rKey);
                if (tile != null && !inst.closed && active == inst) {
                    store.textureDirtyRegions.add(rKey);
                }
            } finally {
                store.inFlightLoads.remove(rKey);
            }
        });
    }

    private static RegionTile loadRegionIntoCache(ProjectInstance inst, DimensionStore store, int rx, int rz, long rKey) {
        if (inst.closed) {
            return null;
        }
        int[][] fromDisk = readRegionFile(store.regionFile(rx, rz), rx, rz);
        RegionTile tile = store.loadedRegions.computeIfAbsent(rKey, k -> new RegionTile(rx, rz, true));
        if (fromDisk != null) {
            for (int i = 0; i < 256; i++) {
                int[] diskPx = fromDisk[i];
                if (diskPx != null) {
                    tile.chunks.compareAndSet(i, null, diskPx);
                }
            }
        }
        tile.diskLoaded = true;
        tile.lastAccessMs = System.currentTimeMillis();
        maybeEvictCleanRegions(store);
        return tile;
    }

    private static void maybeEvictCleanRegions(DimensionStore store) {
        if (store.loadedRegions.size() <= MAX_CACHED_REGIONS_PER_DIM) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - store.lastEvictMs < 500L && store.loadedRegions.size() <= MAX_CACHED_REGIONS_PER_DIM + 64) {
            return;
        }
        store.lastEvictMs = now;
        List<Map.Entry<Long, RegionTile>> clean = new ArrayList<>();
        for (var e : store.loadedRegions.entrySet()) {
            RegionTile t = e.getValue();
            if (!t.dirty && t.diskLoaded) {
                clean.add(e);
            }
        }
        if (clean.size() <= EVICT_TARGET_REGIONS) {
            return;
        }
        clean.sort(Comparator.comparingLong(e -> e.getValue().lastAccessMs));
        int toRemove = clean.size() - EVICT_TARGET_REGIONS;
        for (int i = 0; i < toRemove; i++) {
            var e = clean.get(i);
            RegionTile t = e.getValue();
            if (!t.dirty) {
                store.loadedRegions.remove(e.getKey(), t);
            }
        }
    }

    public static boolean createNew(String folder) {
        Path dir = root().resolve(folder);
        if (Files.exists(dir)) {
            return false;
        }
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            System.err.println("[ChunkVault] Failed to create " + dir + ": " + e);
            return false;
        }
        openAsync(folder);
        return true;
    }

    public static void open(String folder) {
        openAsync(folder);
    }

    public static void openAsync(String folder) {
        if (folder == null || folder.isBlank()) {
            return;
        }
        ProjectInstance prev = active;
        if (prev != null && folder.equals(prev.name) && !prev.closed) {
            return;
        }
        int nextSession = SESSION_GEN.incrementAndGet();
        com.chunkvault.save.ChunkBlockDiffTracker.get().clear();
        Path projectDir = root().resolve(folder);
        ProjectInstance next = new ProjectInstance(folder, projectDir, nextSession);
        next.loading = true;
        next.loadingStageKey = "opening";
        next.loadingPercent = -1;
        if (prev != null) {
            prev.closed = true;
        }
        active = next;
        CHUNK_REV.incrementAndGet();

        LIFECYCLE_IO.execute(() -> {
            try {
                RecordingState.get().awaitFinished();
                if (prev != null) {
                    saveDirtyNow(prev);
                    ContainerDatabase.flushNowIfProject(prev.projectDir);
                    BaseFinder.flushNowIfProject(prev.projectDir);
                    prev.dimensions.clear();
                }
                if (next.closed || active != next) {
                    return;
                }
                loadProjectInstance(next);
            } catch (Throwable t) {
                System.err.println("[ChunkVault] Failed to open project " + folder + ": " + t);
                next.loading = false;
                CHUNK_REV.incrementAndGet();
            }
        });
    }

    public static void ensureOpen(String folder) {
        ProjectInstance inst = active;
        if (inst == null || !folder.equals(inst.name) || inst.closed) {
            openAsync(folder);
        }
    }

    public static void close() {
        closeAsync();
    }

    public static void closeAsync() {
        com.chunkvault.save.ChunkBlockDiffTracker.get().clear();
        ProjectInstance prev = active;
        if (prev == null) {
            LIFECYCLE_IO.execute(() -> {
                RecordingState.get().awaitFinished();
                ContainerDatabase.clear();
                ChunkChangeLog.clear();
                WaypointStore.clear();
                BaseAreaStore.clear();
                AreaPlan.clear();
                BaseFinder.clear();
            });
            return;
        }
        prev.closed = true;
        active = null;
        SESSION_GEN.incrementAndGet();
        CHUNK_REV.incrementAndGet();
        AreaPlan.clear();

        LIFECYCLE_IO.execute(() -> {
            try {
                RecordingState.get().awaitFinished();
                saveDirtyNow(prev);
                ContainerDatabase.clearIfProject(prev.projectDir);
                ChunkChangeLog.clearIfProject(prev.projectDir);
                WaypointStore.clearIfProject(prev.projectDir);
                BaseAreaStore.clearIfProject(prev.projectDir);
                BaseFinder.clearIfProject(prev.projectDir);
                prev.dimensions.clear();
            } catch (Throwable t) {
                System.err.println("[ChunkVault] Failed to close project " + prev.name + ": " + t);
            }
        });
    }

    public static void closeSync() {
        closeAsync();
        awaitIdle(30_000L);
    }

    public static void awaitIdle(long timeoutMs) {
        try {
            Future<?> f = LIFECYCLE_IO.submit(() -> {});
            f.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {
        }
    }

    private static void loadProjectInstance(ProjectInstance inst) {
        try {
            inst.loadingStageKey = "opening";
            inst.loadingPercent = 5;

            loadV2Indexes(inst);
            if (inst.closed || active != inst) {
                return;
            }
            CHUNK_REV.incrementAndGet();

            inst.loadingPercent = 20;
            AreaPlan.loadForProject(inst.projectDir);
            if (inst.closed || active != inst) {
                return;
            }

            inst.loadingPercent = 35;
            BaseFinder.loadForProject(inst.projectDir);
            if (inst.closed || active != inst) {
                return;
            }

            inst.loadingPercent = 50;
            ContainerDatabase.loadForProject(inst.projectDir);
            ChunkChangeLog.loadForProject(inst.projectDir);
            WaypointStore.loadForProject(inst.projectDir);
            BaseAreaStore.loadForProject(inst.projectDir);
            if (inst.closed || active != inst) {
                return;
            }

            migrateLegacyCvmFilesIfNeeded(inst);
        } finally {
            inst.loadingPercent = 100;
            inst.loading = false;
            CHUNK_REV.incrementAndGet();
        }
    }

    private static void loadV2Indexes(ProjectInstance inst) {
        if (!Files.isDirectory(inst.v2Dir)) {
            return;
        }
        try (Stream<Path> dirs = Files.list(inst.v2Dir)) {
            for (Path dimDir : (Iterable<Path>) dirs::iterator) {
                if (inst.closed || !Files.isDirectory(dimDir)) {
                    continue;
                }
                cleanupDirQuietly(dimDir.resolve(".mig_shards"));
                Path idx = dimDir.resolve("index.cvi");
                Path bak = dimDir.resolve("index.cvi.bak");
                Path tmp = dimDir.resolve("index.cvi.tmp");
                if (Files.isRegularFile(idx) && readIndexFile(inst, idx)) {
                    continue;
                }
                if (Files.isRegularFile(bak) && readIndexFile(inst, bak)) {
                    for (DimensionStore s : inst.dimensions.values()) {
                        s.indexDirty = true;
                    }
                    continue;
                }
                if (Files.isRegularFile(tmp) && readIndexFile(inst, tmp)) {
                    for (DimensionStore s : inst.dimensions.values()) {
                        s.indexDirty = true;
                    }
                }
            }
        } catch (Exception e) {
            System.err.println("[ChunkVault] Failed to read v2 map indexes in " + inst.v2Dir + ": " + e);
        }
    }

    private static boolean readIndexFile(ProjectInstance inst, Path file) {
        try (DataInputStream in = new DataInputStream(
                new BufferedInputStream(new GZIPInputStream(Files.newInputStream(file), 32768), 65536))) {
            if (in.readInt() != MAGIC_INDEX_V2) {
                return false;
            }
            String dim = in.readUTF();
            int regionCount = in.readInt();
            if (regionCount < 0) {
                return false;
            }
            DimensionStore store = inst.storeFor(dim);
            int added = 0;
            for (int i = 0; i < regionCount; i++) {
                int rx = in.readInt();
                int rz = in.readInt();
                long m0 = in.readLong();
                long m1 = in.readLong();
                long m2 = in.readLong();
                long m3 = in.readLong();
                if ((m0 | m1 | m2 | m3) == 0L) {
                    continue;
                }
                long rKey = MapCache.key(rx, rz);
                RegionPresence rp = store.presence.computeIfAbsent(rKey, k -> new RegionPresence());
                synchronized (rp) {
                    int before = rp.count;
                    rp.m0 |= m0;
                    rp.m1 |= m1;
                    rp.m2 |= m2;
                    rp.m3 |= m3;
                    rp.count = Long.bitCount(rp.m0) + Long.bitCount(rp.m1)
                            + Long.bitCount(rp.m2) + Long.bitCount(rp.m3);
                    added += (rp.count - before);
                }
            }
            if (added != 0) {
                store.totalChunks.addAndGet(added);
            }
            return true;
        } catch (Exception e) {
            System.err.println("[ChunkVault] Failed to read index file " + file + ": " + e);
            return false;
        }
    }

    private static void writeIndexFile(DimensionStore store) throws IOException {
        Files.createDirectories(store.dimDir);
        Path file = store.indexFile();
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Path bak = file.resolveSibling(file.getFileName() + ".bak");

        List<Map.Entry<Long, RegionPresence>> activeRegions = new ArrayList<>(store.presence.size());
        for (var e : store.presence.entrySet()) {
            if (e.getValue().count > 0) {
                activeRegions.add(e);
            }
        }
        try (FileOutputStream fos = new FileOutputStream(tmp.toFile());
             BufferedOutputStream bos = new BufferedOutputStream(fos, 65536)) {
            GZIPOutputStream gz = new GZIPOutputStream(bos, 32768);
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(gz, 65536));
            out.writeInt(MAGIC_INDEX_V2);
            out.writeUTF(store.dimensionId);
            out.writeInt(activeRegions.size());
            for (var e : activeRegions) {
                long rKey = e.getKey();
                RegionPresence rp = e.getValue();
                long b0, b1, b2, b3;
                synchronized (rp) {
                    b0 = rp.m0;
                    b1 = rp.m1;
                    b2 = rp.m2;
                    b3 = rp.m3;
                }
                out.writeInt(MapCache.keyX(rKey));
                out.writeInt(MapCache.keyZ(rKey));
                out.writeLong(b0);
                out.writeLong(b1);
                out.writeLong(b2);
                out.writeLong(b3);
            }
            out.flush();
            gz.finish();
            bos.flush();
            fos.getChannel().force(true);
        }
        if (Files.isRegularFile(file)) {
            try {
                if (Files.size(file) >= 4L) {
                    Files.copy(file, bak, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (IOException ignored) {
            }
        }
        try {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void migrateLegacyCvmFilesIfNeeded(ProjectInstance inst) {
        if (!Files.isDirectory(inst.mapDir)) {
            return;
        }
        Set<String> baseNames = new LinkedHashSet<>();
        try (Stream<Path> files = Files.list(inst.mapDir)) {
            for (Path f : (Iterable<Path>) files::iterator) {
                String fn = f.getFileName().toString();
                if (fn.endsWith(".cvm")) {
                    baseNames.add(fn);
                } else if (fn.endsWith(".cvm.bak") || fn.endsWith(".cvm.tmp")) {
                    baseNames.add(fn.substring(0, fn.length() - 4));
                }
            }
        } catch (Exception e) {
            return;
        }

        List<Path> toMigrate = new ArrayList<>();
        for (String base : baseNames) {
            String dimSlug = base.substring(0, base.length() - 4);
            Path expectedIdx = inst.v2Dir.resolve(dimSlug).resolve("index.cvi");
            if (Files.isRegularFile(expectedIdx)) {
                continue;
            }
            Path mainFile = inst.mapDir.resolve(base);
            Path bakFile = inst.mapDir.resolve(base + ".bak");
            Path tmpFile = inst.mapDir.resolve(base + ".tmp");
            if (Files.isRegularFile(mainFile)) {
                toMigrate.add(mainFile);
            } else if (Files.isRegularFile(bakFile)) {
                toMigrate.add(bakFile);
            } else if (Files.isRegularFile(tmpFile)) {
                toMigrate.add(tmpFile);
            }
        }

        if (toMigrate.isEmpty()) {
            return;
        }

        inst.loadingStageKey = "migrating";
        int fileCount = toMigrate.size();
        for (int fIdx = 0; fIdx < fileCount; fIdx++) {
            if (inst.closed || active != inst) {
                return;
            }
            Path cvm = toMigrate.get(fIdx);
            int basePct = (fIdx * 100) / fileCount;
            int spanPct = Math.max(1, 100 / fileCount);
            boolean ok = migrateSingleLegacyCvm(inst, cvm, basePct, spanPct);
            if (!ok) {
                Path bak = cvm.resolveSibling(cvm.getFileName() + ".bak");
                if (Files.isRegularFile(bak) && !bak.equals(cvm)) {
                    migrateSingleLegacyCvm(inst, bak, basePct, spanPct);
                }
            }
        }
        SESSION_GEN.incrementAndGet();
    }

    private static boolean migrateSingleLegacyCvm(ProjectInstance inst, Path cvmFile, int basePct, int spanPct) {
        String dimensionId;
        int declaredCount;
        try (DataInputStream in = new DataInputStream(
                new BufferedInputStream(new GZIPInputStream(Files.newInputStream(cvmFile), 65536), 262144))) {
            if (in.readInt() != MAGIC_LEGACY_CVM) {
                return false;
            }
            dimensionId = in.readUTF();
            declaredCount = in.readInt();
            if (declaredCount < 0) {
                return false;
            }
            DimensionStore store = inst.storeFor(dimensionId);
            if (Files.isRegularFile(store.indexFile())) {
                return true;
            }
            Files.createDirectories(store.dimDir);
            if (declaredCount <= DIRECT_MIGRATION_LIMIT) {
                return migrateDirectInMemory(inst, store, in, declaredCount, basePct, spanPct);
            }
            return migrateWithExternalShards(inst, store, in, declaredCount, basePct, spanPct);
        } catch (Exception e) {
            System.err.println("[ChunkVault] Failed to migrate legacy map " + cvmFile + ": " + e);
            return false;
        }
    }

    private static boolean migrateDirectInMemory(ProjectInstance inst, DimensionStore store,
                                                 DataInputStream in, int declaredCount,
                                                 int basePct, int spanPct) throws IOException {
        Map<Long, int[][]> regions = new HashMap<>();
        byte[] buf = new byte[1032];
        int read = 0;
        for (int i = 0; i < declaredCount; i++) {
            if (inst.closed || active != inst) {
                return false;
            }
            try {
                in.readFully(buf);
            } catch (EOFException eof) {
                break;
            }
            int cx = readIntBE(buf, 0);
            int cz = readIntBE(buf, 4);
            int[] px = decodePixelsBE(buf, 8);
            int rx = cx >> 4;
            int rz = cz >> 4;
            long rKey = MapCache.key(rx, rz);
            int idx = ((cz & 15) << 4) | (cx & 15);
            regions.computeIfAbsent(rKey, k -> new int[256][])[idx] = px;
            RegionPresence rp = store.presence.computeIfAbsent(rKey, k -> new RegionPresence());
            if (rp.set(idx)) {
                store.totalChunks.incrementAndGet();
            }
            read++;
            if ((read & 2047) == 0 && declaredCount > 0) {
                inst.loadingPercent = Math.min(99, basePct + (int) ((read * (spanPct / 2L)) / declaredCount));
            }
        }
        if (read == 0 && declaredCount > 0) {
            return false;
        }
        int totalRegs = Math.max(1, regions.size());
        int written = 0;
        for (var e : regions.entrySet()) {
            if (inst.closed || active != inst) {
                return false;
            }
            long rKey = e.getKey();
            int rx = MapCache.keyX(rKey);
            int rz = MapCache.keyZ(rKey);
            writeMigratedRegion(store, rx, rz, rKey, e.getValue(), false);
            written++;
            if ((written & 15) == 0) {
                inst.loadingPercent = Math.min(99, basePct + spanPct / 2 + (written * (spanPct / 2)) / totalRegs);
            }
        }
        writeIndexFile(store);
        store.indexDirty = false;
        CHUNK_REV.incrementAndGet();
        return true;
    }

    private static boolean migrateWithExternalShards(ProjectInstance inst, DimensionStore store,
                                                     DataInputStream in, int declaredCount,
                                                     int basePct, int spanPct) throws IOException {
        Path shardDir = store.dimDir.resolve(".mig_shards");
        cleanupDirQuietly(shardDir);
        Files.createDirectories(shardDir);
        OutputStream[] shardOut = new OutputStream[MIGRATION_SHARDS];
        int[] shardCounts = new int[MIGRATION_SHARDS];
        try {
            for (int s = 0; s < MIGRATION_SHARDS; s++) {
                shardOut[s] = new BufferedOutputStream(Files.newOutputStream(shardDir.resolve("s" + s + ".bin")), 32768);
            }
            byte[] buf = new byte[1032];
            int read = 0;
            for (int i = 0; i < declaredCount; i++) {
                if (inst.closed || active != inst) {
                    return false;
                }
                try {
                    in.readFully(buf);
                } catch (EOFException eof) {
                    break;
                }
                int cx = readIntBE(buf, 0);
                int cz = readIntBE(buf, 4);
                int rx = cx >> 4;
                int rz = cz >> 4;
                int shard = ((rx * 31) ^ rz) & (MIGRATION_SHARDS - 1);
                shardOut[shard].write(buf);
                shardCounts[shard]++;
                long rKey = MapCache.key(rx, rz);
                int idx = ((cz & 15) << 4) | (cx & 15);
                RegionPresence rp = store.presence.computeIfAbsent(rKey, k -> new RegionPresence());
                if (rp.set(idx)) {
                    store.totalChunks.incrementAndGet();
                }
                read++;
                if ((read & 4095) == 0 && declaredCount > 0) {
                    inst.loadingPercent = Math.min(99, basePct + (int) ((read * (spanPct * 45L / 100L)) / declaredCount));
                }
            }
            for (int s = 0; s < MIGRATION_SHARDS; s++) {
                if (shardOut[s] != null) {
                    shardOut[s].close();
                    shardOut[s] = null;
                }
            }
            if (read == 0 && declaredCount > 0) {
                return false;
            }
            CHUNK_REV.incrementAndGet();

            int pass2Base = basePct + (spanPct * 45) / 100;
            int pass2Span = Math.max(1, spanPct - (spanPct * 45) / 100);
            int migThreads = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors()));
            ExecutorService migPool = Executors.newFixedThreadPool(migThreads, r -> {
                Thread t = new Thread(r, "chunkvault-mig-worker");
                t.setDaemon(true);
                return t;
            });
            try {
                for (int s = 0; s < MIGRATION_SHARDS; s++) {
                    if (inst.closed || active != inst) {
                        return false;
                    }
                    Path shardFile = shardDir.resolve("s" + s + ".bin");
                    if (shardCounts[s] > 0 && Files.isRegularFile(shardFile)) {
                        Map<Long, int[][]> shardRegions = new HashMap<>();
                        try (InputStream sin = new BufferedInputStream(Files.newInputStream(shardFile), 65536)) {
                            DataInputStream sdis = new DataInputStream(sin);
                            for (int k = 0; k < shardCounts[s]; k++) {
                                sdis.readFully(buf);
                                int cx = readIntBE(buf, 0);
                                int cz = readIntBE(buf, 4);
                                int[] px = decodePixelsBE(buf, 8);
                                long rKey = MapCache.key(cx >> 4, cz >> 4);
                                int idx = ((cz & 15) << 4) | (cx & 15);
                                shardRegions.computeIfAbsent(rKey, rk -> new int[256][])[idx] = px;
                            }
                        }
                        List<Future<?>> futures = new ArrayList<>(shardRegions.size());
                        for (var e : shardRegions.entrySet()) {
                            long rKey = e.getKey();
                            int rx = MapCache.keyX(rKey);
                            int rz = MapCache.keyZ(rKey);
                            int[][] regChunks = e.getValue();
                            futures.add(migPool.submit(() -> {
                                if (inst.closed || active != inst) {
                                    return;
                                }
                                try {
                                    writeMigratedRegion(store, rx, rz, rKey, regChunks, false);
                                } catch (IOException ex) {
                                    System.err.println("[ChunkVault] Migration region write error " + rx + "," + rz + ": " + ex);
                                }
                            }));
                        }
                        for (Future<?> f : futures) {
                            try {
                                f.get();
                            } catch (Exception ignored) {
                            }
                        }
                        shardRegions.clear();
                    }
                    Files.deleteIfExists(shardFile);
                    inst.loadingPercent = Math.min(99, pass2Base + ((s + 1) * pass2Span) / MIGRATION_SHARDS);
                    if ((s & 3) == 3) {
                        CHUNK_REV.incrementAndGet();
                    }
                }
            } finally {
                migPool.shutdownNow();
            }
            writeIndexFile(store);
            store.indexDirty = false;
            CHUNK_REV.incrementAndGet();
            return true;
        } finally {
            for (int s = 0; s < MIGRATION_SHARDS; s++) {
                if (shardOut[s] != null) {
                    try {
                        shardOut[s].close();
                    } catch (IOException ignored) {
                    }
                }
            }
            cleanupDirQuietly(shardDir);
        }
    }

    private static void writeMigratedRegion(DimensionStore store, int rx, int rz, long rKey, int[][] chunks) throws IOException {
        writeMigratedRegion(store, rx, rz, rKey, chunks, true);
    }

    private static void writeMigratedRegion(DimensionStore store, int rx, int rz, long rKey, int[][] chunks, boolean atomicMove) throws IOException {
        RegionTile live = store.loadedRegions.get(rKey);
        if (live != null) {
            for (int i = 0; i < 256; i++) {
                int[] livePx = live.chunks.get(i);
                if (livePx != null) {
                    chunks[i] = livePx;
                } else if (chunks[i] != null) {
                    live.chunks.compareAndSet(i, null, chunks[i]);
                }
            }
            live.diskLoaded = true;
            store.textureDirtyRegions.add(rKey);
        }
        writeRegionFile(store.regionFile(rx, rz), rx, rz, chunks, atomicMove);
    }

    private static int readIntBE(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24)
                | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
    }

    private static void writeIntBE(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    private static int[] decodePixelsBE(byte[] b, int off) {
        int[] px = new int[256];
        int p = off;
        for (int i = 0; i < 256; i++) {
            px[i] = ((b[p] & 0xFF) << 24)
                    | ((b[p + 1] & 0xFF) << 16)
                    | ((b[p + 2] & 0xFF) << 8)
                    | (b[p + 3] & 0xFF);
            p += 4;
        }
        return px;
    }

    private static int[][] readRegionFile(Path file, int rx, int rz) {
        synchronized (regionLock(rx, rz)) {
            if (!Files.isRegularFile(file)) {
                return null;
            }
            try (InputStream fis = Files.newInputStream(file);
                 InflaterInputStream iis = new InflaterInputStream(new BufferedInputStream(fis, 32768));
                 DataInputStream in = new DataInputStream(new BufferedInputStream(iis, 32768))) {
                if (in.readInt() != MAGIC_REGION_V2) {
                    return null;
                }
                long[] masks = {in.readLong(), in.readLong(), in.readLong(), in.readLong()};
                int[][] chunks = new int[256][];
                byte[] buf = new byte[1024];
                for (int w = 0; w < 4; w++) {
                    long bits = masks[w];
                    while (bits != 0L) {
                        int bit = Long.numberOfTrailingZeros(bits);
                        bits &= bits - 1L;
                        int idx = (w << 6) | bit;
                        in.readFully(buf);
                        chunks[idx] = decodePixelsBE(buf, 0);
                    }
                }
                return chunks;
            } catch (Exception e) {
                System.err.println("[ChunkVault] Failed to read region tile " + file + ": " + e);
                return null;
            }
        }
    }

    private static void writeRegionFile(Path file, int rx, int rz, int[][] chunks) throws IOException {
        writeRegionFile(file, rx, rz, chunks, true);
    }

    private static void writeRegionFile(Path file, int rx, int rz, int[][] chunks, boolean atomicMove) throws IOException {
        long m0 = 0L, m1 = 0L, m2 = 0L, m3 = 0L;
        for (int i = 0; i < 256; i++) {
            if (chunks[i] != null) {
                long bit = 1L << i;
                switch (i >>> 6) {
                    case 0 -> m0 |= bit;
                    case 1 -> m1 |= bit;
                    case 2 -> m2 |= bit;
                    default -> m3 |= bit;
                }
            }
        }
        synchronized (regionLock(rx, rz)) {
            if ((m0 | m1 | m2 | m3) == 0L) {
                Files.deleteIfExists(file);
                return;
            }
            Files.createDirectories(file.getParent());
            Path outTarget = atomicMove ? file.resolveSibling(file.getFileName() + ".tmp") : file;
            Deflater deflater = new Deflater(Deflater.BEST_SPEED);
            try (FileOutputStream fos = new FileOutputStream(outTarget.toFile());
                 BufferedOutputStream bos = new BufferedOutputStream(fos, 32768)) {
                DeflaterOutputStream dos = new DeflaterOutputStream(bos, deflater, 16384);
                DataOutputStream out = new DataOutputStream(new BufferedOutputStream(dos, 32768));
                out.writeInt(MAGIC_REGION_V2);
                out.writeLong(m0);
                out.writeLong(m1);
                out.writeLong(m2);
                out.writeLong(m3);
                byte[] buf = new byte[1024];
                for (int i = 0; i < 256; i++) {
                    int[] px = chunks[i];
                    if (px == null) {
                        continue;
                    }
                    int p = 0;
                    for (int k = 0; k < 256; k++) {
                        writeIntBE(buf, p, px[k]);
                        p += 4;
                    }
                    out.write(buf);
                }
                out.flush();
                dos.finish();
                bos.flush();
                if (atomicMove) {
                    fos.getChannel().force(true);
                }
            } finally {
                deflater.end();
            }
            if (atomicMove) {
                try {
                    Files.move(outTarget, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(outTarget, file, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    public static void onChunkRecorded(String dimensionId, int cx, int cz) {
        int[] px = MapCache.getLivePixels(dimensionId, cx, cz);
        if (px != null) {
            onChunkRecorded(dimensionId, cx, cz, px);
        }
    }

    public static void onChunkRecorded(String dimensionId, int cx, int cz, int[] px) {
        ProjectInstance inst = active;
        if (inst == null || inst.closed || dimensionId == null || px == null) {
            return;
        }
        DimensionStore store = inst.storeFor(dimensionId);
        int rx = cx >> 4;
        int rz = cz >> 4;
        long rKey = MapCache.key(rx, rz);
        int idx = ((cz & 15) << 4) | (cx & 15);

        RegionPresence rp = store.presence.computeIfAbsent(rKey, k -> new RegionPresence());
        boolean existedOnDisk = rp.count > 0;
        boolean newlyAdded = rp.set(idx);
        if (newlyAdded) {
            store.totalChunks.incrementAndGet();
            store.indexDirty = true;
        }

        RegionTile tile = store.loadedRegions.get(rKey);
        if (tile == null) {
            RegionTile created = new RegionTile(rx, rz, !existedOnDisk);
            RegionTile prev = store.loadedRegions.putIfAbsent(rKey, created);
            tile = prev != null ? prev : created;
            if (!tile.diskLoaded) {
                scheduleRegionLoad(inst, store, rx, rz, rKey);
            }
        }
        if (!newlyAdded && !inst.loading) {
            int[] oldPx = tile.chunks.get(idx);
            if (oldPx != null && oldPx.length == 256 && px.length == 256
                    && !PlayerPlacementTracker.wasChunkRecentlyTouchedByPlayer(dimensionId, cx, cz)) {
                int diff = 0;
                int weatherDiff = 0;
                for (int lz = 2; lz <= 13; lz++) {
                    int row = lz * 16;
                    for (int lx = 2; lx <= 13; lx++) {
                        int i = row + lx;
                        int a = oldPx[i];
                        int b = px[i];
                        if (a == 0 || b == 0 || a == b) {
                            continue;
                        }
                        int rgbDist = Math.abs(((a >> 16) & 0xFF) - ((b >> 16) & 0xFF))
                                + Math.abs(((a >> 8) & 0xFF) - ((b >> 8) & 0xFF))
                                + Math.abs((a & 0xFF) - (b & 0xFF));
                        if (rgbDist >= 55) {
                            diff++;
                            if (isSnowOrIcePixel(a) || isSnowOrIcePixel(b)) {
                                weatherDiff++;
                            }
                        }
                    }
                }
                if (diff >= 12 && weatherDiff * 5 < diff * 4) {
                    ChunkChangeLog.recordTerrain(dimensionId, cx, cz, diff);
                }
            }
        }
        tile.chunks.set(idx, px);
        tile.dirtyVersion.incrementAndGet();
        tile.dirty = true;
        tile.lastAccessMs = System.currentTimeMillis();
        store.dirtyRegionKeys.add(rKey);

        if (store.textureDirtyChunks.size() < MAX_DIRTY_CHUNKS_QUEUE) {
            store.textureDirtyChunks.add(MapCache.key(cx, cz));
        } else {
            store.textureDirtyRegions.add(rKey);
        }
        CHUNK_REV.incrementAndGet();

        if (!inst.loading && store.dirtyRegionKeys.size() >= DIRTY_FLUSH_THRESHOLD) {
            triggerAsyncDirtySave(inst);
        }
    }

    private static boolean isSnowOrIcePixel(int argb) {
        int r = (argb >> 16) & 0xFF;
        int g = (argb >> 8) & 0xFF;
        int b = argb & 0xFF;
        int max = Math.max(r, Math.max(g, b));
        int min = Math.min(r, Math.min(g, b));
        if (r >= 195 && g >= 195 && b >= 195 && (max - min) <= 24) {
            return true;
        }
        return b >= 180 && r >= 110 && g >= 145 && (b - r) >= 35;
    }

    public static void tick() {
        ProjectInstance inst = active;
        if (inst == null || inst.loading || inst.closed) {
            return;
        }
        if (++tickCounter % 200 != 0) {
            return;
        }
        if (inst.hasDirtyData()) {
            triggerAsyncDirtySave(inst);
        }
    }

    private static void triggerAsyncDirtySave(ProjectInstance inst) {
        if (!inst.saveInProgress.compareAndSet(false, true)) {
            return;
        }
        LIFECYCLE_IO.execute(() -> {
            try {
                saveDirtyNow(inst);
            } finally {
                inst.saveInProgress.set(false);
            }
        });
    }

    public static void save() {
        ProjectInstance inst = active;
        if (inst == null) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.isSameThread()) {
            if (inst.hasDirtyData()) {
                triggerAsyncDirtySave(inst);
            }
            ContainerDatabase.flushAsync();
            BaseFinder.flushAsync();
            return;
        }
        saveDirtyNow(inst);
        ContainerDatabase.flushNow();
        BaseFinder.flushNow();
        BaseAreaStore.flushNow();
    }

    private static void saveDirtyNow(ProjectInstance inst) {
        if (inst == null || !inst.hasDirtyData()) {
            return;
        }
        for (DimensionStore store : inst.dimensions.values()) {
            if (store.dirtyRegionKeys.isEmpty() && !store.indexDirty) {
                continue;
            }
            List<Long> dirtyList = new ArrayList<>(store.dirtyRegionKeys);
            for (long rKey : dirtyList) {
                RegionTile tile = store.loadedRegions.get(rKey);
                if (tile == null) {
                    store.dirtyRegionKeys.remove(rKey);
                    continue;
                }
                int versionBefore = tile.dirtyVersion.get();
                int rx = tile.rx;
                int rz = tile.rz;
                int[][] merged = new int[256][];
                if (!tile.diskLoaded) {
                    int[][] disk = readRegionFile(store.regionFile(rx, rz), rx, rz);
                    if (disk != null) {
                        for (int i = 0; i < 256; i++) {
                            if (disk[i] != null) {
                                merged[i] = disk[i];
                                tile.chunks.compareAndSet(i, null, disk[i]);
                            }
                        }
                    }
                    tile.diskLoaded = true;
                }
                for (int i = 0; i < 256; i++) {
                    int[] px = tile.chunks.get(i);
                    if (px != null) {
                        merged[i] = px;
                    }
                }
                try {
                    writeRegionFile(store.regionFile(rx, rz), rx, rz, merged);
                    if (tile.dirtyVersion.get() == versionBefore) {
                        tile.dirty = false;
                        store.dirtyRegionKeys.remove(rKey);
                    }
                } catch (Exception e) {
                    System.err.println("[ChunkVault] Failed to write map region " + rx + "," + rz + ": " + e);
                }
            }
            if (store.indexDirty) {
                store.indexDirty = false;
                try {
                    writeIndexFile(store);
                } catch (Exception e) {
                    store.indexDirty = true;
                    System.err.println("[ChunkVault] Failed to write map index for " + store.dimensionId + ": " + e);
                }
            }
            maybeEvictCleanRegions(store);
        }
    }

    public static int trimToArea(String dimensionId, int minCx, int maxCx, int minCz, int maxCz) {
        ProjectInstance inst = active;
        if (inst == null || inst.loading || inst.closed || dimensionId == null) {
            return 0;
        }
        DimensionStore store = inst.dimensions.get(dimensionId);
        if (store == null || store.presence.isEmpty()) {
            return 0;
        }
        int rMinX = minCx >> 4;
        int rMaxX = maxCx >> 4;
        int rMinZ = minCz >> 4;
        int rMaxZ = maxCz >> 4;
        int removed = 0;

        List<Long> allRegions = new ArrayList<>(store.presence.keySet());
        for (long rKey : allRegions) {
            int rx = MapCache.keyX(rKey);
            int rz = MapCache.keyZ(rKey);
            RegionPresence rp = store.presence.get(rKey);
            if (rp == null) {
                continue;
            }
            if (rx < rMinX || rx > rMaxX || rz < rMinZ || rz > rMaxZ) {
                int c = rp.count;
                if (c > 0) {
                    removed += c;
                    store.totalChunks.addAndGet(-c);
                }
                store.presence.remove(rKey);
                store.loadedRegions.remove(rKey);
                store.dirtyRegionKeys.remove(rKey);
                synchronized (regionLock(rx, rz)) {
                    try {
                        Files.deleteIfExists(store.regionFile(rx, rz));
                    } catch (IOException ignored) {
                    }
                }
                continue;
            }
            int baseX = rx << 4;
            int baseZ = rz << 4;
            if (baseX >= minCx && baseX + 15 <= maxCx && baseZ >= minCz && baseZ + 15 <= maxCz) {
                continue;
            }
            int localRemoved = 0;
            RegionTile tile = store.loadedRegions.get(rKey);
            int[][] disk = (tile != null && tile.diskLoaded) ? null : readRegionFile(store.regionFile(rx, rz), rx, rz);
            int[][] merged = new int[256][];
            for (int i = 0; i < 256; i++) {
                int cx = baseX + (i & 15);
                int cz = baseZ + (i >>> 4);
                boolean outside = cx < minCx || cx > maxCx || cz < minCz || cz > maxCz;
                if (outside) {
                    if (rp.clear(i)) {
                        localRemoved++;
                    }
                    if (tile != null) {
                        tile.chunks.set(i, null);
                    }
                } else {
                    int[] px = tile != null ? tile.chunks.get(i) : null;
                    if (px == null && disk != null) {
                        px = disk[i];
                    }
                    merged[i] = px;
                }
            }
            if (localRemoved > 0) {
                removed += localRemoved;
                store.totalChunks.addAndGet(-localRemoved);
                if (rp.count == 0) {
                    store.presence.remove(rKey);
                    store.loadedRegions.remove(rKey);
                    store.dirtyRegionKeys.remove(rKey);
                    synchronized (regionLock(rx, rz)) {
                        try {
                            Files.deleteIfExists(store.regionFile(rx, rz));
                        } catch (IOException ignored) {
                        }
                    }
                } else {
                    try {
                        writeRegionFile(store.regionFile(rx, rz), rx, rz, merged);
                    } catch (IOException ignored) {
                    }
                    store.textureDirtyRegions.add(rKey);
                }
            }
        }
        if (removed > 0) {
            store.textureDirtyChunks.clear();
            store.indexDirty = true;
            try {
                writeIndexFile(store);
                store.indexDirty = false;
            } catch (IOException ignored) {
            }
            SESSION_GEN.incrementAndGet();
            CHUNK_REV.incrementAndGet();
        }
        return removed;
    }

    public static boolean isRebuilding() {
        return REBUILDING.get();
    }

    public static boolean rebuildFromRegionFilesAsync(IntConsumer onComplete) {
        ProjectInstance inst = active;
        if (inst == null || inst.loading || !REBUILDING.compareAndSet(false, true)) {
            return false;
        }
        Thread t = new Thread(() -> {
            int restored = 0;
            try {
                Path projectDir = inst.projectDir;
                restored += scanRegionDir(inst,
                        projectDir.resolve("dimensions").resolve("minecraft").resolve("overworld").resolve("region"),
                        "minecraft:overworld", false);
                restored += scanRegionDir(inst,
                        projectDir.resolve("region"),
                        "minecraft:overworld", false);
                restored += scanRegionDir(inst,
                        projectDir.resolve("dimensions").resolve("minecraft").resolve("the_nether").resolve("region"),
                        "minecraft:the_nether", true);
                restored += scanRegionDir(inst,
                        projectDir.resolve("dimensions").resolve("minecraft").resolve("the_end").resolve("region"),
                        "minecraft:the_end", false);
                if (restored > 0 && !inst.closed && active == inst) {
                    saveDirtyNow(inst);
                    SESSION_GEN.incrementAndGet();
                    CHUNK_REV.incrementAndGet();
                }
            } catch (Exception e) {
                System.err.println("[ChunkVault] Failed to rebuild map from region files: " + e);
            } finally {
                REBUILDING.set(false);
                int total = restored;
                if (onComplete != null) {
                    Minecraft mc = Minecraft.getInstance();
                    if (mc != null) {
                        mc.execute(() -> onComplete.accept(total));
                    } else {
                        onComplete.accept(total);
                    }
                }
            }
        }, "chunkvault-map-rebuild");
        t.setDaemon(true);
        t.start();
        return true;
    }

    private static int scanRegionDir(ProjectInstance inst, Path regionDir, String dimensionId, boolean hasCeiling) {
        if (!Files.isDirectory(regionDir) || inst.closed) {
            return 0;
        }
        DimensionStore store = inst.storeFor(dimensionId);
        int restored = 0;
        List<Path> mcaFiles = new ArrayList<>();
        try (Stream<Path> s = Files.list(regionDir)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                String fn = p.getFileName().toString();
                if (fn.startsWith("r.") && fn.endsWith(".mca") && Files.isRegularFile(p)) {
                    mcaFiles.add(p);
                }
            }
        } catch (IOException e) {
            return 0;
        }
        boolean isEnd = "minecraft:the_end".equals(dimensionId);
        for (Path mca : mcaFiles) {
            if (inst.closed || active != inst) {
                break;
            }
            String fn = mca.getFileName().toString();
            String[] parts = fn.split("\\.");
            if (parts.length != 4) {
                continue;
            }
            int mcaRx;
            int mcaRz;
            try {
                mcaRx = Integer.parseInt(parts[1]);
                mcaRz = Integer.parseInt(parts[2]);
            } catch (NumberFormatException e) {
                continue;
            }
            // Each 32x32 .mca region maps cleanly to 2x2 map regions (16x16 chunks each)
            Map<Long, int[][]> subRegions = new HashMap<>(4);
            try (SimpleRegionFile rf = new SimpleRegionFile(mca)) {
                for (int lz = 0; lz < 32; lz++) {
                    for (int lx = 0; lx < 32; lx++) {
                        int cx = mcaRx * 32 + lx;
                        int cz = mcaRz * 32 + lz;
                        int rx = cx >> 4;
                        int rz = cz >> 4;
                        long rKey = MapCache.key(rx, rz);
                        int idx = ((cz & 15) << 4) | (cx & 15);
                        RegionPresence rp = store.presence.get(rKey);
                        if (rp != null && rp.has(idx)) {
                            continue;
                        }
                        byte[] raw = rf.readChunk(lx, lz);
                        if (raw == null || raw.length == 0) {
                            continue;
                        }
                        int[] px = renderChunkPixelsFromNbt(raw, hasCeiling, isEnd);
                        if (px == null) {
                            continue;
                        }
                        subRegions.computeIfAbsent(rKey, k -> {
                            int[][] existing = readRegionFile(store.regionFile(rx, rz), rx, rz);
                            return existing != null ? existing : new int[256][];
                        })[idx] = px;
                        RegionPresence targetRp = store.presence.computeIfAbsent(rKey, k -> new RegionPresence());
                        if (targetRp.set(idx)) {
                            store.totalChunks.incrementAndGet();
                            store.indexDirty = true;
                        }
                        restored++;
                    }
                }
            } catch (Exception ignored) {
            }
            for (var e : subRegions.entrySet()) {
                long rKey = e.getKey();
                int rx = MapCache.keyX(rKey);
                int rz = MapCache.keyZ(rKey);
                try {
                    writeMigratedRegion(store, rx, rz, rKey, e.getValue(), false);
                } catch (IOException ignored) {
                }
            }
            subRegions.clear();
        }
        if (store.indexDirty) {
            try {
                writeIndexFile(store);
                store.indexDirty = false;
            } catch (IOException ignored) {
            }
        }
        return restored;
    }

    private static void cleanupDirQuietly(Path dir) {
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (Stream<Path> s = Files.walk(dir)) {
            List<Path> paths = new ArrayList<>();
            s.forEach(paths::add);
            paths.sort(Comparator.reverseOrder());
            for (Path p : paths) {
                Files.deleteIfExists(p);
            }
        } catch (Exception ignored) {
        }
    }

    private static int[] renderChunkPixelsFromNbt(byte[] raw, boolean hasCeiling, boolean isEnd) {
        try {
            CompoundTag root = NbtIo.read(new DataInputStream(new ByteArrayInputStream(raw)));
            if (root == null) {
                return null;
            }
            ListTag sectionsTag = root.getList("sections").orElse(null);
            if (sectionsTag == null || sectionsTag.isEmpty()) {
                return null;
            }
            record SecData(int secY, int[] paletteColors, long[] data, int bits, int perLong, long mask) {}
            List<SecData> sections = new ArrayList<>();
            for (Tag t : sectionsTag) {
                if (!(t instanceof CompoundTag sec)) {
                    continue;
                }
                int sy = sec.getInt("Y").orElse(Integer.MIN_VALUE);
                if (sy == Integer.MIN_VALUE) {
                    continue;
                }
                CompoundTag bs = sec.getCompound("block_states").orElse(null);
                if (bs == null) {
                    continue;
                }
                ListTag palTag = bs.getList("palette").orElse(null);
                if (palTag == null || palTag.isEmpty()) {
                    continue;
                }
                int[] palCols = new int[palTag.size()];
                boolean anyNonAir = false;
                for (int i = 0; i < palTag.size(); i++) {
                    if (palTag.get(i) instanceof CompoundTag pe) {
                        int col = MapCache.colorForBlockId(pe.getString("Name").orElse(""));
                        palCols[i] = col;
                        if (col != 0) {
                            anyNonAir = true;
                        }
                    }
                }
                if (!anyNonAir && !hasCeiling) {
                    continue;
                }
                long[] data = null;
                int bits = 0;
                int perLong = 1;
                long mask = 0L;
                if (palCols.length > 1) {
                    if (bs.get("data") instanceof LongArrayTag lat) {
                        data = lat.getAsLongArray();
                    }
                    bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(palCols.length - 1));
                    perLong = 64 / bits;
                    mask = (1L << bits) - 1L;
                }
                sections.add(new SecData(sy, palCols, data, bits, perLong, mask));
            }
            if (sections.isEmpty()) {
                if (isEnd) {
                    int[] emptyEnd = new int[256];
                    Arrays.fill(emptyEnd, 0xFF14151C);
                    return emptyEnd;
                }
                return null;
            }
            sections.sort(Comparator.comparingInt(SecData::secY).reversed());

            int[] baseColors = new int[256];
            int[] heights = new int[256];
            Arrays.fill(heights, Integer.MIN_VALUE);

            for (int lz = 0; lz < 16; lz++) {
                for (int lx = 0; lx < 16; lx++) {
                    int idx2d = lz * 16 + lx;
                    boolean seenAir = !hasCeiling;
                    outer:
                    for (SecData s : sections) {
                        int baseY = s.secY * 16;
                        if (hasCeiling && baseY > 127) {
                            continue;
                        }
                        if (s.paletteColors.length == 1) {
                            int c = s.paletteColors[0];
                            if (c == 0) {
                                seenAir = true;
                            } else if (seenAir) {
                                baseColors[idx2d] = c;
                                heights[idx2d] = hasCeiling ? Math.min(127, baseY + 15) : (baseY + 15);
                                break;
                            }
                            continue;
                        }
                        if (s.data == null || s.data.length == 0) {
                            continue;
                        }
                        int topLy = hasCeiling ? Math.min(15, 127 - baseY) : 15;
                        for (int ly = topLy; ly >= 0; ly--) {
                            int bIdx = ((ly << 4) | lz) << 4 | lx;
                            int longIdx = bIdx / s.perLong;
                            if (longIdx >= s.data.length) {
                                continue;
                            }
                            int bitOff = (bIdx % s.perLong) * s.bits;
                            int pIdx = (int) ((s.data[longIdx] >>> bitOff) & s.mask);
                            int c = (pIdx >= 0 && pIdx < s.paletteColors.length) ? s.paletteColors[pIdx] : 0;
                            if (c == 0) {
                                seenAir = true;
                            } else if (seenAir) {
                                baseColors[idx2d] = c;
                                heights[idx2d] = baseY + ly;
                                break outer;
                            }
                        }
                    }
                }
            }

            int[] px = new int[256];
            for (int lz = 0; lz < 16; lz++) {
                for (int lx = 0; lx < 16; lx++) {
                    int idx = lz * 16 + lx;
                    int rgb = baseColors[idx];
                    if (rgb == 0) {
                        if (isEnd) {
                            px[idx] = 0xFF14151C;
                        }
                        continue;
                    }
                    int h = heights[idx];
                    int nh = lz > 0 && heights[idx - 16] != Integer.MIN_VALUE ? heights[idx - 16] : h;
                    int wh = lx > 0 && heights[idx - 1] != Integer.MIN_VALUE ? heights[idx - 1] : h;
                    int diff = (h - nh) + (h - wh);
                    double shade = diff > 0 ? 1.08 : (diff < 0 ? 0.90 : 1.0);
                    int r = Math.max(0, Math.min(255, (int) Math.round(((rgb >> 16) & 0xFF) * shade)));
                    int g = Math.max(0, Math.min(255, (int) Math.round(((rgb >> 8) & 0xFF) * shade)));
                    int b = Math.max(0, Math.min(255, (int) Math.round((rgb & 0xFF) * shade)));
                    px[idx] = 0xFF000000 | (r << 16) | (g << 8) | b;
                }
            }
            return px;
        } catch (Exception e) {
            return null;
        }
    }
}
