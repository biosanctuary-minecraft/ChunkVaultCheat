package com.chunkvault.save;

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
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Lightweight persistent change log for revisited chunks (terraforming, appeared/removed/modified containers).
 */
public final class ChunkChangeLog {

    public enum ChangeType {
        TERRAIN,
        CONTAINER_ADDED,
        CONTAINER_REMOVED,
        CONTAINER_CHANGED
    }

    public record ChangeEntry(
            long timestamp,
            String dimension,
            int x,
            int y,
            int z,
            ChangeType type,
            String detail
    ) {}

    private static final int MAGIC = 0x43564C31;
    private static final int MAX_ENTRIES = 5000;
    private static final long DEDUP_MS = 10L * 60L * 1000L;
    private static final long SAVE_DEBOUNCE_MS = 10_000L;
    private static final String FILE_NAME = "chunkvault_changelog.dat";

    private static final Object LOCK = new Object();
    private static final Object WRITE_LOCK = new Object();
    private static final List<ChangeEntry> ENTRIES = new ArrayList<>();
    private static final Map<String, Long> RECENT_DEDUP = new ConcurrentHashMap<>();
    private static final AtomicInteger REVISION = new AtomicInteger();
    private static final AtomicBoolean SAVE_SCHEDULED = new AtomicBoolean();

    private static final ScheduledExecutorService IO = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "chunkvault-changelog-io");
        t.setDaemon(true);
        return t;
    });

    private static volatile Path activeProjectDir;
    private static volatile boolean dirty;

    private ChunkChangeLog() {}

    public static int revision() {
        return REVISION.get();
    }

    public static int count() {
        synchronized (LOCK) {
            return ENTRIES.size();
        }
    }

    public static List<ChangeEntry> all() {
        synchronized (LOCK) {
            return new ArrayList<>(ENTRIES);
        }
    }

    private static boolean samePath(Path a, Path b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        return a.toAbsolutePath().normalize().equals(b.toAbsolutePath().normalize());
    }

    public static void loadForProject(Path projectDir) {
        if (projectDir == null) {
            clear();
            return;
        }
        Path prev = activeProjectDir;
        if (prev != null && !samePath(prev, projectDir)) {
            flushNow();
        }
        List<ChangeEntry> loaded = readWithBackup(projectDir);
        synchronized (LOCK) {
            if (!samePath(projectDir, activeProjectDir)) {
                ENTRIES.clear();
                RECENT_DEDUP.clear();
                activeProjectDir = projectDir;
                dirty = false;
                ENTRIES.addAll(loaded);
            }
            REVISION.incrementAndGet();
        }
    }

    public static void clear() {
        flushNow();
        synchronized (LOCK) {
            ENTRIES.clear();
            RECENT_DEDUP.clear();
            activeProjectDir = null;
            dirty = false;
            REVISION.incrementAndGet();
        }
    }

    public static void clearIfProject(Path projectDir) {
        if (projectDir == null || !samePath(projectDir, activeProjectDir)) {
            return;
        }
        flushNowIfProject(projectDir);
        synchronized (LOCK) {
            if (!samePath(projectDir, activeProjectDir)) {
                return;
            }
            ENTRIES.clear();
            RECENT_DEDUP.clear();
            activeProjectDir = null;
            dirty = false;
            REVISION.incrementAndGet();
        }
    }

    public static void clearEntries() {
        synchronized (LOCK) {
            ENTRIES.clear();
            RECENT_DEDUP.clear();
            dirty = true;
            REVISION.incrementAndGet();
            scheduleSaveLocked();
        }
    }

    public static void recordTerrain(String dim, int cx, int cz, int changedCols) {
        if (dim == null || activeProjectDir == null) {
            return;
        }
        long now = System.currentTimeMillis();
        String dedupKey = "T|" + dim + "|" + cx + "|" + cz;
        if (isDuplicate(dedupKey, now)) {
            return;
        }
        addEntry(new ChangeEntry(now, dim.intern(), cx * 16 + 8, 64, cz * 16 + 8,
                ChangeType.TERRAIN, String.valueOf(changedCols)));
    }

    public static void recordContainerAdded(String dim, int x, int y, int z, String title) {
        if (dim == null || activeProjectDir == null) {
            return;
        }
        long now = System.currentTimeMillis();
        String dedupKey = "A|" + dim + "|" + x + "|" + y + "|" + z + "|" + title;
        if (isDuplicate(dedupKey, now)) {
            return;
        }
        addEntry(new ChangeEntry(now, dim.intern(), x, y, z,
                ChangeType.CONTAINER_ADDED, title == null ? "" : title));
    }

    public static void recordContainerRemoved(String dim, int x, int y, int z, String title) {
        if (dim == null || activeProjectDir == null) {
            return;
        }
        long now = System.currentTimeMillis();
        String dedupKey = "R|" + dim + "|" + x + "|" + y + "|" + z + "|" + title;
        if (isDuplicate(dedupKey, now)) {
            return;
        }
        addEntry(new ChangeEntry(now, dim.intern(), x, y, z,
                ChangeType.CONTAINER_REMOVED, title == null ? "" : title));
    }

    public static void recordContainerChanged(String dim, int x, int y, int z, String title,
                                              int oldFilled, int newFilled) {
        if (dim == null || activeProjectDir == null) {
            return;
        }
        long now = System.currentTimeMillis();
        String dedupKey = "C|" + dim + "|" + x + "|" + y + "|" + z + "|" + oldFilled + "->" + newFilled;
        if (isDuplicate(dedupKey, now)) {
            return;
        }
        String detail = (title == null ? "" : title) + "|" + oldFilled + "|" + newFilled;
        addEntry(new ChangeEntry(now, dim.intern(), x, y, z, ChangeType.CONTAINER_CHANGED, detail));
    }

    private static boolean isDuplicate(String key, long now) {
        if (RECENT_DEDUP.size() > 4096) {
            RECENT_DEDUP.entrySet().removeIf(e -> now - e.getValue() > DEDUP_MS);
        }
        Long prev = RECENT_DEDUP.get(key);
        if (prev != null && now - prev < DEDUP_MS) {
            return true;
        }
        RECENT_DEDUP.put(key, now);
        return false;
    }

    private static void addEntry(ChangeEntry entry) {
        synchronized (LOCK) {
            ENTRIES.add(0, entry);
            while (ENTRIES.size() > MAX_ENTRIES) {
                ENTRIES.remove(ENTRIES.size() - 1);
            }
            dirty = true;
            REVISION.incrementAndGet();
            scheduleSaveLocked();
        }
    }

    private static void scheduleSaveLocked() {
        if (activeProjectDir == null) {
            return;
        }
        if (SAVE_SCHEDULED.compareAndSet(false, true)) {
            IO.schedule(ChunkChangeLog::flushNow, SAVE_DEBOUNCE_MS, TimeUnit.MILLISECONDS);
        }
    }

    public static void flushAsync() {
        if (!dirty || activeProjectDir == null) {
            return;
        }
        IO.execute(ChunkChangeLog::flushNow);
    }

    public static void flushNowIfProject(Path projectDir) {
        if (projectDir == null || !samePath(projectDir, activeProjectDir)) {
            return;
        }
        flushNow();
    }

    public static void flushNow() {
        Path dir;
        List<ChangeEntry> snapshot;
        synchronized (LOCK) {
            SAVE_SCHEDULED.set(false);
            if (!dirty || activeProjectDir == null) {
                return;
            }
            dirty = false;
            dir = activeProjectDir;
            snapshot = new ArrayList<>(ENTRIES);
        }
        writeFile(dir.resolve(FILE_NAME), snapshot);
    }

    private static void writeFile(Path file, List<ChangeEntry> snapshot) {
        synchronized (WRITE_LOCK) {
            try {
                Files.createDirectories(file.getParent());
                Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
                Path bak = file.resolveSibling(file.getFileName() + ".bak");
                try (FileOutputStream fos = new FileOutputStream(tmp.toFile());
                     BufferedOutputStream bos = new BufferedOutputStream(fos, 32768)) {
                    bos.write((MAGIC >>> 24) & 0xFF);
                    bos.write((MAGIC >>> 16) & 0xFF);
                    bos.write((MAGIC >>> 8) & 0xFF);
                    bos.write(MAGIC & 0xFF);
                    GZIPOutputStream gz = new GZIPOutputStream(bos, 16384);
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(gz, 32768));
                    out.writeInt(snapshot.size());
                    for (ChangeEntry e : snapshot) {
                        out.writeLong(e.timestamp());
                        out.writeUTF(e.dimension());
                        out.writeInt(e.x());
                        out.writeInt(e.y());
                        out.writeInt(e.z());
                        out.writeByte(e.type().ordinal());
                        out.writeUTF(e.detail() == null ? "" : e.detail());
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
                System.err.println("[ChunkVault] Failed to write chunkvault_changelog.dat: " + e);
            }
        }
    }

    private static List<ChangeEntry> readWithBackup(Path projectDir) {
        Path main = projectDir.resolve(FILE_NAME);
        Path bak = projectDir.resolve(FILE_NAME + ".bak");
        List<ChangeEntry> list = new ArrayList<>();
        if (Files.isRegularFile(main) && readFile(main, list)) {
            return list;
        }
        list.clear();
        if (Files.isRegularFile(bak) && readFile(bak, list)) {
            return list;
        }
        return new ArrayList<>();
    }

    private static boolean readFile(Path file, List<ChangeEntry> out) {
        try (BufferedInputStream bis = new BufferedInputStream(Files.newInputStream(file), 32768)) {
            int b0 = bis.read();
            int b1 = bis.read();
            int b2 = bis.read();
            int b3 = bis.read();
            int magic = (b0 << 24) | (b1 << 16) | (b2 << 8) | b3;
            if (magic != MAGIC) {
                return false;
            }
            DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(bis, 16384), 32768));
            int count = in.readInt();
            if (count < 0 || count > 20000) {
                return false;
            }
            ChangeType[] types = ChangeType.values();
            for (int i = 0; i < count; i++) {
                long ts = in.readLong();
                String dim = in.readUTF().intern();
                int x = in.readInt();
                int y = in.readInt();
                int z = in.readInt();
                int ord = in.readUnsignedByte();
                ChangeType type = (ord >= 0 && ord < types.length) ? types[ord] : ChangeType.TERRAIN;
                String detail = in.readUTF();
                out.add(new ChangeEntry(ts, dim, x, y, z, type, detail));
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
