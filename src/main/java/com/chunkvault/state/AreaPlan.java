package com.chunkvault.state;

import com.chunkvault.ChunkVaultClient;
import com.chunkvault.Lang;
import com.chunkvault.gui.MapCache;
import com.chunkvault.gui.ProjectMap;
import com.chunkvault.save.ContainerDatabase;
import com.chunkvault.save.SimpleRegionFile;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

public final class AreaPlan {

    public record Progress(
            long recorded,
            long total,
            long remaining,
            double percent,
            int nearestCx,
            int nearestCz,
            boolean hasMissing
    ) {}

    public record TrimResult(int removedChunks, int removedContainers) {}

    private record Bounds(int minCx, int maxCx, int minCz, int maxCz) {}

    public static final int WORLD_BORDER = 30_000_000;
    private static final int MIN_CHUNK = -WORLD_BORDER >> 4;
    private static final int MAX_CHUNK = WORLD_BORDER >> 4;

    private static final Object LOCK = new Object();
    private static final AtomicInteger PLAN_REV = new AtomicInteger();

    private static volatile Path activeProjectDir;
    private static final Map<String, Bounds> PLANS = new ConcurrentHashMap<>();
    private static final Set<String> AUTO_STOP_TRIGGERED = ConcurrentHashMap.newKeySet();
    private static volatile String lastDimension = "minecraft:overworld";
    private static volatile boolean hudVisible = true;
    private static volatile boolean autoStop;
    private static volatile boolean clipToArea;
    private static volatile boolean dimOutside = true;

    private static int cachedPlanRev = -1;
    private static int cachedChunkRev = -1;
    private static String cachedDim = "";
    private static int cachedPlayerCx = Integer.MIN_VALUE;
    private static int cachedPlayerCz = Integer.MIN_VALUE;
    private static Progress cachedProgress;

    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "chunkvault-area-io");
        t.setDaemon(true);
        return t;
    });

    private AreaPlan() {}

    private static String currentClientDimension() {
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.level != null) {
            String dim = mc.level.dimension().identifier().toString();
            lastDimension = dim;
            return dim;
        }
        return lastDimension;
    }

    private static Bounds activeBounds() {
        return PLANS.get(currentClientDimension());
    }

    public static boolean isActive() {
        return activeBounds() != null;
    }

    public static boolean isActiveForDimension(String dim) {
        return dim != null && PLANS.containsKey(dim);
    }

    public static String dimension() {
        String dim = currentClientDimension();
        if (PLANS.containsKey(dim)) {
            return dim;
        }
        return lastDimension;
    }

    public static int minCx() {
        Bounds b = activeBounds();
        return b == null ? 0 : b.minCx();
    }

    public static int maxCx() {
        Bounds b = activeBounds();
        return b == null ? 0 : b.maxCx();
    }

    public static int minCz() {
        Bounds b = activeBounds();
        return b == null ? 0 : b.minCz();
    }

    public static int maxCz() {
        Bounds b = activeBounds();
        return b == null ? 0 : b.maxCz();
    }

    public static boolean isHudVisible() {
        return hudVisible;
    }

    public static boolean isAutoStop() {
        return autoStop;
    }

    public static boolean isClipToArea() {
        return clipToArea;
    }

    public static boolean isDimOutside() {
        return dimOutside;
    }

    public static boolean allowsChunk(String dim, int cx, int cz) {
        if (!clipToArea || dim == null) {
            return true;
        }
        Bounds b = PLANS.get(dim);
        if (b == null) {
            return true;
        }
        return cx >= b.minCx() && cx <= b.maxCx() && cz >= b.minCz() && cz <= b.maxCz();
    }

    public static boolean allowsBlock(String dim, int x, int z) {
        return allowsChunk(dim, x >> 4, z >> 4);
    }

    public static long totalChunks() {
        Bounds b = activeBounds();
        if (b == null) {
            return 0L;
        }
        return (long) (b.maxCx() - b.minCx() + 1) * (long) (b.maxCz() - b.minCz() + 1);
    }

    public static void resetAutoStopTrigger() {
        AUTO_STOP_TRIGGERED.clear();
    }

    private static int clampChunk(int c) {
        return Math.max(MIN_CHUNK, Math.min(MAX_CHUNK, c));
    }

    private static int clampBlock(long b) {
        return (int) Math.max(-WORLD_BORDER, Math.min(WORLD_BORDER, b));
    }

    public static void loadForProject(Path projectDir) {
        synchronized (LOCK) {
            activeProjectDir = projectDir;
            PLANS.clear();
            AUTO_STOP_TRIGGERED.clear();
            lastDimension = "minecraft:overworld";
            hudVisible = true;
            autoStop = false;
            clipToArea = false;
            dimOutside = true;
            Path file = projectDir.resolve("chunkvault_area.properties");
            if (Files.isRegularFile(file)) {
                Properties p = new Properties();
                try (var in = Files.newInputStream(file)) {
                    p.load(in);
                    String countStr = p.getProperty("planCount");
                    if (countStr != null) {
                        int count = Math.max(0, Integer.parseInt(countStr.trim()));
                        for (int i = 0; i < count; i++) {
                            String dim = p.getProperty("plan." + i + ".dim");
                            if (dim == null || dim.isBlank()) {
                                continue;
                            }
                            int a = clampChunk(Integer.parseInt(p.getProperty("plan." + i + ".minCx", "0")));
                            int b = clampChunk(Integer.parseInt(p.getProperty("plan." + i + ".maxCx", "0")));
                            int c = clampChunk(Integer.parseInt(p.getProperty("plan." + i + ".minCz", "0")));
                            int d = clampChunk(Integer.parseInt(p.getProperty("plan." + i + ".maxCz", "0")));
                            PLANS.put(dim, new Bounds(Math.min(a, b), Math.max(a, b), Math.min(c, d), Math.max(c, d)));
                            lastDimension = dim;
                        }
                    } else if (Boolean.parseBoolean(p.getProperty("active", "false"))) {
                        String dim = p.getProperty("dimension", "minecraft:overworld");
                        int a = clampChunk(Integer.parseInt(p.getProperty("minCx", "0")));
                        int b = clampChunk(Integer.parseInt(p.getProperty("maxCx", "0")));
                        int c = clampChunk(Integer.parseInt(p.getProperty("minCz", "0")));
                        int d = clampChunk(Integer.parseInt(p.getProperty("maxCz", "0")));
                        PLANS.put(dim, new Bounds(Math.min(a, b), Math.max(a, b), Math.min(c, d), Math.max(c, d)));
                        lastDimension = dim;
                    }
                    hudVisible = Boolean.parseBoolean(p.getProperty("hudVisible", "true"));
                    autoStop = Boolean.parseBoolean(p.getProperty("autoStop", "false"));
                    clipToArea = Boolean.parseBoolean(p.getProperty("clipToArea", "false"));
                    dimOutside = Boolean.parseBoolean(p.getProperty("dimOutside", "true"));
                } catch (Exception e) {
                    System.err.println("[ChunkVault] Failed to load chunkvault_area.properties: " + e);
                    PLANS.clear();
                }
            }
            invalidateLocked();
        }
    }

    public static void clear() {
        synchronized (LOCK) {
            activeProjectDir = null;
            PLANS.clear();
            AUTO_STOP_TRIGGERED.clear();
            invalidateLocked();
        }
    }

    public static void setFromChunks(String dim, int cx1, int cz1, int cx2, int cz2) {
        if (dim == null || dim.isBlank()) {
            return;
        }
        synchronized (LOCK) {
            int a = clampChunk(cx1);
            int b = clampChunk(cx2);
            int c = clampChunk(cz1);
            int d = clampChunk(cz2);
            PLANS.put(dim, new Bounds(Math.min(a, b), Math.max(a, b), Math.min(c, d), Math.max(c, d)));
            lastDimension = dim;
            AUTO_STOP_TRIGGERED.remove(dim);
            invalidateLocked();
            saveAsyncLocked();
        }
    }

    public static void setFromBlocks(String dim, int x1, int z1, int x2, int z2) {
        setFromChunks(dim, clampBlock(x1) >> 4, clampBlock(z1) >> 4, clampBlock(x2) >> 4, clampBlock(z2) >> 4);
    }

    public static void setRadiusBlocks(String dim, int centerX, int centerZ, int radiusBlocks) {
        long r = Math.max(16L, Math.min(WORLD_BORDER, radiusBlocks));
        int x1 = clampBlock((long) centerX - r);
        int z1 = clampBlock((long) centerZ - r);
        int x2 = clampBlock((long) centerX + r);
        int z2 = clampBlock((long) centerZ + r);
        setFromChunks(dim, x1 >> 4, z1 >> 4, x2 >> 4, z2 >> 4);
    }

    public static void clearPlan() {
        synchronized (LOCK) {
            String dim = currentClientDimension();
            PLANS.remove(dim);
            AUTO_STOP_TRIGGERED.remove(dim);
            invalidateLocked();
            saveAsyncLocked();
        }
    }

    public static boolean toggleHud() {
        synchronized (LOCK) {
            hudVisible = !hudVisible;
            saveAsyncLocked();
            return hudVisible;
        }
    }

    public static boolean toggleAutoStop() {
        synchronized (LOCK) {
            autoStop = !autoStop;
            AUTO_STOP_TRIGGERED.clear();
            saveAsyncLocked();
            return autoStop;
        }
    }

    public static boolean toggleClipToArea() {
        synchronized (LOCK) {
            clipToArea = !clipToArea;
            saveAsyncLocked();
            return clipToArea;
        }
    }

    public static boolean toggleDimOutside() {
        synchronized (LOCK) {
            dimOutside = !dimOutside;
            saveAsyncLocked();
            return dimOutside;
        }
    }

    public static TrimResult trimProjectToArea() {
        RecordingState.get().awaitFinished();
        Path dir;
        String dim;
        int x0;
        int x1;
        int z0;
        int z1;
        synchronized (LOCK) {
            dim = currentClientDimension();
            Bounds b = PLANS.get(dim);
            if (b == null || activeProjectDir == null || RecordingState.get().isActive()) {
                return new TrimResult(0, 0);
            }
            dir = activeProjectDir;
            x0 = b.minCx();
            x1 = b.maxCx();
            z0 = b.minCz();
            z1 = b.maxCz();
        }

        int colon = dim.indexOf(':');
        String ns = colon >= 0 ? dim.substring(0, colon) : "minecraft";
        String path = colon >= 0 ? dim.substring(colon + 1) : dim;
        Path dimDir = dir.resolve("dimensions").resolve(ns).resolve(path);

        trimRegionFolder(dimDir.resolve("region"), x0, x1, z0, z1);
        trimRegionFolder(dimDir.resolve("entities"), x0, x1, z0, z1);

        int removedChunks = ProjectMap.trimToArea(dim, x0, x1, z0, z1);
        int removedContainers = ContainerDatabase.trimToArea(dim, x0, x1, z0, z1);

        synchronized (LOCK) {
            invalidateLocked();
        }
        return new TrimResult(removedChunks, removedContainers);
    }

    private static void trimRegionFolder(Path folder, int x0, int x1, int z0, int z1) {
        if (!Files.isDirectory(folder)) {
            return;
        }
        List<Path> files = new ArrayList<>();
        try (Stream<Path> s = Files.list(folder)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                files.add(p);
            }
        } catch (Exception e) {
            System.err.println("[ChunkVault] Failed to list region folder " + folder + ": " + e);
            return;
        }

        for (Path file : files) {
            String name = file.getFileName().toString();
            if (!name.startsWith("r.") || !name.endsWith(".mca")) {
                continue;
            }
            String[] parts = name.split("\\.");
            if (parts.length != 4) {
                continue;
            }
            int rx;
            int rz;
            try {
                rx = Integer.parseInt(parts[1]);
                rz = Integer.parseInt(parts[2]);
            } catch (NumberFormatException ignored) {
                continue;
            }
            int rMinX = rx * 32;
            int rMaxX = rMinX + 31;
            int rMinZ = rz * 32;
            int rMaxZ = rMinZ + 31;

            if (rMaxX < x0 || rMinX > x1 || rMaxZ < z0 || rMinZ > z1) {
                try {
                    Files.deleteIfExists(file);
                } catch (Exception e) {
                    System.err.println("[ChunkVault] Failed to delete region " + file + ": " + e);
                }
                continue;
            }
            if (rMinX >= x0 && rMaxX <= x1 && rMinZ >= z0 && rMaxZ <= z1) {
                continue;
            }

            boolean keep = true;
            try (SimpleRegionFile rf = new SimpleRegionFile(file)) {
                for (int lz = 0; lz < 32; lz++) {
                    int cz = rMinZ + lz;
                    for (int lx = 0; lx < 32; lx++) {
                        int cx = rMinX + lx;
                        if (cx < x0 || cx > x1 || cz < z0 || cz > z1) {
                            rf.deleteChunk(lx, lz);
                        }
                    }
                }
                keep = rf.hasAnyChunks();
            } catch (Exception e) {
                System.err.println("[ChunkVault] Failed to trim region " + file + ": " + e);
            }
            if (!keep) {
                try {
                    Files.deleteIfExists(file);
                } catch (Exception ignored) {
                }
            }
        }
    }

    public static Progress computeProgress(int playerCx, int playerCz) {
        String dim = currentClientDimension();
        Bounds b = PLANS.get(dim);
        if (b == null) {
            return new Progress(0, 0, 0, 0.0, 0, 0, false);
        }
        int pRev = PLAN_REV.get();
        int cRev = ProjectMap.chunkRevision();
        synchronized (LOCK) {
            if (cachedProgress != null
                    && cachedPlanRev == pRev
                    && cachedChunkRev == cRev
                    && dim.equals(cachedDim)
                    && cachedPlayerCx == playerCx
                    && cachedPlayerCz == playerCz) {
                return cachedProgress;
            }
        }

        Map<Long, MapCache.ChunkColors> recordedMap = ProjectMap.forDimension(dim);
        int x0 = b.minCx();
        int x1 = b.maxCx();
        int z0 = b.minCz();
        int z1 = b.maxCz();
        long total = (long) (x1 - x0 + 1) * (long) (z1 - z0 + 1);
        long recorded = 0L;

        for (long key : recordedMap.keySet()) {
            int cx = MapCache.keyX(key);
            int cz = MapCache.keyZ(key);
            if (cx >= x0 && cx <= x1 && cz >= z0 && cz <= z1) {
                recorded++;
            }
        }

        long remaining = Math.max(0L, total - recorded);
        boolean hasMissing = false;
        int nearestCx = 0;
        int nearestCz = 0;

        if (remaining > 0L) {
            int startCx = Math.max(x0, Math.min(x1, playerCx));
            int startCz = Math.max(z0, Math.min(z1, playerCz));
            if (!recordedMap.containsKey(MapCache.key(startCx, startCz))) {
                hasMissing = true;
                nearestCx = startCx;
                nearestCz = startCz;
            } else {
                long baseDx = Math.abs((long) startCx - playerCx);
                long baseDz = Math.abs((long) startCz - playerCz);
                long bestDistSq = Long.MAX_VALUE;
                int maxRing = Math.max(
                        Math.max(startCx - x0, x1 - startCx),
                        Math.max(startCz - z0, z1 - startCz)
                );
                for (int r = 1; r <= maxRing; r++) {
                    if (hasMissing) {
                        long minRingDistSq = Math.min(
                                (baseDx + r) * (baseDx + r) + baseDz * baseDz,
                                baseDx * baseDx + (baseDz + r) * (baseDz + r)
                        );
                        if (minRingDistSq >= bestDistSq) {
                            break;
                        }
                    }
                    int rx0 = Math.max(x0, startCx - r);
                    int rx1 = Math.min(x1, startCx + r);
                    int rz0 = Math.max(z0, startCz - r);
                    int rz1 = Math.min(z1, startCz + r);

                    if (startCz - r >= z0) {
                        int cz = startCz - r;
                        for (int cx = rx0; cx <= rx1; cx++) {
                            if (!recordedMap.containsKey(MapCache.key(cx, cz))) {
                                long dx = cx - playerCx;
                                long dz = cz - playerCz;
                                long d2 = dx * dx + dz * dz;
                                if (d2 < bestDistSq) {
                                    bestDistSq = d2;
                                    nearestCx = cx;
                                    nearestCz = cz;
                                    hasMissing = true;
                                }
                            }
                        }
                    }
                    if (startCz + r <= z1) {
                        int cz = startCz + r;
                        for (int cx = rx0; cx <= rx1; cx++) {
                            if (!recordedMap.containsKey(MapCache.key(cx, cz))) {
                                long dx = cx - playerCx;
                                long dz = cz - playerCz;
                                long d2 = dx * dx + dz * dz;
                                if (d2 < bestDistSq) {
                                    bestDistSq = d2;
                                    nearestCx = cx;
                                    nearestCz = cz;
                                    hasMissing = true;
                                }
                            }
                        }
                    }
                    if (startCx - r >= x0) {
                        int cx = startCx - r;
                        for (int cz = rz0 + 1; cz <= rz1 - 1; cz++) {
                            if (!recordedMap.containsKey(MapCache.key(cx, cz))) {
                                long dx = cx - playerCx;
                                long dz = cz - playerCz;
                                long d2 = dx * dx + dz * dz;
                                if (d2 < bestDistSq) {
                                    bestDistSq = d2;
                                    nearestCx = cx;
                                    nearestCz = cz;
                                    hasMissing = true;
                                }
                            }
                        }
                    }
                    if (startCx + r <= x1) {
                        int cx = startCx + r;
                        for (int cz = rz0 + 1; cz <= rz1 - 1; cz++) {
                            if (!recordedMap.containsKey(MapCache.key(cx, cz))) {
                                long dx = cx - playerCx;
                                long dz = cz - playerCz;
                                long d2 = dx * dx + dz * dz;
                                if (d2 < bestDistSq) {
                                    bestDistSq = d2;
                                    nearestCx = cx;
                                    nearestCz = cz;
                                    hasMissing = true;
                                }
                            }
                        }
                    }
                }
            }
        }

        double percent = total > 0L ? (recorded * 100.0 / total) : 0.0;
        Progress result = new Progress(recorded, total, remaining, percent, nearestCx, nearestCz, hasMissing);

        synchronized (LOCK) {
            cachedPlanRev = pRev;
            cachedChunkRev = cRev;
            cachedDim = dim;
            cachedPlayerCx = playerCx;
            cachedPlayerCz = playerCz;
            cachedProgress = result;
        }
        return result;
    }

    public static void checkAutoStop() {
        if (!autoStop || !RecordingState.get().isActive()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) {
            return;
        }
        String dim = mc.level.dimension().identifier().toString();
        if (!PLANS.containsKey(dim) || AUTO_STOP_TRIGGERED.contains(dim)) {
            return;
        }
        int pcx = mc.player.blockPosition().getX() >> 4;
        int pcz = mc.player.blockPosition().getZ() >> 4;
        Progress p = computeProgress(pcx, pcz);
        if (p.total() > 0L && p.remaining() == 0L) {
            AUTO_STOP_TRIGGERED.add(dim);
            var res = ChunkVaultClient.stopRecording();
            if (res != null && mc.player != null) {
                mc.player.sendSystemMessage(Component.literal("§a[ChunkVault] "
                        + Lang.s("area.autostop_done", p.total(), res.chunks(), res.chests(), res.entities())));
            }
        }
    }

    private static void invalidateLocked() {
        PLAN_REV.incrementAndGet();
        cachedProgress = null;
        cachedDim = "";
    }

    private static void saveAsyncLocked() {
        Path dir = activeProjectDir;
        if (dir == null) {
            return;
        }
        Properties p = new Properties();
        int idx = 0;
        for (var e : PLANS.entrySet()) {
            Bounds b = e.getValue();
            p.setProperty("plan." + idx + ".dim", e.getKey());
            p.setProperty("plan." + idx + ".minCx", Integer.toString(b.minCx()));
            p.setProperty("plan." + idx + ".maxCx", Integer.toString(b.maxCx()));
            p.setProperty("plan." + idx + ".minCz", Integer.toString(b.minCz()));
            p.setProperty("plan." + idx + ".maxCz", Integer.toString(b.maxCz()));
            idx++;
        }
        p.setProperty("planCount", Integer.toString(idx));
        p.setProperty("hudVisible", Boolean.toString(hudVisible));
        p.setProperty("autoStop", Boolean.toString(autoStop));
        p.setProperty("clipToArea", Boolean.toString(clipToArea));
        p.setProperty("dimOutside", Boolean.toString(dimOutside));
        IO.execute(() -> writeProperties(dir.resolve("chunkvault_area.properties"), p));
    }

    private static void writeProperties(Path file, Properties props) {
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            try (var out = Files.newOutputStream(tmp)) {
                props.store(out, "ChunkVault Area Plan");
            }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            System.err.println("[ChunkVault] Failed to save chunkvault_area.properties: " + e);
        }
    }
}
