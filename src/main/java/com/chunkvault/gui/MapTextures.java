package com.chunkvault.gui;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.FilterMode;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class MapTextures {

    static final int[] SIZE = {256, 128, 64};
    private static final int[] PX_PER_CHUNK = {16, 8, 4};

    private static final int BUILD_PER_FRAME = 10;
    private static final int UPLOAD_PER_FRAME = 14;
    private static final int DIRTY_CHUNKS_PER_FRAME = 96;
    private static final int DIRTY_REGIONS_PER_FRAME = 16;
    private static final long EVICT_AFTER_MS = 15000L;
    private static final int MAX_GPU_REGIONS = 512;

    private static final class RegionTexture extends DynamicTexture {
        private boolean linear;

        RegionTexture(String name, int size) {
            super(name, size, size, true);
        }

        void setLinear(boolean smooth) {
            if (this.linear != smooth) {
                this.linear = smooth;
                this.sampler = RenderSystem.getSamplerCache().getClampToEdge(
                        smooth ? FilterMode.LINEAR : FilterMode.NEAREST);
            }
        }
    }

    static final class Lod {
        RegionTexture tex;
        NativeImage img;
        Identifier id;
        int size;
        boolean needsUpload;
        boolean ready;

        void setLinear(boolean smooth) {
            if (tex != null) {
                tex.setLinear(smooth);
            }
        }
    }

    private static final class Region {
        final Lod[] lods = new Lod[3];
        long lastUsed;
    }

    private static final Map<String, Map<Long, Region>> REGIONS = new HashMap<>();

    private static boolean ok = true;
    private static int counter;
    private static int session = -1;
    private static int buildLeft;
    private static int uploadLeft;
    private static long lastEvictMs;

    private MapTextures() {}

    static boolean available() {
        return ok;
    }

    private static void fail(Throwable t) {
        if (ok) {
            System.err.println("[ChunkVault] Map texture error, falling back to fill renderer: " + t);
        }
        ok = false;
    }

    static void beginFrame(long frame, String dimension) {
        buildLeft = BUILD_PER_FRAME;
        uploadLeft = UPLOAD_PER_FRAME;

        int s = ProjectMap.sessionCounter();
        if (s != session) {
            closeAll();
            session = s;
        }

        Map<Long, Region> regions = REGIONS.get(dimension);
        Set<Long> dirtyRegs = ProjectMap.dirtyRegions(dimension);
        if (regions != null && !dirtyRegs.isEmpty()) {
            int n = 0;
            Iterator<Long> it = dirtyRegs.iterator();
            while (it.hasNext() && n < DIRTY_REGIONS_PER_FRAME) {
                long rKey = it.next();
                it.remove();
                n++;
                Region r = regions.get(rKey);
                if (r == null) {
                    continue;
                }
                int rx = MapCache.keyX(rKey);
                int rz = MapCache.keyZ(rKey);
                ProjectMap.RegionTile tile = ProjectMap.getRegionTile(dimension, rx, rz, false);
                if (tile == null) {
                    continue;
                }
                try {
                    for (int i = 0; i < 3; i++) {
                        Lod lod = r.lods[i];
                        if (lod != null) {
                            fullFill(lod, i, tile);
                        }
                    }
                } catch (Throwable t) {
                    fail(t);
                    return;
                }
            }
        } else if (regions == null && !dirtyRegs.isEmpty()) {
            dirtyRegs.clear();
        }

        Set<Long> dirty = ProjectMap.dirtyChunks(dimension);
        if (regions != null && !dirty.isEmpty()) {
            int n = 0;
            Iterator<Long> it = dirty.iterator();
            while (it.hasNext() && n < DIRTY_CHUNKS_PER_FRAME) {
                long key = it.next();
                it.remove();
                n++;
                int cx = MapCache.keyX(key);
                int cz = MapCache.keyZ(key);
                int rx = cx >> 4;
                int rz = cz >> 4;
                Region r = regions.get(MapCache.key(rx, rz));
                if (r == null) {
                    continue;
                }
                ProjectMap.RegionTile tile = ProjectMap.getRegionTile(dimension, rx, rz, false);
                int[] px = tile == null ? null : tile.getChunk(cx & 15, cz & 15);
                try {
                    for (int i = 0; i < 3; i++) {
                        Lod lod = r.lods[i];
                        if (lod != null) {
                            writeChunk(lod, i, cx & 15, cz & 15, px);
                            lod.needsUpload = true;
                        }
                    }
                } catch (Throwable t) {
                    fail(t);
                    return;
                }
            }
        } else if (regions == null && !dirty.isEmpty()) {
            dirty.clear();
        }

        long nowMs = System.currentTimeMillis();
        if (nowMs - lastEvictMs >= 2000L) {
            lastEvictMs = nowMs;
            evict(nowMs);
        }
    }

    static Lod acquire(String dimension, int rx, int rz, int lodIdx, long frame) {
        return acquire(dimension, rx, rz, lodIdx, frame, false);
    }

    static Lod acquire(String dimension, int rx, int rz, int lodIdx, long frame, boolean linear) {
        if (!ok) {
            return null;
        }
        try {
            Map<Long, Region> regions = REGIONS.computeIfAbsent(dimension, k -> new HashMap<>());
            long rKey = MapCache.key(rx, rz);
            Region r = regions.get(rKey);
            Lod lod = r == null ? null : r.lods[lodIdx];

            if (lod == null) {
                ProjectMap.RegionTile tile = ProjectMap.getRegionTile(dimension, rx, rz, true);
                if (tile == null) {
                    if (r != null) {
                        r.lastUsed = System.currentTimeMillis();
                        Lod fb = fallbackReady(r, lodIdx);
                        if (fb != null) {
                            fb.setLinear(linear);
                        }
                        return fb;
                    }
                    return null;
                }
                if (r == null) {
                    r = new Region();
                    regions.put(rKey, r);
                }
                r.lastUsed = System.currentTimeMillis();
                int cost = lodIdx == 0 ? 2 : 1;
                if (buildLeft < cost) {
                    Lod fb = fallbackReady(r, lodIdx);
                    if (fb != null) {
                        fb.setLinear(linear);
                    }
                    return fb;
                }
                buildLeft -= cost;
                lod = createLod(lodIdx);
                r.lods[lodIdx] = lod;
                fullFill(lod, lodIdx, tile);
            } else {
                r.lastUsed = System.currentTimeMillis();
            }

            if (lod.needsUpload && uploadLeft > 0) {
                uploadLeft--;
                lod.tex.upload();
                lod.needsUpload = false;
                lod.ready = true;
            }
            Lod out = lod.ready ? lod : fallbackReady(r, lodIdx);
            if (out != null) {
                out.setLinear(linear);
            }
            return out;
        } catch (Throwable t) {
            fail(t);
            return null;
        }
    }

    private static Lod fallbackReady(Region r, int preferred) {
        for (int dist = 1; dist < 3; dist++) {
            int lower = preferred - dist;
            if (lower >= 0 && r.lods[lower] != null && r.lods[lower].ready) {
                return r.lods[lower];
            }
            int higher = preferred + dist;
            if (higher < 3 && r.lods[higher] != null && r.lods[higher].ready) {
                return r.lods[higher];
            }
        }
        return null;
    }

    private static Lod createLod(int lodIdx) {
        int size = SIZE[lodIdx];
        int n = ++counter;
        RegionTexture tex = new RegionTexture("chunkvault_map_" + n, size);
        NativeImage img = tex.getPixels();
        if (img == null) {
            tex.close();
            throw new IllegalStateException("DynamicTexture has no pixels");
        }
        Identifier id = Identifier.fromNamespaceAndPath("chunkvault", "map/" + n);
        Minecraft.getInstance().getTextureManager().register(id, tex);

        Lod lod = new Lod();
        lod.tex = tex;
        lod.img = img;
        lod.id = id;
        lod.size = size;
        return lod;
    }

    private static void fullFill(Lod lod, int lodIdx, ProjectMap.RegionTile tile) {
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                int[] px = tile.getChunk(lx, lz);
                writeChunk(lod, lodIdx, lx, lz, px);
            }
        }
        lod.needsUpload = true;
    }

    private static void writeChunk(Lod lod, int lodIdx, int lx, int lz, int[] px) {
        int n = PX_PER_CHUNK[lodIdx];
        NativeImage img = lod.img;
        int baseX = lx * n;
        int baseY = lz * n;
        if (px == null) {
            for (int y = 0; y < n; y++) {
                for (int x = 0; x < n; x++) {
                    img.setPixel(baseX + x, baseY + y, 0);
                }
            }
            return;
        }
        if (lodIdx == 0) {
            for (int y = 0; y < 16; y++) {
                int row = y << 4;
                for (int x = 0; x < 16; x++) {
                    img.setPixel(baseX + x, baseY + y, px[row + x]);
                }
            }
            return;
        }
        int factor = 16 / n;
        for (int y = 0; y < n; y++) {
            for (int x = 0; x < n; x++) {
                img.setPixel(baseX + x, baseY + y, MapCache.downsampleBlock(px, x, y, factor));
            }
        }
    }

    private static void evict(long nowMs) {
        int totalRegions = 0;
        for (Map<Long, Region> regions : REGIONS.values()) {
            Iterator<Region> it = regions.values().iterator();
            while (it.hasNext()) {
                Region r = it.next();
                if (nowMs - r.lastUsed > EVICT_AFTER_MS) {
                    for (Lod lod : r.lods) {
                        closeLod(lod);
                    }
                    it.remove();
                } else {
                    totalRegions++;
                }
            }
        }
        if (totalRegions > MAX_GPU_REGIONS) {
            List<Map.Entry<Long, Region>> all = new ArrayList<>(totalRegions);
            Map<Region, Map<Long, Region>> owner = new HashMap<>(totalRegions);
            for (Map<Long, Region> regions : REGIONS.values()) {
                for (var e : regions.entrySet()) {
                    all.add(e);
                    owner.put(e.getValue(), regions);
                }
            }
            all.sort(Comparator.comparingLong(e -> e.getValue().lastUsed));
            int toDrop = totalRegions - (MAX_GPU_REGIONS * 3 / 4);
            for (int i = 0; i < toDrop && i < all.size(); i++) {
                var e = all.get(i);
                Region r = e.getValue();
                for (Lod lod : r.lods) {
                    closeLod(lod);
                }
                Map<Long, Region> map = owner.get(r);
                if (map != null) {
                    map.remove(e.getKey());
                }
            }
        }
    }

    private static void closeAll() {
        for (Map<Long, Region> regions : REGIONS.values()) {
            for (Region r : regions.values()) {
                for (Lod lod : r.lods) {
                    closeLod(lod);
                }
            }
        }
        REGIONS.clear();
    }

    private static void closeLod(Lod lod) {
        if (lod == null) {
            return;
        }
        try {
            Minecraft.getInstance().getTextureManager().release(lod.id);
            lod.tex.close();
        } catch (Throwable ignored) {
        }
    }
}
