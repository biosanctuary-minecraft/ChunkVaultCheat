package com.chunkvault.bot;

import com.chunkvault.save.ContainerContentReader;
import com.chunkvault.save.ContainerDatabase;
import com.chunkvault.state.BaseAreaStore;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Shared base-storage facade over {@link ContainerDatabase} and {@link BaseAreaStore}.
 * Uses opened containers inside defined {@link BaseAreaStore.BaseZone}s (plus explicit gear/buffer chests).
 */
public final class StorageService {
    private static final StorageService INSTANCE = new StorageService();

    private StorageService() {}

    public static StorageService get() {
        return INSTANCE;
    }

    public Map<String, Integer> countItemsInBaseStorage(ClientLevel level) {
        if (level == null) return Map.of();
        return countItemsInBaseStorage(BaseAreaStore.state(), level.registryAccess());
    }

    public Map<String, Integer> countItemsInBaseStorage(
            BaseAreaStore.BaseState base,
            HolderLookup.Provider registries
    ) {
        if (base == null || registries == null) return Map.of();
        Map<String, Integer> counts = new HashMap<>();
        List<BaseAreaStore.BaseZone> zones = base.getZones();
        if (zones.isEmpty()) return counts;

        for (ContainerDatabase.ContainerEntry entry : ContainerDatabase.all()) {
            if (entry == null || !entry.opened() || entry.isNatural()) continue;
            if (ContainerDatabase.isSecondaryHalf(entry)) continue;
            if (!base.isInsideAnyBase(entry.pos(), entry.dimension())) continue;

            for (ItemStack stack : ContainerContentReader.collectAllItemsIncludingNested(entry, registries)) {
                if (stack == null || stack.isEmpty()) continue;
                String itemId = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
                counts.merge(itemId, stack.getCount(), Integer::sum);
            }
        }
        return counts;
    }

    public List<BlockPos> findBaseStorageChests(Minecraft mc, Predicate<ItemStack> matcher, int maxDistance) {
        if (mc == null || mc.player == null || mc.level == null || matcher == null) return List.of();
        ClientLevel level = mc.level;
        String dim = level.dimension().identifier().toString();
        BaseAreaStore.BaseState base = BaseAreaStore.state();
        BlockPos playerPos = mc.player.blockPosition();
        long maxDistSq = maxDistance > 0 ? (long) maxDistance * maxDistance : Long.MAX_VALUE;

        Set<BlockPos> candidates = new LinkedHashSet<>();
        for (BlockPos g : base.gearChests) {
            if (g != null && dim.equals(base.baseDimension)) candidates.add(g);
        }

        try {
            var registries = level.registryAccess();
            for (ContainerDatabase.ContainerEntry entry : ContainerDatabase.inDimension(dim)) {
                if (entry == null || !entry.opened() || entry.isNatural()) continue;
                if (ContainerDatabase.isSecondaryHalf(entry)) continue;
                BlockPos pos = entry.pos();
                if (!base.isInsideAnyBase(pos, dim)) continue;
                if (pos.distSqr(playerPos) > maxDistSq) continue;
                for (ItemStack s : ContainerContentReader.collectAllItemsIncludingNested(entry, registries)) {
                    if (s != null && !s.isEmpty() && matcher.test(s)) {
                        candidates.add(pos.immutable());
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        List<BlockPos> result = new ArrayList<>(candidates);
        result.removeIf(p -> p.distSqr(playerPos) > maxDistSq);
        result.sort(Comparator.comparingDouble(p -> p.distSqr(playerPos)));
        return result;
    }

    public List<BlockPos> findUnopenedBaseChests(String dim, BlockPos playerPos) {
        if (dim == null) return List.of();
        BaseAreaStore.BaseState base = BaseAreaStore.state();
        List<BlockPos> out = new ArrayList<>();
        try {
            for (ContainerDatabase.ContainerEntry entry : ContainerDatabase.inDimension(dim)) {
                if (entry == null || entry.opened() || entry.isNatural()) continue;
                if (ContainerDatabase.isSecondaryHalf(entry)) continue;
                BlockPos pos = entry.pos();
                if (base.isInsideAnyBase(pos, dim)) {
                    out.add(pos);
                }
            }
        } catch (Throwable ignored) {
        }
        if (playerPos != null) {
            out.sort(Comparator.comparingDouble(p -> p.distSqr(playerPos)));
        }
        return out;
    }
}
