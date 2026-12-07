package com.chunkvault.save;

import com.chunkvault.gui.ProjectMap;
import com.chunkvault.state.BaseAreaStore;
import com.chunkvault.state.ChunkVaultSettings;
import com.chunkvault.state.MapPinFilter;
import com.chunkvault.state.PlayerPlacementTracker;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.NonNullList;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.Identifier;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.Container;
import net.minecraft.world.ContainerHelper;
import net.minecraft.world.Nameable;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChiseledBookShelfBlockEntity;
import net.minecraft.world.level.block.entity.EnderChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.storage.TagValueOutput;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.InflaterInputStream;

public final class ContainerDatabase {

    private static final int MAGIC_CVC2 = 0x43564332;
    private static final long SAVE_DEBOUNCE_MS = 10_000L;

    public static final String CAT_CHESTS = "chests";
    public static final String CAT_SHULKERS = "shulkers";
    public static final String CAT_ENDER = "ender";
    public static final String CAT_FURNACES = "furnaces";
    public static final String CAT_OTHER = "other";
    public static final String ORIGIN_PLAYER = "PLAYER";
    public static final String ORIGIN_UNKNOWN = "UNKNOWN";
    public static final String ORIGIN_NATURAL = "NATURAL";

    private static final Comparator<ContainerEntry> BY_Y_DESC =
            Comparator.comparingInt(ContainerEntry::y).reversed();

    private static final Map<String, String> DISPLAY_TITLE_CACHE = new ConcurrentHashMap<>();
    private static final Map<Block, Byte> ORIGIN_PATH_TAG_CACHE = new ConcurrentHashMap<>();
    private static final Map<Block, Boolean> TRACKED_BLOCK_CACHE = new ConcurrentHashMap<>();

    public record ContainerEntry(
            String key,
            String dimension,
            int x,
            int y,
            int z,
            String blockId,
            String customName,
            int slotCount,
            int filledSlots,
            long updatedAt,
            String chestType,
            BlockPos connectedPos,
            boolean opened,
            CompoundTag blockEntityTag,
            String origin
    ) {
        public boolean isNatural() {
            return ORIGIN_NATURAL.equals(origin);
        }

        public boolean isPlayer() {
            return ORIGIN_PLAYER.equals(origin);
        }

        public BlockPos pos() {
            return new BlockPos(x, y, z);
        }

        public int chunkX() {
            return x >> 4;
        }

        public int chunkZ() {
            return z >> 4;
        }

        public boolean isDoubleChest() {
            return connectedPos != null && ("left".equals(chestType) || "right".equals(chestType));
        }

        public String category() {
            String id = blockId == null ? "" : blockId.toLowerCase(Locale.ROOT);
            if (id.endsWith("shulker_box")) {
                return CAT_SHULKERS;
            }
            if (id.endsWith(":ender_chest")) {
                return CAT_ENDER;
            }
            if (id.contains("chest") || id.endsWith(":barrel")) {
                return CAT_CHESTS;
            }
            if (id.contains("furnace") || id.endsWith(":smoker")) {
                return CAT_FURNACES;
            }
            return CAT_OTHER;
        }

        public String displayTitle() {
            if (customName != null && !customName.isBlank()) {
                return customName;
            }
            if (blockId == null || blockId.isEmpty()) {
                return "";
            }
            return DISPLAY_TITLE_CACHE.computeIfAbsent(blockId, idStr -> {
                Identifier id = Identifier.tryParse(idStr);
                if (id != null) {
                    var opt = BuiltInRegistries.BLOCK.getOptional(id);
                    if (opt.isPresent()) {
                        Block block = opt.get();
                        return block.getName().getString();
                    }
                    var itemOpt = BuiltInRegistries.ITEM.getOptional(id);
                    if (itemOpt.isPresent()) {
                        return new ItemStack(itemOpt.get()).getHoverName().getString();
                    }
                }
                return idStr;
            });
        }
    }

    private static final Map<String, ContainerEntry> ENTRIES = new ConcurrentHashMap<>();
    private static final Object INDEX_LOCK = new Object();
    private static final Object WRITE_LOCK = new Object();
    private static final Map<String, Map<Long, List<ContainerEntry>>> BY_CHUNK = new ConcurrentHashMap<>();
    private static final Map<String, Map<Long, List<ContainerEntry>>> BY_COLUMN = new ConcurrentHashMap<>();
    private static volatile Path activeProjectDir;
    private static volatile boolean showUnopened = loadShowUnopenedPref();
    private static final AtomicInteger REVISION = new AtomicInteger();
    private static final AtomicBoolean SAVE_SCHEDULED = new AtomicBoolean();
    private static final AtomicBoolean REBUILDING = new AtomicBoolean();
    private static volatile int rebuildProgressPct;
    private static volatile boolean dirty;

    private static volatile CompoundTag lastEnderChestItemsTag;
    private static volatile int lastEnderChestFilledSlots;
    private static volatile long lastEnderChestUpdatedAt;

    private static final ScheduledExecutorService IO = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "chunkvault-containers-io");
        t.setDaemon(true);
        return t;
    });

    private ContainerDatabase() {}

    public static int revision() {
        return REVISION.get();
    }

    public static int totalCount() {
        return ENTRIES.size();
    }

    public static boolean isRebuilding() {
        return REBUILDING.get();
    }

    public static int rebuildProgressPercent() {
        return rebuildProgressPct;
    }

    public static boolean showUnopened() {
        return showUnopened;
    }

    public static boolean toggleShowUnopened() {
        setShowUnopened(!showUnopened);
        return showUnopened;
    }

    public static void setShowUnopened(boolean value) {
        if (showUnopened == value) {
            return;
        }
        showUnopened = value;
        saveShowUnopenedPref(showUnopened);
        REVISION.incrementAndGet();
    }

    private static Path prefsFile() {
        return FabricLoader.getInstance().getConfigDir().resolve("chunkvault_containers.properties");
    }

    private static boolean loadShowUnopenedPref() {
        try {
            Path f = prefsFile();
            if (!Files.isRegularFile(f)) {
                return true;
            }
            Properties p = new Properties();
            try (var in = Files.newInputStream(f)) {
                p.load(in);
            }
            return Boolean.parseBoolean(p.getProperty("showUnopened", "true"));
        } catch (Exception ignored) {
            return true;
        }
    }

    private static void saveShowUnopenedPref(boolean value) {
        IO.execute(() -> {
            try {
                Path f = prefsFile();
                Files.createDirectories(f.getParent());
                Properties p = new Properties();
                p.setProperty("showUnopened", Boolean.toString(value));
                Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
                try (var out = Files.newOutputStream(tmp)) {
                    p.store(out, "ChunkVault Container Preferences");
                }
                Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception ignored) {
            }
        });
    }

    private static String internSmall(String s) {
        return (s == null || s.isEmpty()) ? "" : s.intern();
    }

    public static String keyOf(String dimension, int x, int y, int z) {
        return dimension + "|" + x + "|" + y + "|" + z;
    }

    private static long packCoords(int a, int b) {
        return (((long) a) << 32) | (b & 0xFFFFFFFFL);
    }

    private static String blockIdOf(BlockEntity be) {
        return String.valueOf(BuiltInRegistries.BLOCK.getKey(be.getBlockState().getBlock())).intern();
    }

    public static void loadForProject(Path projectDir) {
        if (projectDir == null) {
            clear();
            return;
        }
        Path prevDir = activeProjectDir;
        if (prevDir != null && !prevDir.equals(projectDir)) {
            flushNow();
        }
        Map<String, ContainerEntry> loaded = new HashMap<>();
        Path mainFile = projectDir.resolve("chunkvault_containers.dat");
        Path bakFile = projectDir.resolve("chunkvault_containers.dat.bak");
        Path tmpFile = projectDir.resolve("chunkvault_containers.dat.tmp");

        boolean mainExists = Files.isRegularFile(mainFile);
        boolean loadedOk = false;
        boolean recoveredFromBackup = false;
        Map<String, ContainerEntry> partialFromMain = new HashMap<>();

        if (mainExists) {
            loadedOk = readFileInto(mainFile, loaded, partialFromMain);
        }
        if (!loadedOk) {
            if (mainExists) {
                try {
                    long mainSize = Files.size(mainFile);
                    if (mainSize > 0) {
                        Path corruptCopy = projectDir.resolve("chunkvault_containers.dat.corrupt");
                        Files.copy(mainFile, corruptCopy, StandardCopyOption.REPLACE_EXISTING);
                    }
                } catch (Exception ignored) {
                }
                System.err.println("[ChunkVault] chunkvault_containers.dat appears corrupted, trying backup...");
            }
            if (Files.isRegularFile(bakFile) && readFileInto(bakFile, loaded, null)) {
                loadedOk = true;
                recoveredFromBackup = true;
                System.err.println("[ChunkVault] Recovered containers from chunkvault_containers.dat.bak (" + loaded.size() + " entries)");
            } else if (Files.isRegularFile(tmpFile) && readFileInto(tmpFile, loaded, null)) {
                loadedOk = true;
                recoveredFromBackup = true;
                System.err.println("[ChunkVault] Recovered containers from chunkvault_containers.dat.tmp (" + loaded.size() + " entries)");
            } else if (!partialFromMain.isEmpty()) {
                loaded.putAll(partialFromMain);
                recoveredFromBackup = true;
                System.err.println("[ChunkVault] Salvaged partial containers from corrupted dat (" + loaded.size() + " entries)");
            }
        }

        synchronized (INDEX_LOCK) {
            boolean sameProject = projectDir.equals(activeProjectDir);
            if (!sameProject) {
                ENTRIES.clear();
                activeProjectDir = projectDir;
                dirty = false;
                ENTRIES.putAll(loaded);
            } else {
                for (var e : loaded.entrySet()) {
                    ENTRIES.putIfAbsent(e.getKey(), e.getValue());
                }
            }
            if (recoveredFromBackup && !loaded.isEmpty()) {
                dirty = true;
                scheduleSaveLocked();
            }
            rebuildIndexesLocked();
            REVISION.incrementAndGet();
        }
        reclassifyWithSeedAndBase();
        loadEnderChestSnapshot(projectDir);
    }

    public static void ensureLoaded(Path projectDir) {
        if (projectDir != null && !projectDir.equals(activeProjectDir)) {
            loadForProject(projectDir);
        }
    }

    public static void clear() {
        flushNow();
        synchronized (INDEX_LOCK) {
            ENTRIES.clear();
            activeProjectDir = null;
            dirty = false;
            lastEnderChestItemsTag = null;
            lastEnderChestFilledSlots = 0;
            lastEnderChestUpdatedAt = 0L;
            BY_CHUNK.clear();
            BY_COLUMN.clear();
            REVISION.incrementAndGet();
        }
    }

    public static void clearIfProject(Path projectDir) {
        if (projectDir == null || !samePath(projectDir, activeProjectDir)) {
            return;
        }
        flushNowIfProject(projectDir);
        synchronized (INDEX_LOCK) {
            if (!samePath(projectDir, activeProjectDir)) {
                return;
            }
            ENTRIES.clear();
            activeProjectDir = null;
            dirty = false;
            lastEnderChestItemsTag = null;
            lastEnderChestFilledSlots = 0;
            lastEnderChestUpdatedAt = 0L;
            BY_CHUNK.clear();
            BY_COLUMN.clear();
            REVISION.incrementAndGet();
        }
    }

    public static void flushAsync() {
        if (!dirty || activeProjectDir == null) {
            return;
        }
        IO.execute(ContainerDatabase::flushNow);
    }

    private static boolean samePath(Path a, Path b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        return a.toAbsolutePath().normalize().equals(b.toAbsolutePath().normalize());
    }

    public static void flushNowIfProject(Path projectDir) {
        if (projectDir == null || !samePath(projectDir, activeProjectDir)) {
            return;
        }
        Path targetDir;
        List<ContainerEntry> snapshot;
        synchronized (INDEX_LOCK) {
            if (!dirty || !samePath(projectDir, activeProjectDir)) {
                return;
            }
            SAVE_SCHEDULED.set(false);
            dirty = false;
            targetDir = activeProjectDir;
            snapshot = new ArrayList<>(ENTRIES.values());
        }
        writeFile(targetDir.resolve("chunkvault_containers.dat"), snapshot);
    }

    public static void flushNow() {
        Path targetDir;
        List<ContainerEntry> snapshot;
        synchronized (INDEX_LOCK) {
            SAVE_SCHEDULED.set(false);
            if (!dirty || activeProjectDir == null) {
                return;
            }
            dirty = false;
            targetDir = activeProjectDir;
            snapshot = new ArrayList<>(ENTRIES.values());
        }
        writeFile(targetDir.resolve("chunkvault_containers.dat"), snapshot);
    }

    public static void put(ClientLevel level, BlockEntity be) {
        try {
            ContainerEntry entry = buildEntry(level, be, true);
            if (entry == null) {
                return;
            }
            synchronized (INDEX_LOCK) {
                ContainerEntry prev = ENTRIES.get(entry.key());
                if (prev != null && prev.opened() && prev.blockId().equals(entry.blockId())
                        && !PlayerPlacementTracker.isPlayerPlaced(entry.dimension(), entry.x(), entry.y(), entry.z())) {
                    boolean changed = prev.filledSlots() != entry.filledSlots()
                            || !Objects.equals(prev.blockEntityTag(), entry.blockEntityTag());
                    if (changed) {
                        ChunkChangeLog.recordContainerChanged(
                                entry.dimension(), entry.x(), entry.y(), entry.z(),
                                entry.displayTitle(), prev.filledSlots(), entry.filledSlots());
                    }
                }
                ENTRIES.put(entry.key(), entry);
                indexSingleLocked(entry);
                REVISION.incrementAndGet();
                dirty = true;
                scheduleSaveLocked();
            }
        } catch (Throwable t) {
            System.err.println("[ChunkVault] Failed to store container at " + be.getBlockPos() + ": " + t);
        }
    }

    public static void putEnderChest(ClientLevel level, BlockEntity be, Container source) {
        try {
            String dimension = level.dimension().identifier().toString().intern();
            BlockPos pos = be.getBlockPos();
            String blockId = blockIdOf(be);
            CompoundTag tag = be.saveWithFullMetadata(level.registryAccess());
            NonNullList<ItemStack> items = NonNullList.withSize(27, ItemStack.EMPTY);
            int filled = 0;
            int count = Math.min(27, source.getContainerSize());
            for (int i = 0; i < count; i++) {
                ItemStack stack = source.getItem(i);
                if (!stack.isEmpty()) {
                    items.set(i, stack.copy());
                    filled++;
                }
            }
            TagValueOutput output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, level.registryAccess());
            ContainerHelper.saveAllItems(output, items);
            CompoundTag itemTag = output.buildResult();
            if (itemTag.contains("Items")) {
                tag.put("Items", itemTag.get("Items").copy());
            } else {
                tag.remove("Items");
            }
            long now = System.currentTimeMillis();
            lastEnderChestItemsTag = itemTag.copy();
            lastEnderChestFilledSlots = filled;
            lastEnderChestUpdatedAt = now;
            Path saveDir = activeProjectDir;
            if (saveDir != null) {
                final CompoundTag snap = itemTag.copy();
                final int snapFilled = filled;
                IO.execute(() -> saveEnderChestSnapshot(saveDir, snap, snapFilled, now));
            }

            String key = keyOf(dimension, pos.getX(), pos.getY(), pos.getZ());
            ContainerEntry entry = new ContainerEntry(
                    key, dimension, pos.getX(), pos.getY(), pos.getZ(),
                    blockId, "", 27, filled,
                    now, "", null, true, tag, ORIGIN_PLAYER
            );
            synchronized (INDEX_LOCK) {
                ENTRIES.put(entry.key(), entry);
                indexSingleLocked(entry);
                List<ContainerEntry> toUpdate = new ArrayList<>();
                for (ContainerEntry e : ENTRIES.values()) {
                    if (!e.key().equals(key) && isEnderChestId(e.blockId())) {
                        CompoundTag updTag = buildEnderChestTag(e.x(), e.y(), e.z(), lastEnderChestItemsTag);
                        toUpdate.add(new ContainerEntry(
                                e.key(), e.dimension(), e.x(), e.y(), e.z(),
                                e.blockId(), e.customName(), 27, filled,
                                now, "", null, true, updTag, e.origin()
                        ));
                    }
                }
                for (ContainerEntry upd : toUpdate) {
                    ENTRIES.put(upd.key(), upd);
                    indexSingleLocked(upd);
                }
                REVISION.incrementAndGet();
                dirty = true;
                scheduleSaveLocked();
            }
        } catch (Throwable t) {
            System.err.println("[ChunkVault] Failed to store ender chest at " + be.getBlockPos() + ": " + t);
        }
    }

    private static boolean isEnderChestId(String blockId) {
        return blockId != null && blockId.endsWith(":ender_chest");
    }

    private static CompoundTag buildEnderChestTag(int x, int y, int z, CompoundTag itemsContainer) {
        CompoundTag tag = new CompoundTag();
        tag.putString("id", "minecraft:ender_chest");
        tag.putInt("x", x);
        tag.putInt("y", y);
        tag.putInt("z", z);
        if (itemsContainer != null && itemsContainer.contains("Items")) {
            tag.put("Items", itemsContainer.get("Items").copy());
        }
        return tag;
    }

    private static void saveEnderChestSnapshot(Path projectDir, CompoundTag itemsTag, int filled, long updatedAt) {
        if (projectDir == null || itemsTag == null) {
            return;
        }
        try {
            CompoundTag root = new CompoundTag();
            root.putInt("FilledSlots", filled);
            root.putLong("UpdatedAt", updatedAt);
            if (itemsTag.contains("Items")) {
                root.put("Items", itemsTag.get("Items").copy());
            }
            Path file = projectDir.resolve("chunkvault_echest.nbt");
            Path tmp = projectDir.resolve("chunkvault_echest.nbt.tmp");
            Files.createDirectories(projectDir);
            NbtIo.writeCompressed(root, tmp);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception ignored) {
        }
    }

    private static void loadEnderChestSnapshot(Path projectDir) {
        if (projectDir == null) {
            return;
        }
        Path file = projectDir.resolve("chunkvault_echest.nbt");
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            CompoundTag root = NbtIo.readCompressed(file, net.minecraft.nbt.NbtAccounter.unlimitedHeap());
            if (root == null) {
                return;
            }
            int filled = root.getInt("FilledSlots").orElse(0);
            long updatedAt = root.getLong("UpdatedAt").orElse(System.currentTimeMillis());
            CompoundTag snap = new CompoundTag();
            if (root.contains("Items")) {
                snap.put("Items", root.get("Items").copy());
            }
            lastEnderChestItemsTag = snap;
            lastEnderChestFilledSlots = filled;
            lastEnderChestUpdatedAt = updatedAt;

            synchronized (INDEX_LOCK) {
                if (!samePath(projectDir, activeProjectDir)) {
                    return;
                }
                List<ContainerEntry> upgraded = new ArrayList<>();
                for (ContainerEntry e : ENTRIES.values()) {
                    if (isEnderChestId(e.blockId()) && !e.opened()) {
                        CompoundTag t = buildEnderChestTag(e.x(), e.y(), e.z(), snap);
                        upgraded.add(new ContainerEntry(
                                e.key(), e.dimension(), e.x(), e.y(), e.z(),
                                e.blockId(), e.customName(), 27, filled,
                                updatedAt, "", null, true, t, e.origin()
                        ));
                    }
                }
                if (!upgraded.isEmpty()) {
                    for (ContainerEntry u : upgraded) {
                        ENTRIES.put(u.key(), u);
                        indexSingleLocked(u);
                    }
                    REVISION.incrementAndGet();
                }
            }
        } catch (Exception ignored) {
        }
    }

    public static boolean isTrackedContainerBlock(Block b) {
        if (b == null || b == Blocks.AIR) {
            return false;
        }
        return TRACKED_BLOCK_CACHE.computeIfAbsent(b, blk -> {
            Identifier id = BuiltInRegistries.BLOCK.getKey(blk);
            return id != null && isRecoverableContainerId(id.toString());
        });
    }

    public static boolean removeAt(String dimension, BlockPos pos) {
        if (dimension == null || pos == null) {
            return false;
        }
        String key = keyOf(dimension, pos.getX(), pos.getY(), pos.getZ());
        if (!ENTRIES.containsKey(key)) {
            return false;
        }
        synchronized (INDEX_LOCK) {
            ContainerEntry removed = ENTRIES.remove(key);
            if (removed == null) {
                return false;
            }
            removeSingleLocked(removed);
            REVISION.incrementAndGet();
            dirty = true;
            scheduleSaveLocked();
            return true;
        }
    }

    public static boolean isItemFrameId(String blockId) {
        return "minecraft:item_frame".equals(blockId)
                || "minecraft:glow_item_frame".equals(blockId)
                || "minecraft:elytra".equals(blockId);
    }

    public static void syncNearbyElytraEntities(ClientLevel level, double px, double py, double pz, double maxDist,
                                                java.util.Set<String> liveKeys) {
        if (level == null || liveKeys == null) {
            return;
        }
        String dimension = level.dimension().identifier().toString();
        Map<Long, List<ContainerEntry>> dimChunks = BY_CHUNK.get(dimension);
        if (dimChunks == null || dimChunks.isEmpty()) {
            return;
        }
        double maxDistSq = maxDist * maxDist;
        int minCx = ((int) Math.floor(px - maxDist)) >> 4;
        int maxCx = ((int) Math.floor(px + maxDist)) >> 4;
        int minCz = ((int) Math.floor(pz - maxDist)) >> 4;
        int maxCz = ((int) Math.floor(pz + maxDist)) >> 4;

        List<ContainerEntry> stale = null;
        for (int cz = minCz; cz <= maxCz; cz++) {
            for (int cx = minCx; cx <= maxCx; cx++) {
                List<ContainerEntry> list = dimChunks.get(packCoords(cx, cz));
                if (list == null || list.isEmpty()) {
                    continue;
                }
                for (ContainerEntry e : list) {
                    if (!isItemFrameId(e.blockId()) || liveKeys.contains(e.key())) {
                        continue;
                    }
                    double dx = e.x() + 0.5 - px;
                    double dy = e.y() + 0.5 - py;
                    double dz = e.z() + 0.5 - pz;
                    if (dx * dx + dy * dy + dz * dz <= maxDistSq) {
                        if (stale == null) {
                            stale = new ArrayList<>();
                        }
                        stale.add(e);
                    }
                }
            }
        }
        if (stale != null) {
            synchronized (INDEX_LOCK) {
                for (ContainerEntry e : stale) {
                    ENTRIES.remove(e.key());
                    removeSingleLocked(e);
                }
                REVISION.incrementAndGet();
                dirty = true;
                scheduleSaveLocked();
            }
        }
    }

    public static String putItemFrame(ClientLevel level, BlockPos pos, String frameId, ItemStack stack) {
        if (level == null || pos == null || stack == null || stack.isEmpty()) {
            return null;
        }
        try {
            String dimension = level.dimension().identifier().toString().intern();
            String id = ((frameId == null || frameId.isEmpty()) ? "minecraft:item_frame" : frameId).intern();
            String key = keyOf(dimension, pos.getX(), pos.getY(), pos.getZ());
            NonNullList<ItemStack> items = NonNullList.withSize(1, ItemStack.EMPTY);
            items.set(0, stack.copy());
            TagValueOutput output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, level.registryAccess());
            ContainerHelper.saveAllItems(output, items);
            CompoundTag tag = output.buildResult();
            ContainerEntry existing = ENTRIES.get(key);
            if (existing != null && id.equals(existing.blockId()) && existing.opened()
                    && existing.blockEntityTag() != null && existing.blockEntityTag().equals(tag)) {
                return key;
            }
            ContainerEntry entry = new ContainerEntry(
                    key, dimension, pos.getX(), pos.getY(), pos.getZ(),
                    id, "", 1, 1,
                    System.currentTimeMillis(), "", null, true, tag, ORIGIN_NATURAL
            );
            synchronized (INDEX_LOCK) {
                ENTRIES.put(entry.key(), entry);
                indexSingleLocked(entry);
                REVISION.incrementAndGet();
                dirty = true;
                scheduleSaveLocked();
            }
            return key;
        } catch (Throwable t) {
            System.err.println("[ChunkVault] Failed to store item frame at " + pos + ": " + t);
            return null;
        }
    }

    public static void syncChunkContainers(ClientLevel level, LevelChunk chunk) {
        if (level == null || chunk == null) {
            return;
        }
        String dimension = level.dimension().identifier().toString().intern();
        int chunkX = chunk.getPos().x();
        int chunkZ = chunk.getPos().z();
        long chunkKey = packCoords(chunkX, chunkZ);

        Collection<BlockEntity> blockEntities = chunk.getBlockEntities().values();
        Map<String, String> liveBlockIds = null;
        List<ContainerEntry> toAdd = null;

        for (BlockEntity be : blockEntities) {
            if (be instanceof ChiseledBookShelfBlockEntity) {
                continue;
            }
            boolean isEnder = be instanceof EnderChestBlockEntity;
            if (!isEnder && (!(be instanceof Container container) || container.getContainerSize() < 3)) {
                continue;
            }
            BlockPos pos = be.getBlockPos();
            String key = keyOf(dimension, pos.getX(), pos.getY(), pos.getZ());
            String liveId = blockIdOf(be);
            if (liveBlockIds == null) {
                liveBlockIds = new HashMap<>();
            }
            liveBlockIds.put(key, liveId);

            ContainerEntry existing = ENTRIES.get(key);
            if (existing == null || !liveId.equals(existing.blockId())) {
                try {
                    ContainerEntry entry = buildEntry(level, be, false);
                    if (entry != null) {
                        if (toAdd == null) {
                            toAdd = new ArrayList<>();
                        }
                        toAdd.add(entry);
                    }
                } catch (Throwable ignored) {
                }
            }
        }

        Map<Long, List<ContainerEntry>> dimChunksCheck = BY_CHUNK.get(dimension);
        List<ContainerEntry> existingCheck = dimChunksCheck == null ? null : dimChunksCheck.get(chunkKey);
        if (toAdd == null && (existingCheck == null || existingCheck.isEmpty())) {
            return;
        }
        boolean chunkWasKnown = ProjectMap.hasChunk(dimension, chunkX, chunkZ);

        synchronized (INDEX_LOCK) {
            boolean changed = false;

            Map<Long, List<ContainerEntry>> dimChunks = BY_CHUNK.get(dimension);
            List<ContainerEntry> existingInChunk = dimChunks == null ? null : dimChunks.get(chunkKey);
            if (existingInChunk != null && !existingInChunk.isEmpty()) {
                List<ContainerEntry> stale = null;
                for (ContainerEntry e : existingInChunk) {
                    if (isItemFrameId(e.blockId())) {
                        continue;
                    }
                    String liveId = liveBlockIds == null ? null : liveBlockIds.get(e.key());
                    if (liveId == null || !liveId.equals(e.blockId())) {
                        if (stale == null) {
                            stale = new ArrayList<>();
                        }
                        stale.add(e);
                    }
                }
                if (stale != null) {
                    for (ContainerEntry e : stale) {
                        ENTRIES.remove(e.key());
                        removeSingleLocked(e);
                        changed = true;
                        if (chunkWasKnown
                                && !PlayerPlacementTracker.wasRecentlyBrokenByPlayer(dimension, e.x(), e.y(), e.z())
                                && !PlayerPlacementTracker.isPlayerPlaced(dimension, e.x(), e.y(), e.z())) {
                            ChunkChangeLog.recordContainerRemoved(dimension, e.x(), e.y(), e.z(), e.displayTitle());
                        }
                    }
                }
            }

            if (toAdd != null) {
                for (ContainerEntry e : toAdd) {
                    ContainerEntry cur = ENTRIES.get(e.key());
                    if (cur == null || !cur.blockId().equals(e.blockId())) {
                        ENTRIES.put(e.key(), e);
                        indexSingleLocked(e);
                        changed = true;
                        if (chunkWasKnown
                                && !PlayerPlacementTracker.isPlayerPlaced(dimension, e.x(), e.y(), e.z())) {
                            ChunkChangeLog.recordContainerAdded(dimension, e.x(), e.y(), e.z(), e.displayTitle());
                        }
                    }
                }
            }

            if (changed) {
                REVISION.incrementAndGet();
                dirty = true;
                scheduleSaveLocked();
            }
        }
    }

    public static void putUnopenedBatch(ClientLevel level, Collection<BlockEntity> blockEntities) {
        if (blockEntities == null || blockEntities.isEmpty()) {
            return;
        }
        List<ContainerEntry> added = null;
        String dimension = level.dimension().identifier().toString().intern();
        for (BlockEntity be : blockEntities) {
            if (be instanceof ChiseledBookShelfBlockEntity) {
                continue;
            }
            boolean isEnder = be instanceof EnderChestBlockEntity;
            if (!isEnder && (!(be instanceof Container container) || container.getContainerSize() < 3)) {
                continue;
            }
            BlockPos pos = be.getBlockPos();
            String key = keyOf(dimension, pos.getX(), pos.getY(), pos.getZ());
            if (ENTRIES.containsKey(key)) {
                continue;
            }
            try {
                ContainerEntry entry = buildEntry(level, be, false);
                if (entry != null) {
                    if (added == null) {
                        added = new ArrayList<>();
                    }
                    added.add(entry);
                }
            } catch (Throwable ignored) {
            }
        }
        if (added == null || added.isEmpty()) {
            return;
        }
        synchronized (INDEX_LOCK) {
            boolean changed = false;
            for (ContainerEntry e : added) {
                if (!ENTRIES.containsKey(e.key())) {
                    ENTRIES.put(e.key(), e);
                    indexSingleLocked(e);
                    changed = true;
                }
            }
            if (changed) {
                REVISION.incrementAndGet();
                dirty = true;
                scheduleSaveLocked();
            }
        }
    }

    private static ContainerEntry buildEntry(ClientLevel level, BlockEntity be, boolean opened) {
        CompoundTag tag = opened ? be.saveWithFullMetadata(level.registryAccess()) : null;
        String dimension = level.dimension().identifier().toString().intern();
        BlockPos pos = be.getBlockPos();
        BlockState state = be.getBlockState();
        String blockId = blockIdOf(be);

        String customName = "";
        if (be instanceof Nameable nameable && nameable.hasCustomName() && nameable.getCustomName() != null) {
            customName = nameable.getCustomName().getString();
        }
        if (customName.isEmpty() && tag != null) {
            customName = extractCustomName(tag);
        }

        int slotCount;
        int filledSlots = 0;
        if (be instanceof Container container) {
            slotCount = container.getContainerSize();
            if (opened) {
                for (int i = 0; i < slotCount; i++) {
                    if (!container.getItem(i).isEmpty()) {
                        filledSlots++;
                    }
                }
            }
        } else {
            slotCount = defaultSlotCount(blockId);
            filledSlots = (opened && tag != null) ? countItemsInTag(tag) : 0;
        }

        String chestType = "";
        BlockPos connectedPos = null;
        if (state.getBlock() instanceof ChestBlock) {
            ChestType type = state.getValue(ChestBlock.TYPE);
            chestType = internSmall(type.getSerializedName());
            if (type != ChestType.SINGLE) {
                connectedPos = pos.relative(ChestBlock.getConnectedDirection(state));
            }
        }

        String key = keyOf(dimension, pos.getX(), pos.getY(), pos.getZ());
        String origin = classifyOrigin(level, pos, blockId, chestType);
        boolean effOpened = opened;
        long updatedAt = System.currentTimeMillis();
        if (!opened && be instanceof EnderChestBlockEntity && lastEnderChestItemsTag != null) {
            effOpened = true;
            filledSlots = lastEnderChestFilledSlots;
            updatedAt = Math.max(updatedAt, lastEnderChestUpdatedAt);
            tag = buildEnderChestTag(pos.getX(), pos.getY(), pos.getZ(), lastEnderChestItemsTag);
        }
        return new ContainerEntry(
                key, dimension, pos.getX(), pos.getY(), pos.getZ(),
                blockId, customName, slotCount, filledSlots,
                updatedAt, chestType, connectedPos, effOpened, tag, origin
        );
    }

    private static String classifyOrigin(ClientLevel level, BlockPos pos, String blockId, String chestType) {
        String id = blockId == null ? "" : blockId.toLowerCase(Locale.ROOT);
        boolean isEnd = level != null && Level.END.equals(level.dimension());
        boolean isNether = level != null && Level.NETHER.equals(level.dimension());
        String dim = level != null ? level.dimension().identifier().toString() : null;
        if (pos != null && dim != null && PlayerPlacementTracker.isPlayerPlaced(dim, pos.getX(), pos.getY(), pos.getZ())) {
            return ORIGIN_PLAYER;
        }
        boolean insideBase = pos != null && dim != null && BaseAreaStore.state().isInsideAnyBase(pos, dim);

        if (id.endsWith("shulker_box") || id.endsWith(":crafter")) {
            return ORIGIN_PLAYER;
        }
        if (id.endsWith(":ender_chest") && !isEnd) {
            return ORIGIN_PLAYER;
        }
        boolean doubleChest = "left".equals(chestType) || "right".equals(chestType);
        if (insideBase) {
            return (id.endsWith(":trapped_chest") || id.endsWith(":hopper") || doubleChest)
                    ? ORIGIN_PLAYER
                    : ORIGIN_UNKNOWN;
        }
        if (level == null || pos == null) {
            if (id.endsWith(":trapped_chest") || id.endsWith(":hopper") || doubleChest) {
                return ORIGIN_PLAYER;
            }
            return ORIGIN_UNKNOWN;
        }

        int nearbyContainers = 0;
        int waterCount = 0;
        int mossyCobbleCount = 0;
        int cobbleCount = 0;
        boolean hasSpawner = false;
        boolean hasTrialBlock = false;
        boolean hasSculk = false;
        boolean hasStrongholdDirect = false;
        boolean hasIronBars = false;
        boolean hasStoneBricks = false;
        boolean hasCutSandstone = false;
        boolean hasOrangeTerracotta = false;
        boolean hasTntBelow = false;
        boolean hasCryingObsidian = false;
        boolean hasObsidian = false;
        boolean hasNetherRock = false;
        boolean hasNetherStructBrick = false;
        boolean hasMineshaftFence = false;
        boolean hasMineshaftTrackOrWeb = false;
        boolean hasEndCity = false;
        boolean hasVillage = false;

        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        int px = pos.getX();
        int py = pos.getY();
        int pz = pos.getZ();

        for (int dx = -7; dx <= 7; dx++) {
            for (int dz = -7; dz <= 7; dz++) {
                boolean near5 = Math.abs(dx) <= 5 && Math.abs(dz) <= 5;
                for (int dy = -3; dy <= 4; dy++) {
                    if (dx == 0 && dy == 0 && dz == 0) {
                        continue;
                    }
                    mpos.set(px + dx, py + dy, pz + dz);
                    BlockState st = level.getBlockState(mpos);
                    if (st.isAir()) {
                        continue;
                    }
                    Block b = st.getBlock();
                    if (near5 && dy >= -2 && dy <= 3) {
                        if (isContainerBlock(b)) {
                            nearbyContainers++;
                        }
                        if (!st.getFluidState().isEmpty() && b == Blocks.WATER) {
                            waterCount++;
                        }
                    }
                    if (b == Blocks.MOSSY_COBBLESTONE) {
                        mossyCobbleCount++;
                    } else if (b == Blocks.COBBLESTONE) {
                        cobbleCount++;
                    }
                    if (b == Blocks.SPAWNER || b == Blocks.TRIAL_SPAWNER || b == Blocks.VAULT) {
                        hasSpawner = true;
                    } else if (b == Blocks.TUFF_BRICKS || b == Blocks.CHISELED_TUFF_BRICKS) {
                        hasTrialBlock = true;
                    } else if (b == Blocks.SCULK || b == Blocks.SCULK_VEIN
                            || b == Blocks.SCULK_SENSOR || b == Blocks.SCULK_SHRIEKER
                            || b == Blocks.REINFORCED_DEEPSLATE) {
                        hasSculk = true;
                    } else if (b == Blocks.INFESTED_STONE_BRICKS || b == Blocks.END_PORTAL_FRAME) {
                        hasStrongholdDirect = true;
                    } else if (b == Blocks.IRON_BARS) {
                        hasIronBars = true;
                    } else if (b == Blocks.STONE_BRICKS) {
                        hasStoneBricks = true;
                    } else if (b == Blocks.CUT_SANDSTONE) {
                        hasCutSandstone = true;
                    } else if (dy < 0 && near5 && b == Blocks.TNT) {
                        hasTntBelow = true;
                    } else if (b == Blocks.CRYING_OBSIDIAN) {
                        hasCryingObsidian = true;
                    } else if (b == Blocks.OBSIDIAN) {
                        hasObsidian = true;
                    } else if (b == Blocks.NETHERRACK || b == Blocks.MAGMA_BLOCK) {
                        hasNetherRock = true;
                    } else if (b == Blocks.NETHER_BRICKS || b == Blocks.CHISELED_NETHER_BRICKS
                            || b == Blocks.POLISHED_BLACKSTONE_BRICKS || b == Blocks.GILDED_BLACKSTONE) {
                        hasNetherStructBrick = true;
                    } else if (b == Blocks.OAK_FENCE || b == Blocks.DARK_OAK_FENCE) {
                        hasMineshaftFence = true;
                    } else if (b instanceof net.minecraft.world.level.block.BaseRailBlock || b == Blocks.COBWEB) {
                        hasMineshaftTrackOrWeb = true;
                    } else if (isEnd && (b == Blocks.PURPUR_BLOCK || b == Blocks.PURPUR_PILLAR
                            || b == Blocks.END_STONE_BRICKS)) {
                        hasEndCity = true;
                    } else if (b == Blocks.BELL || b == Blocks.DIRT_PATH || b == Blocks.HAY_BLOCK
                            || b == Blocks.COMPOSTER || b == Blocks.LECTERN
                            || b == Blocks.FLETCHING_TABLE || b == Blocks.CARTOGRAPHY_TABLE
                            || b == Blocks.SMITHING_TABLE) {
                        hasVillage = true;
                    } else {
                        byte tag = originPathTag(b);
                        if (tag == 1) {
                            hasOrangeTerracotta = true;
                        } else if (tag == 2) {
                            hasTrialBlock = true;
                        }
                    }
                }
            }
        }

        boolean hasMonsterRoom = mossyCobbleCount >= 4 && cobbleCount >= 4;
        boolean hasMineshaft = py < 56 && hasMineshaftFence && hasMineshaftTrackOrWeb;
        boolean hasNetherStruct = isNether && hasNetherStructBrick;
        boolean hasStronghold = hasStrongholdDirect || (hasIronBars && hasStoneBricks);
        boolean hasDesertPyramid = (hasCutSandstone && hasOrangeTerracotta) || hasTntBelow;
        boolean hasRuinedPortal = hasCryingObsidian || (!isNether && hasObsidian && hasNetherRock);

        if (hasSpawner || hasMonsterRoom || hasMineshaft || hasNetherStruct || hasTrialBlock || hasSculk
                || hasStronghold || hasDesertPyramid || hasRuinedPortal || hasEndCity) {
            return ORIGIN_NATURAL;
        }
        if (id.endsWith(":trapped_chest") || id.endsWith(":hopper") || doubleChest) {
            return ORIGIN_PLAYER;
        }

        BlockState above = level.getBlockState(pos.above());
        BlockState below = level.getBlockState(pos.below());
        if (isContainerBlock(above.getBlock()) || isContainerBlock(below.getBlock())) {
            return ORIGIN_PLAYER;
        }

        BlockState self = level.getBlockState(pos);
        if (!self.getFluidState().isEmpty() || waterCount >= 16) {
            return ORIGIN_NATURAL;
        }

        boolean buriedBeach = isBeachBlock(above.getBlock())
                && isBeachBlock(level.getBlockState(pos.north()).getBlock())
                && isBeachBlock(level.getBlockState(pos.south()).getBlock())
                && isBeachBlock(level.getBlockState(pos.east()).getBlock())
                && isBeachBlock(level.getBlockState(pos.west()).getBlock());
        if (buriedBeach) {
            return ORIGIN_NATURAL;
        }

        if (nearbyContainers >= 3 && !hasVillage) {
            return ORIGIN_PLAYER;
        }
        String heuristic = hasVillage ? ORIGIN_NATURAL : ORIGIN_UNKNOWN;
        return resolveOriginWithBaseAndSeed(
                heuristic, false, false, doubleChest, effectiveWorldSeedOpt(), dim, px, py, pz
        );
    }

    public static OptionalLong effectiveWorldSeedOpt() {
        try {
            ChunkVaultSettings cfg = ChunkVaultSettings.get();
            OptionalLong bot = cfg.effectiveBotSeed();
            if (bot.isPresent()) return bot;
            if (cfg.autopilotStructureSeedSet()) return OptionalLong.of(cfg.autopilotStructureSeed());
            if (cfg.useSeed()) return OptionalLong.of(cfg.seed());
        } catch (Throwable ignored) {
        }
        return OptionalLong.empty();
    }

    /** Pure origin resolution rule prioritizing player-placement & BaseZones before world-seed structure classification. */
    public static String resolveOriginWithBaseAndSeed(
            String baseOrigin,
            boolean playerPlaced,
            boolean insideBaseZone,
            boolean doubleChest,
            OptionalLong seedOpt,
            String dim,
            int x,
            int y,
            int z
    ) {
        if (playerPlaced) return ORIGIN_PLAYER;
        if (insideBaseZone) {
            return ORIGIN_NATURAL.equals(baseOrigin) ? ORIGIN_UNKNOWN : (baseOrigin != null ? baseOrigin : ORIGIN_UNKNOWN);
        }
        if (ORIGIN_NATURAL.equals(baseOrigin)) return ORIGIN_NATURAL;
        if (ORIGIN_PLAYER.equals(baseOrigin) || doubleChest) {
            return ORIGIN_PLAYER;
        }
        if (seedOpt != null && seedOpt.isPresent() && dim != null
                && SeedStructureClassifier.isLikelyNaturalStructureAt(seedOpt.getAsLong(), dim, x, y, z)) {
            return ORIGIN_NATURAL;
        }
        return baseOrigin != null ? baseOrigin : ORIGIN_UNKNOWN;
    }

    /** Re-evaluates loaded container origins against current {@link BaseAreaStore} zones and world seed. */
    public static int reclassifyWithSeedAndBase() {
        OptionalLong seedOpt = effectiveWorldSeedOpt();
        BaseAreaStore.BaseState base = BaseAreaStore.state();
        int changed = 0;
        synchronized (INDEX_LOCK) {
            for (Map.Entry<String, ContainerEntry> mapEntry : ENTRIES.entrySet()) {
                ContainerEntry e = mapEntry.getValue();
                if (e == null) continue;
                String id = e.blockId() == null ? "" : e.blockId().toLowerCase(Locale.ROOT);
                if (id.endsWith("shulker_box") || id.endsWith(":crafter")) continue;
                boolean playerPlaced = PlayerPlacementTracker.isPlayerPlaced(e.dimension(), e.x(), e.y(), e.z());
                boolean inBase = base.isInsideAnyBase(e.pos(), e.dimension());
                boolean dbl = "left".equals(e.chestType()) || "right".equals(e.chestType());
                String resolved = resolveOriginWithBaseAndSeed(
                        e.origin(), playerPlaced, inBase, dbl, seedOpt, e.dimension(), e.x(), e.y(), e.z()
                );
                if (!resolved.equals(e.origin())) {
                    mapEntry.setValue(new ContainerEntry(
                            e.key(), e.dimension(), e.x(), e.y(), e.z(),
                            e.blockId(), e.customName(), e.slotCount(), e.filledSlots(),
                            e.updatedAt(), e.chestType(), e.connectedPos(), e.opened(),
                            e.blockEntityTag(), resolved
                    ));
                    changed++;
                }
            }
            if (changed > 0) {
                rebuildIndexesLocked();
                REVISION.incrementAndGet();
            }
        }
        return changed;
    }

    private static byte originPathTag(Block b) {
        Byte cached = ORIGIN_PATH_TAG_CACHE.get(b);
        if (cached != null) {
            return cached;
        }
        String path = BuiltInRegistries.BLOCK.getKey(b).getPath();
        byte tag = 0;
        if (path.equals("orange_terracotta")) {
            tag = 1;
        } else if (path.equals("waxed_oxidized_copper")
                || path.contains("copper_grate")
                || path.contains("copper_bulb")) {
            tag = 2;
        }
        ORIGIN_PATH_TAG_CACHE.put(b, tag);
        return tag;
    }

    private static boolean isBeachBlock(Block b) {
        return b == Blocks.SAND || b == Blocks.GRAVEL || b == Blocks.SANDSTONE || b == Blocks.RED_SAND;
    }

    private static boolean isContainerBlock(Block b) {
        return b == Blocks.CHEST
                || b == Blocks.TRAPPED_CHEST
                || b == Blocks.BARREL
                || b == Blocks.HOPPER
                || b == Blocks.ENDER_CHEST
                || b instanceof net.minecraft.world.level.block.ShulkerBoxBlock;
    }

    public static CompoundTag overrideFor(ClientLevel level, BlockPos pos, BlockEntity be) {
        if (be instanceof EnderChestBlockEntity) {
            return null;
        }
        String key = keyOf(level.dimension().identifier().toString(), pos.getX(), pos.getY(), pos.getZ());
        ContainerEntry entry = ENTRIES.get(key);
        if (entry == null || !entry.opened() || entry.blockEntityTag() == null || !entry.blockId().equals(blockIdOf(be))) {
            return null;
        }
        return entry.blockEntityTag().copy();
    }

    public static ContainerEntry get(String key) {
        return key == null ? null : ENTRIES.get(key);
    }

    public static ContainerEntry partnerOf(ContainerEntry entry) {
        if (entry == null || entry.connectedPos() == null) {
            return null;
        }
        BlockPos cp = entry.connectedPos();
        return ENTRIES.get(keyOf(entry.dimension(), cp.getX(), cp.getY(), cp.getZ()));
    }

    public static boolean isSecondaryHalf(ContainerEntry entry) {
        ContainerEntry partner = partnerOf(entry);
        if (partner == null) {
            return false;
        }
        if ("left".equals(entry.chestType()) && "right".equals(partner.chestType())) {
            return true;
        }
        if ("right".equals(entry.chestType()) && "left".equals(partner.chestType())) {
            return false;
        }
        return entry.key().compareTo(partner.key()) > 0;
    }

    public static List<ContainerEntry> all() {
        return new ArrayList<>(ENTRIES.values());
    }

    public static List<ContainerEntry> inDimension(String dimension) {
        List<ContainerEntry> result = new ArrayList<>();
        for (ContainerEntry e : ENTRIES.values()) {
            if (e.dimension().equals(dimension)) {
                result.add(e);
            }
        }
        return result;
    }

    public static List<ContainerEntry> inChunkRange(String dimension, int minCx, int maxCx, int minCz, int maxCz) {
        Map<Long, List<ContainerEntry>> dimMap = BY_CHUNK.get(dimension);
        if (dimMap == null || dimMap.isEmpty()) {
            return List.of();
        }
        List<ContainerEntry> out = new ArrayList<>();
        long area = (long) (maxCx - minCx + 1) * (long) (maxCz - minCz + 1);
        if (area <= dimMap.size() * 2L) {
            for (int cz = minCz; cz <= maxCz; cz++) {
                for (int cx = minCx; cx <= maxCx; cx++) {
                    List<ContainerEntry> list = dimMap.get(packCoords(cx, cz));
                    if (list != null) {
                        out.addAll(list);
                    }
                }
            }
        } else {
            for (List<ContainerEntry> list : dimMap.values()) {
                if (list.isEmpty()) {
                    continue;
                }
                ContainerEntry first = list.get(0);
                int cx = first.chunkX();
                int cz = first.chunkZ();
                if (cx >= minCx && cx <= maxCx && cz >= minCz && cz <= maxCz) {
                    out.addAll(list);
                }
            }
        }
        return out;
    }

    public static List<ContainerEntry> atColumn(String dimension, int x, int z) {
        Map<Long, List<ContainerEntry>> dimMap = BY_COLUMN.get(dimension);
        if (dimMap == null) {
            return List.of();
        }
        List<ContainerEntry> list = dimMap.get(packCoords(x, z));
        return list == null ? List.of() : list;
    }

    public static int colorFor(ContainerEntry entry) {
        int base;
        if (isItemFrameId(entry.blockId())) {
            base = 0xFFFF55FF;
        } else if (entry.blockId() != null && entry.blockId().endsWith(":ender_chest")) {
            base = 0xFF28B8A8;
        } else if (CAT_SHULKERS.equals(entry.category())) {
            base = MapPinFilter.shulkerColorRgb(entry.blockId());
        } else {
            base = switch (entry.category()) {
                case CAT_FURNACES -> 0xFFB8C0CC;
                case CAT_OTHER -> 0xFF55CCFF;
                default -> 0xFFFFB830;
            };
        }
        if (!entry.opened()) {
            int r = ((base >> 16) & 0xFF) * 6 / 10;
            int g = ((base >> 8) & 0xFF) * 6 / 10;
            int b = (base & 0xFF) * 6 / 10;
            return 0xFF000000 | (r << 16) | (g << 8) | b;
        }
        return base;
    }

    public static int trimToArea(String dimension, int minCx, int maxCx, int minCz, int maxCz) {
        int removed = 0;
        synchronized (INDEX_LOCK) {
            var it = ENTRIES.entrySet().iterator();
            while (it.hasNext()) {
                ContainerEntry e = it.next().getValue();
                if (e.dimension().equals(dimension)
                        && (e.chunkX() < minCx || e.chunkX() > maxCx || e.chunkZ() < minCz || e.chunkZ() > maxCz)) {
                    it.remove();
                    removed++;
                }
            }
            if (removed > 0) {
                rebuildIndexesLocked();
                REVISION.incrementAndGet();
                dirty = true;
                scheduleSaveLocked();
            }
        }
        return removed;
    }

    private static void removeSingleLocked(ContainerEntry entry) {
        String dim = entry.dimension();
        long chunkKey = packCoords(entry.chunkX(), entry.chunkZ());
        Map<Long, List<ContainerEntry>> dimChunks = BY_CHUNK.get(dim);
        if (dimChunks != null) {
            List<ContainerEntry> prev = dimChunks.get(chunkKey);
            if (prev != null) {
                List<ContainerEntry> next = new ArrayList<>(prev.size());
                for (ContainerEntry e : prev) {
                    if (!e.key().equals(entry.key())) {
                        next.add(e);
                    }
                }
                if (next.isEmpty()) {
                    dimChunks.remove(chunkKey);
                } else {
                    dimChunks.put(chunkKey, List.copyOf(next));
                }
            }
        }

        long colKey = packCoords(entry.x(), entry.z());
        Map<Long, List<ContainerEntry>> dimCols = BY_COLUMN.get(dim);
        if (dimCols != null) {
            List<ContainerEntry> prev = dimCols.get(colKey);
            if (prev != null) {
                List<ContainerEntry> next = new ArrayList<>(prev.size());
                for (ContainerEntry e : prev) {
                    if (!e.key().equals(entry.key())) {
                        next.add(e);
                    }
                }
                if (next.isEmpty()) {
                    dimCols.remove(colKey);
                } else {
                    dimCols.put(colKey, List.copyOf(next));
                }
            }
        }
    }

    private static void indexSingleLocked(ContainerEntry entry) {
        String dim = entry.dimension();
        long chunkKey = packCoords(entry.chunkX(), entry.chunkZ());
        Map<Long, List<ContainerEntry>> dimChunks = BY_CHUNK.computeIfAbsent(dim, k -> new ConcurrentHashMap<>());
        List<ContainerEntry> prevChunk = dimChunks.get(chunkKey);
        List<ContainerEntry> nextChunk = new ArrayList<>(prevChunk == null ? 1 : prevChunk.size() + 1);
        if (prevChunk != null) {
            for (ContainerEntry e : prevChunk) {
                if (!e.key().equals(entry.key())) {
                    nextChunk.add(e);
                }
            }
        }
        nextChunk.add(entry);
        dimChunks.put(chunkKey, List.copyOf(nextChunk));

        long colKey = packCoords(entry.x(), entry.z());
        Map<Long, List<ContainerEntry>> dimCols = BY_COLUMN.computeIfAbsent(dim, k -> new ConcurrentHashMap<>());
        List<ContainerEntry> prevCol = dimCols.get(colKey);
        List<ContainerEntry> nextCol = new ArrayList<>(prevCol == null ? 1 : prevCol.size() + 1);
        if (prevCol != null) {
            for (ContainerEntry e : prevCol) {
                if (!e.key().equals(entry.key())) {
                    nextCol.add(e);
                }
            }
        }
        nextCol.add(entry);
        nextCol.sort(BY_Y_DESC);
        dimCols.put(colKey, List.copyOf(nextCol));
    }

    private static void rebuildIndexesLocked() {
        BY_CHUNK.clear();
        BY_COLUMN.clear();
        Map<String, Map<Long, List<ContainerEntry>>> chunks = new HashMap<>();
        Map<String, Map<Long, List<ContainerEntry>>> columns = new HashMap<>();

        for (ContainerEntry e : ENTRIES.values()) {
            chunks.computeIfAbsent(e.dimension(), k -> new HashMap<>())
                    .computeIfAbsent(packCoords(e.chunkX(), e.chunkZ()), k -> new ArrayList<>())
                    .add(e);
            columns.computeIfAbsent(e.dimension(), k -> new HashMap<>())
                    .computeIfAbsent(packCoords(e.x(), e.z()), k -> new ArrayList<>())
                    .add(e);
        }

        for (var dimEntry : chunks.entrySet()) {
            Map<Long, List<ContainerEntry>> target = new ConcurrentHashMap<>(dimEntry.getValue().size());
            for (var cEntry : dimEntry.getValue().entrySet()) {
                target.put(cEntry.getKey(), List.copyOf(cEntry.getValue()));
            }
            BY_CHUNK.put(dimEntry.getKey(), target);
        }

        for (var dimEntry : columns.entrySet()) {
            Map<Long, List<ContainerEntry>> target = new ConcurrentHashMap<>(dimEntry.getValue().size());
            for (var cEntry : dimEntry.getValue().entrySet()) {
                List<ContainerEntry> list = cEntry.getValue();
                if (list.size() > 1) {
                    list.sort(BY_Y_DESC);
                }
                target.put(cEntry.getKey(), List.copyOf(list));
            }
            BY_COLUMN.put(dimEntry.getKey(), target);
        }
    }

    private static void scheduleSaveLocked() {
        if (activeProjectDir == null) {
            return;
        }
        if (SAVE_SCHEDULED.compareAndSet(false, true)) {
            IO.schedule(ContainerDatabase::runScheduledSave, SAVE_DEBOUNCE_MS, TimeUnit.MILLISECONDS);
        }
    }

    private static void runScheduledSave() {
        Path targetDir;
        List<ContainerEntry> snapshot;
        synchronized (INDEX_LOCK) {
            SAVE_SCHEDULED.set(false);
            if (!dirty || activeProjectDir == null) {
                return;
            }
            dirty = false;
            targetDir = activeProjectDir;
            snapshot = new ArrayList<>(ENTRIES.values());
        }
        writeFile(targetDir.resolve("chunkvault_containers.dat"), snapshot);
    }

    private static void writeFile(Path file, List<ContainerEntry> entries) {
        synchronized (WRITE_LOCK) {
            try {
                Files.createDirectories(file.getParent());
                Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
                Path bak = file.resolveSibling(file.getFileName() + ".bak");
                // Streaming GZIP format (CVC2) with fsync before atomic swap so NTFS power loss cannot zero the file
                try (FileOutputStream fos = new FileOutputStream(tmp.toFile());
                     BufferedOutputStream bos = new BufferedOutputStream(fos, 65536)) {
                    bos.write((MAGIC_CVC2 >>> 24) & 0xFF);
                    bos.write((MAGIC_CVC2 >>> 16) & 0xFF);
                    bos.write((MAGIC_CVC2 >>> 8) & 0xFF);
                    bos.write(MAGIC_CVC2 & 0xFF);
                    GZIPOutputStream gz = new GZIPOutputStream(bos, 32768);
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(gz, 65536));
                    out.writeInt(entries.size());
                    for (ContainerEntry e : entries) {
                        out.writeUTF(e.dimension());
                        out.writeInt(e.x());
                        out.writeInt(e.y());
                        out.writeInt(e.z());
                        out.writeUTF(e.blockId() == null ? "" : e.blockId());
                        out.writeUTF(e.customName() == null ? "" : e.customName());
                        out.writeInt(e.slotCount());
                        out.writeInt(e.filledSlots());
                        out.writeLong(e.updatedAt());
                        out.writeUTF(e.chestType() == null ? "" : e.chestType());
                        out.writeUTF(e.origin() == null ? ORIGIN_UNKNOWN : e.origin());
                        int flags = 0;
                        if (e.opened()) flags |= 1;
                        if (e.connectedPos() != null) flags |= 2;
                        boolean writeTag = e.opened() && e.blockEntityTag() != null;
                        if (writeTag) flags |= 4;
                        out.writeByte(flags);
                        if (e.connectedPos() != null) {
                            out.writeInt(e.connectedPos().getX());
                            out.writeInt(e.connectedPos().getY());
                            out.writeInt(e.connectedPos().getZ());
                        }
                        if (writeTag) {
                            NbtIo.write(e.blockEntityTag(), out);
                        }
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
                    } catch (Exception ignored) {
                    }
                }
                try {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (Exception e) {
                System.err.println("[ChunkVault] Failed to write chunkvault_containers.dat: " + e);
            }
        }
    }

    private static boolean readFileInto(Path file, Map<String, ContainerEntry> target,
                                        Map<String, ContainerEntry> partialTarget) {
        if (!Files.isRegularFile(file)) {
            return false;
        }
        long fallbackTime = 0L;
        try {
            fallbackTime = Files.getLastModifiedTime(file).toMillis();
        } catch (Exception ignored) {
        }
        Map<String, ContainerEntry> parsed = new HashMap<>();
        try (BufferedInputStream bis = new BufferedInputStream(Files.newInputStream(file), 65536)) {
            bis.mark(4);
            int b0 = bis.read();
            int b1 = bis.read();
            int b2 = bis.read();
            int b3 = bis.read();
            if (b3 < 0) {
                return false;
            }
            int magic = ((b0 & 0xFF) << 24) | ((b1 & 0xFF) << 16) | ((b2 & 0xFF) << 8) | (b3 & 0xFF);
            if (magic == MAGIC_CVC2) {
                try (DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(bis, 32768), 65536))) {
                    int count = in.readInt();
                    if (count < 0 || count > 20_000_000) {
                        return false;
                    }
                    for (int i = 0; i < count; i++) {
                        String dim = internSmall(in.readUTF());
                        int x = in.readInt();
                        int y = in.readInt();
                        int z = in.readInt();
                        String blockId = internSmall(in.readUTF());
                        String customName = in.readUTF();
                        int slotCount = in.readInt();
                        int filledSlots = in.readInt();
                        long updatedAt = in.readLong();
                        String chestType = internSmall(in.readUTF());
                        String origin = internSmall(in.readUTF());
                        int flags = in.readUnsignedByte();
                        boolean opened = (flags & 1) != 0;
                        BlockPos conn = null;
                        if ((flags & 2) != 0) {
                            conn = new BlockPos(in.readInt(), in.readInt(), in.readInt());
                        }
                        CompoundTag tag = null;
                        if ((flags & 4) != 0) {
                            tag = NbtIo.read(in);
                        }
                        String key = keyOf(dim, x, y, z);
                        parsed.put(key, new ContainerEntry(
                                key, dim, x, y, z, blockId, customName,
                                slotCount, filledSlots, updatedAt, chestType, conn, opened,
                                opened ? tag : null, origin.isEmpty() ? ORIGIN_UNKNOWN : origin
                        ));
                    }
                }
                target.putAll(parsed);
                return true;
            }

            // Legacy uncompressed NBT format fallback
            bis.reset();
            try (DataInputStream dis = new DataInputStream(bis)) {
                CompoundTag root = NbtIo.read(dis);
                if (root == null) {
                    return false;
                }
                for (String key : root.keySet()) {
                    CompoundTag entryTag = root.getCompound(key).orElse(null);
                    if (entryTag == null) {
                        continue;
                    }
                    String type = internSmall(entryTag.getString("type").orElse(""));
                    CompoundTag data = entryTag.getCompound("data").orElse(null);
                    if (type.isEmpty()) {
                        continue;
                    }
                    int p1 = key.indexOf('|');
                    int p2 = p1 < 0 ? -1 : key.indexOf('|', p1 + 1);
                    int p3 = p2 < 0 ? -1 : key.indexOf('|', p2 + 1);
                    if (p1 < 0 || p2 < 0 || p3 < 0) {
                        continue;
                    }
                    String dim = internSmall(key.substring(0, p1));
                    int x;
                    int y;
                    int z;
                    try {
                        x = Integer.parseInt(key, p1 + 1, p2, 10);
                        y = Integer.parseInt(key, p2 + 1, p3, 10);
                        z = Integer.parseInt(key, p3 + 1, key.length(), 10);
                    } catch (NumberFormatException ignored) {
                        continue;
                    }
                    String customName = entryTag.getString("customName").orElse("");
                    if (customName.isEmpty() && data != null) {
                        customName = extractCustomName(data);
                    }
                    int slotCount = entryTag.getInt("slotCount").orElse(defaultSlotCount(type));
                    boolean opened = entryTag.getBoolean("opened").orElse(true);
                    int filledSlots = entryTag.getInt("filledSlots").orElse((opened && data != null) ? countItemsInTag(data) : 0);
                    long updatedAt = entryTag.getLong("updatedAt").orElse(fallbackTime);
                    String chestType = internSmall(entryTag.getString("chestType").orElse(""));
                    BlockPos connectedPos = null;
                    if (entryTag.contains("connX") && entryTag.contains("connY") && entryTag.contains("connZ")) {
                        connectedPos = new BlockPos(
                                entryTag.getInt("connX").orElse(0),
                                entryTag.getInt("connY").orElse(0),
                                entryTag.getInt("connZ").orElse(0)
                        );
                    }
                    String origin = internSmall(entryTag.getString("origin").orElse(ORIGIN_UNKNOWN));
                    // Drop heavy NBT for unopened containers to cut RAM by 80-90%
                    CompoundTag keptTag = opened ? data : null;
                    if (opened && keptTag == null) {
                        continue;
                    }
                    parsed.put(key, new ContainerEntry(
                            key, dim, x, y, z, type, customName,
                            slotCount, filledSlots, updatedAt, chestType, connectedPos, opened,
                            keptTag, origin.isEmpty() ? ORIGIN_UNKNOWN : origin
                    ));
                }
            }
            target.putAll(parsed);
            return true;
        } catch (Exception e) {
            System.err.println("[ChunkVault] Failed to read chunkvault_containers.dat (" + file.getFileName() + "): " + e);
            if (partialTarget != null && !parsed.isEmpty()) {
                partialTarget.putAll(parsed);
            }
            return false;
        }
    }

    private static int defaultSlotCount(String blockId) {
        String id = blockId == null ? "" : blockId.toLowerCase(Locale.ROOT);
        if (id.contains("furnace") || id.endsWith(":smoker")) {
            return 3;
        }
        if (id.endsWith(":hopper") || id.endsWith(":brewing_stand")) {
            return 5;
        }
        if (id.endsWith(":dispenser") || id.endsWith(":dropper") || id.endsWith(":crafter")) {
            return 9;
        }
        return 27;
    }

    private static int countItemsInTag(CompoundTag tag) {
        ListTag list = tag.getList("Items").orElse(null);
        return list == null ? 0 : list.size();
    }

    private static String extractCustomName(CompoundTag tag) {
        String s = tag.getString("CustomName").orElse("");
        if (!s.isEmpty()) {
            if (s.startsWith("\"") && s.endsWith("\"") && s.length() >= 2) {
                return s.substring(1, s.length() - 1);
            }
            return s;
        }
        CompoundTag c = tag.getCompound("CustomName").orElse(null);
        if (c != null) {
            return c.getString("text").orElse("");
        }
        return "";
    }

    private record McaTask(Path file, String dimensionId) {}

    private record ChunkSectorEntry(int offset, int count) {}

    private record SectionPaletteInfo(
            int secY,
            String[] blockIds,
            String[] chestTypes,
            String[] facings,
            long[] data,
            int bits,
            int perLong,
            long mask,
            int originFlags
    ) {}

    private static final int ORG_FLAG_SPAWNER = 1;
    private static final int ORG_FLAG_TRIAL = 2;
    private static final int ORG_FLAG_SCULK = 4;
    private static final int ORG_FLAG_STRONGHOLD = 8;
    private static final int ORG_FLAG_IRON_BARS = 16;
    private static final int ORG_FLAG_STONE_BRICKS = 32;
    private static final int ORG_FLAG_CUT_SANDSTONE = 64;
    private static final int ORG_FLAG_ORANGE_TERRACOTTA = 128;
    private static final int ORG_FLAG_TNT = 256;
    private static final int ORG_FLAG_CRYING_OBSIDIAN = 512;
    private static final int ORG_FLAG_OBSIDIAN = 1024;
    private static final int ORG_FLAG_NETHER_ROCK = 2048;
    private static final int ORG_FLAG_END_CITY = 4096;
    private static final int ORG_FLAG_VILLAGE = 8192;

    private static final byte[][] CONTAINER_HINTS = {
            "chest".getBytes(StandardCharsets.US_ASCII),
            "shulker".getBytes(StandardCharsets.US_ASCII),
            "barrel".getBytes(StandardCharsets.US_ASCII),
            "furnace".getBytes(StandardCharsets.US_ASCII),
            "smoker".getBytes(StandardCharsets.US_ASCII),
            "hopper".getBytes(StandardCharsets.US_ASCII),
            "dispenser".getBytes(StandardCharsets.US_ASCII),
            "dropper".getBytes(StandardCharsets.US_ASCII),
            "crafter".getBytes(StandardCharsets.US_ASCII),
            "brewing_stand".getBytes(StandardCharsets.US_ASCII)
    };

    public static boolean rebuildFromRegionFilesAsync(Path projectDir, IntConsumer onComplete) {
        Path dir = projectDir != null ? projectDir : activeProjectDir;
        if (dir == null || !REBUILDING.compareAndSet(false, true)) {
            return false;
        }
        rebuildProgressPct = 0;
        Thread t = new Thread(() -> {
            int restored = 0;
            ExecutorService pool = null;
            try {
                List<McaTask> tasks = discoverMcaTasks(dir);
                if (!tasks.isEmpty()) {
                    int totalFiles = tasks.size();
                    AtomicInteger doneFiles = new AtomicInteger();
                    int threads = Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors()));
                    AtomicInteger workerId = new AtomicInteger();
                    pool = Executors.newFixedThreadPool(threads, r -> {
                        Thread wt = new Thread(r, "chunkvault-containers-scan-" + workerId.incrementAndGet());
                        wt.setDaemon(true);
                        return wt;
                    });
                    Map<String, ContainerEntry> recovered = new ConcurrentHashMap<>();
                    List<Future<?>> futures = new ArrayList<>(totalFiles);
                    for (McaTask task : tasks) {
                        futures.add(pool.submit(() -> {
                            scanMcaFileForContainers(task.file(), task.dimensionId(), recovered);
                            int done = doneFiles.incrementAndGet();
                            rebuildProgressPct = (int) Math.min(99L, (done * 100L) / totalFiles);
                        }));
                    }
                    for (Future<?> f : futures) {
                        try {
                            f.get();
                        } catch (Exception ignored) {
                        }
                    }

                    if (!recovered.isEmpty()) {
                        Path flushDir = null;
                        synchronized (INDEX_LOCK) {
                            if (activeProjectDir == null) {
                                activeProjectDir = dir;
                            }
                            if (samePath(dir, activeProjectDir)) {
                                for (ContainerEntry e : recovered.values()) {
                                    ContainerEntry cur = ENTRIES.get(e.key());
                                    if (cur == null || (!cur.opened() && e.opened())) {
                                        ENTRIES.put(e.key(), e);
                                        restored++;
                                    }
                                }
                                if (restored > 0) {
                                    rebuildIndexesLocked();
                                    REVISION.incrementAndGet();
                                    dirty = true;
                                    flushDir = activeProjectDir;
                                }
                            }
                        }
                        if (restored > 0 && flushDir != null) {
                            flushNowIfProject(flushDir);
                        }
                    }
                }
            } catch (Exception e) {
                System.err.println("[ChunkVault] Failed to rebuild containers from .mca files: " + e);
            } finally {
                if (pool != null) {
                    pool.shutdownNow();
                }
                rebuildProgressPct = 100;
                REBUILDING.set(false);
                int result = restored;
                if (onComplete != null) {
                    Minecraft mc = Minecraft.getInstance();
                    if (mc != null) {
                        mc.execute(() -> onComplete.accept(result));
                    } else {
                        onComplete.accept(result);
                    }
                }
            }
        }, "chunkvault-containers-rebuild");
        t.setDaemon(true);
        t.start();
        return true;
    }

    private static List<McaTask> discoverMcaTasks(Path projectDir) {
        List<McaTask> tasks = new ArrayList<>();
        Set<Path> seenDirs = new HashSet<>();
        addMcaDir(projectDir.resolve("dimensions").resolve("minecraft").resolve("overworld").resolve("region"),
                "minecraft:overworld", seenDirs, tasks);
        addMcaDir(projectDir.resolve("region"), "minecraft:overworld", seenDirs, tasks);
        addMcaDir(projectDir.resolve("dimensions").resolve("minecraft").resolve("the_nether").resolve("region"),
                "minecraft:the_nether", seenDirs, tasks);
        addMcaDir(projectDir.resolve("DIM-1").resolve("region"), "minecraft:the_nether", seenDirs, tasks);
        addMcaDir(projectDir.resolve("dimensions").resolve("minecraft").resolve("the_end").resolve("region"),
                "minecraft:the_end", seenDirs, tasks);
        addMcaDir(projectDir.resolve("DIM1").resolve("region"), "minecraft:the_end", seenDirs, tasks);

        Path dimsRoot = projectDir.resolve("dimensions");
        if (Files.isDirectory(dimsRoot)) {
            try (Stream<Path> nsStream = Files.list(dimsRoot)) {
                for (Path nsDir : (Iterable<Path>) nsStream::iterator) {
                    if (!Files.isDirectory(nsDir)) {
                        continue;
                    }
                    String ns = nsDir.getFileName().toString();
                    try (Stream<Path> dimStream = Files.list(nsDir)) {
                        for (Path dimDir : (Iterable<Path>) dimStream::iterator) {
                            if (!Files.isDirectory(dimDir)) {
                                continue;
                            }
                            String dimId = (ns + ":" + dimDir.getFileName().toString()).intern();
                            addMcaDir(dimDir.resolve("region"), dimId, seenDirs, tasks);
                        }
                    } catch (IOException ignored) {
                    }
                }
            } catch (IOException ignored) {
            }
        }
        return tasks;
    }

    private static void addMcaDir(Path regionDir, String dimensionId, Set<Path> seenDirs, List<McaTask> out) {
        if (!Files.isDirectory(regionDir)) {
            return;
        }
        Path norm = regionDir.toAbsolutePath().normalize();
        if (!seenDirs.add(norm)) {
            return;
        }
        try (Stream<Path> s = Files.list(regionDir)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                String fn = p.getFileName().toString();
                if (fn.startsWith("r.") && fn.endsWith(".mca") && Files.isRegularFile(p)) {
                    out.add(new McaTask(p, dimensionId.intern()));
                }
            }
        } catch (IOException ignored) {
        }
    }

    private static void scanMcaFileForContainers(Path mcaFile, String dimensionId,
                                                 Map<String, ContainerEntry> recovered) {
        long fallbackTime = 0L;
        try {
            fallbackTime = Files.getLastModifiedTime(mcaFile).toMillis();
        } catch (Exception ignored) {
        }
        try (RandomAccessFile raf = new RandomAccessFile(mcaFile.toFile(), "r")) {
            long fileLen = raf.length();
            if (fileLen < 8192L) {
                return;
            }
            byte[] header = new byte[4096];
            raf.readFully(header);
            List<ChunkSectorEntry> sectors = new ArrayList<>(64);
            for (int i = 0; i < 1024; i++) {
                int p = i << 2;
                int packed = ((header[p] & 0xFF) << 24)
                        | ((header[p + 1] & 0xFF) << 16)
                        | ((header[p + 2] & 0xFF) << 8)
                        | (header[p + 3] & 0xFF);
                if (packed == 0) {
                    continue;
                }
                int offset = packed >>> 8;
                int count = packed & 0xFF;
                if (offset >= 2 && count > 0) {
                    sectors.add(new ChunkSectorEntry(offset, count));
                }
            }
            if (sectors.isEmpty()) {
                return;
            }
            sectors.sort(Comparator.comparingInt(ChunkSectorEntry::offset));

            ByteArrayOutputStream decompressBuf = new ByteArrayOutputStream(32768);
            byte[] ioBuf = new byte[8192];
            for (ChunkSectorEntry sec : sectors) {
                long bytePos = (long) sec.offset() * 4096L;
                if (bytePos + 5L > fileLen) {
                    continue;
                }
                try {
                    raf.seek(bytePos);
                    int totalLen = raf.readInt();
                    if (totalLen <= 1 || totalLen > sec.count() * 4096 || bytePos + 4L + totalLen > fileLen) {
                        continue;
                    }
                    int compression = raf.readByte() & 0xFF;
                    int compLen = totalLen - 1;
                    byte[] compBytes = new byte[compLen];
                    raf.readFully(compBytes);

                    byte[] raw;
                    if (compression == 3) {
                        raw = compBytes;
                    } else {
                        decompressBuf.reset();
                        InputStream src = new ByteArrayInputStream(compBytes);
                        try (InputStream in = compression == 1
                                ? new GZIPInputStream(src, 8192)
                                : (compression == 2 ? new InflaterInputStream(src) : null)) {
                            if (in == null) {
                                continue;
                            }
                            int n;
                            while ((n = in.read(ioBuf)) >= 0) {
                                decompressBuf.write(ioBuf, 0, n);
                            }
                        }
                        raw = decompressBuf.toByteArray();
                    }
                    if (!mightContainContainer(raw)) {
                        continue;
                    }
                    extractContainersFromChunkNbt(raw, dimensionId, fallbackTime, recovered);
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean mightContainContainer(byte[] raw) {
        if (raw == null || raw.length < 32) {
            return false;
        }
        for (byte[] hint : CONTAINER_HINTS) {
            if (containsAsciiBytes(raw, hint)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsAsciiBytes(byte[] haystack, byte[] needle) {
        int limit = haystack.length - needle.length;
        byte first = needle[0];
        for (int i = 0; i <= limit; i++) {
            if (haystack[i] != first) {
                continue;
            }
            boolean match = true;
            for (int j = 1; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    match = false;
                    break;
                }
            }
            if (match) {
                return true;
            }
        }
        return false;
    }

    private static void extractContainersFromChunkNbt(byte[] raw, String dimensionId, long fallbackTime,
                                                      Map<String, ContainerEntry> recovered) throws IOException {
        CompoundTag root = NbtIo.read(new DataInputStream(new ByteArrayInputStream(raw)));
        if (root == null) {
            return;
        }
        ListTag blockEntities = root.getList("block_entities").orElse(null);
        if (blockEntities == null || blockEntities.isEmpty()) {
            return;
        }

        List<CompoundTag> matchingBe = null;
        for (Tag t : blockEntities) {
            if (!(t instanceof CompoundTag be)) {
                continue;
            }
            String beId = normalizeBlockId(be.getString("id").orElse(""));
            if (!isRecoverableContainerId(beId)) {
                continue;
            }
            if (matchingBe == null) {
                matchingBe = new ArrayList<>(4);
            }
            matchingBe.add(be);
        }
        if (matchingBe == null || matchingBe.isEmpty()) {
            return;
        }

        Map<Integer, SectionPaletteInfo> sections = decodeSectionsForRecovery(root);
        int containerCountInChunk = matchingBe.size();

        for (CompoundTag be : matchingBe) {
            if (!be.contains("x") || !be.contains("y") || !be.contains("z")) {
                continue;
            }
            int x = be.getInt("x").orElse(0);
            int y = be.getInt("y").orElse(0);
            int z = be.getInt("z").orElse(0);
            String beId = normalizeBlockId(be.getString("id").orElse(""));

            SectionPaletteInfo secInfo = sections.get(y >> 4);
            String blockId = beId;
            String chestType = "";
            BlockPos connectedPos = null;

            int palIdx = lookupPaletteIndex(secInfo, x & 15, y & 15, z & 15);
            if (palIdx >= 0) {
                String stateId = secInfo.blockIds()[palIdx];
                if (isRecoverableContainerId(stateId)) {
                    blockId = stateId;
                }
                String rawType = secInfo.chestTypes()[palIdx];
                if (rawType != null && !rawType.isEmpty()) {
                    chestType = internSmall(rawType);
                    if (!"single".equals(chestType)) {
                        String facingStr = secInfo.facings()[palIdx];
                        Direction facing = facingStr == null ? null : Direction.byName(facingStr);
                        if (facing != null && facing.getAxis().isHorizontal()) {
                            Direction connDir = "left".equals(chestType)
                                    ? facing.getClockWise()
                                    : facing.getCounterClockWise();
                            connectedPos = new BlockPos(x, y, z).relative(connDir);
                        }
                    }
                }
            }

            String customName = extractCustomName(be);
            int slotCount = defaultSlotCount(blockId);
            int filledSlots = countItemsInTag(be);
            boolean opened = filledSlots > 0;
            CompoundTag keptTag = opened ? be : null;
            long recTime = fallbackTime;
            if (!opened && isEnderChestId(blockId) && lastEnderChestItemsTag != null) {
                opened = true;
                filledSlots = lastEnderChestFilledSlots;
                recTime = Math.max(fallbackTime, lastEnderChestUpdatedAt);
                keptTag = buildEnderChestTag(x, y, z, lastEnderChestItemsTag);
            }
            String origin = classifyRecoveredOrigin(dimensionId, blockId, chestType, y >> 4,
                    containerCountInChunk, sections);

            String key = keyOf(dimensionId, x, y, z);
            ContainerEntry entry = new ContainerEntry(
                    key, dimensionId, x, y, z, blockId, customName,
                    slotCount, filledSlots, recTime, chestType, connectedPos,
                    opened, keptTag, origin
            );
            recovered.merge(key, entry, (a, b) -> (!a.opened() && b.opened()) ? b : a);
        }
    }

    private static String normalizeBlockId(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String lower = raw.toLowerCase(Locale.ROOT);
        if (lower.indexOf(':') < 0) {
            lower = "minecraft:" + lower;
        }
        return internSmall(lower);
    }

    private static boolean isRecoverableContainerId(String blockId) {
        if (blockId == null || blockId.isEmpty() || blockId.endsWith(":chiseled_bookshelf")) {
            return false;
        }
        return blockId.endsWith(":chest")
                || blockId.endsWith(":trapped_chest")
                || blockId.endsWith(":barrel")
                || blockId.endsWith("shulker_box")
                || blockId.endsWith(":ender_chest")
                || blockId.endsWith(":furnace")
                || blockId.endsWith(":blast_furnace")
                || blockId.endsWith(":smoker")
                || blockId.endsWith(":hopper")
                || blockId.endsWith(":dispenser")
                || blockId.endsWith(":dropper")
                || blockId.endsWith(":crafter")
                || blockId.endsWith(":brewing_stand");
    }

    private static Map<Integer, SectionPaletteInfo> decodeSectionsForRecovery(CompoundTag root) {
        Map<Integer, SectionPaletteInfo> map = new HashMap<>();
        ListTag sectionsTag = root.getList("sections").orElse(null);
        if (sectionsTag == null || sectionsTag.isEmpty()) {
            return map;
        }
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
            int size = palTag.size();
            String[] blockIds = new String[size];
            String[] chestTypes = new String[size];
            String[] facings = new String[size];
            int orgFlags = 0;

            for (int i = 0; i < size; i++) {
                if (!(palTag.get(i) instanceof CompoundTag pe)) {
                    blockIds[i] = "";
                    continue;
                }
                String name = normalizeBlockId(pe.getString("Name").orElse(""));
                blockIds[i] = name;
                orgFlags |= originFlagForBlockId(name);

                CompoundTag props = pe.getCompound("Properties").orElse(null);
                if (props != null) {
                    String type = props.getString("type").orElse("");
                    if (!type.isEmpty()) {
                        chestTypes[i] = internSmall(type);
                    }
                    String facing = props.getString("facing").orElse("");
                    if (!facing.isEmpty()) {
                        facings[i] = internSmall(facing);
                    }
                }
            }

            long[] data = null;
            int bits = 0;
            int perLong = 1;
            long mask = 0L;
            if (size > 1) {
                if (bs.get("data") instanceof LongArrayTag lat) {
                    data = lat.getAsLongArray();
                }
                bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(size - 1));
                perLong = 64 / bits;
                mask = (1L << bits) - 1L;
            }
            map.put(sy, new SectionPaletteInfo(sy, blockIds, chestTypes, facings, data, bits, perLong, mask, orgFlags));
        }
        return map;
    }

    private static int lookupPaletteIndex(SectionPaletteInfo sec, int lx, int ly, int lz) {
        if (sec == null || sec.blockIds().length == 0) {
            return -1;
        }
        if (sec.blockIds().length == 1) {
            return 0;
        }
        if (sec.data() == null || sec.data().length == 0) {
            return -1;
        }
        int bIdx = ((ly << 4) | lz) << 4 | lx;
        int longIdx = bIdx / sec.perLong();
        if (longIdx >= sec.data().length) {
            return -1;
        }
        int bitOff = (bIdx % sec.perLong()) * sec.bits();
        int pIdx = (int) ((sec.data()[longIdx] >>> bitOff) & sec.mask());
        return (pIdx >= 0 && pIdx < sec.blockIds().length) ? pIdx : -1;
    }

    private static int originFlagForBlockId(String id) {
        return switch (id) {
            case "minecraft:spawner", "minecraft:trial_spawner", "minecraft:vault" -> ORG_FLAG_SPAWNER;
            case "minecraft:tuff_bricks", "minecraft:chiseled_tuff_bricks",
                 "minecraft:waxed_oxidized_copper" -> ORG_FLAG_TRIAL;
            case "minecraft:sculk", "minecraft:sculk_vein", "minecraft:sculk_sensor",
                 "minecraft:sculk_shrieker", "minecraft:reinforced_deepslate" -> ORG_FLAG_SCULK;
            case "minecraft:infested_stone_bricks", "minecraft:end_portal_frame" -> ORG_FLAG_STRONGHOLD;
            case "minecraft:iron_bars" -> ORG_FLAG_IRON_BARS;
            case "minecraft:stone_bricks" -> ORG_FLAG_STONE_BRICKS;
            case "minecraft:cut_sandstone" -> ORG_FLAG_CUT_SANDSTONE;
            case "minecraft:orange_terracotta" -> ORG_FLAG_ORANGE_TERRACOTTA;
            case "minecraft:tnt" -> ORG_FLAG_TNT;
            case "minecraft:crying_obsidian" -> ORG_FLAG_CRYING_OBSIDIAN;
            case "minecraft:obsidian" -> ORG_FLAG_OBSIDIAN;
            case "minecraft:netherrack", "minecraft:magma_block" -> ORG_FLAG_NETHER_ROCK;
            case "minecraft:purpur_block", "minecraft:purpur_pillar",
                 "minecraft:end_stone_bricks" -> ORG_FLAG_END_CITY;
            case "minecraft:bell", "minecraft:dirt_path", "minecraft:hay_block",
                 "minecraft:composter", "minecraft:lectern", "minecraft:fletching_table",
                 "minecraft:cartography_table", "minecraft:smithing_table" -> ORG_FLAG_VILLAGE;
            default -> {
                if (id.contains("copper_grate") || id.contains("copper_bulb")) {
                    yield ORG_FLAG_TRIAL;
                }
                yield 0;
            }
        };
    }

    private static String classifyRecoveredOrigin(String dimensionId, String blockId, String chestType,
                                                int secY, int containerCountInChunk,
                                                Map<Integer, SectionPaletteInfo> sections) {
        boolean isEnd = "minecraft:the_end".equals(dimensionId);
        boolean isNether = "minecraft:the_nether".equals(dimensionId);
        if (blockId.endsWith("shulker_box") || blockId.endsWith(":crafter")) {
            return ORIGIN_PLAYER;
        }
        if (blockId.endsWith(":ender_chest") && !isEnd) {
            return ORIGIN_PLAYER;
        }

        int combined = 0;
        for (int dy = -1; dy <= 1; dy++) {
            SectionPaletteInfo info = sections.get(secY + dy);
            if (info != null) {
                combined |= info.originFlags();
            }
        }
        boolean hasSpawner = (combined & ORG_FLAG_SPAWNER) != 0;
        boolean hasTrial = (combined & ORG_FLAG_TRIAL) != 0;
        boolean hasSculk = (combined & ORG_FLAG_SCULK) != 0;
        boolean hasStronghold = (combined & ORG_FLAG_STRONGHOLD) != 0
                || ((combined & ORG_FLAG_IRON_BARS) != 0 && (combined & ORG_FLAG_STONE_BRICKS) != 0);
        boolean hasPyramid = ((combined & ORG_FLAG_CUT_SANDSTONE) != 0 && (combined & ORG_FLAG_ORANGE_TERRACOTTA) != 0)
                || (combined & ORG_FLAG_TNT) != 0;
        boolean hasRuinedPortal = (combined & ORG_FLAG_CRYING_OBSIDIAN) != 0
                || (!isNether && (combined & ORG_FLAG_OBSIDIAN) != 0 && (combined & ORG_FLAG_NETHER_ROCK) != 0);
        boolean hasEndCity = isEnd && (combined & ORG_FLAG_END_CITY) != 0;
        boolean hasVillage = (combined & ORG_FLAG_VILLAGE) != 0;

        if (hasSpawner || hasTrial || hasSculk || hasStronghold || hasPyramid || hasRuinedPortal || hasEndCity) {
            return ORIGIN_NATURAL;
        }
        if (blockId.endsWith(":trapped_chest") || blockId.endsWith(":hopper")
                || "left".equals(chestType) || "right".equals(chestType)) {
            return ORIGIN_PLAYER;
        }
        if (containerCountInChunk >= 3 && !hasVillage) {
            return ORIGIN_PLAYER;
        }
        if (hasVillage) {
            return ORIGIN_NATURAL;
        }
        return ORIGIN_UNKNOWN;
    }
}
