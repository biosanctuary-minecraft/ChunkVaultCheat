package com.chunkvault.autopilot;

import com.chunkvault.bot.BotSeedOracle;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.RandomState;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Predictive Nether terrain and biome classifier backed by RandomState + NoiseGeneratorSettings.NETHER.
 * Samples on a coarse 4x4x4 grid with bounded caching for 3D A* pathfinding through unloaded chunks.
 */
public final class NetherSeedTerrain {

    public static final byte CELL_OPEN = 0;
    public static final byte CELL_SOLID = 1;
    public static final byte CELL_LAVA = 2;

    private static final int MAX_DENSITY_CACHE = 65_536;
    private static final int MAX_BIOME_CACHE = 32_768;

    private static final Map<Long, Byte> DENSITY_CACHE = new ConcurrentHashMap<>();
    private static final Map<Long, Boolean> BASALT_CACHE = new ConcurrentHashMap<>();

    private static volatile long cachedSeed;
    private static volatile boolean hasCachedSeed;

    private NetherSeedTerrain() {}

    public static void invalidate() {
        DENSITY_CACHE.clear();
        BASALT_CACHE.clear();
        hasCachedSeed = false;
    }

    private static void ensureSeed(long seed) {
        if (!hasCachedSeed || cachedSeed != seed) {
            synchronized (NetherSeedTerrain.class) {
                if (!hasCachedSeed || cachedSeed != seed) {
                    DENSITY_CACHE.clear();
                    BASALT_CACHE.clear();
                    cachedSeed = seed;
                    hasCachedSeed = true;
                }
            }
        }
    }

    private static long cellKey(int gx, int gy, int gz) {
        return ((long) (gx & 0x3FFFFFFL) << 38)
                | ((long) (gz & 0x3FFFFFFL) << 12)
                | (long) (gy & 0xFFL);
    }

    private static long colKey(int gx, int gz) {
        return ((long) gx << 32) | (gz & 0xFFFFFFFFL);
    }

    public static byte classifyCell(long seed, int wx, int wy, int wz) {
        if (wy <= 4 || wy >= 123) {
            return CELL_SOLID;
        }
        if (wy < 0) {
            return CELL_SOLID;
        }
        ensureSeed(seed);
        if (DENSITY_CACHE.size() > MAX_DENSITY_CACHE) {
            DENSITY_CACHE.clear();
        }
        int gx = wx >> 2;
        int gy = wy >> 2;
        int gz = wz >> 2;
        long key = cellKey(gx, gy, gz);
        Byte cached = DENSITY_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        int cx = (gx << 2) + 2;
        int cy = (gy << 2) + 2;
        int cz = (gz << 2) + 2;
        RandomState rs = BotSeedOracle.get().getNetherRandomState(seed);
        double density = rs.router().finalDensity().compute(new DensityFunction.SinglePointContext(cx, cy, cz));
        byte result;
        if (cy <= 31) {
            result = density <= 0.0 ? CELL_LAVA : CELL_SOLID;
        } else {
            // MC Nether opens into air around density <= 0.0; check center (-0.005) and 6 faces (<= 0.005)
            if (density > -0.005) {
                result = CELL_SOLID;
            } else {
                var router = rs.router().finalDensity();
                boolean safe = router.compute(new DensityFunction.SinglePointContext(cx + 2, cy, cz)) <= 0.005
                        && router.compute(new DensityFunction.SinglePointContext(cx - 2, cy, cz)) <= 0.005
                        && router.compute(new DensityFunction.SinglePointContext(cx, cy + 2, cz)) <= 0.005
                        && router.compute(new DensityFunction.SinglePointContext(cx, cy - 2, cz)) <= 0.005
                        && router.compute(new DensityFunction.SinglePointContext(cx, cy, cz + 2)) <= 0.005
                        && router.compute(new DensityFunction.SinglePointContext(cx, cy, cz - 2)) <= 0.005;
                result = safe ? CELL_OPEN : CELL_SOLID;
            }
        }
        DENSITY_CACHE.put(key, result);
        return result;
    }

    public static boolean isPassable(long seed, int wx, int wy, int wz) {
        return classifyCell(seed, wx, wy, wz) == CELL_OPEN;
    }

    public static boolean isSolidExact(long seed, int wx, int wy, int wz) {
        if (wy <= 31 || wy >= 123) {
            return true;
        }
        return classifyCell(seed, wx, wy, wz) != CELL_OPEN;
    }

    public static boolean isLavaHazard(long seed, int wx, int wy, int wz) {
        if (wy <= 31) {
            return classifyCell(seed, wx, wy, wz) == CELL_LAVA;
        }
        return wy <= 35 && classifyCell(seed, wx, 31, wz) == CELL_LAVA;
    }

    public static boolean isBasaltDelta(long seed, int wx, int wy, int wz) {
        ensureSeed(seed);
        if (BASALT_CACHE.size() > MAX_BIOME_CACHE) {
            BASALT_CACHE.clear();
        }
        int gx = wx >> 2;
        int gz = wz >> 2;
        long key = colKey(gx, gz);
        Boolean cached = BASALT_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        ResourceKey<Biome> biome = BotSeedOracle.get().getNetherBiome(seed, wx, wy, wz);
        boolean basalt = Biomes.BASALT_DELTAS.equals(biome);
        BASALT_CACHE.put(key, basalt);
        return basalt;
    }
}
