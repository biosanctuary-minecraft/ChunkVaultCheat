package com.chunkvault.bot;

import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Supported wood types with matching logs, saplings, and preferred Overworld biomes.
 */
public enum WoodType {
    ANY(
            Set.of(
                    Blocks.OAK_LOG, Blocks.BIRCH_LOG, Blocks.SPRUCE_LOG,
                    Blocks.DARK_OAK_LOG, Blocks.ACACIA_LOG, Blocks.JUNGLE_LOG,
                    Blocks.CHERRY_LOG, Blocks.PALE_OAK_LOG, Blocks.MANGROVE_LOG
            ),
            Items.OAK_SAPLING,
            Set.of(
                    Biomes.FOREST, Biomes.FLOWER_FOREST, Biomes.BIRCH_FOREST,
                    Biomes.OLD_GROWTH_BIRCH_FOREST, Biomes.TAIGA, Biomes.OLD_GROWTH_PINE_TAIGA,
                    Biomes.OLD_GROWTH_SPRUCE_TAIGA, Biomes.DARK_FOREST, Biomes.SAVANNA,
                    Biomes.JUNGLE, Biomes.SPARSE_JUNGLE, Biomes.CHERRY_GROVE
            )
    ),
    OAK(
            Set.of(Blocks.OAK_LOG),
            Items.OAK_SAPLING,
            Set.of(Biomes.FOREST, Biomes.FLOWER_FOREST, Biomes.WOODED_BADLANDS, Biomes.SWAMP)
    ),
    BIRCH(
            Set.of(Blocks.BIRCH_LOG),
            Items.BIRCH_SAPLING,
            Set.of(Biomes.BIRCH_FOREST, Biomes.OLD_GROWTH_BIRCH_FOREST, Biomes.FOREST)
    ),
    SPRUCE(
            Set.of(Blocks.SPRUCE_LOG),
            Items.SPRUCE_SAPLING,
            Set.of(Biomes.TAIGA, Biomes.OLD_GROWTH_PINE_TAIGA, Biomes.OLD_GROWTH_SPRUCE_TAIGA, Biomes.SNOWY_TAIGA, Biomes.GROVE)
    ),
    DARK_OAK(
            Set.of(Blocks.DARK_OAK_LOG),
            Items.DARK_OAK_SAPLING,
            Set.of(Biomes.DARK_FOREST)
    ),
    ACACIA(
            Set.of(Blocks.ACACIA_LOG),
            Items.ACACIA_SAPLING,
            Set.of(Biomes.SAVANNA, Biomes.SAVANNA_PLATEAU, Biomes.WINDSWEPT_SAVANNA)
    ),
    JUNGLE(
            Set.of(Blocks.JUNGLE_LOG),
            Items.JUNGLE_SAPLING,
            Set.of(Biomes.JUNGLE, Biomes.SPARSE_JUNGLE, Biomes.BAMBOO_JUNGLE)
    ),
    CHERRY(
            Set.of(Blocks.CHERRY_LOG),
            Items.CHERRY_SAPLING,
            Set.of(Biomes.CHERRY_GROVE)
    ),
    PALE_OAK(
            Set.of(Blocks.PALE_OAK_LOG),
            Items.PALE_OAK_SAPLING,
            Set.of(Biomes.PALE_GARDEN)
    ),
    MANGROVE(
            Set.of(Blocks.MANGROVE_LOG),
            Items.MANGROVE_PROPAGULE,
            Set.of(Biomes.MANGROVE_SWAMP)
    );

    private static final Map<Block, Item> LOG_TO_SAPLING = Map.of(
            Blocks.OAK_LOG, Items.OAK_SAPLING,
            Blocks.BIRCH_LOG, Items.BIRCH_SAPLING,
            Blocks.SPRUCE_LOG, Items.SPRUCE_SAPLING,
            Blocks.DARK_OAK_LOG, Items.DARK_OAK_SAPLING,
            Blocks.ACACIA_LOG, Items.ACACIA_SAPLING,
            Blocks.JUNGLE_LOG, Items.JUNGLE_SAPLING,
            Blocks.CHERRY_LOG, Items.CHERRY_SAPLING,
            Blocks.PALE_OAK_LOG, Items.PALE_OAK_SAPLING,
            Blocks.MANGROVE_LOG, Items.MANGROVE_PROPAGULE
    );

    private final Set<Block> logs;
    private final Item defaultSapling;
    private final Set<ResourceKey<Biome>> biomes;

    WoodType(Set<Block> logs, Item defaultSapling, Set<ResourceKey<Biome>> biomes) {
        this.logs = logs;
        this.defaultSapling = defaultSapling;
        this.biomes = biomes;
    }

    public boolean matchesLog(Block block) {
        return logs.contains(block);
    }

    public Set<Block> logs() {
        return logs;
    }

    public Item defaultSapling() {
        return defaultSapling;
    }

    public Set<ResourceKey<Biome>> biomes() {
        return biomes;
    }

    public String langKey() {
        return "bot.wood." + name().toLowerCase(Locale.ROOT);
    }

    public WoodType next() {
        WoodType[] vals = values();
        return vals[(ordinal() + 1) % vals.length];
    }

    public static WoodType byName(String raw) {
        if (raw != null) {
            for (WoodType w : values()) {
                if (w.name().equalsIgnoreCase(raw.trim())) return w;
            }
        }
        return ANY;
    }

    public static Item saplingForLog(Block logBlock) {
        return LOG_TO_SAPLING.get(logBlock);
    }
}
