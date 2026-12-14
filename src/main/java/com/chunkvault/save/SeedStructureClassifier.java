package com.chunkvault.save;

import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.structure.BuiltinStructureSets;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Deterministic world-seed classifier checking whether a coordinate falls inside or near
 * vanilla generated structure chunks ({@link BuiltinStructureSets} + Mineshaft chunk random).
 */
public final class SeedStructureClassifier {
    private record PlacementRule(String dimension, RandomSpreadStructurePlacement placement, int chunkRadius) {}

    private record ChunkCacheKey(long seed, String dim, int cx, int cz, boolean underground) {}

    private static final int MAX_CACHE = 16384;
    private static final Map<ChunkCacheKey, Boolean> CACHE = new ConcurrentHashMap<>();
    private static volatile List<PlacementRule> rules;

    private SeedStructureClassifier() {}

    private static List<PlacementRule> getRules() {
        List<PlacementRule> r = rules;
        if (r != null) return r;
        synchronized (SeedStructureClassifier.class) {
            if (rules != null) return rules;
            List<PlacementRule> built = new ArrayList<>();
            try {
                HolderLookup.Provider lookup = VanillaRegistries.createWorldLookup();
                HolderLookup.RegistryLookup<StructureSet> sets = lookup.lookupOrThrow(Registries.STRUCTURE_SET);

                addRule(built, sets, "minecraft:overworld", BuiltinStructureSets.VILLAGES, 2);
                addRule(built, sets, "minecraft:overworld", BuiltinStructureSets.DESERT_PYRAMIDS, 1);
                addRule(built, sets, "minecraft:overworld", BuiltinStructureSets.IGLOOS, 1);
                addRule(built, sets, "minecraft:overworld", BuiltinStructureSets.JUNGLE_TEMPLES, 1);
                addRule(built, sets, "minecraft:overworld", BuiltinStructureSets.PILLAGER_OUTPOSTS, 2);
                addRule(built, sets, "minecraft:overworld", BuiltinStructureSets.WOODLAND_MANSIONS, 3);
                addRule(built, sets, "minecraft:overworld", BuiltinStructureSets.BURIED_TREASURES, 1);
                addRule(built, sets, "minecraft:overworld", BuiltinStructureSets.RUINED_PORTALS, 1);
                addRule(built, sets, "minecraft:overworld", BuiltinStructureSets.SHIPWRECKS, 1);
                addRule(built, sets, "minecraft:overworld", BuiltinStructureSets.OCEAN_RUINS, 1);
                addRule(built, sets, "minecraft:overworld", BuiltinStructureSets.ANCIENT_CITIES, 3);
                addRule(built, sets, "minecraft:overworld", BuiltinStructureSets.TRAIL_RUINS, 1);
                addRule(built, sets, "minecraft:overworld", BuiltinStructureSets.TRIAL_CHAMBERS, 2);

                addRule(built, sets, "minecraft:the_nether", BuiltinStructureSets.NETHER_COMPLEXES, 2);
                addRule(built, sets, "minecraft:the_nether", BuiltinStructureSets.RUINED_PORTALS, 1);

                addRule(built, sets, "minecraft:the_end", BuiltinStructureSets.END_CITIES, 2);
            } catch (Throwable t) {
                System.err.println("[ChunkVault] SeedStructureClassifier init failed: " + t);
            }
            rules = List.copyOf(built);
            return rules;
        }
    }

    private static void addRule(
            List<PlacementRule> out,
            HolderLookup.RegistryLookup<StructureSet> sets,
            String dim,
            ResourceKey<StructureSet> key,
            int chunkRadius
    ) {
        sets.get(key).map(Holder.Reference::value).ifPresent(set -> {
            if (set.placement() instanceof RandomSpreadStructurePlacement rsp) {
                out.add(new PlacementRule(dim, rsp, chunkRadius));
            }
        });
    }

    public static int loadedRuleCount() {
        return getRules().size();
    }

    public static boolean isLikelyNaturalStructureAt(long seed, String dimension, int blockX, int blockY, int blockZ) {
        if (dimension == null || dimension.isEmpty()) return false;
        int cx = blockX >> 4;
        int cz = blockZ >> 4;
        boolean underground = blockY < 56;
        ChunkCacheKey key = new ChunkCacheKey(seed, dimension, cx, cz, underground);
        Boolean cached = CACHE.get(key);
        if (cached != null) return cached;

        boolean hit = computeAtChunk(seed, dimension, cx, cz, underground);
        if (CACHE.size() >= MAX_CACHE) {
            CACHE.clear();
        }
        CACHE.put(key, hit);
        return hit;
    }

    private static boolean computeAtChunk(long seed, String dimension, int cx, int cz, boolean underground) {
        for (PlacementRule rule : getRules()) {
            if (!rule.dimension().equals(dimension)) continue;
            int spacing = Math.max(1, rule.placement().spacing());
            int r = rule.chunkRadius();
            int minRx = Math.floorDiv(cx - r, spacing);
            int maxRx = Math.floorDiv(cx + r, spacing);
            int minRz = Math.floorDiv(cz - r, spacing);
            int maxRz = Math.floorDiv(cz + r, spacing);
            for (int rx = minRx; rx <= maxRx; rx++) {
                for (int rz = minRz; rz <= maxRz; rz++) {
                    ChunkPos cand = rule.placement().getPotentialStructureChunk(seed, rx, rz);
                    if (Math.abs(cand.x() - cx) <= r && Math.abs(cand.z() - cz) <= r) {
                        return true;
                    }
                }
            }
        }
        if ("minecraft:overworld".equals(dimension) && underground) {
            WorldgenRandom rng = new WorldgenRandom(new LegacyRandomSource(0L));
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    rng.setLargeFeatureSeed(seed, cx + dx, cz + dz);
                    if (rng.nextDouble() < 0.004D) {
                        return true;
                    }
                }
            }
        }
        return false;
    }
}
