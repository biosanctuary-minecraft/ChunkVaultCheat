package com.chunkvault.autopilot;

import com.chunkvault.Lang;
import com.chunkvault.gui.MapCache;
import com.chunkvault.state.PlayerPlacementTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class BaseFinder {

    private static final int MAGIC = 0x43564831;
    private static final int ALERT_THRESHOLD = 25;
    private static final long SAVE_DEBOUNCE_MS = 10_000L;

    private static final Object LOCK = new Object();
    private static final Object WRITE_LOCK = new Object();
    private static final Map<String, Map<Long, Integer>> HEAT = new ConcurrentHashMap<>();
    private static final Set<String> REPORTED_CLUSTERS = ConcurrentHashMap.newKeySet();
    private static final AtomicBoolean SAVE_SCHEDULED = new AtomicBoolean();
    private static final ScheduledExecutorService IO = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "chunkvault-heatmap");
        t.setDaemon(true);
        return t;
    });

    private static volatile Path activeProjectDir;
    private static volatile boolean dirty;

    private BaseFinder() {}

    public static Map<Long, Integer> forDimension(String dimensionId) {
        Map<Long, Integer> m = HEAT.get(dimensionId);
        return m == null ? Collections.emptyMap() : m;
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
        Map<String, Map<Long, Integer>> loaded = readFile(projectDir.resolve("chunkvault_heatmap.dat"));
        synchronized (LOCK) {
            boolean same = projectDir.equals(activeProjectDir);
            if (!same) {
                HEAT.clear();
                REPORTED_CLUSTERS.clear();
                activeProjectDir = projectDir;
                dirty = false;
            }
            for (var e : loaded.entrySet()) {
                Map<Long, Integer> dst = HEAT.computeIfAbsent(e.getKey(), k -> new ConcurrentHashMap<>());
                for (var c : e.getValue().entrySet()) {
                    dst.putIfAbsent(c.getKey(), c.getValue());
                }
            }
        }
    }

    public static void clear() {
        flushNow();
        synchronized (LOCK) {
            HEAT.clear();
            REPORTED_CLUSTERS.clear();
            activeProjectDir = null;
            dirty = false;
        }
    }

    public static void clearIfProject(Path projectDir) {
        if (projectDir == null || !projectDir.equals(activeProjectDir)) {
            return;
        }
        flushNowIfProject(projectDir);
        synchronized (LOCK) {
            if (!projectDir.equals(activeProjectDir)) {
                return;
            }
            HEAT.clear();
            REPORTED_CLUSTERS.clear();
            activeProjectDir = null;
            dirty = false;
        }
    }

    public static void flushAsync() {
        if (!dirty || activeProjectDir == null) {
            return;
        }
        IO.execute(BaseFinder::flushNow);
    }

    public static void flushNowIfProject(Path projectDir) {
        if (projectDir == null || !projectDir.equals(activeProjectDir)) {
            return;
        }
        Path dir;
        Map<String, Map<Long, Integer>> snapshot;
        synchronized (LOCK) {
            if (!dirty || !projectDir.equals(activeProjectDir)) {
                return;
            }
            SAVE_SCHEDULED.set(false);
            dirty = false;
            dir = activeProjectDir;
            snapshot = new HashMap<>();
            for (var e : HEAT.entrySet()) {
                snapshot.put(e.getKey(), new HashMap<>(e.getValue()));
            }
        }
        writeFile(dir.resolve("chunkvault_heatmap.dat"), snapshot);
    }

    public static void flushNow() {
        Path dir;
        Map<String, Map<Long, Integer>> snapshot;
        synchronized (LOCK) {
            SAVE_SCHEDULED.set(false);
            if (!dirty || activeProjectDir == null) {
                return;
            }
            dirty = false;
            dir = activeProjectDir;
            snapshot = new HashMap<>();
            for (var e : HEAT.entrySet()) {
                snapshot.put(e.getKey(), new HashMap<>(e.getValue()));
            }
        }
        writeFile(dir.resolve("chunkvault_heatmap.dat"), snapshot);
    }

    public static void scanChunk(ClientLevel level, LevelChunk chunk, Path projectDir) {
        if (level == null || chunk == null) {
            return;
        }
        int cx = chunk.getPos().x();
        int cz = chunk.getPos().z();
        String dim = level.dimension().identifier().toString();
        final boolean isEnd = Level.END.identifier().toString().equals(dim);

        int score = 0;
        int shulkers = 0;
        int beacons = 0;
        int enderChests = 0;
        int utility = 0;

        int minSectionY = chunk.getMinSectionY();
        LevelChunkSection[] sections = chunk.getSections();
        for (int si = 0; si < sections.length; si++) {
            LevelChunkSection section = sections[si];
            if (section == null || section.hasOnlyAir()) {
                continue;
            }
            if (!section.maybeHas(st -> blockWeight(st, isEnd) > 0)) {
                continue;
            }
            int baseY = (minSectionY + si) << 4;
            int baseX = cx << 4;
            int baseZ = cz << 4;
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        BlockState st = section.getBlockState(x, y, z);
                        int w = blockWeight(st, isEnd);
                        if (w > 0) {
                            if (PlayerPlacementTracker.isPlayerPlaced(dim, baseX + x, baseY + y, baseZ + z)) {
                                continue;
                            }
                            score += w;
                            Block b = st.getBlock();
                            if (b instanceof ShulkerBoxBlock) {
                                shulkers++;
                            } else if (b == Blocks.BEACON) {
                                beacons++;
                            } else if (b == Blocks.ENDER_CHEST) {
                                enderChests++;
                            } else {
                                utility++;
                            }
                            if (score >= 120) {
                                break;
                            }
                        }
                    }
                    if (score >= 120) {
                        break;
                    }
                }
                if (score >= 120) {
                    break;
                }
            }
            if (score >= 120) {
                break;
            }
        }

        int clamped = Math.min(100, score);
        long key = MapCache.key(cx, cz);
        Map<Long, Integer> dimMap = HEAT.computeIfAbsent(dim, k -> new ConcurrentHashMap<>());
        Integer prev = clamped > 0 ? dimMap.put(key, clamped) : dimMap.remove(key);
        if ((prev == null && clamped > 0) || (prev != null && prev != clamped)) {
            synchronized (LOCK) {
                dirty = true;
                if (activeProjectDir != null && SAVE_SCHEDULED.compareAndSet(false, true)) {
                    IO.schedule(BaseFinder::flushNow, SAVE_DEBOUNCE_MS, TimeUnit.MILLISECONDS);
                }
            }
        }

        if (clamped >= ALERT_THRESHOLD) {
            String clusterKey = dim + ":" + (cx >> 2) + "," + (cz >> 2);
            if (REPORTED_CLUSTERS.add(clusterKey)) {
                int bx = cx * 16 + 8;
                int bz = cz * 16 + 8;
                String details = "score=" + clamped
                        + " shulkers=" + shulkers
                        + " beacons=" + beacons
                        + " enderChests=" + enderChests
                        + " utility=" + utility;
                appendFindAsync(projectDir != null ? projectDir : activeProjectDir, dim, bx, bz, details);
                Minecraft mc = Minecraft.getInstance();
                if (mc.player != null) {
                    mc.player.sendSystemMessage(Component.literal("§d[ChunkVault] "
                            + Lang.s("basefinder.detected", bx, bz, clamped)));
                }
                SafetyMonitor.flashWindow(mc);
            }
        }
    }

    private static void appendFindAsync(Path projectDir, String dim, int bx, int bz, String details) {
        if (projectDir == null) {
            return;
        }
        String ts = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date());
        String line = "[" + ts + "] " + dim + " X=" + bx + " Z=" + bz + " (" + details + ")" + System.lineSeparator();
        IO.execute(() -> {
            try {
                Files.createDirectories(projectDir);
                Files.writeString(projectDir.resolve("chunkvault_finds.txt"), line, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (Exception ignored) {
            }
        });
    }

    private static int blockWeight(BlockState st, boolean isEnd) {
        Block b = st.getBlock();
        if (b == Blocks.BEACON) {
            return 50;
        }
        if (b == Blocks.NETHERITE_BLOCK) {
            return 45;
        }
        if (b instanceof ShulkerBoxBlock) {
            return 35;
        }
        if (b == Blocks.CONDUIT) {
            return 35;
        }
        if (b == Blocks.ENDER_CHEST) {
            return isEnd ? 0 : 35;
        }
        if (b == Blocks.ENCHANTING_TABLE || b == Blocks.RESPAWN_ANCHOR || b == Blocks.LODESTONE) {
            return 30;
        }
        if (b == Blocks.ANVIL || b == Blocks.CHIPPED_ANVIL || b == Blocks.DAMAGED_ANVIL || b == Blocks.CRAFTER) {
            return 25;
        }
        return 0;
    }

    private static void writeFile(Path file, Map<String, Map<Long, Integer>> snapshot) {
        synchronized (WRITE_LOCK) {
            try {
                Files.createDirectories(file.getParent());
                Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
                try (DataOutputStream dos = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp), 32768))) {
                    dos.writeInt(MAGIC);
                    dos.writeInt(snapshot.size());
                    for (var dimEntry : snapshot.entrySet()) {
                        dos.writeUTF(dimEntry.getKey());
                        Map<Long, Integer> chunks = dimEntry.getValue();
                        dos.writeInt(chunks.size());
                        for (var c : chunks.entrySet()) {
                            dos.writeLong(c.getKey());
                            dos.writeByte(c.getValue());
                        }
                    }
                }
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception e) {
                System.err.println("[ChunkVault] Failed to write heatmap: " + e);
            }
        }
    }

    private static Map<String, Map<Long, Integer>> readFile(Path file) {
        Map<String, Map<Long, Integer>> out = new HashMap<>();
        if (!Files.isRegularFile(file)) {
            return out;
        }
        try (DataInputStream dis = new DataInputStream(new BufferedInputStream(Files.newInputStream(file), 65536))) {
            if (dis.readInt() != MAGIC) {
                return out;
            }
            int dimCount = dis.readInt();
            for (int d = 0; d < dimCount; d++) {
                String dim = dis.readUTF();
                int count = dis.readInt();
                Map<Long, Integer> map = out.computeIfAbsent(dim, k -> new HashMap<>(Math.min(count, 65536)));
                for (int i = 0; i < count; i++) {
                    long key = dis.readLong();
                    int score = dis.readUnsignedByte();
                    if (score > 0) {
                        map.put(key, score);
                    }
                }
            }
        } catch (Exception e) {
            System.err.println("[ChunkVault] Failed to read heatmap: " + e);
        }
        return out;
    }
}
