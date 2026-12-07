package com.chunkvault.bot;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Pure Java parser for Litematica {@code .litematic} files that extracts required block counts
 * from packed {@code BlockStatePalette} + {@code BlockStates} arrays across all regions.
 */
public final class LitematicMaterialReader {
    private LitematicMaterialReader() {}

    public static Map<String, Integer> parse(Path file) throws IOException {
        if (file == null || !Files.isRegularFile(file)) return Map.of();
        try (InputStream in = Files.newInputStream(file)) {
            return parse(in);
        }
    }

    public static Map<String, Integer> parse(InputStream compressedStream) throws IOException {
        CompoundTag root = NbtIo.readCompressed(compressedStream, NbtAccounter.unlimitedHeap());
        CompoundTag regions = root.getCompoundOrEmpty("Regions");
        Map<String, Integer> totals = new LinkedHashMap<>();

        for (String regionName : regions.keySet()) {
            CompoundTag region = regions.getCompoundOrEmpty(regionName);
            CompoundTag size = region.getCompoundOrEmpty("Size");
            int sx = Math.abs(size.getIntOr("x", 0));
            int sy = Math.abs(size.getIntOr("y", 0));
            int sz = Math.abs(size.getIntOr("z", 0));
            long volLong = (long) sx * sy * sz;
            if (volLong <= 0 || volLong > 16_000_000L) continue;
            int totalBlocks = (int) volLong;

            ListTag paletteList = region.getListOrEmpty("BlockStatePalette");
            int palSize = paletteList.size();
            if (palSize <= 0) continue;

            String[] paletteNames = new String[palSize];
            int[] paletteWeights = new int[palSize];
            for (int i = 0; i < palSize; i++) {
                CompoundTag entry = paletteList.getCompoundOrEmpty(i);
                String blockId = entry.getStringOr("Name", "minecraft:air");
                paletteNames[i] = blockId;
                CompoundTag props = entry.getCompoundOrEmpty("Properties");
                paletteWeights[i] = "double".equals(props.getStringOr("type", "")) ? 2 : 1;
            }

            long[] rawStates = region.getLongArray("BlockStates").orElse(new long[0]);
            int[] counts = countPaletteIndices(rawStates, palSize, totalBlocks);
            for (int i = 0; i < palSize; i++) {
                int c = counts[i];
                if (c <= 0) continue;
                String blockId = paletteNames[i];
                if (isIgnoredMaterial(blockId)) continue;
                String itemKey = normalizeBlockToItemId(blockId);
                totals.merge(itemKey, c * paletteWeights[i], Integer::sum);
            }
        }
        return totals;
    }

    public static int[] countPaletteIndices(long[] blockStates, int paletteSize, int totalBlocks) {
        int[] counts = new int[Math.max(1, paletteSize)];
        if (paletteSize <= 0 || totalBlocks <= 0) return counts;
        if (paletteSize == 1 || blockStates == null || blockStates.length == 0) {
            counts[0] = totalBlocks;
            return counts;
        }
        int bitsPerEntry = Math.max(2, 32 - Integer.numberOfLeadingZeros(paletteSize - 1));
        long mask = (1L << bitsPerEntry) - 1L;
        for (int i = 0; i < totalBlocks; i++) {
            long bitIdx = (long) i * bitsPerEntry;
            int longIdx = (int) (bitIdx >>> 6);
            int bitOff = (int) (bitIdx & 63L);
            if (longIdx >= blockStates.length) break;

            long val;
            if (bitOff + bitsPerEntry <= 64) {
                val = (blockStates[longIdx] >>> bitOff) & mask;
            } else {
                long lo = blockStates[longIdx] >>> bitOff;
                long hi = (longIdx + 1 < blockStates.length) ? (blockStates[longIdx + 1] << (64 - bitOff)) : 0L;
                val = (lo | hi) & mask;
            }
            int idx = (int) val;
            if (idx >= 0 && idx < paletteSize) {
                counts[idx]++;
            }
        }
        return counts;
    }

    private static boolean isIgnoredMaterial(String id) {
        return id == null
                || id.equals("minecraft:air")
                || id.equals("minecraft:cave_air")
                || id.equals("minecraft:void_air")
                || id.equals("minecraft:water")
                || id.equals("minecraft:lava")
                || id.equals("minecraft:bubble_column");
    }

    private static String normalizeBlockToItemId(String blockId) {
        return switch (blockId) {
            case "minecraft:water_cauldron", "minecraft:lava_cauldron", "minecraft:powder_snow_cauldron" ->
                    "minecraft:cauldron";
            case "minecraft:redstone_wall_torch" -> "minecraft:redstone_torch";
            case "minecraft:wall_torch" -> "minecraft:torch";
            case "minecraft:soul_wall_torch" -> "minecraft:soul_torch";
            default -> blockId;
        };
    }

    /** Maps a missing schematic item ID into a supported {@link GatherRequest}, or {@code null} if unsupported. */
    public static GatherRequest toGatherRequest(String itemId, int missingCount) {
        if (itemId == null || missingCount <= 0) return null;
        String path = itemId.startsWith("minecraft:")
                ? itemId.substring("minecraft:".length()).toLowerCase(Locale.ROOT)
                : itemId.toLowerCase(Locale.ROOT);

        if (path.contains("quartz")) {
            int quartzNeeded = path.contains("block") || path.contains("pillar") || path.contains("chiseled")
                    || path.contains("bricks") || path.contains("stairs")
                    ? missingCount * 4
                    : (path.contains("slab") ? missingCount * 2 : missingCount);
            return new GatherRequest(GatherRequest.ResourceKind.NETHER_QUARTZ, "QUARTZ", quartzNeeded);
        }

        WoodType matchedWood = matchWoodByPrefix(path);
        if (matchedWood != null) {
            int logsNeeded = (path.endsWith("_planks") || path.endsWith("_stairs") || path.endsWith("_fence")
                    || path.endsWith("_fence_gate") || path.endsWith("_door") || path.endsWith("_trapdoor")
                    || path.endsWith("_slab"))
                    ? Math.max(1, (missingCount + 3) / 4)
                    : missingCount;
            return new GatherRequest(GatherRequest.ResourceKind.WOOD, matchedWood.name(), logsNeeded);
        }
        String fullId = VanillaRecipeCatalog.normalizeId(path);
        if (VanillaRecipeCatalog.get().isObtainable(fullId, true)) {
            return new GatherRequest(GatherRequest.ResourceKind.ITEM, fullId, missingCount);
        }
        return null;
    }

    private static WoodType matchWoodByPrefix(String path) {
        if (path.startsWith("dark_oak_")) return WoodType.DARK_OAK;
        if (path.startsWith("pale_oak_")) return WoodType.PALE_OAK;
        if (path.startsWith("oak_")) return WoodType.OAK;
        if (path.startsWith("birch_")) return WoodType.BIRCH;
        if (path.startsWith("spruce_")) return WoodType.SPRUCE;
        if (path.startsWith("acacia_")) return WoodType.ACACIA;
        if (path.startsWith("jungle_")) return WoodType.JUNGLE;
        if (path.startsWith("cherry_")) return WoodType.CHERRY;
        if (path.startsWith("mangrove_")) return WoodType.MANGROVE;
        if (path.endsWith("_log") || path.endsWith("_wood") || path.endsWith("_planks")) {
            return WoodType.ANY;
        }
        return null;
    }
}
