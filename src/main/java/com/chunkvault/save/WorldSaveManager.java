package com.chunkvault.save;

import com.chunkvault.autopilot.BaseFinder;
import com.chunkvault.gui.MapCache;
import com.chunkvault.gui.ProjectMap;
import com.chunkvault.state.AreaPlan;
import com.chunkvault.state.ChunkVaultSettings;
import net.minecraft.SharedConstants;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.Container;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.storage.TagValueOutput;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class WorldSaveManager {

    private static final int MAX_OPEN_REGIONS = 64;
    private static final int COMPACT_PENDING_THRESHOLD = 256;
    private static final double ENTITY_EVICT_DIST_SQ = 96.0 * 96.0;

    private record EntityRecord(String entitiesFolder, int chunkX, int chunkZ, double x, double z, CompoundTag tag, boolean dirty) {
        EntityRecord markClean() {
            return dirty ? new EntityRecord(entitiesFolder, chunkX, chunkZ, x, z, tag, false) : this;
        }
    }

    private record PendingChunk(String regionFolder, int chunkX, int chunkZ, CompoundTag tag, byte[] serialized) {}

    private final Path rootDir;
    private final Path gameDir;
    private final String levelName;

    private final LinkedHashMap<String, SimpleRegionFile> openRegions = new LinkedHashMap<>(64, 0.75f, true);
    private final Map<String, Set<Long>> recordedChunksByDim = new ConcurrentHashMap<>();
    private final AtomicInteger chunksSavedCount = new AtomicInteger();

    private final Map<String, PendingChunk> pendingChunks = new ConcurrentHashMap<>();

    private final Map<UUID, EntityRecord> entityRecords = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastEntitySnapshotMs = new ConcurrentHashMap<>();
    private final Set<String> deadEntityUuids = ConcurrentHashMap.newKeySet();
    private final Set<String> dirtyEntityChunks = ConcurrentHashMap.newKeySet();
    private final Set<UUID> seenEntityUuids = ConcurrentHashMap.newKeySet();
    private final AtomicInteger entitiesSeenCount = new AtomicInteger();
    private volatile String lastEntitiesFolder = "";
    private volatile double lastPlayerX;
    private volatile double lastPlayerZ;

    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "chunkvault-io");
        t.setDaemon(true);
        return t;
    });

    private final AtomicInteger chestsSeen = new AtomicInteger();
    private volatile boolean closed;

    public WorldSaveManager(Path rootDir, Path gameDir, String levelName) {
        this.rootDir = rootDir;
        this.gameDir = gameDir;
        this.levelName = levelName;
    }

    public void waitForPreviousOnIoThread(WorldSaveManager previous) {
        if (previous == null) {
            return;
        }
        try {
            ioExecutor.execute(previous::awaitTermination);
        } catch (RejectedExecutionException ignored) {
        }
    }

    public Path rootDir() {
        return rootDir;
    }

    public int chunksSaved() {
        return chunksSavedCount.get();
    }

    public boolean hasRecordedChunk(String dim, int cx, int cz) {
        Set<Long> set = recordedChunksByDim.get(dim);
        return set != null && set.contains(MapCache.key(cx, cz));
    }

    public void notifyChestCaptured() {
        chestsSeen.incrementAndGet();
    }

    public int chestsSeen() {
        return chestsSeen.get();
    }

    public int entitiesSeen() {
        return entitiesSeenCount.get();
    }

    public void init() {
        try {
            ioExecutor.execute(() -> {
                try {
                    Files.createDirectories(rootDir.resolve("dimensions/minecraft/overworld/region"));
                    Files.createDirectories(rootDir.resolve("data"));
                } catch (IOException e) {
                    System.err.println("[ChunkVault] Failed to create save directory " + rootDir + ": " + e);
                }
            });
        } catch (RejectedExecutionException ignored) {
        }
    }

    public void rememberContainer(ClientLevel level, BlockEntity be) {
        String dim = level.dimension().identifier().toString();
        BlockPos pos = be.getBlockPos();
        if (!AreaPlan.allowsBlock(dim, pos.getX(), pos.getZ())) {
            return;
        }
        ContainerDatabase.put(level, be);
    }

    public void rememberEnderChest(ClientLevel level, BlockEntity be, Container source) {
        String dim = level.dimension().identifier().toString();
        BlockPos pos = be.getBlockPos();
        if (!AreaPlan.allowsBlock(dim, pos.getX(), pos.getZ())) {
            return;
        }
        ContainerDatabase.putEnderChest(level, be, source);
    }

    private CompoundTag containerOverride(ClientLevel level, BlockPos pos, BlockEntity be) {
        return ContainerDatabase.overrideFor(level, pos, be);
    }

    private static String regionFolderFor(Level level) {
        var id = level.dimension().identifier();
        return "dimensions/" + id.getNamespace() + "/" + id.getPath() + "/region";
    }

    private SimpleRegionFile openRegion(String folder, int regionX, int regionZ) throws IOException {
        String key = folder + ":" + regionX + "," + regionZ;
        SimpleRegionFile region = openRegions.get(key);
        if (region == null) {
            evictOldestRegionsIfNeeded();
            Path dir = rootDir.resolve(folder);
            Files.createDirectories(dir);
            region = new SimpleRegionFile(dir.resolve("r." + regionX + "." + regionZ + ".mca"));
            openRegions.put(key, region);
        }
        return region;
    }

    private void evictOldestRegionsIfNeeded() {
        while (openRegions.size() >= MAX_OPEN_REGIONS) {
            Iterator<Map.Entry<String, SimpleRegionFile>> it = openRegions.entrySet().iterator();
            if (!it.hasNext()) {
                break;
            }
            Map.Entry<String, SimpleRegionFile> eldest = it.next();
            it.remove();
            try {
                eldest.getValue().close();
            } catch (IOException e) {
                System.err.println("[ChunkVault] Error closing evicted region file: " + e);
            }
        }
    }

    public boolean saveChunk(ClientLevel level, LevelChunk chunk) {
        if (closed) {
            return false;
        }
        int chunkX = chunk.getPos().x();
        int chunkZ = chunk.getPos().z();
        String dim = level.dimension().identifier().toString();
        if (!AreaPlan.allowsChunk(dim, chunkX, chunkZ)) {
            return false;
        }
        try {
            ContainerDatabase.syncChunkContainers(level, chunk);
            BaseFinder.scanChunk(level, chunk, rootDir);
            CompoundTag tag = ChunkNbtWriter.write(level, chunk,
                    (pos, be) -> containerOverride(level, pos, be));

            String regionFolder = regionFolderFor(level);
            Set<Long> dimSet = recordedChunksByDim.computeIfAbsent(dim, k -> ConcurrentHashMap.newKeySet());
            if (dimSet.add(MapCache.key(chunkX, chunkZ))) {
                chunksSavedCount.incrementAndGet();
            }

            String pendingKey = regionFolder + "|" + chunkX + "|" + chunkZ;
            PendingChunk pending;
            if (pendingChunks.size() >= COMPACT_PENDING_THRESHOLD) {
                ByteArrayOutputStream compact = new ByteArrayOutputStream(16384);
                NbtIo.write(tag, new DataOutputStream(compact));
                pending = new PendingChunk(regionFolder, chunkX, chunkZ, null, compact.toByteArray());
            } else {
                pending = new PendingChunk(regionFolder, chunkX, chunkZ, tag, null);
            }
            boolean alreadyQueued = pendingChunks.put(pendingKey, pending) != null;
            if (!alreadyQueued) {
                ioExecutor.execute(() -> drainSinglePendingChunk(pendingKey));
            }
            return true;
        } catch (RejectedExecutionException ignored) {
            return false;
        } catch (Exception e) {
            System.err.println("[ChunkVault] Failed to save chunk " + chunk.getPos() + ": " + e);
            return false;
        }
    }

    private void drainSinglePendingChunk(String pendingKey) {
        PendingChunk item = pendingChunks.remove(pendingKey);
        if (item == null) {
            return;
        }
        if (item.serialized() != null) {
            writeChunkBytesAsync(item.regionFolder(), item.chunkX(), item.chunkZ(), item.serialized());
        } else {
            writeChunkAsync(item.regionFolder(), item.chunkX(), item.chunkZ(), item.tag());
        }
    }

    private void writeChunkAsync(String regionFolder, int chunkX, int chunkZ, CompoundTag tag) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(16384);
            NbtIo.write(tag, new DataOutputStream(bytes));
            writeChunkBytesAsync(regionFolder, chunkX, chunkZ, bytes.toByteArray());
        } catch (Exception e) {
            System.err.println("[ChunkVault] Failed to write chunk " + chunkX + "," + chunkZ + ": " + e);
        }
    }

    private void writeChunkBytesAsync(String regionFolder, int chunkX, int chunkZ, byte[] nbtBytes) {
        try {
            int regionX = Math.floorDiv(chunkX, 32);
            int regionZ = Math.floorDiv(chunkZ, 32);
            int localX = Math.floorMod(chunkX, 32);
            int localZ = Math.floorMod(chunkZ, 32);
            SimpleRegionFile region = openRegion(regionFolder, regionX, regionZ);
            String dim = ChunkBlockDiffTracker.dimensionFromRegionFolder(regionFolder);
            ChunkBlockDiffTracker tracker = ChunkBlockDiffTracker.get();
            if (tracker.needsBaseline(dim, chunkX, chunkZ)) {
                byte[] prev = region.readChunk(localX, localZ);
                tracker.registerBaselineFromBytes(dim, chunkX, chunkZ, prev != null ? prev : nbtBytes);
            }
            region.writeChunk(localX, localZ, nbtBytes);
        } catch (Exception e) {
            System.err.println("[ChunkVault] Failed to write chunk " + chunkX + "," + chunkZ + ": " + e);
        }
    }

    private void recordEntitySeen(UUID uuid) {
        if (seenEntityUuids.size() > 65536) {
            seenEntityUuids.clear();
        }
        if (seenEntityUuids.add(uuid)) {
            entitiesSeenCount.incrementAndGet();
        }
    }

    public void captureSingleEntity(ClientLevel level, Entity entity) {
        if (closed || level == null || entity == null || !ChunkVaultSettings.get().saveEntities()) {
            return;
        }
        try {
            if (entity instanceof Player || entity.isPassenger() || entity.isRemoved()
                    || !entity.getType().canSerialize()) {
                return;
            }
            String dimensionId = level.dimension().identifier().toString();
            int chunkX = (int) Math.floor(entity.getX() / 16.0);
            int chunkZ = (int) Math.floor(entity.getZ() / 16.0);
            if (!AreaPlan.allowsChunk(dimensionId, chunkX, chunkZ)) {
                return;
            }
            boolean chunkRecorded = hasRecordedChunk(dimensionId, chunkX, chunkZ)
                    || ProjectMap.hasChunk(dimensionId, chunkX, chunkZ);
            if (!chunkRecorded) {
                return;
            }
            String entitiesFolder = regionFolderFor(level).replaceAll("region$", "entities");
            String entityId = EntityType.getKey(entity.getType()).toString();
            if (entity instanceof ItemFrame frame) {
                ItemStack held = frame.getItem();
                if (!held.isEmpty() && held.is(Items.ELYTRA)) {
                    ContainerDatabase.putItemFrame(level, frame.getPos(), entityId, held);
                }
            } else if (entity instanceof ItemEntity itemEntity) {
                ItemStack dropped = itemEntity.getItem();
                if (!dropped.isEmpty() && dropped.is(Items.ELYTRA)) {
                    ContainerDatabase.putItemFrame(level, itemEntity.blockPosition(), "minecraft:elytra", dropped);
                }
            }
            TagValueOutput output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, level.registryAccess());
            output.putString("id", entityId);
            entity.saveWithoutId(output);
            UUID uuid = entity.getUUID();
            EntityRecord prev = entityRecords.put(uuid,
                    new EntityRecord(entitiesFolder, chunkX, chunkZ, entity.getX(), entity.getZ(), output.buildResult(), true));
            if (prev != null && (prev.chunkX() != chunkX || prev.chunkZ() != chunkZ || !entitiesFolder.equals(prev.entitiesFolder()))) {
                dirtyEntityChunks.add(prev.entitiesFolder() + "|" + prev.chunkX() + "|" + prev.chunkZ());
            }
            dirtyEntityChunks.add(entitiesFolder + "|" + chunkX + "|" + chunkZ);
            lastEntitySnapshotMs.put(uuid, System.currentTimeMillis());
            recordEntitySeen(uuid);
        } catch (Throwable ignored) {
        }
    }

    public void snapshotEntities(ClientLevel level) {
        if (closed || !ChunkVaultSettings.get().saveEntities()) {
            return;
        }
        long nowMs = System.currentTimeMillis();
        if (lastEntitySnapshotMs.size() > 16384) {
            lastEntitySnapshotMs.clear();
        }
        boolean pruneDead = ChunkVaultSettings.get().pruneDeadEntities();
        String dimensionId = level.dimension().identifier().toString();
        String entitiesFolder = regionFolderFor(level).replaceAll("region$", "entities");
        Set<String> liveElytraKeys = new HashSet<>();
        Set<UUID> liveUuids = pruneDead ? new HashSet<>() : null;
        for (Entity entity : level.entitiesForRendering()) {
            try {
                if (entity instanceof Player || entity.isPassenger() || !entity.getType().canSerialize()) {
                    continue;
                }
                UUID uuid = entity.getUUID();
                if (entity.isRemoved() || (pruneDead && entity instanceof LivingEntity living
                        && (!living.isAlive() || living.getHealth() <= 0.0f || living.isDeadOrDying()))) {
                    if (pruneDead) {
                        EntityRecord removed = entityRecords.remove(uuid);
                        lastEntitySnapshotMs.remove(uuid);
                        deadEntityUuids.add(uuidKeyFromUuid(uuid));
                        if (removed != null) {
                            dirtyEntityChunks.add(removed.entitiesFolder() + "|" + removed.chunkX() + "|" + removed.chunkZ());
                        }
                    }
                    continue;
                }
                if (liveUuids != null) {
                    liveUuids.add(uuid);
                }
                int chunkX = (int) Math.floor(entity.getX() / 16.0);
                int chunkZ = (int) Math.floor(entity.getZ() / 16.0);
                if (!AreaPlan.allowsChunk(dimensionId, chunkX, chunkZ)) {
                    continue;
                }
                boolean chunkRecorded = hasRecordedChunk(dimensionId, chunkX, chunkZ)
                        || ProjectMap.hasChunk(dimensionId, chunkX, chunkZ);
                if (!chunkRecorded) {
                    continue;
                }
                String entityId = EntityType.getKey(entity.getType()).toString();
                boolean isElytraEntity = false;
                if (entity instanceof ItemFrame frame) {
                    ItemStack held = frame.getItem();
                    if (!held.isEmpty() && held.is(Items.ELYTRA)) {
                        isElytraEntity = true;
                        String k = ContainerDatabase.putItemFrame(level, frame.getPos(), entityId, held);
                        if (k != null) {
                            liveElytraKeys.add(k);
                        }
                    }
                } else if (entity instanceof ItemEntity itemEntity) {
                    ItemStack dropped = itemEntity.getItem();
                    if (!dropped.isEmpty() && dropped.is(Items.ELYTRA)) {
                        isElytraEntity = true;
                        String k = ContainerDatabase.putItemFrame(level, itemEntity.blockPosition(), "minecraft:elytra", dropped);
                        if (k != null) {
                            liveElytraKeys.add(k);
                        }
                    }
                }
                Long prevMs = lastEntitySnapshotMs.get(uuid);
                if (!isElytraEntity && prevMs != null && nowMs - prevMs < 1000L) {
                    continue;
                }
                TagValueOutput output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, level.registryAccess());
                output.putString("id", entityId);
                entity.saveWithoutId(output);
                EntityRecord prev = entityRecords.put(uuid,
                        new EntityRecord(entitiesFolder, chunkX, chunkZ, entity.getX(), entity.getZ(), output.buildResult(), true));
                if (prev != null && (prev.chunkX() != chunkX || prev.chunkZ() != chunkZ || !entitiesFolder.equals(prev.entitiesFolder()))) {
                    dirtyEntityChunks.add(prev.entitiesFolder() + "|" + prev.chunkX() + "|" + prev.chunkZ());
                }
                dirtyEntityChunks.add(entitiesFolder + "|" + chunkX + "|" + chunkZ);
                lastEntitySnapshotMs.put(uuid, nowMs);
                recordEntitySeen(uuid);
            } catch (Throwable ignored) {
            }
        }
        net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
        if (mc.player != null) {
            double px = mc.player.getX();
            double pz = mc.player.getZ();
            lastEntitiesFolder = entitiesFolder;
            lastPlayerX = px;
            lastPlayerZ = pz;
            if (pruneDead && liveUuids != null) {
                var it = entityRecords.entrySet().iterator();
                while (it.hasNext()) {
                    var e = it.next();
                    UUID uuid = e.getKey();
                    EntityRecord rec = e.getValue();
                    if (!entitiesFolder.equals(rec.entitiesFolder()) || liveUuids.contains(uuid)) {
                        continue;
                    }
                    double dx = rec.x() - px;
                    double dz = rec.z() - pz;
                    if (dx * dx + dz * dz <= 48.0 * 48.0) {
                        it.remove();
                        lastEntitySnapshotMs.remove(uuid);
                        String uk = entityUuidKey(rec.tag());
                        if (uk != null) {
                            deadEntityUuids.add(uk);
                        } else {
                            deadEntityUuids.add(uuidKeyFromUuid(uuid));
                        }
                        dirtyEntityChunks.add(rec.entitiesFolder() + "|" + rec.chunkX() + "|" + rec.chunkZ());
                    }
                }
                if (deadEntityUuids.size() > 16384) {
                    deadEntityUuids.clear();
                }
            }
            ContainerDatabase.syncNearbyElytraEntities(
                    level, px, mc.player.getY(), pz, 24.0, liveElytraKeys);
        }
    }

    private static String entityUuidKey(CompoundTag tag) {
        if (tag.get("UUID") instanceof IntArrayTag arr) {
            int[] vals = arr.getAsIntArray();
            if (vals.length == 4) {
                return vals[0] + ":" + vals[1] + ":" + vals[2] + ":" + vals[3];
            }
        }
        return null;
    }

    private static String uuidKeyFromUuid(UUID uuid) {
        long msb = uuid.getMostSignificantBits();
        long lsb = uuid.getLeastSignificantBits();
        return ((int) (msb >> 32)) + ":" + ((int) msb) + ":" + ((int) (lsb >> 32)) + ":" + ((int) lsb);
    }

    private void flushEntities(boolean evictFarClean) {
        if (dirtyEntityChunks.isEmpty()) {
            return;
        }
        Set<String> chunksToFlush = new HashSet<>();
        Iterator<String> dirtyIt = dirtyEntityChunks.iterator();
        while (dirtyIt.hasNext()) {
            chunksToFlush.add(dirtyIt.next());
            dirtyIt.remove();
        }
        if (chunksToFlush.isEmpty()) {
            return;
        }

        Map<String, List<EntityRecord>> byChunk = new HashMap<>(chunksToFlush.size());
        for (String ck : chunksToFlush) {
            byChunk.put(ck, new ArrayList<>());
        }
        Set<String> updatedGlobalUuids = new HashSet<>();
        List<Map.Entry<UUID, EntityRecord>> flushedEntries = new ArrayList<>();
        for (var e : entityRecords.entrySet()) {
            EntityRecord record = e.getValue();
            String ck = record.entitiesFolder() + "|" + record.chunkX() + "|" + record.chunkZ();
            List<EntityRecord> bucket = byChunk.get(ck);
            if (bucket != null) {
                bucket.add(record);
                flushedEntries.add(e);
            }
            if (record.dirty() || bucket != null) {
                String key = entityUuidKey(record.tag());
                if (key != null) {
                    updatedGlobalUuids.add(key);
                }
            }
        }

        boolean pruneDead = ChunkVaultSettings.get().pruneDeadEntities();
        int dataVersion = SharedConstants.getCurrentVersion().dataVersion().version();
        for (var entry : byChunk.entrySet()) {
            try {
                String[] parts = entry.getKey().split("\\|");
                if (parts.length != 3) {
                    continue;
                }
                String folder = parts[0];
                int chunkX = Integer.parseInt(parts[1]);
                int chunkZ = Integer.parseInt(parts[2]);
                List<EntityRecord> group = entry.getValue();
                int regionX = Math.floorDiv(chunkX, 32);
                int regionZ = Math.floorDiv(chunkZ, 32);
                int localX = Math.floorMod(chunkX, 32);
                int localZ = Math.floorMod(chunkZ, 32);
                SimpleRegionFile region = openRegion(folder, regionX, regionZ);

                Set<String> chunkUuids = new HashSet<>();
                ListTag list = new ListTag();
                for (EntityRecord record : group) {
                    String uuidKey = entityUuidKey(record.tag());
                    if (uuidKey != null) {
                        chunkUuids.add(uuidKey);
                    }
                    list.add(record.tag());
                }

                byte[] existingBytes = region.readChunk(localX, localZ);
                if (existingBytes != null) {
                    try {
                        CompoundTag existingRoot = NbtIo.read(new DataInputStream(new ByteArrayInputStream(existingBytes)));
                        ListTag oldList = existingRoot.getList("Entities").orElse(null);
                        if (oldList != null) {
                            for (Tag tagEntry : oldList) {
                                if (tagEntry instanceof CompoundTag oldTag) {
                                    String oldUuid = entityUuidKey(oldTag);
                                    if (oldUuid != null && (chunkUuids.contains(oldUuid)
                                            || updatedGlobalUuids.contains(oldUuid)
                                            || (pruneDead && deadEntityUuids.contains(oldUuid)))) {
                                        continue;
                                    }
                                    if (oldUuid != null) {
                                        chunkUuids.add(oldUuid);
                                    }
                                    list.add(oldTag);
                                }
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }

                CompoundTag root = new CompoundTag();
                root.putInt("DataVersion", dataVersion);
                root.put("Position", new IntArrayTag(new int[]{chunkX, chunkZ}));
                root.put("Entities", list);

                ByteArrayOutputStream bytes = new ByteArrayOutputStream(4096);
                NbtIo.write(root, new DataOutputStream(bytes));
                region.writeChunk(localX, localZ, bytes.toByteArray());
            } catch (Exception e) {
                System.err.println("[ChunkVault] Failed to write entity chunk: " + e);
            }
        }

        String curFolder = lastEntitiesFolder;
        double px = lastPlayerX;
        double pz = lastPlayerZ;
        for (var e : flushedEntries) {
            UUID uuid = e.getKey();
            EntityRecord rec = e.getValue();
            if (evictFarClean) {
                boolean differentDim = !curFolder.isEmpty() && !curFolder.equals(rec.entitiesFolder());
                double dx = rec.x() - px;
                double dz = rec.z() - pz;
                if (differentDim || dx * dx + dz * dz > ENTITY_EVICT_DIST_SQ) {
                    entityRecords.remove(uuid, rec);
                    lastEntitySnapshotMs.remove(uuid);
                    continue;
                }
            }
            if (rec.dirty()) {
                entityRecords.replace(uuid, rec, rec.markClean());
            }
        }
    }

    public void writeInitialLevelDatAsync(BlockPos spawnPos, UUID uuid) {
        if (closed) {
            return;
        }
        try {
            ioExecutor.execute(() -> {
                if (!closed) {
                    LevelDatWriter.write(rootDir, gameDir, levelName, spawnPos, uuid);
                }
            });
        } catch (RejectedExecutionException ignored) {
        }
    }

    public void checkpointAsync(BlockPos spawnPos, UUID uuid, CompoundTag playerTag) {
        if (closed) {
            return;
        }
        try {
            ioExecutor.execute(() -> {
                if (closed) {
                    return;
                }
                try {
                    flushEntities(true);
                    ContainerDatabase.flushAsync();
                    ChunkChangeLog.flushAsync();
                    BaseFinder.flushAsync();
                    if (playerTag != null && uuid != null) {
                        PlayerDataWriter.writeToWorld(rootDir, uuid, playerTag);
                    }
                    LevelDatWriter.write(rootDir, gameDir, levelName, spawnPos, uuid);
                } catch (Exception e) {
                    System.err.println("[ChunkVault] Checkpoint failed: " + e);
                }
            });
        } catch (RejectedExecutionException ignored) {
        }
    }

    public synchronized void closeAndFinish(BlockPos spawnPos, UUID uuid, CompoundTag playerTag) {
        closeAndFinishAsync(spawnPos, uuid, playerTag, null);
        awaitTermination();
    }

    public synchronized void closeAndFinishAsync(BlockPos spawnPos, UUID uuid, CompoundTag playerTag, Runnable onDone) {
        if (closed) {
            if (onDone != null) {
                onDone.run();
            }
            return;
        }
        closed = true;
        try {
            ioExecutor.execute(() -> finishOnIoThread(spawnPos, uuid, playerTag, onDone));
        } catch (RejectedExecutionException e) {
            if (onDone != null) {
                onDone.run();
            }
        }
        ioExecutor.shutdown();
    }

    public void awaitTermination() {
        try {
            ioExecutor.awaitTermination(60, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void finishOnIoThread(BlockPos spawnPos, UUID uuid, CompoundTag playerTag, Runnable onDone) {
        try {
            // Drain any remaining pending chunks
            if (!pendingChunks.isEmpty()) {
                for (String key : new ArrayList<>(pendingChunks.keySet())) {
                    drainSinglePendingChunk(key);
                }
            }
            flushEntities(false);
            for (SimpleRegionFile region : openRegions.values()) {
                try {
                    region.close();
                } catch (IOException e) {
                    System.err.println("[ChunkVault] Error closing region file: " + e);
                }
            }
            openRegions.clear();
            entityRecords.clear();
            lastEntitySnapshotMs.clear();
            deadEntityUuids.clear();
            dirtyEntityChunks.clear();
            seenEntityUuids.clear();
            recordedChunksByDim.clear();
            ContainerDatabase.flushAsync();
            ChunkChangeLog.flushAsync();
            BaseFinder.flushAsync();
            if (playerTag != null && uuid != null) {
                PlayerDataWriter.writeToWorld(rootDir, uuid, playerTag);
            }
            LevelDatWriter.write(rootDir, gameDir, levelName, spawnPos, uuid);
        } finally {
            if (onDone != null) {
                onDone.run();
            }
        }
    }
}
