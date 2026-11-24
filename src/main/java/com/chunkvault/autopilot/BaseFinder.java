package com.chunkvault.autopilot;

import com.chunkvault.Lang;
import com.chunkvault.gui.MapCache;
import com.chunkvault.save.ContainerDatabase;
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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class BaseFinder {

    private static final int MAGIC = 0x43564831;
    private static final int ALERT_THRESHOLD = 45;

    private static final Object LOCK = new Object();
    private static final Map<String, Map<Long, Integer>> HEAT = new ConcurrentHashMap<>();
    private static final Set<String> REPORTED_CLUSTERS = ConcurrentHashMap.newKeySet();
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "chunkvault-heatmap");
        t.setDaemon(true);
        return t;
    });

    private static volatile Path activeProjectDir;
    private static volatile boolean dirty;
    private static volatile boolean saveScheduled;

    private BaseFinder() {}

    public static Map<Long, Integer> forDimension(String dimensionId) {
        Map<Long, Integer> m = HEAT.get(dimensionId);
        return m == null ? Collections.emptyMap() : m;
    }

    public static void loadForProject(Path projectDir) {
        flushNow();
        synchronized (LOCK) {
            HEAT.clear();
            REPORTED_CLUSTERS.clear();
            activeProjectDir = projectDir;
            dirty = false;
            if (projectDir != null) {
                readFile(projectDir.resolve("chunkvault_heatmap.dat"));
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

    public static void flushNow() {
        Path dir;
        Map<String, Map<Long, Integer>> snapshot;
        synchronized (LOCK) {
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
        boolean isEnd = Level.END.identifier().toString().equals(dim);
        boolean isOverworld = Level.OVERWORLD.identifier().toString().equals(dim);

        LevelChunkSection[] sections = chunk.getSections();
        boolean hasTrialOrSculk = false;
        boolean hasTripwire = false;
        boolean hasMossy = false;
        boolean hasPurpur = false;
        boolean hasDarkOak = false;

        for (LevelChunkSection section : sections) {
            if (section == null || section.hasOnlyAir()) {
                continue;
            }
            if (!hasTrialOrSculk && section.maybeHas(BaseFinder::isTrialOrSculkMarker)) {
                hasTrialOrSculk = true;
            }
            if (!hasTripwire && section.maybeHas(st -> st.getBlock() == Blocks.TRIPWIRE_HOOK)) {
                hasTripwire = true;
            }
            if (!hasMossy && section.maybeHas(st -> st.getBlock() == Blocks.MOSSY_COBBLESTONE)) {
                hasMossy = true;
            }
            if (isEnd && !hasPurpur && section.maybeHas(st -> st.getBlock() == Blocks.PURPUR_BLOCK)) {
                hasPurpur = true;
            }
            if (!hasDarkOak && section.maybeHas(st -> st.getBlock() == Blocks.DARK_OAK_PLANKS)) {
                hasDarkOak = true;
            }
        }

        final boolean naturalRedstoneStructure = hasTrialOrSculk || (hasTripwire && hasMossy) || hasPurpur;
        final boolean mansionChunk = hasDarkOak;

        int score = 0;
        int shulkers = 0;
        int beacons = 0;
        int utility = 0;

        for (LevelChunkSection section : sections) {
            if (section == null || section.hasOnlyAir()) {
                continue;
            }
            if (!section.maybeHas(st -> blockWeight(st, isEnd, isOverworld, naturalRedstoneStructure, mansionChunk) > 0)) {
                continue;
            }
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        BlockState st = section.getBlockState(x, y, z);
                        int w = blockWeight(st, isEnd, isOverworld, naturalRedstoneStructure, mansionChunk);
                        if (w > 0) {
                            score += w;
                            Block b = st.getBlock();
                            if (b instanceof ShulkerBoxBlock) {
                                shulkers++;
                            } else if (b == Blocks.BEACON) {
                                beacons++;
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

        int playerContainers = 0;
        List<ContainerDatabase.ContainerEntry> containers = ContainerDatabase.inChunkRange(dim, cx, cx, cz, cz);
        for (ContainerDatabase.ContainerEntry e : containers) {
            if (e.isPlayer()) {
                playerContainers++;
                score += 15;
            }
        }

        int clamped = Math.min(100, score);
        long key = MapCache.key(cx, cz);
        Map<Long, Integer> dimMap = HEAT.computeIfAbsent(dim, k -> new ConcurrentHashMap<>());
        Integer prev = clamped > 0 ? dimMap.put(key, clamped) : dimMap.remove(key);
        if ((prev == null && clamped > 0) || (prev != null && prev != clamped)) {
            synchronized (LOCK) {
                dirty = true;
                if (!saveScheduled) {
                    saveScheduled = true;
                    IO.execute(() -> {
                        try {
                            Thread.sleep(2000L);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                        saveScheduled = false;
                        flushNow();
                    });
                }
            }
        }

        if (clamped >= ALERT_THRESHOLD) {
            String clusterKey = dim + ":" + (cx >> 2) + "," + (cz >> 2);
            if (REPORTED_CLUSTERS.add(clusterKey)) {
                int bx = cx * 16 + 8;
                int bz = cz * 16 + 8;
                String details = "score=" + clamped
                        + " playerContainers=" + playerContainers
                        + " shulkers=" + shulkers
                        + " beacons=" + beacons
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

    private static boolean isTrialOrSculkMarker(BlockState st) {
        Block b = st.getBlock();
        return b == Blocks.TRIAL_SPAWNER
                || b == Blocks.VAULT
                || b == Blocks.SCULK_SHRIEKER
                || b == Blocks.SCULK_SENSOR
                || b == Blocks.REINFORCED_DEEPSLATE;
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

    private static int blockWeight(BlockState st, boolean isEnd, boolean isOverworld,
                                   boolean naturalRedstoneStructure, boolean hasDarkOak) {
        Block b = st.getBlock();
        if (b instanceof ShulkerBoxBlock) {
            return 25;
        }
        if (b == Blocks.BEACON) {
            return 40;
        }
        if (b == Blocks.ENDER_CHEST) {
            return isEnd ? 0 : 25;
        }
        if (b == Blocks.NETHERITE_BLOCK) {
            return 30;
        }
        if (b == Blocks.CONDUIT) {
            return 25;
        }
        if (b == Blocks.ENCHANTING_TABLE) {
            return 20;
        }
        if (b == Blocks.RESPAWN_ANCHOR) {
            return isOverworld ? 20 : 0;
        }
        if (b == Blocks.ANVIL || b == Blocks.CHIPPED_ANVIL || b == Blocks.DAMAGED_ANVIL) {
            return 15;
        }
        if (b == Blocks.CRAFTER) {
            return 12;
        }
        if (b == Blocks.DIAMOND_BLOCK) {
            return hasDarkOak ? 0 : 20;
        }
        if (b == Blocks.EMERALD_BLOCK) {
            return hasDarkOak ? 0 : 15;
        }
        if (naturalRedstoneStructure) {
            return 0;
        }
        if (b == Blocks.LODESTONE) {
            return 15;
        }
        if (b == Blocks.TRAPPED_CHEST) {
            return 12;
        }
        if (b == Blocks.HOPPER || b == Blocks.OBSERVER) {
            return 6;
        }
        if (b == Blocks.PISTON || b == Blocks.STICKY_PISTON) {
            return 5;
        }
        if (b == Blocks.COMPARATOR || b == Blocks.REPEATER) {
            return 4;
        }
        return 0;
    }

    private static void writeFile(Path file, Map<String, Map<Long, Integer>> snapshot) {
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            try (DataOutputStream dos = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp)))) {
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

    private static void readFile(Path file) {
        if (!Files.isRegularFile(file)) {
            return;
        }
        try (DataInputStream dis = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            if (dis.readInt() != MAGIC) {
                return;
            }
            int dimCount = dis.readInt();
            for (int d = 0; d < dimCount; d++) {
                String dim = dis.readUTF();
                int count = dis.readInt();
                Map<Long, Integer> map = HEAT.computeIfAbsent(dim, k -> new ConcurrentHashMap<>());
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
    }
}
