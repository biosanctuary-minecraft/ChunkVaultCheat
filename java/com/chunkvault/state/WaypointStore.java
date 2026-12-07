package com.chunkvault.state;

import net.fabricmc.loader.api.FabricLoader;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileOutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Custom Xaero-style map waypoints saved atomically per project (or globally when no project is open).
 */
public final class WaypointStore {

    public record Waypoint(
            String id,
            String dimension,
            String name,
            int x,
            int y,
            int z,
            int color,
            boolean visible,
            long createdAt
    ) {}

    public static final int[] PRESET_COLORS = {
            0xFFFF4040,
            0xFFFF8830,
            0xFFFFD840,
            0xFF70FF70,
            0xFF30C860,
            0xFF38D8FF,
            0xFF4A88FF,
            0xFFA860FF,
            0xFFFF55FF,
            0xFFFF70A8,
            0xFFFFFFFF,
            0xFFFFB830
    };

    private static final int MAGIC = 0x43565731;
    private static final long SAVE_DEBOUNCE_MS = 3_000L;
    private static final String FILE_NAME = "chunkvault_waypoints.dat";

    private static final Object LOCK = new Object();
    private static final Object WRITE_LOCK = new Object();
    private static final List<Waypoint> ITEMS = new ArrayList<>();
    private static final AtomicInteger REVISION = new AtomicInteger();
    private static final AtomicBoolean SAVE_SCHEDULED = new AtomicBoolean();
    private static final ScheduledExecutorService IO = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "chunkvault-waypoints-io");
        t.setDaemon(true);
        return t;
    });

    private static volatile Path activeFile = globalFile();
    private static volatile Path activeProjectDir;
    private static volatile boolean dirty;

    static {
        loadGlobalFallback();
    }

    private WaypointStore() {}

    private static Path globalFile() {
        return FabricLoader.getInstance().getConfigDir().resolve(FILE_NAME);
    }

    private static boolean samePath(Path a, Path b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        return a.toAbsolutePath().normalize().equals(b.toAbsolutePath().normalize());
    }

    public static int revision() {
        return REVISION.get();
    }

    public static void loadGlobalFallback() {
        Path gf = globalFile();
        List<Waypoint> loaded = readWithBackup(gf);
        synchronized (LOCK) {
            if (activeProjectDir == null) {
                ITEMS.clear();
                ITEMS.addAll(loaded);
                activeFile = gf;
                dirty = false;
                REVISION.incrementAndGet();
            }
        }
    }

    public static void loadForProject(Path projectDir) {
        if (projectDir == null) {
            clear();
            return;
        }
        flushNow();
        Path file = projectDir.resolve(FILE_NAME);
        List<Waypoint> loaded = readWithBackup(file);
        synchronized (LOCK) {
            ITEMS.clear();
            ITEMS.addAll(loaded);
            activeProjectDir = projectDir;
            activeFile = file;
            dirty = false;
            REVISION.incrementAndGet();
        }
    }

    public static void clear() {
        flushNow();
        Path gf = globalFile();
        List<Waypoint> loaded = readWithBackup(gf);
        synchronized (LOCK) {
            ITEMS.clear();
            ITEMS.addAll(loaded);
            activeProjectDir = null;
            activeFile = gf;
            dirty = false;
            REVISION.incrementAndGet();
        }
    }

    public static void clearIfProject(Path projectDir) {
        if (projectDir == null || !samePath(projectDir, activeProjectDir)) {
            return;
        }
        flushNow();
        clear();
    }

    public static List<Waypoint> all() {
        synchronized (LOCK) {
            return new ArrayList<>(ITEMS);
        }
    }

    public static List<Waypoint> forDimension(String dimension) {
        synchronized (LOCK) {
            if (dimension == null || ITEMS.isEmpty()) {
                return List.of();
            }
            List<Waypoint> out = new ArrayList<>();
            for (Waypoint wp : ITEMS) {
                if (dimension.equals(wp.dimension())) {
                    out.add(wp);
                }
            }
            return out;
        }
    }

    public static Waypoint add(String dimension, String name, int x, int y, int z, int color) {
        String id = UUID.randomUUID().toString();
        String safeName = (name == null || name.isBlank()) ? (x + ", " + z) : name.trim();
        Waypoint wp = new Waypoint(
                id,
                dimension == null ? "minecraft:overworld" : dimension.intern(),
                safeName,
                x, y, z,
                color | 0xFF000000,
                true,
                System.currentTimeMillis()
        );
        synchronized (LOCK) {
            ITEMS.add(wp);
            dirty = true;
            REVISION.incrementAndGet();
            scheduleSaveLocked();
        }
        return wp;
    }

    public static void update(String id, String name, int x, int y, int z, int color, boolean visible) {
        if (id == null) {
            return;
        }
        synchronized (LOCK) {
            for (int i = 0; i < ITEMS.size(); i++) {
                Waypoint old = ITEMS.get(i);
                if (id.equals(old.id())) {
                    String safeName = (name == null || name.isBlank()) ? (x + ", " + z) : name.trim();
                    ITEMS.set(i, new Waypoint(
                            old.id(), old.dimension(), safeName,
                            x, y, z, color | 0xFF000000, visible, old.createdAt()
                    ));
                    dirty = true;
                    REVISION.incrementAndGet();
                    scheduleSaveLocked();
                    return;
                }
            }
        }
    }

    public static boolean remove(String id) {
        if (id == null) {
            return false;
        }
        synchronized (LOCK) {
            for (int i = 0; i < ITEMS.size(); i++) {
                if (id.equals(ITEMS.get(i).id())) {
                    ITEMS.remove(i);
                    dirty = true;
                    REVISION.incrementAndGet();
                    scheduleSaveLocked();
                    return true;
                }
            }
        }
        return false;
    }

    private static void scheduleSaveLocked() {
        if (activeFile == null) {
            return;
        }
        if (SAVE_SCHEDULED.compareAndSet(false, true)) {
            IO.schedule(WaypointStore::flushNow, SAVE_DEBOUNCE_MS, TimeUnit.MILLISECONDS);
        }
    }

    public static void flushNow() {
        Path file;
        List<Waypoint> snapshot;
        synchronized (LOCK) {
            SAVE_SCHEDULED.set(false);
            if (!dirty || activeFile == null) {
                return;
            }
            dirty = false;
            file = activeFile;
            snapshot = new ArrayList<>(ITEMS);
        }
        writeFile(file, snapshot);
    }

    private static void writeFile(Path file, List<Waypoint> snapshot) {
        synchronized (WRITE_LOCK) {
            try {
                Files.createDirectories(file.getParent());
                Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
                Path bak = file.resolveSibling(file.getFileName() + ".bak");
                try (FileOutputStream fos = new FileOutputStream(tmp.toFile());
                     BufferedOutputStream bos = new BufferedOutputStream(fos, 16384)) {
                    bos.write((MAGIC >>> 24) & 0xFF);
                    bos.write((MAGIC >>> 16) & 0xFF);
                    bos.write((MAGIC >>> 8) & 0xFF);
                    bos.write(MAGIC & 0xFF);
                    GZIPOutputStream gz = new GZIPOutputStream(bos, 8192);
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(gz, 16384));
                    out.writeInt(snapshot.size());
                    for (Waypoint w : snapshot) {
                        out.writeUTF(w.id());
                        out.writeUTF(w.dimension());
                        out.writeUTF(w.name());
                        out.writeInt(w.x());
                        out.writeInt(w.y());
                        out.writeInt(w.z());
                        out.writeInt(w.color());
                        out.writeBoolean(w.visible());
                        out.writeLong(w.createdAt());
                    }
                    out.flush();
                    gz.finish();
                    bos.flush();
                    fos.getChannel().force(true);
                }
                if (Files.isRegularFile(file) && Files.size(file) >= 4L) {
                    try {
                        Files.copy(file, bak, StandardCopyOption.REPLACE_EXISTING);
                    } catch (Exception ignored) {
                    }
                }
                try {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (Exception e) {
                System.err.println("[ChunkVault] Failed to write chunkvault_waypoints.dat: " + e);
            }
        }
    }

    private static List<Waypoint> readWithBackup(Path file) {
        if (file == null) {
            return new ArrayList<>();
        }
        Path bak = file.resolveSibling(file.getFileName() + ".bak");
        List<Waypoint> out = new ArrayList<>();
        if (Files.isRegularFile(file) && readFile(file, out)) {
            return out;
        }
        out.clear();
        if (Files.isRegularFile(bak) && readFile(bak, out)) {
            return out;
        }
        return new ArrayList<>();
    }

    private static boolean readFile(Path file, List<Waypoint> out) {
        try (BufferedInputStream bis = new BufferedInputStream(Files.newInputStream(file), 16384)) {
            int b0 = bis.read();
            int b1 = bis.read();
            int b2 = bis.read();
            int b3 = bis.read();
            int magic = (b0 << 24) | (b1 << 16) | (b2 << 8) | b3;
            if (magic != MAGIC) {
                return false;
            }
            DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(bis, 8192), 16384));
            int count = in.readInt();
            if (count < 0 || count > 20000) {
                return false;
            }
            for (int i = 0; i < count; i++) {
                String id = in.readUTF();
                String dim = in.readUTF().intern();
                String name = in.readUTF();
                int x = in.readInt();
                int y = in.readInt();
                int z = in.readInt();
                int color = in.readInt();
                boolean visible = in.readBoolean();
                long created = in.readLong();
                out.add(new Waypoint(id, dim, name, x, y, z, color, visible, created));
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
