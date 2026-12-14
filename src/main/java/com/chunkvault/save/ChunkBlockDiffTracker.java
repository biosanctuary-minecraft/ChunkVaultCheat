package com.chunkvault.save;

import com.chunkvault.gui.ProjectMap;
import com.chunkvault.state.ChunkVaultSettings;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.EmptyLevelChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/**
 * Tracks per-block differences between live world chunks and the saved/initial session baseline (.mca).
 * Highlights removed blocks (RED), added blocks (GREEN), and changed blocks (AMBER) in 3D and 2D map.
 */
public final class ChunkBlockDiffTracker {

    public enum DiffKind {
        REMOVED,
        ADDED,
        CHANGED
    }

    public record BlockDiff(int x, int y, int z, DiffKind kind) {}

    public record SectionSnapshot(String[] palette, short[] indices) {
        public String blockAt(int lx, int ly, int lz) {
            if (palette == null || palette.length == 0) {
                return AIR;
            }
            if (indices == null || palette.length == 1) {
                return palette[0];
            }
            int idx = (ly << 8) | (lz << 4) | lx;
            int palIdx = indices[idx] & 0xFFFF;
            return palIdx < palette.length ? palette[palIdx] : AIR;
        }
    }

    public record ChunkSnapshot(Map<Integer, SectionSnapshot> sections) {
        public String blockAt(int lx, int wy, int lz) {
            int sy = Math.floorDiv(wy, 16);
            SectionSnapshot sec = sections.get(sy);
            if (sec == null) {
                return AIR;
            }
            return sec.blockAt(lx, wy & 15, lz);
        }
    }

    private record ChunkKey(String dim, int cx, int cz) {}

    private static final class ChunkDiffData {
        final ConcurrentHashMap<BlockPos, DiffKind> blocks = new ConcurrentHashMap<>();
        final byte[] columnMask = new byte[256]; // 0=none, 1=CHANGED, 2=ADDED, 3=REMOVED

        void set(BlockPos pos, DiffKind kind) {
            int lx = pos.getX() & 15;
            int lz = pos.getZ() & 15;
            if (kind == null) {
                if (blocks.remove(pos) != null) {
                    recomputeColumn(lx, lz);
                }
            } else {
                blocks.put(pos, kind);
                byte code = maskCode(kind);
                int idx = (lz << 4) | lx;
                if (code > columnMask[idx]) {
                    columnMask[idx] = code;
                } else {
                    recomputeColumn(lx, lz);
                }
            }
        }

        void recomputeColumn(int lx, int lz) {
            byte best = 0;
            for (Map.Entry<BlockPos, DiffKind> e : blocks.entrySet()) {
                BlockPos p = e.getKey();
                if ((p.getX() & 15) == lx && (p.getZ() & 15) == lz) {
                    byte c = maskCode(e.getValue());
                    if (c > best) {
                        best = c;
                        if (best == 3) {
                            break;
                        }
                    }
                }
            }
            columnMask[(lz << 4) | lx] = best;
        }

        private static byte maskCode(DiffKind k) {
            return switch (k) {
                case CHANGED -> (byte) 1;
                case ADDED -> (byte) 2;
                case REMOVED -> (byte) 3;
            };
        }
    }

    private static final String AIR = "minecraft:air";
    private static final int MAX_BASELINES = 512;
    private static final int MAX_DIFFS_PER_CHUNK = 4096;
    private static final int CHUNKS_PER_TICK_BUDGET = 2;

    private static final ChunkBlockDiffTracker INSTANCE = new ChunkBlockDiffTracker();

    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "chunkvault-diff-io");
        t.setDaemon(true);
        return t;
    });

    private final Map<ChunkKey, ChunkSnapshot> baselines = new ConcurrentHashMap<>();
    private final Set<ChunkKey> pendingIo = ConcurrentHashMap.newKeySet();
    private final Queue<ChunkKey> pendingDiffQueue = new ConcurrentLinkedQueue<>();
    private final Set<ChunkKey> pendingDiffSet = ConcurrentHashMap.newKeySet();
    private final Map<ChunkKey, ChunkDiffData> chunkDiffs = new ConcurrentHashMap<>();

    private ChunkBlockDiffTracker() {}

    public static ChunkBlockDiffTracker get() {
        return INSTANCE;
    }

    public static String normalizeBlockId(String id) {
        if (id == null || id.isEmpty()
                || "minecraft:cave_air".equals(id)
                || "minecraft:void_air".equals(id)) {
            return AIR;
        }
        return id;
    }

    public static DiffKind classifyChange(String oldRaw, String newRaw) {
        String oldId = normalizeBlockId(oldRaw);
        String newId = normalizeBlockId(newRaw);
        if (oldId.equals(newId)) {
            return null;
        }
        // Filter ephemeral natural noise (snowfall, fire flicker, ice freeze, bubble columns)
        if (isAirSnowNoise(oldId, newId)
                || isAirFireNoise(oldId, newId)
                || isWaterIceNoise(oldId, newId)) {
            return null;
        }
        if (AIR.equals(newId)) {
            return DiffKind.REMOVED;
        }
        if (AIR.equals(oldId)) {
            return DiffKind.ADDED;
        }
        return DiffKind.CHANGED;
    }

    private static boolean isAirSnowNoise(String a, String b) {
        return (AIR.equals(a) && "minecraft:snow".equals(b))
                || (AIR.equals(b) && "minecraft:snow".equals(a));
    }

    private static boolean isAirFireNoise(String a, String b) {
        boolean aFire = "minecraft:fire".equals(a) || "minecraft:soul_fire".equals(a);
        boolean bFire = "minecraft:fire".equals(b) || "minecraft:soul_fire".equals(b);
        return (AIR.equals(a) && bFire) || (AIR.equals(b) && aFire);
    }

    private static boolean isWaterIceNoise(String a, String b) {
        boolean aWater = "minecraft:water".equals(a);
        boolean bWater = "minecraft:water".equals(b);
        boolean aAlt = "minecraft:ice".equals(a) || "minecraft:frosted_ice".equals(a) || "minecraft:bubble_column".equals(a);
        boolean bAlt = "minecraft:ice".equals(b) || "minecraft:frosted_ice".equals(b) || "minecraft:bubble_column".equals(b);
        return (aWater && bAlt) || (bWater && aAlt);
    }

    public static ChunkSnapshot decodeChunkBlocks(byte[] uncompressedNbtBytes) throws IOException {
        if (uncompressedNbtBytes == null || uncompressedNbtBytes.length == 0) {
            return new ChunkSnapshot(Map.of());
        }
        CompoundTag root = NbtIo.read(new DataInputStream(new ByteArrayInputStream(uncompressedNbtBytes)));
        if (root == null) {
            return new ChunkSnapshot(Map.of());
        }
        ListTag sectionsTag = root.getList("sections").orElse(null);
        if (sectionsTag == null || sectionsTag.isEmpty()) {
            return new ChunkSnapshot(Map.of());
        }
        Map<Integer, SectionSnapshot> sections = new HashMap<>(sectionsTag.size());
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
            int palSize = palTag.size();
            String[] palette = new String[palSize];
            for (int i = 0; i < palSize; i++) {
                if (palTag.get(i) instanceof CompoundTag pe) {
                    palette[i] = normalizeBlockId(pe.getString("Name").orElse(AIR)).intern();
                } else {
                    palette[i] = AIR;
                }
            }
            if (palSize == 1 || !(bs.get("data") instanceof LongArrayTag lat)) {
                sections.put(sy, new SectionSnapshot(palette, null));
                continue;
            }
            long[] data = lat.getAsLongArray();
            int bitsPerEntry = Math.max(4, 32 - Integer.numberOfLeadingZeros(palSize - 1));
            int entriesPerLong = Math.max(1, 64 / bitsPerEntry);
            long mask = (1L << bitsPerEntry) - 1L;
            short[] indices = new short[4096];
            for (int i = 0; i < 4096; i++) {
                int longIdx = i / entriesPerLong;
                if (longIdx >= data.length) {
                    break;
                }
                int bitOffset = (i % entriesPerLong) * bitsPerEntry;
                int palIdx = (int) ((data[longIdx] >>> bitOffset) & mask);
                indices[i] = (short) (palIdx < palSize ? palIdx : 0);
            }
            sections.put(sy, new SectionSnapshot(palette, indices));
        }
        return new ChunkSnapshot(Map.copyOf(sections));
    }

    public static String dimensionFromRegionFolder(String regionFolder) {
        if (regionFolder == null || regionFolder.isEmpty() || "region".equals(regionFolder)) {
            return "minecraft:overworld";
        }
        String norm = regionFolder.replace('\\', '/');
        if (norm.startsWith("dimensions/")) {
            String[] parts = norm.split("/");
            if (parts.length >= 3) {
                return parts[1] + ":" + parts[2];
            }
        }
        return "minecraft:overworld";
    }

    private static String regionFolderForDimension(String dim) {
        if (dim == null || dim.isEmpty()) {
            return "dimensions/minecraft/overworld/region";
        }
        int colon = dim.indexOf(':');
        String ns = colon >= 0 ? dim.substring(0, colon) : "minecraft";
        String path = colon >= 0 ? dim.substring(colon + 1) : dim;
        return "dimensions/" + ns + "/" + path + "/region";
    }

    public boolean needsBaseline(String dim, int cx, int cz) {
        return !baselines.containsKey(new ChunkKey(dim, cx, cz));
    }

    public void registerBaselineFromBytes(String dim, int cx, int cz, byte[] nbtBytes) {
        if (dim == null || nbtBytes == null || nbtBytes.length == 0) {
            return;
        }
        ChunkKey key = new ChunkKey(dim, cx, cz);
        if (baselines.containsKey(key)) {
            return;
        }
        try {
            ChunkSnapshot snap = decodeChunkBlocks(nbtBytes);
            storeBaseline(key, snap);
            enqueueDiff(key);
        } catch (Exception ignored) {
        }
    }

    private void storeBaseline(ChunkKey key, ChunkSnapshot snap) {
        if (baselines.size() > MAX_BASELINES) {
            baselines.clear();
            chunkDiffs.clear();
        }
        baselines.putIfAbsent(key, snap);
    }

    private void enqueueDiff(ChunkKey key) {
        if (pendingDiffSet.add(key)) {
            pendingDiffQueue.add(key);
        }
    }

    public void onChunkLoaded(ClientLevel level, int cx, int cz) {
        if (level == null || !ChunkVaultSettings.get().highlightChunkChanges()) {
            return;
        }
        String dim = level.dimension().identifier().toString();
        ChunkKey key = new ChunkKey(dim, cx, cz);
        if (baselines.containsKey(key)) {
            enqueueDiff(key);
            return;
        }
        if (!ProjectMap.isOpen() || !ProjectMap.hasChunk(dim, cx, cz)) {
            return;
        }
        Path activeDir = ProjectMap.activeDir();
        if (activeDir == null || !pendingIo.add(key)) {
            return;
        }
        ioExecutor.execute(() -> {
            try {
                byte[] bytes = readSavedChunkReadOnly(activeDir, dim, cx, cz);
                if (bytes != null) {
                    ChunkSnapshot snap = decodeChunkBlocks(bytes);
                    storeBaseline(key, snap);
                    enqueueDiff(key);
                }
            } catch (Exception ignored) {
            } finally {
                pendingIo.remove(key);
            }
        });
    }

    private static byte[] readSavedChunkReadOnly(Path projectDir, String dim, int cx, int cz) throws IOException {
        int rx = Math.floorDiv(cx, 32);
        int rz = Math.floorDiv(cz, 32);
        String name = "r." + rx + "." + rz + ".mca";
        Path mca = projectDir.resolve(regionFolderForDimension(dim)).resolve(name);
        if (!Files.isRegularFile(mca) && "minecraft:overworld".equals(dim)) {
            mca = projectDir.resolve("region").resolve(name);
        }
        if (!Files.isRegularFile(mca)) {
            return null;
        }
        int lx = Math.floorMod(cx, 32);
        int lz = Math.floorMod(cz, 32);
        int headerIdx = (lz * 32 + lx) * 4;
        try (FileChannel ch = FileChannel.open(mca, StandardOpenOption.READ)) {
            long fileLen = ch.size();
            if (fileLen < 8192L) {
                return null;
            }
            ByteBuffer hdr = ByteBuffer.allocate(4);
            ch.read(hdr, headerIdx);
            hdr.flip();
            if (hdr.remaining() < 4) {
                return null;
            }
            int packed = hdr.getInt();
            if (packed == 0) {
                return null;
            }
            int offset = packed >>> 8;
            int count = packed & 0xFF;
            long bytePos = (long) offset * 4096L;
            if (offset < 2 || count == 0 || bytePos + 5L > fileLen) {
                return null;
            }
            ByteBuffer meta = ByteBuffer.allocate(5);
            ch.read(meta, bytePos);
            meta.flip();
            if (meta.remaining() < 5) {
                return null;
            }
            int totalLen = meta.getInt();
            int compression = meta.get() & 0xFF;
            if (totalLen <= 1 || totalLen > count * 4096 || bytePos + 4L + totalLen > fileLen) {
                return null;
            }
            ByteBuffer payload = ByteBuffer.allocate(totalLen - 1);
            while (payload.hasRemaining()) {
                int r = ch.read(payload, bytePos + 5L + payload.position());
                if (r < 0) {
                    return null;
                }
            }
            byte[] compressed = payload.array();
            if (compression == 3) {
                return compressed;
            }
            InputStream raw = new ByteArrayInputStream(compressed);
            InputStream in = switch (compression) {
                case 1 -> new GZIPInputStream(raw);
                case 2 -> new InflaterInputStream(raw);
                default -> null;
            };
            if (in == null) {
                return null;
            }
            try (InputStream s = in) {
                return s.readAllBytes();
            }
        }
    }

    /**
     * Budgeted client-thread update comparing queued chunks against their baselines.
     */
    public void tick(Minecraft mc) {
        if (mc == null || mc.level == null || !ChunkVaultSettings.get().highlightChunkChanges()) {
            return;
        }
        ClientLevel level = mc.level;
        String dim = level.dimension().identifier().toString();
        int processed = 0;
        while (processed < CHUNKS_PER_TICK_BUDGET) {
            ChunkKey key = pendingDiffQueue.poll();
            if (key == null) {
                break;
            }
            pendingDiffSet.remove(key);
            if (!dim.equals(key.dim)) {
                continue;
            }
            ChunkSnapshot snap = baselines.get(key);
            if (snap == null) {
                continue;
            }
            LevelChunk chunk = level.getChunkSource().getChunk(key.cx, key.cz, false);
            if (chunk == null || chunk instanceof EmptyLevelChunk) {
                continue;
            }
            computeLiveChunkDiff(key, chunk, snap);
            processed++;
        }
    }

    private void computeLiveChunkDiff(ChunkKey key, LevelChunk chunk, ChunkSnapshot snap) {
        ChunkDiffData diffData = new ChunkDiffData();
        int minSec = chunk.getMinSectionY();
        LevelChunkSection[] sections = chunk.getSections();
        int baseX = key.cx << 4;
        int baseZ = key.cz << 4;
        int count = 0;

        for (int i = 0; i < sections.length && count < MAX_DIFFS_PER_CHUNK; i++) {
            int sy = minSec + i;
            LevelChunkSection liveSec = sections[i];
            SectionSnapshot oldSec = snap.sections().get(sy);
            boolean liveAir = liveSec == null || liveSec.hasOnlyAir();
            boolean oldAir = oldSec == null || (oldSec.palette().length == 1 && AIR.equals(oldSec.palette()[0]));
            if (liveAir && oldAir) {
                continue;
            }
            int baseY = sy << 4;
            for (int ly = 0; ly < 16 && count < MAX_DIFFS_PER_CHUNK; ly++) {
                int wy = baseY + ly;
                for (int lz = 0; lz < 16 && count < MAX_DIFFS_PER_CHUNK; lz++) {
                    for (int lx = 0; lx < 16 && count < MAX_DIFFS_PER_CHUNK; lx++) {
                        String oldId = oldSec == null ? AIR : oldSec.blockAt(lx, ly, lz);
                        String newId;
                        if (liveAir) {
                            newId = AIR;
                        } else {
                            BlockState st = liveSec.getBlockState(lx, ly, lz);
                            newId = st.isAir() ? AIR : BuiltInRegistries.BLOCK.getKey(st.getBlock()).toString();
                        }
                        DiffKind kind = classifyChange(oldId, newId);
                        if (kind != null) {
                            diffData.set(new BlockPos(baseX + lx, wy, baseZ + lz), kind);
                            count++;
                        }
                    }
                }
            }
        }
        if (diffData.blocks.isEmpty()) {
            chunkDiffs.remove(key);
        } else {
            chunkDiffs.put(key, diffData);
        }
    }

    public void onLiveBlockChanged(String dim, BlockPos pos, BlockState newState) {
        if (dim == null || pos == null || newState == null) {
            return;
        }
        ChunkKey key = new ChunkKey(dim, pos.getX() >> 4, pos.getZ() >> 4);
        ChunkSnapshot snap = baselines.get(key);
        if (snap == null) {
            return;
        }
        String oldId = snap.blockAt(pos.getX() & 15, pos.getY(), pos.getZ() & 15);
        String newId = newState.isAir() ? AIR : BuiltInRegistries.BLOCK.getKey(newState.getBlock()).toString();
        DiffKind kind = classifyChange(oldId, newId);
        ChunkDiffData data = chunkDiffs.get(key);
        if (data == null) {
            if (kind == null) {
                return;
            }
            data = chunkDiffs.computeIfAbsent(key, k -> new ChunkDiffData());
        }
        data.set(pos.immutable(), kind);
        if (data.blocks.isEmpty()) {
            chunkDiffs.remove(key, data);
        }
    }

    public void collectDiffsNear(String dim, double px, double py, double pz,
                                 double maxDistSq, List<BlockDiff> out, int maxTotal) {
        out.clear();
        if (dim == null || chunkDiffs.isEmpty()) {
            return;
        }
        int pcx = (int) Math.floor(px) >> 4;
        int pcz = (int) Math.floor(pz) >> 4;
        int chunkRadius = (int) Math.ceil(Math.sqrt(maxDistSq) / 16.0) + 1;
        for (int dx = -chunkRadius; dx <= chunkRadius && out.size() < maxTotal; dx++) {
            for (int dz = -chunkRadius; dz <= chunkRadius && out.size() < maxTotal; dz++) {
                ChunkDiffData data = chunkDiffs.get(new ChunkKey(dim, pcx + dx, pcz + dz));
                if (data == null || data.blocks.isEmpty()) {
                    continue;
                }
                for (Map.Entry<BlockPos, DiffKind> e : data.blocks.entrySet()) {
                    BlockPos p = e.getKey();
                    double bx = p.getX() + 0.5 - px;
                    double by = p.getY() + 0.5 - py;
                    double bz = p.getZ() + 0.5 - pz;
                    if (bx * bx + by * by + bz * bz <= maxDistSq) {
                        out.add(new BlockDiff(p.getX(), p.getY(), p.getZ(), e.getValue()));
                        if (out.size() >= maxTotal) {
                            break;
                        }
                    }
                }
            }
        }
    }

    public byte[] getColumnMask(String dim, int cx, int cz) {
        if (dim == null) {
            return null;
        }
        ChunkDiffData data = chunkDiffs.get(new ChunkKey(dim, cx, cz));
        return data == null ? null : data.columnMask;
    }

    public void clear() {
        baselines.clear();
        pendingIo.clear();
        pendingDiffQueue.clear();
        pendingDiffSet.clear();
        chunkDiffs.clear();
    }
}
