package com.chunkvault.bot;

import com.chunkvault.state.BaseAreaStore;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biome;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Spatial memory facade over {@link BotSeedOracle} and {@link BaseAreaStore} (zones & Nether portals).
 */
public final class WorldMemory {
    private static final WorldMemory INSTANCE = new WorldMemory();

    private WorldMemory() {}

    public static WorldMemory get() {
        return INSTANCE;
    }

    public CompletableFuture<Optional<BotSeedOracle.BiomeSearchResult>> findNearestOverworldBiomeAsync(
            long seed,
            BlockPos origin,
            Set<ResourceKey<Biome>> targets,
            int maxRadius,
            int stepBlocks,
            List<BlockPos> exhaustedSpots,
            int exhaustedRadius
    ) {
        return BotSeedOracle.get().findNearestOverworldBiomeAsync(
                seed,
                origin,
                targets,
                maxRadius,
                stepBlocks,
                BaseAreaStore.zones(),
                com.chunkvault.state.ChunkVaultSettings.get().botBaseExcludeMargin(),
                exhaustedSpots,
                exhaustedRadius
        );
    }

    public BaseAreaStore.PortalEntry findNearestPortal(String dimension, BlockPos from) {
        return findNearestPortal(BaseAreaStore.state().portals, dimension, from);
    }

    public static BaseAreaStore.PortalEntry findNearestPortal(
            List<BaseAreaStore.PortalEntry> portals,
            String dimension,
            BlockPos from
    ) {
        if (portals == null || portals.isEmpty() || dimension == null) return null;
        BaseAreaStore.PortalEntry best = null;
        double bestDist = Double.MAX_VALUE;
        for (BaseAreaStore.PortalEntry entry : portals) {
            if (entry == null || !dimension.equals(entry.dimension()) || entry.pos() == null) continue;
            double d = from == null ? 0.0 : entry.pos().distSqr(from);
            if (d < bestDist) {
                bestDist = d;
                best = entry;
            }
        }
        return best;
    }
}
