package com.chunkvault.bot;

import com.chunkvault.state.BaseAreaStore;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Exact Minecraft 26.2 world-seed biome oracle backed by VanillaRegistries + RandomState.
 */
public final class BotSeedOracle {
    public record BiomeSearchResult(BlockPos pos, ResourceKey<Biome> biome, double distance) {}

    private record SeedKey(long seed, boolean nether) {}

    private static final BotSeedOracle INSTANCE = new BotSeedOracle();

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "chunkvault-seed-oracle");
        t.setDaemon(true);
        return t;
    });

    private final Map<SeedKey, RandomState> randomStateCache = new ConcurrentHashMap<>();
    private final Map<SeedKey, Climate.Sampler> climateSamplerCache = new ConcurrentHashMap<>();
    private final Map<Long, DensitySampler> netherDensityCache = new ConcurrentHashMap<>();
    private volatile HolderLookup.Provider registryLookup;
    private volatile Climate.ParameterList<ResourceKey<Biome>> overworldBiomes;
    private volatile Climate.ParameterList<ResourceKey<Biome>> netherBiomes;
    private volatile Map<String, ResourceKey<Biome>> biomesByName;

    private BotSeedOracle() {}

    public static BotSeedOracle get() {
        return INSTANCE;
    }

    public static OptionalLong parseSeedString(String raw) {
        if (raw == null) return OptionalLong.empty();
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return OptionalLong.empty();
        try {
            return OptionalLong.of(Long.parseLong(trimmed));
        } catch (NumberFormatException ignored) {
            return OptionalLong.of(trimmed.hashCode());
        }
    }

    private void ensureInitialized() {
        if (registryLookup != null) return;
        synchronized (this) {
            if (registryLookup != null) return;
            registryLookup = VanillaRegistries.createWorldLookup();
            Map<MultiNoiseBiomeSourceParameterList.Preset, Climate.ParameterList<ResourceKey<Biome>>> presets =
                    MultiNoiseBiomeSourceParameterList.knownPresets();
            overworldBiomes = presets.get(MultiNoiseBiomeSourceParameterList.Preset.OVERWORLD);
            netherBiomes = presets.get(MultiNoiseBiomeSourceParameterList.Preset.NETHER);

            Map<String, ResourceKey<Biome>> nameMap = new HashMap<>();
            MultiNoiseBiomeSourceParameterList.Preset.OVERWORLD.usedBiomes()
                    .forEach(k -> nameMap.put(k.identifier().getPath().toLowerCase(Locale.ROOT), k));
            MultiNoiseBiomeSourceParameterList.Preset.NETHER.usedBiomes()
                    .forEach(k -> nameMap.putIfAbsent(k.identifier().getPath().toLowerCase(Locale.ROOT), k));
            biomesByName = Map.copyOf(nameMap);
        }
    }

    private RandomState getRandomState(long seed, boolean nether) {
        ensureInitialized();
        return randomStateCache.computeIfAbsent(new SeedKey(seed, nether), k -> {
            if (randomStateCache.size() > 8) randomStateCache.clear();
            ResourceKey<NoiseGeneratorSettings> settingsKey =
                    k.nether() ? NoiseGeneratorSettings.NETHER : NoiseGeneratorSettings.OVERWORLD;
            NoiseGeneratorSettings settings = registryLookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                    .getOrThrow(settingsKey).value();
            return RandomState.create(registryLookup.lookupOrThrow(Registries.NOISE), k.seed(), settings);
        });
    }

    private Climate.Sampler getClimateSampler(long seed, boolean nether) {
        ensureInitialized();
        return climateSamplerCache.computeIfAbsent(new SeedKey(seed, nether), k -> {
            if (climateSamplerCache.size() > 8) climateSamplerCache.clear();
            return getRandomState(k.seed(), k.nether()).createClimateSampler(SamplerContext.EMPTY_UNCACHED);
        });
    }

    public DensitySampler getNetherFinalDensitySampler(long seed) {
        ensureInitialized();
        return netherDensityCache.computeIfAbsent(seed, s -> {
            if (netherDensityCache.size() > 8) netherDensityCache.clear();
            RandomState rs = getRandomState(s, true);
            DensityFunction df = registryLookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                    .getOrThrow(NoiseGeneratorSettings.NETHER).value().noiseRouter().finalDensity();
            return rs.getSampler(df);
        });
    }

    public ResourceKey<Biome> getOverworldBiome(long seed, int blockX, int blockY, int blockZ) {
        return overworldBiomes.findValue(getClimateSampler(seed, false).sample(blockX >> 2, blockY >> 2, blockZ >> 2));
    }

    public RandomState getNetherRandomState(long seed) {
        return getRandomState(seed, true);
    }

    public ResourceKey<Biome> getNetherBiome(long seed, int blockX, int blockY, int blockZ) {
        return netherBiomes.findValue(getClimateSampler(seed, true).sample(blockX >> 2, blockY >> 2, blockZ >> 2));
    }

    public Optional<ResourceKey<Biome>> resolveBiomeByName(String rawName) {
        if (rawName == null || rawName.isBlank()) return Optional.empty();
        ensureInitialized();
        String norm = rawName.trim().toLowerCase(Locale.ROOT)
                .replace("minecraft:", "")
                .replace('-', '_')
                .replace(' ', '_');
        ResourceKey<Biome> exact = biomesByName.get(norm);
        if (exact != null) return Optional.of(exact);
        for (Map.Entry<String, ResourceKey<Biome>> e : biomesByName.entrySet()) {
            if (e.getKey().contains(norm)) return Optional.of(e.getValue());
        }
        return Optional.empty();
    }

    public Optional<BiomeSearchResult> findNearestOverworldBiome(
            long seed,
            BlockPos origin,
            Set<ResourceKey<Biome>> targets,
            int maxRadius,
            int stepBlocks,
            List<BaseAreaStore.BaseZone> excludeZones,
            int baseExcludeMargin,
            List<BlockPos> exhaustedSpots,
            int exhaustedRadius
    ) {
        if (origin == null || targets == null || targets.isEmpty()) return Optional.empty();
        int step = Math.max(16, stepBlocks);
        int maxR = Math.max(step, maxRadius);
        boolean checkHighAltitude = targets.contains(Biomes.CHERRY_GROVE) || targets.contains(Biomes.GROVE);

        Climate.Sampler sampler = getClimateSampler(seed, false);
        Climate.ParameterList<ResourceKey<Biome>> list = overworldBiomes;

        BiomeSearchResult fallback = null;
        int fallbackRing = Integer.MAX_VALUE;
        long exhaustedSq = (long) exhaustedRadius * exhaustedRadius;

        for (int radius = step; radius <= maxR; radius += step) {
            if (fallback != null && radius > fallbackRing + step * 4) {
                return Optional.of(fallback);
            }

            for (int dx = -radius; dx <= radius; dx += step) {
                for (int dz = -radius; dz <= radius; dz += step) {
                    if (Math.abs(dx) != radius && Math.abs(dz) != radius) continue;

                    int wx = origin.getX() + dx;
                    int wz = origin.getZ() + dz;

                    if (isExcluded(wx, wz, excludeZones, baseExcludeMargin, exhaustedSpots, exhaustedSq)) {
                        continue;
                    }

                    ResourceKey<Biome> matched = sampleMatched(sampler, list, wx, wz, targets, checkHighAltitude);
                    if (matched == null) continue;

                    double dist = Math.hypot(dx, dz);
                    if (countMatchingNeighbors(sampler, list, wx, wz, targets, checkHighAltitude) >= 2) {
                        return Optional.of(new BiomeSearchResult(new BlockPos(wx, 64, wz), matched, dist));
                    }
                    if (fallback == null || dist < fallback.distance()) {
                        fallback = new BiomeSearchResult(new BlockPos(wx, 64, wz), matched, dist);
                        fallbackRing = radius;
                    }
                }
            }
        }

        return Optional.ofNullable(fallback);
    }

    public CompletableFuture<Optional<BiomeSearchResult>> findNearestOverworldBiomeAsync(
            long seed,
            BlockPos origin,
            Set<ResourceKey<Biome>> targets,
            int maxRadius,
            int stepBlocks,
            List<BaseAreaStore.BaseZone> excludeZones,
            int baseExcludeMargin,
            List<BlockPos> exhaustedSpots,
            int exhaustedRadius
    ) {
        List<BaseAreaStore.BaseZone> zonesCopy = excludeZones == null ? List.of() : List.copyOf(excludeZones);
        List<BlockPos> exhaustedCopy = exhaustedSpots == null ? List.of() : List.copyOf(exhaustedSpots);
        BlockPos originCopy = origin.immutable();
        Set<ResourceKey<Biome>> targetsCopy = Set.copyOf(targets);

        return CompletableFuture.supplyAsync(() ->
                        findNearestOverworldBiome(
                                seed, originCopy, targetsCopy, maxRadius, stepBlocks,
                                zonesCopy, baseExcludeMargin, exhaustedCopy, exhaustedRadius
                        ),
                executor
        );
    }

    public static boolean isSlimeChunk(long seed, int chunkX, int chunkZ) {
        RandomSource random = WorldgenRandom.seedSlimeChunk(chunkX, chunkZ, seed, 987234911L);
        return random.nextInt(10) == 0;
    }

    private static ResourceKey<Biome> sampleMatched(
            Climate.Sampler sampler,
            Climate.ParameterList<ResourceKey<Biome>> list,
            int wx,
            int wz,
            Set<ResourceKey<Biome>> targets,
            boolean checkHighAltitude
    ) {
        ResourceKey<Biome> b64 = list.findValue(sampler.sample(wx >> 2, 64 >> 2, wz >> 2));
        if (targets.contains(b64)) return b64;
        if (checkHighAltitude) {
            ResourceKey<Biome> b110 = list.findValue(sampler.sample(wx >> 2, 110 >> 2, wz >> 2));
            if (targets.contains(b110)) return b110;
        }
        return null;
    }

    private static int countMatchingNeighbors(
            Climate.Sampler sampler,
            Climate.ParameterList<ResourceKey<Biome>> list,
            int wx,
            int wz,
            Set<ResourceKey<Biome>> targets,
            boolean checkHighAltitude
    ) {
        int hits = 0;
        if (sampleMatched(sampler, list, wx + 16, wz, targets, checkHighAltitude) != null) hits++;
        if (sampleMatched(sampler, list, wx - 16, wz, targets, checkHighAltitude) != null) hits++;
        if (sampleMatched(sampler, list, wx, wz + 16, targets, checkHighAltitude) != null) hits++;
        if (sampleMatched(sampler, list, wx, wz - 16, targets, checkHighAltitude) != null) hits++;
        return hits;
    }

    private static boolean isExcluded(
            int wx,
            int wz,
            List<BaseAreaStore.BaseZone> excludeZones,
            int baseExcludeMargin,
            List<BlockPos> exhaustedSpots,
            long exhaustedSq
    ) {
        if (excludeZones != null) {
            for (BaseAreaStore.BaseZone z : excludeZones) {
                if (z.enabled() && z.protectBreak()
                        && z.containsXZWithMargin(wx, wz, "minecraft:overworld", baseExcludeMargin)) {
                    return true;
                }
            }
        }
        if (exhaustedSpots != null && exhaustedSq > 0) {
            for (BlockPos spot : exhaustedSpots) {
                long ddx = (long) wx - spot.getX();
                long ddz = (long) wz - spot.getZ();
                if (ddx * ddx + ddz * ddz <= exhaustedSq) return true;
            }
        }
        return false;
    }
}
