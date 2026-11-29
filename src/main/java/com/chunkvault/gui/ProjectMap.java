package com.chunkvault.gui;

import com.chunkvault.autopilot.BaseFinder;
import com.chunkvault.save.ContainerDatabase;
import com.chunkvault.save.SimpleRegionFile;
import com.chunkvault.state.AreaPlan;
import com.chunkvault.state.RecordingState;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

public final class ProjectMap {

    private static final int MAGIC = 0x43564D31;

    private static volatile String name;
    private static final Map<String, Map<Long, MapCache.ChunkColors>> CHUNKS = new ConcurrentHashMap<>();
    private static final Map<String, Set<Long>> DIRTY = new ConcurrentHashMap<>();
    private static final Map<String, Set<Long>> REGION_KEYS = new ConcurrentHashMap<>();
    private static final AtomicInteger CHUNK_REV = new AtomicInteger();
    private static volatile int session;
    private static volatile boolean storeDirty;
    private static int tickCounter;
    private static final Object SAVE_LOCK = new Object();
    private static final AtomicBoolean REBUILDING = new AtomicBoolean(false);

    private ProjectMap() {}

    public static Path root() {
        return FabricLoader.getInstance().getGameDir().resolve("chunkvault");
    }

    public static boolean isOpen() {
        return name != null;
    }

    public static String name() {
        return name;
    }

    public static int sessionCounter() {
        return session;
    }

    public static int chunkRevision() {
        return CHUNK_REV.get();
    }

    public static Map<Long, MapCache.ChunkColors> forDimension(String dimensionId) {
        return CHUNKS.computeIfAbsent(dimensionId, k -> new ConcurrentHashMap<>());
    }

    public static Set<Long> dirtyChunks(String dimensionId) {
        return DIRTY.computeIfAbsent(dimensionId, k -> ConcurrentHashMap.newKeySet());
    }

    public static Set<Long> regionKeys(String dimensionId) {
        return REGION_KEYS.computeIfAbsent(dimensionId, k -> ConcurrentHashMap.newKeySet());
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
        open(folder);
        return true;
    }

    public static void open(String folder) {
        RecordingState.get().awaitFinished();
        synchronized (SAVE_LOCK) {
            if (name != null) {
                save();
            }
            ContainerDatabase.flushNow();
            CHUNKS.clear();
            DIRTY.clear();
            REGION_KEYS.clear();
            session++;
            name = folder;
            storeDirty = false;
            Path projectDir = root().resolve(folder);
            load(projectDir.resolve("chunkvault_map"));
            ContainerDatabase.loadForProject(projectDir);
            AreaPlan.loadForProject(projectDir);
            BaseFinder.loadForProject(projectDir);
            CHUNK_REV.incrementAndGet();
        }
    }

    public static void ensureOpen(String folder) {
        if (!folder.equals(name)) {
            open(folder);
        }
    }

    public static void close() {
        RecordingState.get().awaitFinished();
        synchronized (SAVE_LOCK) {
            if (name != null) {
                save();
            }
            ContainerDatabase.flushNow();
            CHUNKS.clear();
            DIRTY.clear();
            REGION_KEYS.clear();
            ContainerDatabase.clear();
            AreaPlan.clear();
            BaseFinder.clear();
            session++;
            name = null;
            CHUNK_REV.incrementAndGet();
        }
    }

    public static void onChunkRecorded(String dimensionId, int cx, int cz) {
        if (name == null) {
            return;
        }
        long k = MapCache.key(cx, cz);
        MapCache.ChunkColors c = MapCache.forDimension(dimensionId).get(k);
        if (c == null) {
            return;
        }
        forDimension(dimensionId).put(k, c);
        dirtyChunks(dimensionId).add(k);
        regionKeys(dimensionId).add(MapCache.key(cx >> 4, cz >> 4));
        storeDirty = true;
        CHUNK_REV.incrementAndGet();
    }

    public static int trimToArea(String dimensionId, int minCx, int maxCx, int minCz, int maxCz) {
        synchronized (SAVE_LOCK) {
            if (name == null) {
                return 0;
            }
            Map<Long, MapCache.ChunkColors> map = CHUNKS.get(dimensionId);
            if (map == null || map.isEmpty()) {
                return 0;
            }
            int removed = 0;
            var it = map.keySet().iterator();
            while (it.hasNext()) {
                long key = it.next();
                int cx = MapCache.keyX(key);
                int cz = MapCache.keyZ(key);
                if (cx < minCx || cx > maxCx || cz < minCz || cz > maxCz) {
                    it.remove();
                    removed++;
                }
            }
            if (removed == 0) {
                return 0;
            }
            Set<Long> regions = regionKeys(dimensionId);
            regions.clear();
            for (long key : map.keySet()) {
                regions.add(MapCache.key(MapCache.keyX(key) >> 4, MapCache.keyZ(key) >> 4));
            }
            dirtyChunks(dimensionId).clear();
            session++;
            CHUNK_REV.incrementAndGet();
            if (map.isEmpty()) {
                try {
                    Files.deleteIfExists(root().resolve(name).resolve("chunkvault_map").resolve(fileFor(dimensionId)));
                } catch (Exception ignored) {
                }
            } else {
                save();
            }
            return removed;
        }
    }

    public static void tick() {
        if (name == null || !storeDirty) {
            return;
        }
        if (++tickCounter % 600 != 0) {
            return;
        }
        Thread t = new Thread(ProjectMap::save, "chunkvault-mapsave");
        t.setDaemon(true);
        t.start();
    }

    private static String fileFor(String dimensionId) {
        return dimensionId.replace(':', '_').replace('/', '_') + ".cvm";
    }

    public static void save() {
        synchronized (SAVE_LOCK) {
            String project = name;
            if (project == null) {
                return;
            }
            try {
                Path dir = root().resolve(project).resolve("chunkvault_map");
                Files.createDirectories(dir);
                for (Map.Entry<String, Map<Long, MapCache.ChunkColors>> e : CHUNKS.entrySet()) {
                    if (!e.getValue().isEmpty()) {
                        write(dir.resolve(fileFor(e.getKey())), e.getKey(), e.getValue());
                    }
                }
                ContainerDatabase.flushNow();
                storeDirty = false;
            } catch (Exception ex) {
                System.err.println("[ChunkVault] Failed to save map for " + project + ": " + ex);
            }
        }
    }

    private static void write(Path file, String dimensionId, Map<Long, MapCache.ChunkColors> map) throws IOException {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Path bak = file.resolveSibling(file.getFileName() + ".bak");
        var entries = new ArrayList<>(map.entrySet());
        try (FileOutputStream fos = new FileOutputStream(tmp.toFile());
             GZIPOutputStream gzip = new GZIPOutputStream(new BufferedOutputStream(fos, 65536));
             DataOutputStream out = new DataOutputStream(new BufferedOutputStream(gzip, 65536))) {
            out.writeInt(MAGIC);
            out.writeUTF(dimensionId);
            out.writeInt(entries.size());
            for (var e : entries) {
                out.writeInt(MapCache.keyX(e.getKey()));
                out.writeInt(MapCache.keyZ(e.getKey()));
                for (int v : e.getValue().px) {
                    out.writeInt(v);
                }
            }
            out.flush();
            gzip.finish();
            fos.flush();
            fos.getFD().sync();
        }
        if (Files.isRegularFile(file)) {
            try {
                Files.move(file, bak, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException ignored) {
            }
        }
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void load(Path dir) {
        if (!Files.isDirectory(dir)) {
            return;
        }
        Set<String> baseNames = new LinkedHashSet<>();
        try (Stream<Path> files = Files.list(dir)) {
            for (Path f : (Iterable<Path>) files::iterator) {
                String fn = f.getFileName().toString();
                if (fn.endsWith(".cvm")) {
                    baseNames.add(fn);
                } else if (fn.endsWith(".cvm.bak")) {
                    baseNames.add(fn.substring(0, fn.length() - 4));
                } else if (fn.endsWith(".cvm.tmp")) {
                    baseNames.add(fn.substring(0, fn.length() - 4));
                }
            }
        } catch (Exception e) {
            System.err.println("[ChunkVault] Failed to read map directory " + dir + ": " + e);
            return;
        }
        for (String base : baseNames) {
            Path mainFile = dir.resolve(base);
            Path bakFile = dir.resolve(base + ".bak");
            Path tmpFile = dir.resolve(base + ".tmp");
            boolean ok = Files.isRegularFile(mainFile) && read(mainFile);
            if (!ok) {
                if (Files.isRegularFile(bakFile)) {
                    read(bakFile);
                }
                if (Files.isRegularFile(tmpFile)) {
                    read(tmpFile);
                }
                storeDirty = true;
            }
        }
    }

    private static boolean read(Path file) {
        try (DataInputStream in = new DataInputStream(
                new BufferedInputStream(new GZIPInputStream(Files.newInputStream(file)), 65536))) {
            if (in.readInt() != MAGIC) {
                return false;
            }
            String dimensionId = in.readUTF();
            int count = in.readInt();
            if (count < 0) {
                return false;
            }
            Map<Long, MapCache.ChunkColors> map = forDimension(dimensionId);
            Set<Long> dirty = dirtyChunks(dimensionId);
            Set<Long> regions = regionKeys(dimensionId);
            for (int i = 0; i < count; i++) {
                int cx = in.readInt();
                int cz = in.readInt();
                int[] px = new int[256];
                for (int k = 0; k < 256; k++) {
                    px[k] = in.readInt();
                }
                long key = MapCache.key(cx, cz);
                map.put(key, MapCache.fromPixels(px));
                dirty.add(key);
                regions.add(MapCache.key(cx >> 4, cz >> 4));
            }
            return true;
        } catch (Exception e) {
            System.err.println("[ChunkVault] Failed to read map file " + file + ": " + e);
            return false;
        }
    }

    public static boolean isRebuilding() {
        return REBUILDING.get();
    }

    public static boolean rebuildFromRegionFilesAsync(IntConsumer onComplete) {
        String project = name;
        if (project == null || !REBUILDING.compareAndSet(false, true)) {
            return false;
        }
        Thread t = new Thread(() -> {
            int restored = 0;
            try {
                Path projectDir = root().resolve(project);
                restored += scanRegionDir(projectDir.resolve("dimensions").resolve("minecraft").resolve("overworld").resolve("region"),
                        "minecraft:overworld", false);
                restored += scanRegionDir(projectDir.resolve("region"),
                        "minecraft:overworld", false);
                restored += scanRegionDir(projectDir.resolve("dimensions").resolve("minecraft").resolve("the_nether").resolve("region"),
                        "minecraft:the_nether", true);
                restored += scanRegionDir(projectDir.resolve("dimensions").resolve("minecraft").resolve("the_end").resolve("region"),
                        "minecraft:the_end", false);
                if (restored > 0 && project.equals(name)) {
                    session++;
                    storeDirty = true;
                    CHUNK_REV.incrementAndGet();
                    save();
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

    private static int scanRegionDir(Path regionDir, String dimensionId, boolean hasCeiling) {
        if (!Files.isDirectory(regionDir)) {
            return 0;
        }
        Map<Long, MapCache.ChunkColors> dimMap = forDimension(dimensionId);
        Set<Long> dirty = dirtyChunks(dimensionId);
        Set<Long> regions = regionKeys(dimensionId);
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
        for (Path mca : mcaFiles) {
            String fn = mca.getFileName().toString();
            String[] parts = fn.split("\\.");
            if (parts.length != 4) {
                continue;
            }
            int rx;
            int rz;
            try {
                rx = Integer.parseInt(parts[1]);
                rz = Integer.parseInt(parts[2]);
            } catch (NumberFormatException e) {
                continue;
            }
            try (SimpleRegionFile rf = new SimpleRegionFile(mca)) {
                for (int lz = 0; lz < 32; lz++) {
                    for (int lx = 0; lx < 32; lx++) {
                        int cx = rx * 32 + lx;
                        int cz = rz * 32 + lz;
                        long key = MapCache.key(cx, cz);
                        if (dimMap.containsKey(key)) {
                            continue;
                        }
                        byte[] raw = rf.readChunk(lx, lz);
                        if (raw == null || raw.length == 0) {
                            continue;
                        }
                        int[] px = renderChunkPixelsFromNbt(raw, hasCeiling, "minecraft:the_end".equals(dimensionId));
                        if (px == null) {
                            continue;
                        }
                        dimMap.put(key, MapCache.fromPixels(px));
                        dirty.add(key);
                        regions.add(MapCache.key(cx >> 4, cz >> 4));
                        restored++;
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return restored;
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
