package com.chunkvault.bot;

import com.chunkvault.Lang;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.Locale;

/**
 * Queued resource gathering order processed by {@link GathererBot}.
 */
public record GatherRequest(ResourceKind kind, String variant, int targetCount) {
    public enum ResourceKind {
        WOOD,
        NETHER_QUARTZ,
        ITEM
    }

    public String displayLabel() {
        String countStr;
        if (targetCount <= 0) {
            countStr = "∞";
        } else if (targetCount >= 64 && targetCount % 64 == 0) {
            countStr = Lang.s("bot.gather.stacks_fmt", targetCount, targetCount / 64);
        } else {
            countStr = Integer.toString(targetCount);
        }
        if (kind == ResourceKind.WOOD) {
            WoodType wood = WoodType.byName(variant);
            return Lang.s(wood.langKey()) + " × " + countStr;
        }
        if (kind == ResourceKind.ITEM) {
            return VanillaRecipeCatalog.get().displayName(variant) + " × " + countStr;
        }
        return Lang.s("bot.gather.quartz") + " × " + countStr;
    }

    public String toItemId() {
        return switch (kind) {
            case WOOD -> switch (WoodType.byName(variant)) {
                case BIRCH -> "minecraft:birch_log";
                case SPRUCE -> "minecraft:spruce_log";
                case JUNGLE -> "minecraft:jungle_log";
                case ACACIA -> "minecraft:acacia_log";
                case DARK_OAK -> "minecraft:dark_oak_log";
                case MANGROVE -> "minecraft:mangrove_log";
                case CHERRY -> "minecraft:cherry_log";
                case PALE_OAK -> "minecraft:pale_oak_log";
                default -> "minecraft:oak_log";
            };
            case NETHER_QUARTZ -> "minecraft:quartz";
            case ITEM -> VanillaRecipeCatalog.normalizeId(variant);
        };
    }

    public ItemStack iconStack() {
        Item item = BotInventoryHelper.itemById(toItemId());
        return item != null ? new ItemStack(item) : new ItemStack(Items.CRAFTING_TABLE);
    }

    public static GatherRequest fromItemId(String itemId, int count) {
        String norm = VanillaRecipeCatalog.normalizeId(itemId);
        int qty = Math.max(0, count);
        if (norm == null) return new GatherRequest(ResourceKind.ITEM, "minecraft:oak_log", qty);
        return switch (norm) {
            case "minecraft:oak_log" -> new GatherRequest(ResourceKind.WOOD, WoodType.OAK.name(), qty);
            case "minecraft:birch_log" -> new GatherRequest(ResourceKind.WOOD, WoodType.BIRCH.name(), qty);
            case "minecraft:spruce_log" -> new GatherRequest(ResourceKind.WOOD, WoodType.SPRUCE.name(), qty);
            case "minecraft:jungle_log" -> new GatherRequest(ResourceKind.WOOD, WoodType.JUNGLE.name(), qty);
            case "minecraft:acacia_log" -> new GatherRequest(ResourceKind.WOOD, WoodType.ACACIA.name(), qty);
            case "minecraft:dark_oak_log" -> new GatherRequest(ResourceKind.WOOD, WoodType.DARK_OAK.name(), qty);
            case "minecraft:mangrove_log" -> new GatherRequest(ResourceKind.WOOD, WoodType.MANGROVE.name(), qty);
            case "minecraft:cherry_log" -> new GatherRequest(ResourceKind.WOOD, WoodType.CHERRY.name(), qty);
            case "minecraft:pale_oak_log" -> new GatherRequest(ResourceKind.WOOD, WoodType.PALE_OAK.name(), qty);
            case "minecraft:quartz" -> new GatherRequest(ResourceKind.NETHER_QUARTZ, "QUARTZ", qty);
            default -> new GatherRequest(ResourceKind.ITEM, norm, qty);
        };
    }

    public boolean sameTarget(GatherRequest other) {
        if (other == null || other.kind != this.kind) return false;
        String a = variant == null ? "" : variant.toUpperCase(Locale.ROOT);
        String b = other.variant == null ? "" : other.variant.toUpperCase(Locale.ROOT);
        return a.equals(b);
    }
}
