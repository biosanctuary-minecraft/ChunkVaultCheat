package com.chunkvault.state;

import net.minecraft.core.BlockPos;

import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tracks blocks placed or broken by the local player / autopilot so BaseFinder
 * ignores self-placed utility blocks and ChunkChangeLog ignores self-edits.
 */
public final class PlayerPlacementTracker {

    private static final int MAX_PLACED_TRACKED = 8192;
    private static final long BROKEN_TTL_MS = 15_000L;
    private static final long CHUNK_TOUCH_TTL_MS = 20_000L;

    private static final Set<String> PLACED_BLOCKS = ConcurrentHashMap.newKeySet();
    private static final Map<String, Long> RECENTLY_BROKEN = new ConcurrentHashMap<>();
    private static final Map<String, Long> RECENTLY_TOUCHED_CHUNKS = new ConcurrentHashMap<>();

    private PlayerPlacementTracker() {}

    private static String blockKey(String dim, int x, int y, int z) {
        return dim + "|" + x + "|" + y + "|" + z;
    }

    private static String chunkKey(String dim, int cx, int cz) {
        return dim + "|" + cx + "|" + cz;
    }

    public static void markPlaced(String dim, BlockPos pos) {
        if (dim == null || pos == null) {
            return;
        }
        if (PLACED_BLOCKS.size() >= MAX_PLACED_TRACKED) {
            prunePlaced();
        }
        PLACED_BLOCKS.add(blockKey(dim, pos.getX(), pos.getY(), pos.getZ()));
        markChunkTouched(dim, pos.getX() >> 4, pos.getZ() >> 4);
    }

    public static void markBroken(String dim, BlockPos pos) {
        if (dim == null || pos == null) {
            return;
        }
        String bk = blockKey(dim, pos.getX(), pos.getY(), pos.getZ());
        PLACED_BLOCKS.remove(bk);
        if (RECENTLY_BROKEN.size() > 2048) {
            pruneMap(RECENTLY_BROKEN, BROKEN_TTL_MS);
        }
        RECENTLY_BROKEN.put(bk, System.currentTimeMillis());
        markChunkTouched(dim, pos.getX() >> 4, pos.getZ() >> 4);
    }

    public static void markChunkTouched(String dim, int cx, int cz) {
        if (dim == null) {
            return;
        }
        if (RECENTLY_TOUCHED_CHUNKS.size() > 2048) {
            pruneMap(RECENTLY_TOUCHED_CHUNKS, CHUNK_TOUCH_TTL_MS);
        }
        RECENTLY_TOUCHED_CHUNKS.put(chunkKey(dim, cx, cz), System.currentTimeMillis());
    }

    public static boolean isPlayerPlaced(String dim, int x, int y, int z) {
        return dim != null && PLACED_BLOCKS.contains(blockKey(dim, x, y, z));
    }

    public static boolean wasRecentlyBrokenByPlayer(String dim, int x, int y, int z) {
        if (dim == null) {
            return false;
        }
        String bk = blockKey(dim, x, y, z);
        Long ts = RECENTLY_BROKEN.get(bk);
        if (ts == null) {
            return false;
        }
        if (System.currentTimeMillis() - ts > BROKEN_TTL_MS) {
            RECENTLY_BROKEN.remove(bk, ts);
            return false;
        }
        return true;
    }

    public static boolean wasChunkRecentlyTouchedByPlayer(String dim, int cx, int cz) {
        if (dim == null) {
            return false;
        }
        String ck = chunkKey(dim, cx, cz);
        Long ts = RECENTLY_TOUCHED_CHUNKS.get(ck);
        if (ts == null) {
            return false;
        }
        if (System.currentTimeMillis() - ts > CHUNK_TOUCH_TTL_MS) {
            RECENTLY_TOUCHED_CHUNKS.remove(ck, ts);
            return false;
        }
        return true;
    }

    public static void clear() {
        PLACED_BLOCKS.clear();
        RECENTLY_BROKEN.clear();
        RECENTLY_TOUCHED_CHUNKS.clear();
    }

    private static void prunePlaced() {
        int removeTarget = PLACED_BLOCKS.size() / 4;
        Iterator<String> it = PLACED_BLOCKS.iterator();
        int removed = 0;
        while (it.hasNext() && removed < removeTarget) {
            it.next();
            it.remove();
            removed++;
        }
    }

    private static void pruneMap(Map<String, Long> map, long ttlMs) {
        long now = System.currentTimeMillis();
        map.entrySet().removeIf(e -> now - e.getValue() > ttlMs);
    }
}
