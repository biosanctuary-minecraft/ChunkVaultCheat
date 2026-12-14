package com.chunkvault.autopilot;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.server.packs.resources.CloseableResourceManager;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList;
import net.minecraft.world.level.biome.TheEndBiomeSource;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.structures.EndCityPieces;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import net.minecraft.util.Mth;
import net.minecraft.world.level.storage.LevelStorageSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public final class SeedStructureLocator {

    public static final int DEFAULT_END_CITY_SALT = 10387313;
    private static final int END_CITY_SPACING = 20;
    private static final int END_CITY_SEPARATION = 11;
    private static final long MIN_RING_DIST_SQ = 63L * 63L;
    private static final int STRONGHOLD_DISTANCE = 32;
    private static final int STRONGHOLD_SPREAD = 3;
    private static final int STRONGHOLD_COUNT = 128;
    private static final int VILLAGE_SPACING = 34;
    private static final int VILLAGE_SEPARATION = 8;
    private static final int VILLAGE_SALT = 10387312;
    private static final int TRIAL_CHAMBER_SPACING = 34;
    private static final int TRIAL_CHAMBER_SEPARATION = 12;
    private static final int TRIAL_CHAMBER_SALT = 94251327;
    private static final Set<ResourceKey<Biome>> VILLAGE_BIOMES = Set.of(
            Biomes.PLAINS,
            Biomes.DESERT,
            Biomes.SAVANNA,
            Biomes.SNOWY_PLAINS,
            Biomes.TAIGA,
            Biomes.MEADOW
    );
    private static final LevelHeightAccessor END_HEIGHT = LevelHeightAccessor.create(56, 72);
    private static final int MAX_CACHE_ENTRIES = 16;

    public record PredictedStructure(
            int chunkX,
            int chunkZ,
            int blockX,
            int blockZ,
            boolean hasShip,
            StructureTargetType type
    ) {}

    private record CacheKey(
            long seed,
            int salt,
            String dim,
            int minCx,
            int maxCx,
            int minCz,
            int maxCz,
            StructureTargetType type
    ) {}

    private static final class EndEngine {
        final long seed;
        final NoiseBasedChunkGenerator generator;
        final RandomState randomState;
        final VanillaSimplex2D islandNoise;

        EndEngine(long seed, NoiseBasedChunkGenerator generator, RandomState randomState, VanillaSimplex2D islandNoise) {
            this.seed = seed;
            this.generator = generator;
            this.randomState = randomState;
            this.islandNoise = islandNoise;
        }
    }

    private static final class OverworldEngine {
        final long seed;
        final RandomState randomState;
        final Climate.ParameterList<ResourceKey<Biome>> overworldBiomes;

        OverworldEngine(long seed, RandomState randomState, Climate.ParameterList<ResourceKey<Biome>> overworldBiomes) {
            this.seed = seed;
            this.randomState = randomState;
            this.overworldBiomes = overworldBiomes;
        }
    }

    private static final SeedStructureLocator INSTANCE = new SeedStructureLocator();

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "chunkvault-structure-locator");
        t.setDaemon(true);
        return t;
    });

    private final int workerThreads = Math.max(1, Math.min(6, Runtime.getRuntime().availableProcessors() - 1));
    private final ExecutorService workerPool = Executors.newFixedThreadPool(workerThreads, r -> {
        Thread t = new Thread(r, "chunkvault-structure-worker");
        t.setDaemon(true);
        return t;
    });

    private final ConcurrentHashMap<CacheKey, List<PredictedStructure>> cache = new ConcurrentHashMap<>();
    private final AtomicLong generation = new AtomicLong();
    private final AtomicBoolean scanning = new AtomicBoolean();
    private final AtomicInteger scanDone = new AtomicInteger();
    private volatile int scanTotal;
    private volatile String scanStage = "";
    private volatile String lastError = "";
    private final Object templateLock = new Object();
    private volatile CacheKey pendingKey;
    private volatile CacheKey priorityKey;
    private volatile CacheKey failedKey;
    private volatile List<PredictedStructure> lastResults = List.of();
    private volatile long lastSeed;
    private volatile int lastSalt;
    private volatile String lastDim = "";
    private volatile StructureTargetType lastType = StructureTargetType.END_SHIPS;

    private HolderLookup.Provider vanillaLookup;
    private StructureTemplateManager templateManager;
    private CloseableResourceManager templateResourceManager;
    private EndEngine endEngine;
    private OverworldEngine overworldEngine;
    private Climate.ParameterList<ResourceKey<Biome>> overworldBiomes;
    private boolean initFailed;

    private SeedStructureLocator() {}

    public static SeedStructureLocator get() {
        return INSTANCE;
    }

    public boolean isScanning() {
        return scanning.get();
    }

    public int scanProgressPercent() {
        int tot = scanTotal;
        if (tot <= 0) {
            return 0;
        }
        int done = scanDone.get();
        return Math.max(0, Math.min(99, (int) ((done * 100L) / tot)));
    }

    public String lastError() {
        return lastError == null ? "" : lastError;
    }

    public String scanStatusText() {
        String err = lastError;
        if (err != null && !err.isEmpty()) {
            return "ERR: " + err;
        }
        String stage = scanStage;
        if ("init".equals(stage)) {
            return "init…";
        }
        if ("engine".equals(stage)) {
            return "engine…";
        }
        int tot = scanTotal;
        if (tot > 0) {
            int done = Math.min(tot, scanDone.get());
            int pct = Math.max(0, Math.min(99, (int) ((done * 100L) / tot)));
            return pct + "% (" + done + "/" + tot + ")";
        }
        return "0%";
    }

    public void invalidate() {
        generation.incrementAndGet();
        cache.clear();
        pendingKey = null;
        priorityKey = null;
        failedKey = null;
        lastError = "";
        scanStage = "";
        scanDone.set(0);
        scanTotal = 0;
        lastResults = List.of();
    }

    public List<PredictedStructure> query(long seed, int salt, String dim,
                                          int minCx, int maxCx, int minCz, int maxCz,
                                          StructureTargetType targetType) {
        StructureTargetType type = targetType == null ? StructureTargetType.END_SHIPS : targetType;
        if (dim == null || !type.requiredDimension().equals(dim)) {
            return List.of();
        }
        int aMinX = Math.min(minCx, maxCx);
        int aMaxX = Math.max(minCx, maxCx);
        int aMinZ = Math.min(minCz, maxCz);
        int aMaxZ = Math.max(minCz, maxCz);
        int effectiveSalt = type.isOverworld() ? 0 : salt;
        CacheKey key = new CacheKey(seed, effectiveSalt, dim, aMinX, aMaxX, aMinZ, aMaxZ, type);

        List<PredictedStructure> hit = cache.get(key);
        if (hit != null) {
            return hit;
        }
        if (type == StructureTargetType.STRONGHOLDS) {
            return computeStrongholdsCached(key);
        }
        if (initFailed) {
            return List.of();
        }
        for (var entry : cache.entrySet()) {
            CacheKey k = entry.getKey();
            if (k.seed() == seed && k.salt() == effectiveSalt && k.dim().equals(dim) && k.type() == type
                    && k.minCx() <= aMinX + 2 && k.maxCx() >= aMaxX - 2
                    && k.minCz() <= aMinZ + 2 && k.maxCz() >= aMaxZ - 2) {
                return entry.getValue();
            }
        }

        if (priorityKey == null && !key.equals(pendingKey) && !key.equals(failedKey)) {
            pendingKey = key;
            long gen = generation.incrementAndGet();
            scanning.set(true);
            executor.submit(() -> runScan(key, gen));
        }

        if (seed == lastSeed && effectiveSalt == lastSalt && dim.equals(lastDim) && type == lastType) {
            return lastResults;
        }
        return List.of();
    }

    public List<PredictedStructure> queryExact(long seed, int salt, String dim,
                                               int minCx, int maxCx, int minCz, int maxCz,
                                               StructureTargetType targetType) {
        StructureTargetType type = targetType == null ? StructureTargetType.END_SHIPS : targetType;
        if (dim == null || !type.requiredDimension().equals(dim)) {
            return List.of();
        }
        int aMinX = Math.min(minCx, maxCx);
        int aMaxX = Math.max(minCx, maxCx);
        int aMinZ = Math.min(minCz, maxCz);
        int aMaxZ = Math.max(minCz, maxCz);
        int effectiveSalt = type.isOverworld() ? 0 : salt;
        CacheKey key = new CacheKey(seed, effectiveSalt, dim, aMinX, aMaxX, aMinZ, aMaxZ, type);

        List<PredictedStructure> hit = cache.get(key);
        if (hit != null) {
            return hit;
        }
        if (type == StructureTargetType.STRONGHOLDS) {
            return computeStrongholdsCached(key);
        }
        if (initFailed) {
            return List.of();
        }
        if (key.equals(failedKey)) {
            return List.of();
        }

        if (!key.equals(priorityKey)) {
            priorityKey = key;
            if (key.equals(pendingKey) && scanning.get()) {
                return null;
            }
            pendingKey = key;
            lastError = "";
            long gen = generation.incrementAndGet();
            scanning.set(true);
            executor.submit(() -> runScan(key, gen));
        }
        return null;
    }

    private List<PredictedStructure> computeStrongholdsCached(CacheKey key) {
        List<PredictedStructure> out = new ArrayList<>();
        LegacyRandomSource rand = new LegacyRandomSource(key.seed());
        double angle = rand.nextDouble() * Math.PI * 2.0;
        int ring = 0;
        int placedInRing = 0;
        int spread = STRONGHOLD_SPREAD;
        for (int i = 0; i < STRONGHOLD_COUNT; i++) {
            double distChunks = (double) (4 * STRONGHOLD_DISTANCE + STRONGHOLD_DISTANCE * ring * 6)
                    + (rand.nextDouble() - 0.5) * ((double) STRONGHOLD_DISTANCE * 2.5);
            int cx = (int) Math.round(Math.cos(angle) * distChunks);
            int cz = (int) Math.round(Math.sin(angle) * distChunks);
            if (cx >= key.minCx() && cx <= key.maxCx() && cz >= key.minCz() && cz <= key.maxCz()) {
                int bx = (cx << 4) + 8;
                int bz = (cz << 4) + 8;
                out.add(new PredictedStructure(cx, cz, bx, bz, false, StructureTargetType.STRONGHOLDS));
            }
            angle += (Math.PI * 2.0) / (double) spread;
            placedInRing++;
            if (placedInRing == spread) {
                ring++;
                placedInRing = 0;
                spread += 2 * spread / (ring + 1);
                spread = Math.min(spread, STRONGHOLD_COUNT - i);
                angle += rand.nextDouble() * Math.PI * 2.0;
            }
        }
        List<PredictedStructure> immutable = Collections.unmodifiableList(out);
        if (cache.size() >= MAX_CACHE_ENTRIES) {
            cache.clear();
        }
        cache.put(key, immutable);
        return immutable;
    }

    private void runScan(CacheKey key, long gen) {
        try {
            if (gen != generation.get()) {
                return;
            }
            List<PredictedStructure> found;
            if (key.type() == StructureTargetType.VILLAGES || key.type() == StructureTargetType.TRIAL_CHAMBERS) {
                scanStage = "init";
                if (!ensureVanillaLookup()) {
                    failedKey = key;
                    return;
                }
                scanStage = "engine";
                OverworldEngine owEngine = ensureOverworldEngine(key.seed());
                if (owEngine == null) {
                    failedKey = key;
                    return;
                }
                scanStage = "scan";
                found = scanOverworldStructures(owEngine, key, gen);
            } else {
                scanStage = "init";
                if (!ensureInitialized()) {
                    failedKey = key;
                    return;
                }
                scanStage = "engine";
                EndEngine engine = ensureEndEngine(key.seed());
                if (engine == null) {
                    failedKey = key;
                    return;
                }
                scanStage = "scan";
                found = scanEndCities(engine, key, gen);
            }
            if (gen != generation.get()) {
                return;
            }

            List<PredictedStructure> immutable = Collections.unmodifiableList(found);
            if (cache.size() >= MAX_CACHE_ENTRIES) {
                cache.clear();
            }
            cache.put(key, immutable);
            lastSeed = key.seed();
            lastSalt = key.salt();
            lastDim = key.dim();
            lastType = key.type();
            lastResults = immutable;
            lastError = "";
            scanStage = "";
        } catch (Throwable t) {
            lastError = t.getClass().getSimpleName();
            failedKey = key;
            System.err.println("[ChunkVault] SeedStructureLocator scan failed: " + t);
            t.printStackTrace();
        } finally {
            if (gen == generation.get()) {
                if (key.equals(pendingKey)) {
                    pendingKey = null;
                }
                if (key.equals(priorityKey)) {
                    priorityKey = null;
                }
                scanning.set(false);
            }
        }
    }

    private boolean ensureVanillaLookup() {
        if (vanillaLookup != null) {
            return true;
        }
        if (initFailed) {
            return false;
        }
        try {
            this.vanillaLookup = VanillaRegistries.createWorldLookup();
            return true;
        } catch (Throwable t) {
            initFailed = true;
            lastError = t.getClass().getSimpleName();
            System.err.println("[ChunkVault] SeedStructureLocator lookup init failed: " + t);
            t.printStackTrace();
            return false;
        }
    }

    private boolean ensureInitialized() {
        if (templateManager != null && vanillaLookup != null) {
            return true;
        }
        if (!ensureVanillaLookup()) {
            return false;
        }
        try {
            HolderLookup.Provider lookup = this.vanillaLookup;
            HolderGetter<Block> blockLookup = lookup.lookupOrThrow(Registries.BLOCK);
            CloseableResourceManager rm = new MultiPackResourceManager(
                    PackType.SERVER_DATA,
                    List.of(ServerPacksSource.createVanillaPackSource().fullResources())
            );
            Path tmpDir = Files.createTempDirectory("chunkvault_struct_tpl");
            tmpDir.toFile().deleteOnExit();
            StructureTemplateManager mgr;
            try (LevelStorageSource.LevelStorageAccess access =
                         LevelStorageSource.createDefault(tmpDir).createAccess("tpl")) {
                mgr = new StructureTemplateManager(
                        rm,
                        access,
                        Minecraft.getInstance().getFixerUpper(),
                        blockLookup
                );
            }
            this.vanillaLookup = lookup;
            this.templateResourceManager = rm;
            this.templateManager = mgr;
            return true;
        } catch (Throwable t) {
            initFailed = true;
            lastError = t.getClass().getSimpleName();
            System.err.println("[ChunkVault] SeedStructureLocator init failed: " + t);
            t.printStackTrace();
            return false;
        }
    }

    private EndEngine ensureEndEngine(long seed) {
        EndEngine cur = this.endEngine;
        if (cur != null && cur.seed == seed) {
            return cur;
        }
        LegacyRandomSource islandRand = new LegacyRandomSource(seed);
        islandRand.consumeCount(17292);
        VanillaSimplex2D islandNoise = new VanillaSimplex2D(islandRand);
        NoiseBasedChunkGenerator generator = null;
        RandomState randomState = null;
        try {
            var nsOpt = vanillaLookup.lookup(Registries.NOISE_SETTINGS);
            var nOpt = vanillaLookup.lookup(Registries.NOISE);
            var bOpt = vanillaLookup.lookup(Registries.BIOME);
            if (nsOpt.isPresent() && nOpt.isPresent() && bOpt.isPresent()) {
                Holder<NoiseGeneratorSettings> endSettings = nsOpt.get().getOrThrow(NoiseGeneratorSettings.END);
                randomState = RandomState.create(nOpt.get(), seed, endSettings.value());
                generator = new NoiseBasedChunkGenerator(TheEndBiomeSource.create(bOpt.get()), endSettings);
            }
        } catch (Throwable ignored) {
            generator = null;
            randomState = null;
        }
        EndEngine created = new EndEngine(seed, generator, randomState, islandNoise);
        this.endEngine = created;
        return created;
    }

    private OverworldEngine ensureOverworldEngine(long seed) {
        OverworldEngine cur = this.overworldEngine;
        if (cur != null && cur.seed == seed) {
            return cur;
        }
        Climate.ParameterList<ResourceKey<Biome>> biomes = this.overworldBiomes;
        if (biomes == null) {
            Map<MultiNoiseBiomeSourceParameterList.Preset, Climate.ParameterList<ResourceKey<Biome>>> presets =
                    MultiNoiseBiomeSourceParameterList.knownPresets();
            biomes = presets.get(MultiNoiseBiomeSourceParameterList.Preset.OVERWORLD);
            this.overworldBiomes = biomes;
        }
        if (biomes == null) {
            return null;
        }
        NoiseGeneratorSettings owSettings = vanillaLookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        RandomState rs = RandomState.create(vanillaLookup.lookupOrThrow(Registries.NOISE), seed, owSettings);
        OverworldEngine created = new OverworldEngine(seed, rs, biomes);
        this.overworldEngine = created;
        return created;
    }

    private List<PredictedStructure> scanOverworldStructures(OverworldEngine engine, CacheKey key, long gen) {
        boolean isVillage = key.type() == StructureTargetType.VILLAGES;
        int spacing = isVillage ? VILLAGE_SPACING : TRIAL_CHAMBER_SPACING;
        int separation = isVillage ? VILLAGE_SEPARATION : TRIAL_CHAMBER_SEPARATION;
        int structSalt = isVillage ? VILLAGE_SALT : TRIAL_CHAMBER_SALT;

        int minRx = Math.floorDiv(key.minCx(), spacing);
        int maxRx = Math.floorDiv(key.maxCx(), spacing);
        int minRz = Math.floorDiv(key.minCz(), spacing);
        int maxRz = Math.floorDiv(key.maxCz(), spacing);
        int totalCols = Math.max(1, maxRx - minRx + 1);
        int totalRows = Math.max(1, maxRz - minRz + 1);
        scanDone.set(0);
        scanTotal = totalCols * totalRows;

        if (totalRows <= 2 || workerThreads <= 1) {
            return scanOverworldRowRange(engine, key, gen, spacing, separation, structSalt, minRx, maxRx, minRz, maxRz);
        }

        int numTasks = Math.min(workerThreads, totalRows);
        List<Future<List<PredictedStructure>>> futures = new ArrayList<>(numTasks);
        for (int t = 0; t < numTasks; t++) {
            int rStart = minRz + (int) (((long) t * totalRows) / numTasks);
            int rEnd = minRz + (int) (((long) (t + 1) * totalRows) / numTasks) - 1;
            if (rStart > rEnd) {
                continue;
            }
            futures.add(workerPool.submit(() ->
                    scanOverworldRowRange(engine, key, gen, spacing, separation, structSalt, minRx, maxRx, rStart, rEnd)));
        }

        List<PredictedStructure> out = new ArrayList<>();
        for (Future<List<PredictedStructure>> f : futures) {
            try {
                List<PredictedStructure> part = f.get();
                if (part != null) {
                    out.addAll(part);
                }
            } catch (ExecutionException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                lastError = cause.getClass().getSimpleName();
                System.err.println("[ChunkVault] Overworld structure worker failed: " + cause);
                cause.printStackTrace();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        return out;
    }

    private List<PredictedStructure> scanOverworldRowRange(OverworldEngine engine, CacheKey key, long gen,
                                                           int spacing, int separation, int structSalt,
                                                           int minRx, int maxRx, int startRz, int endRz) {
        List<PredictedStructure> out = new ArrayList<>();
        int bound = spacing - separation;
        WorldgenRandom spreadRand = new WorldgenRandom(new LegacyRandomSource(0L));
        Climate.Sampler sampler = engine.randomState.createClimateSampler(SamplerContext.EMPTY_UNCACHED);
        Climate.ParameterList<ResourceKey<Biome>> biomes = engine.overworldBiomes;
        boolean isVillage = key.type() == StructureTargetType.VILLAGES;

        for (int rz = startRz; rz <= endRz; rz++) {
            if (gen != generation.get()) {
                return out;
            }
            for (int rx = minRx; rx <= maxRx; rx++) {
                scanDone.incrementAndGet();
                spreadRand.setLargeFeatureWithSalt(key.seed(), rx, rz, structSalt);
                int ox = spreadRand.nextInt(bound);
                int oz = spreadRand.nextInt(bound);
                int cx = rx * spacing + ox;
                int cz = rz * spacing + oz;

                if (cx < key.minCx() || cx > key.maxCx() || cz < key.minCz() || cz > key.maxCz()) {
                    continue;
                }

                int bx = (cx << 4) + 8;
                int bz = (cz << 4) + 8;
                if (isVillage) {
                    ResourceKey<Biome> biome = biomes.findValue(sampler.sample(bx >> 2, 80 >> 2, bz >> 2));
                    if (biome == null || !VILLAGE_BIOMES.contains(biome)) {
                        continue;
                    }
                } else {
                    ResourceKey<Biome> biome = biomes.findValue(sampler.sample(bx >> 2, (-24) >> 2, bz >> 2));
                    if (Biomes.DEEP_DARK.equals(biome)) {
                        continue;
                    }
                }
                out.add(new PredictedStructure(cx, cz, bx, bz, false, key.type()));
            }
        }
        return out;
    }

    private List<PredictedStructure> scanEndCities(EndEngine engine, CacheKey key, long gen) {
        int minRx = Math.floorDiv(key.minCx(), END_CITY_SPACING);
        int maxRx = Math.floorDiv(key.maxCx(), END_CITY_SPACING);
        int minRz = Math.floorDiv(key.minCz(), END_CITY_SPACING);
        int maxRz = Math.floorDiv(key.maxCz(), END_CITY_SPACING);
        int totalCols = Math.max(1, maxRx - minRx + 1);
        int totalRows = Math.max(1, maxRz - minRz + 1);
        scanDone.set(0);
        scanTotal = totalCols * totalRows;

        if (totalRows <= 2 || workerThreads <= 1) {
            return scanRowRange(engine, key, gen, minRx, maxRx, minRz, maxRz);
        }

        int numTasks = Math.min(workerThreads, totalRows);
        List<Future<List<PredictedStructure>>> futures = new ArrayList<>(numTasks);
        for (int t = 0; t < numTasks; t++) {
            int rStart = minRz + (int) (((long) t * totalRows) / numTasks);
            int rEnd = minRz + (int) (((long) (t + 1) * totalRows) / numTasks) - 1;
            if (rStart > rEnd) {
                continue;
            }
            futures.add(workerPool.submit(() -> scanRowRange(engine, key, gen, minRx, maxRx, rStart, rEnd)));
        }

        List<PredictedStructure> out = new ArrayList<>();
        for (Future<List<PredictedStructure>> f : futures) {
            try {
                List<PredictedStructure> part = f.get();
                if (part != null) {
                    out.addAll(part);
                }
            } catch (ExecutionException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                lastError = cause.getClass().getSimpleName();
                System.err.println("[ChunkVault] Structure worker failed: " + cause);
                cause.printStackTrace();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        return out;
    }

    private List<PredictedStructure> scanRowRange(EndEngine engine, CacheKey key, long gen,
                                                  int minRx, int maxRx, int startRz, int endRz) {
        List<PredictedStructure> out = new ArrayList<>();
        int bound = END_CITY_SPACING - END_CITY_SEPARATION;
        WorldgenRandom spreadRand = new WorldgenRandom(new LegacyRandomSource(0L));
        WorldgenRandom pieceRand = new WorldgenRandom(new LegacyRandomSource(0L));
        List<StructurePiece> pieces = new ArrayList<>(64);

        for (int rz = startRz; rz <= endRz; rz++) {
            if (gen != generation.get()) {
                return out;
            }
            for (int rx = minRx; rx <= maxRx; rx++) {
                scanDone.incrementAndGet();
                spreadRand.setLargeFeatureWithSalt(key.seed(), rx, rz, key.salt());
                int ox = (spreadRand.nextInt(bound) + spreadRand.nextInt(bound)) / 2;
                int oz = (spreadRand.nextInt(bound) + spreadRand.nextInt(bound)) / 2;
                int cx = rx * END_CITY_SPACING + ox;
                int cz = rz * END_CITY_SPACING + oz;

                if (cx < key.minCx() || cx > key.maxCx() || cz < key.minCz() || cz > key.maxCz()) {
                    continue;
                }
                if ((long) cx * cx + (long) cz * cz < MIN_RING_DIST_SQ) {
                    continue;
                }

                pieceRand.setLargeFeatureSeed(key.seed(), cx, cz);
                Rotation rotation = Rotation.getRandom(pieceRand);
                int y = lowestYIn5by5Offset7(engine, cx, cz, rotation);
                if (y < 60) {
                    continue;
                }

                int startX = (cx << 4) + 7;
                int startZ = (cz << 4) + 7;
                pieces.clear();
                synchronized (templateLock) {
                    EndCityPieces.startHouseTower(
                            templateManager,
                            new BlockPos(startX, y, startZ),
                            rotation,
                            pieces,
                            pieceRand
                    );
                }

                boolean hasShip = false;
                int targetX = startX;
                int targetZ = startZ;
                for (int i = 0; i < pieces.size(); i++) {
                    BoundingBox bb = pieces.get(i).getBoundingBox();
                    int sx = bb.maxX() - bb.minX() + 1;
                    int sy = bb.maxY() - bb.minY() + 1;
                    int sz = bb.maxZ() - bb.minZ() + 1;
                    if (sy >= 20 && Math.max(sx, sz) >= 25) {
                        hasShip = true;
                        targetX = (bb.minX() + bb.maxX()) / 2;
                        targetZ = (bb.minZ() + bb.maxZ()) / 2;
                        break;
                    }
                }

                if (key.type() == StructureTargetType.END_SHIPS && !hasShip) {
                    continue;
                }
                out.add(new PredictedStructure(cx, cz, targetX, targetZ, hasShip, key.type()));
            }
        }
        return out;
    }

    private static int lowestYIn5by5Offset7(EndEngine engine, int cx, int cz, Rotation rotation) {
        int dx = 5;
        int dz = 5;
        if (rotation == Rotation.CLOCKWISE_90) {
            dx = -5;
        } else if (rotation == Rotation.CLOCKWISE_180) {
            dx = -5;
            dz = -5;
        } else if (rotation == Rotation.COUNTERCLOCKWISE_90) {
            dz = -5;
        }
        int bx = (cx << 4) + 7;
        int bz = (cz << 4) + 7;
        if (engine.generator != null && engine.randomState != null) {
            int h1 = engine.generator.getFirstOccupiedHeight(bx, bz, Heightmap.Types.WORLD_SURFACE_WG, END_HEIGHT, engine.randomState);
            if (h1 < 60) {
                return h1;
            }
            int h2 = engine.generator.getFirstOccupiedHeight(bx, bz + dz, Heightmap.Types.WORLD_SURFACE_WG, END_HEIGHT, engine.randomState);
            if (h2 < 60) {
                return h2;
            }
            int h3 = engine.generator.getFirstOccupiedHeight(bx + dx, bz, Heightmap.Types.WORLD_SURFACE_WG, END_HEIGHT, engine.randomState);
            if (h3 < 60) {
                return h3;
            }
            int h4 = engine.generator.getFirstOccupiedHeight(bx + dx, bz + dz, Heightmap.Types.WORLD_SURFACE_WG, END_HEIGHT, engine.randomState);
            return Math.min(Math.min(h1, h2), Math.min(h3, h4));
        }
        int h1 = approxEndSurfaceY(engine.islandNoise, bx, bz);
        if (h1 < 60) {
            return h1;
        }
        int h2 = approxEndSurfaceY(engine.islandNoise, bx, bz + dz);
        if (h2 < 60) {
            return h2;
        }
        int h3 = approxEndSurfaceY(engine.islandNoise, bx + dx, bz);
        if (h3 < 60) {
            return h3;
        }
        int h4 = approxEndSurfaceY(engine.islandNoise, bx + dx, bz + dz);
        return Math.min(Math.min(h1, h2), Math.min(h3, h4));
    }

    private static int approxEndSurfaceY(VanillaSimplex2D noise, int bx, int bz) {
        int x = Math.floorDiv(bx, 8);
        int z = Math.floorDiv(bz, 8);
        int i = x / 2;
        int j = z / 2;
        int k = x % 2;
        int l = z % 2;
        float f = 100.0f - Mth.sqrt((float) (x * x + z * z)) * 8.0f;
        f = Mth.clamp(f, -100.0f, 80.0f);
        for (int m = -12; m <= 12; m++) {
            for (int n = -12; n <= 12; n++) {
                long o = i + m;
                long p = j + n;
                if (o * o + p * p > 4096L && noise.getValue((double) o, (double) p) < -0.9) {
                    float q = (Mth.abs((float) o) * 3439.0f + Mth.abs((float) p) * 147.0f) % 13.0f + 9.0f;
                    float r = (float) (k - m * 2);
                    float s = (float) (l - n * 2);
                    float t = 100.0f - Mth.sqrt(r * r + s * s) * q;
                    t = Mth.clamp(t, -100.0f, 80.0f);
                    f = Math.max(f, t);
                }
            }
        }
        return f >= 15.0f ? 60 : 0;
    }

    private static final class VanillaSimplex2D {
        private static final int[][] GRADIENT = {
                {1, 1}, {-1, 1}, {1, -1}, {-1, -1},
                {1, 0}, {-1, 0}, {1, 0}, {-1, 0},
                {0, 1}, {0, -1}, {0, 1}, {0, -1},
                {1, 1}, {0, -1}, {-1, 1}, {0, -1}
        };
        private static final double SQRT_3 = Math.sqrt(3.0);
        private static final double F2 = 0.5 * (SQRT_3 - 1.0);
        private static final double G2 = (3.0 - SQRT_3) / 6.0;

        private final int[] p = new int[256];
        private final double xo;
        private final double yo;

        VanillaSimplex2D(LegacyRandomSource rand) {
            this.xo = rand.nextDouble() * 256.0;
            this.yo = rand.nextDouble() * 256.0;
            rand.nextDouble();
            for (int i = 0; i < 256; i++) {
                p[i] = i;
            }
            for (int i = 0; i < 256; i++) {
                int j = rand.nextInt(256 - i);
                int tmp = p[i];
                p[i] = p[j + i];
                p[j + i] = tmp;
            }
        }

        private int p(int i) {
            return p[i & 255];
        }

        private static double getCornerNoise(int gradIdx, double x, double y) {
            double t = 0.5 - x * x - y * y;
            if (t < 0.0) {
                return 0.0;
            }
            t *= t;
            int[] g = GRADIENT[gradIdx & 15];
            return t * t * (g[0] * x + g[1] * y);
        }

        double getValue(double x, double y) {
            double s = (x + y) * F2;
            int i = Mth.floor(x + s);
            int j = Mth.floor(y + s);
            double t = (i + j) * G2;
            double x0 = x - (i - t);
            double y0 = y - (j - t);
            int i1 = x0 > y0 ? 1 : 0;
            int j1 = x0 > y0 ? 0 : 1;
            double x1 = x0 - i1 + G2;
            double y1 = y0 - j1 + G2;
            double x2 = x0 - 1.0 + 2.0 * G2;
            double y2 = y0 - 1.0 + 2.0 * G2;
            int ii = i & 255;
            int jj = j & 255;
            int gi0 = p(ii + p(jj)) % 12;
            int gi1 = p(ii + i1 + p(jj + j1)) % 12;
            int gi2 = p(ii + 1 + p(jj + 1)) % 12;
            double n0 = getCornerNoise(gi0, x0, y0);
            double n1 = getCornerNoise(gi1, x1, y1);
            double n2 = getCornerNoise(gi2, x2, y2);
            return 70.0 * (n0 + n1 + n2);
        }
    }
}
