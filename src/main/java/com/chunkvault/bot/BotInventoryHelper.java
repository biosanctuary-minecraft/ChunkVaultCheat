package com.chunkvault.bot;

import com.chunkvault.autopilot.ElytraAutopilot;
import com.chunkvault.save.ContainerContentReader;
import com.chunkvault.save.ContainerDatabase;
import com.chunkvault.state.BaseAreaStore;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.ItemTags;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.item.equipment.Equippable;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Pure vanilla MC 26.2 inventory, armor-swap, rotation, and ChunkVault-storage query utilities.
 */
public final class BotInventoryHelper {
    private BotInventoryHelper() {}

    public static void lookAt(LocalPlayer player, Vec3 target) {
        if (player == null || target == null) return;
        Vec3 eyes = player.getEyePosition();
        double dx = target.x - eyes.x;
        double dy = target.y - eyes.y;
        double dz = target.z - eyes.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) (Mth.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0f;
        float pitch = (float) (-(Mth.atan2(dy, horiz) * (180.0 / Math.PI)));
        player.setYRot(yaw);
        player.setXRot(Mth.clamp(pitch, -90.0f, 90.0f));
        player.yHeadRot = yaw;
    }

    public static boolean moveSlotToHotbar(Minecraft mc, int invSlot, int hotbarIdx) {
        if (mc.player == null || mc.gameMode == null) return false;
        if (hotbarIdx < 0 || hotbarIdx >= 9 || invSlot < 0 || invSlot >= 36) return false;
        if (invSlot == hotbarIdx) return true;
        if (mc.player.containerMenu != mc.player.inventoryMenu) return false;

        int menuSlot = invSlot < 9 ? 36 + invSlot : invSlot;
        mc.gameMode.handleContainerInput(
                mc.player.inventoryMenu.containerId, menuSlot, hotbarIdx, ContainerInput.SWAP, mc.player
        );
        return true;
    }

    public static boolean equipChestSlotFromInv(Minecraft mc, int invSlot) {
        return equipArmorSlotFromInv(mc, invSlot, EquipmentSlot.CHEST);
    }

    public static boolean equipArmorSlotFromInv(Minecraft mc, int invSlot, EquipmentSlot eqSlot) {
        if (mc.player == null || mc.gameMode == null || eqSlot == null) return false;
        if (invSlot < 0 || invSlot >= 36) return false;
        if (mc.player.containerMenu != mc.player.inventoryMenu) return false;

        int targetArmorSlot = switch (eqSlot) {
            case HEAD -> 5;
            case CHEST -> 6;
            case LEGS -> 7;
            case FEET -> 8;
            default -> -1;
        };
        if (targetArmorSlot < 0) return false;

        int menuId = mc.player.inventoryMenu.containerId;
        int menuSlot = invSlot < 9 ? 36 + invSlot : invSlot;
        mc.gameMode.handleContainerInput(menuId, menuSlot, 0, ContainerInput.PICKUP, mc.player);
        mc.gameMode.handleContainerInput(menuId, targetArmorSlot, 0, ContainerInput.PICKUP, mc.player);
        if (!mc.player.inventoryMenu.getCarried().isEmpty()) {
            mc.gameMode.handleContainerInput(menuId, menuSlot, 0, ContainerInput.PICKUP, mc.player);
        }
        return true;
    }

    public static boolean isHealthyElytra(ItemStack stack, int minDurability) {
        if (stack == null || stack.isEmpty() || !stack.is(Items.ELYTRA)) return false;
        if (!stack.isDamageableItem()) return true;
        return (stack.getMaxDamage() - stack.getDamageValue()) >= Math.max(1, minDurability);
    }

    public static boolean isElytraEquippedAndHealthy(LocalPlayer player, int minDurability) {
        if (player == null) return false;
        return isHealthyElytra(player.getItemBySlot(EquipmentSlot.CHEST), minDurability);
    }

    public static boolean hasUsableElytraInInventory(LocalPlayer player, int minDurability) {
        if (player == null) return false;
        if (isElytraEquippedAndHealthy(player, minDurability)) return true;
        Inventory inv = player.getInventory();
        for (int i = 0; i < 36; i++) {
            if (isHealthyElytra(inv.getItem(i), minDurability)) return true;
        }
        return false;
    }

    public static boolean ensureElytraEquipped(Minecraft mc, int minDurability) {
        if (mc.player == null) return false;
        if (isElytraEquippedAndHealthy(mc.player, minDurability)) return true;

        Inventory inv = mc.player.getInventory();
        int bestSlot = -1;
        int bestRemaining = -1;
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (!isHealthyElytra(s, minDurability)) continue;
            int rem = s.isDamageableItem() ? (s.getMaxDamage() - s.getDamageValue()) : Integer.MAX_VALUE;
            if (s.isEnchanted()) rem += 1000;
            if (rem > bestRemaining) {
                bestRemaining = rem;
                bestSlot = i;
            }
        }
        if (bestSlot == -1) return false;
        return equipChestSlotFromInv(mc, bestSlot);
    }

    public static boolean hasChestplateInInventory(LocalPlayer player) {
        if (player == null) return false;
        if (isChestplate(player.getItemBySlot(EquipmentSlot.CHEST))) return true;
        Inventory inv = player.getInventory();
        for (int i = 0; i < 36; i++) {
            if (isChestplate(inv.getItem(i))) return true;
        }
        return false;
    }

    public static boolean swapChestplateBack(Minecraft mc) {
        if (mc.player == null) return false;
        ItemStack chest = mc.player.getItemBySlot(EquipmentSlot.CHEST);
        if (!chest.isEmpty() && !chest.is(Items.ELYTRA)) return false;

        Inventory inv = mc.player.getInventory();
        int bestSlot = -1;
        int bestScore = -1;
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (!isChestplate(s)) continue;
            int score = scoreChestplate(s);
            if (score > bestScore) {
                bestScore = score;
                bestSlot = i;
            }
        }
        if (bestSlot == -1) return false;
        return equipChestSlotFromInv(mc, bestSlot);
    }

    public static boolean isChestplate(ItemStack stack) {
        if (stack == null || stack.isEmpty() || stack.is(Items.ELYTRA)) return false;
        Equippable eq = stack.get(DataComponents.EQUIPPABLE);
        return eq != null && eq.slot() == EquipmentSlot.CHEST;
    }

    private static int scoreChestplate(ItemStack stack) {
        Item item = stack.getItem();
        int base = 100;
        if (item == Items.NETHERITE_CHESTPLATE) base = 700;
        else if (item == Items.DIAMOND_CHESTPLATE) base = 600;
        else if (item == Items.IRON_CHESTPLATE) base = 500;
        else if (item == Items.COPPER_CHESTPLATE) base = 450;
        else if (item == Items.CHAINMAIL_CHESTPLATE) base = 400;
        else if (item == Items.GOLDEN_CHESTPLATE) base = 300;
        else if (item == Items.LEATHER_CHESTPLATE) base = 200;
        if (stack.isEnchanted()) base += 50;
        return base;
    }

    public static boolean isSafeFood(ItemStack stack) {
        if (stack == null || stack.isEmpty() || !stack.has(DataComponents.FOOD)) return false;
        Item item = stack.getItem();
        return item != Items.ROTTEN_FLESH
                && item != Items.SPIDER_EYE
                && item != Items.PUFFERFISH
                && item != Items.POISONOUS_POTATO
                && item != Items.CHORUS_FRUIT
                && item != Items.SUSPICIOUS_STEW;
    }

    public static int findFoodHotbarSlot(Minecraft mc) {
        if (mc.player == null) return -1;
        Inventory inv = mc.player.getInventory();
        for (int i = 0; i < 9; i++) {
            if (isSafeFood(inv.getItem(i))) return i;
        }
        for (int i = 9; i < 36; i++) {
            if (isSafeFood(inv.getItem(i))) {
                int hotbar = findSpareHotbarSlot(inv);
                if (moveSlotToHotbar(mc, i, hotbar)) return hotbar;
            }
        }
        return -1;
    }

    public static boolean isHealthyAxe(ItemStack stack, int minDurability) {
        if (stack == null || stack.isEmpty() || !stack.is(ItemTags.AXES)) return false;
        if (!stack.isDamageableItem()) return true;
        return (stack.getMaxDamage() - stack.getDamageValue()) >= Math.max(1, minDurability);
    }

    public static int findBestHealthyAxe(Minecraft mc, int minDurability, boolean autoSwapSpare) {
        if (mc.player == null) return -1;
        Inventory inv = mc.player.getInventory();

        int bestHotbar = -1;
        int bestScore = Integer.MIN_VALUE;
        for (int i = 0; i < 9; i++) {
            ItemStack s = inv.getItem(i);
            if (isHealthyAxe(s, minDurability)) {
                int score = scoreAxe(s);
                if (score > bestScore) {
                    bestScore = score;
                    bestHotbar = i;
                }
            }
        }
        if (bestHotbar != -1) return bestHotbar;
        if (!autoSwapSpare) return -1;

        int bestMain = -1;
        for (int i = 9; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (isHealthyAxe(s, minDurability)) {
                int score = scoreAxe(s);
                if (score > bestScore) {
                    bestScore = score;
                    bestMain = i;
                }
            }
        }
        if (bestMain == -1) return -1;
        int hotbar = findSpareHotbarSlot(inv);
        if (moveSlotToHotbar(mc, bestMain, hotbar)) return hotbar;
        return -1;
    }

    private static int scoreAxe(ItemStack stack) {
        int score = stack.getMaxDamage();
        if (stack.isEnchanted()) score += 500;
        if (stack.isDamageableItem()) {
            score += (stack.getMaxDamage() - stack.getDamageValue()) / 10;
        }
        return score;
    }

    public static int findItemInHotbarOrPull(Minecraft mc, Item item) {
        if (mc.player == null || item == null) return -1;
        Inventory inv = mc.player.getInventory();
        for (int i = 0; i < 9; i++) {
            if (inv.getItem(i).is(item)) return i;
        }
        for (int i = 9; i < 36; i++) {
            if (inv.getItem(i).is(item)) {
                int hotbar = findSpareHotbarSlot(inv);
                if (moveSlotToHotbar(mc, i, hotbar)) return hotbar;
            }
        }
        return -1;
    }

    public static int findSpareHotbarSlot(Inventory inv) {
        for (int i = 0; i < 9; i++) {
            if (inv.getItem(i).isEmpty()) return i;
        }
        for (int i = 0; i < 9; i++) {
            ItemStack s = inv.getItem(i);
            if (!s.is(ItemTags.AXES) && !isSafeFood(s)) return i;
        }
        return inv.getSelectedSlot();
    }

    public static int countFreeMainSlots(Inventory inv) {
        int free = 0;
        for (int i = 0; i < 36; i++) {
            if (inv.getItem(i).isEmpty()) free++;
        }
        return free;
    }

    public static int countPartialStackRoom(Inventory inv, Predicate<ItemStack> matcher) {
        if (inv == null || matcher == null) return 0;
        int room = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && matcher.test(s)) {
                room += Math.max(0, s.getMaxStackSize() - s.getCount());
            }
        }
        return room;
    }

    public static int countMatchingItems(Inventory inv, Predicate<ItemStack> matcher) {
        if (inv == null || matcher == null) return 0;
        int total = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && matcher.test(s)) {
                total += s.getCount();
            }
        }
        return total;
    }

    public static boolean canFitItemStack(Inventory inv, ItemStack incoming) {
        if (inv == null || incoming == null || incoming.isEmpty()) return false;
        if (countFreeMainSlots(inv) > 0) return true;
        for (int i = 0; i < 36; i++) {
            ItemStack slot = inv.getItem(i);
            if (!slot.isEmpty()
                    && ItemStack.isSameItemSameComponents(slot, incoming)
                    && slot.getCount() < slot.getMaxStackSize()) {
                return true;
            }
        }
        return false;
    }

    public static List<BlockPos> findBaseChestsContaining(
            Minecraft mc,
            Predicate<ItemStack> matcher,
            int maxDistFromBase
    ) {
        if (mc.player == null || mc.level == null) return List.of();
        Set<BlockPos> ordered = new LinkedHashSet<>();
        BaseAreaStore.BaseState base = BaseAreaStore.state();
        String curDim = mc.level.dimension().identifier().toString();
        BlockPos playerPos = mc.player.blockPosition();
        int maxR = Math.max(16, maxDistFromBase);

        try {
            List<ContainerDatabase.ContainerEntry> entries = ContainerDatabase.inDimension(curDim);
            List<ContainerDatabase.ContainerEntry> matched = new ArrayList<>();
            for (ContainerDatabase.ContainerEntry entry : entries) {
                if (!entry.opened()) continue;
                BlockPos pos = entry.pos();
                if (!isNearPlayerOrBase(pos, playerPos, curDim, base, maxR)) continue;

                ContainerContentReader.DecodedContainer decoded =
                        ContainerContentReader.decode(entry, mc.level.registryAccess());
                if (decoded == null || decoded.slots() == null) continue;
                for (ItemStack slotStack : decoded.slots()) {
                    if (slotStack != null && !slotStack.isEmpty() && matcher.test(slotStack)) {
                        matched.add(entry);
                        break;
                    }
                }
            }
            matched.sort(Comparator.comparingDouble(e -> e.pos().distSqr(playerPos)));
            for (ContainerDatabase.ContainerEntry entry : matched) {
                ordered.add(entry.pos().immutable());
            }
        } catch (Throwable ignored) {
        }

        if (curDim.equals(base.baseDimension)) {
            for (BlockPos p : base.gearChests) ordered.add(p.immutable());
            for (BlockPos p : base.depositChests) ordered.add(p.immutable());
        }
        return new ArrayList<>(ordered);
    }

    private static boolean isNearPlayerOrBase(
            BlockPos pos,
            BlockPos playerPos,
            String curDim,
            BaseAreaStore.BaseState base,
            int maxDist
    ) {
        if (base.isInsideAnyBase(pos, curDim)) return true;
        double maxDistSq = (double) maxDist * maxDist;
        if (pos.distSqr(playerPos) <= maxDistSq) return true;
        if (base.isProtectedWithMargin(pos, curDim, maxDist)) return true;
        if (curDim.equals(base.baseDimension)) {
            for (BlockPos p : base.gearChests) {
                if (pos.distSqr(p) <= maxDistSq) return true;
            }
            for (BlockPos p : base.depositChests) {
                if (pos.distSqr(p) <= maxDistSq) return true;
            }
            for (BlockPos p : base.bufferChests) {
                if (pos.distSqr(p) <= maxDistSq) return true;
            }
        }
        return false;
    }

    public static int countSafeRockets(LocalPlayer player) {
        return ElytraAutopilot.countSafeRockets(player);
    }

    public static boolean isSafeRocket(ItemStack stack) {
        return ElytraAutopilot.isSafeFlightRocket(stack);
    }

    public static boolean isShulkerBox(ItemStack stack) {
        return stack != null && !stack.isEmpty()
                && stack.getItem() instanceof BlockItem bi
                && bi.getBlock() instanceof ShulkerBoxBlock;
    }

    public static boolean isEssentialBotItem(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return true;
        if (stack.is(ItemTags.AXES)
                || stack.is(ItemTags.PICKAXES)
                || stack.is(ItemTags.SHOVELS)
                || stack.is(ItemTags.SWORDS)
                || stack.is(ItemTags.HOES)
                || stack.is(ItemTags.SAPLINGS)) {
            return true;
        }
        Item item = stack.getItem();
        String path = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(item).getPath();
        if (path.endsWith("_axe")
                || path.endsWith("_pickaxe")
                || path.endsWith("_shovel")
                || path.endsWith("_sword")
                || path.endsWith("_hoe")
                || path.endsWith("_sapling")
                || "mangrove_propagule".equals(path)) {
            return true;
        }
        if (item == Items.SHEARS
                || item == Items.FLINT_AND_STEEL
                || item == Items.TOTEM_OF_UNDYING
                || item == Items.SHIELD
                || item == Items.WATER_BUCKET
                || item == Items.ELYTRA
                || item == Items.FIREWORK_ROCKET
                || item == Items.PAPER
                || item == Items.GUNPOWDER
                || item == Items.ENDER_CHEST
                || item == Items.ENDER_PEARL
                || item == Items.EXPERIENCE_BOTTLE
                || item == Items.TORCH
                || item == Items.SOUL_TORCH) {
            return true;
        }
        if (stack.has(DataComponents.FOOD)) return true;
        if (isChestplate(stack) || stack.has(DataComponents.EQUIPPABLE)) return true;
        return isShulkerBox(stack);
    }

    public static boolean hasStorableClutterInMainInv(LocalPlayer player) {
        if (player == null) return false;
        Inventory inv = player.getInventory();
        for (int i = 9; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && !isEssentialBotItem(s)) return true;
        }
        return false;
    }

    public static int findBufferShulkerSlot(LocalPlayer player) {
        if (player == null) return -1;
        Inventory inv = player.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (!isShulkerBox(s)) continue;
            ItemContainerContents contents = s.get(DataComponents.CONTAINER);
            boolean reserved = false;
            int occupied = 0;
            if (contents != null) {
                for (ItemStack inner : contents.nonEmptyItemCopyStream().toList()) {
                    occupied++;
                    if (inner.is(Items.FIREWORK_ROCKET) || inner.is(Items.EXPERIENCE_BOTTLE)) {
                        reserved = true;
                        break;
                    }
                }
            }
            if (!reserved && occupied < 24) {
                return i;
            }
        }
        return -1;
    }

    public static int findAnyPickaxeSlot(LocalPlayer player) {
        if (player == null) return -1;
        Inventory inv = player.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && s.is(ItemTags.PICKAXES)) return i;
        }
        return -1;
    }

    /**
     * Returns true if {@code pos} is either unloaded (cannot inspect yet) or currently holds a
     * Chest/Barrel/Shulker container that is not top-blocked by a redstone-conducting block.
     */
    public static boolean isValidLoadedContainer(ClientLevel level, BlockPos pos) {
        if (level == null || pos == null || !level.isLoaded(pos)) return true;
        Block b = level.getBlockState(pos).getBlock();
        if (b instanceof ChestBlock) {
            BlockPos above = pos.above();
            return !level.getBlockState(above).isRedstoneConductor(level, above);
        }
        return b instanceof BarrelBlock || b instanceof ShulkerBoxBlock;
    }

    public static int countTotems(LocalPlayer player) {
        if (player == null) return 0;
        int total = player.getOffhandItem().is(Items.TOTEM_OF_UNDYING) ? 1 : 0;
        Inventory inv = player.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (s.is(Items.TOTEM_OF_UNDYING)) total += s.getCount();
        }
        return total;
    }

    /** Moves a {@code TOTEM_OF_UNDYING} from inventory into offhand when offhand isn't already a totem. */
    public static boolean ensureTotemInOffhand(Minecraft mc) {
        if (mc == null || mc.player == null || mc.gameMode == null) return false;
        LocalPlayer player = mc.player;
        if (player.getOffhandItem().is(Items.TOTEM_OF_UNDYING)) return true;
        if (player.containerMenu != player.inventoryMenu) return false;

        Inventory inv = player.getInventory();
        for (int i = 0; i < 36; i++) {
            if (inv.getItem(i).is(Items.TOTEM_OF_UNDYING)) {
                int menuSlot = i < 9 ? 36 + i : i;
                mc.gameMode.handleContainerInput(
                        player.inventoryMenu.containerId, menuSlot, 40, ContainerInput.SWAP, player
                );
                return true;
            }
        }
        return false;
    }

    public static boolean isGoldArmorItem(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        Item item = stack.getItem();
        return item == Items.GOLDEN_BOOTS
                || item == Items.GOLDEN_HELMET
                || item == Items.GOLDEN_LEGGINGS
                || item == Items.GOLDEN_CHESTPLATE;
    }

    public static boolean isFireResistancePotion(ItemStack stack) {
        if (stack == null || stack.isEmpty() || !stack.is(Items.POTION)) return false;
        PotionContents pc = stack.get(DataComponents.POTION_CONTENTS);
        return pc != null && (pc.is(Potions.FIRE_RESISTANCE) || pc.is(Potions.LONG_FIRE_RESISTANCE));
    }

    public static boolean hasSilkTouch(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        ItemEnchantments ench = stack.get(DataComponents.ENCHANTMENTS);
        if (ench == null || ench == ItemEnchantments.EMPTY) return false;
        for (Holder<Enchantment> h : ench.keySet()) {
            if (h.is(Enchantments.SILK_TOUCH) && ench.getLevel(h) > 0) {
                return true;
            }
        }
        return false;
    }

    public static int findSilkTouchPickaxeSlot(LocalPlayer player) {
        if (player == null) return -1;
        Inventory inv = player.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && s.is(ItemTags.PICKAXES) && hasSilkTouch(s)) {
                return i;
            }
        }
        return -1;
    }

    public static boolean hasSilkTouchPickaxe(LocalPlayer player) {
        return findSilkTouchPickaxeSlot(player) >= 0;
    }

    public static int findNonSilkPickaxeSlot(LocalPlayer player) {
        int strict = findStrictNonSilkPickaxeSlot(player);
        return strict >= 0 ? strict : findAnyPickaxeSlot(player);
    }

    public static int findStrictNonSilkPickaxeSlot(LocalPlayer player) {
        if (player == null) return -1;
        Inventory inv = player.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && s.is(ItemTags.PICKAXES) && !hasSilkTouch(s)) {
                return i;
            }
        }
        return -1;
    }

    private static final Set<Item> MINING_JUNK_ITEMS = Set.of(
            Items.COBBLESTONE,
            Items.COBBLED_DEEPSLATE,
            Items.NETHERRACK,
            Items.DIRT,
            Items.COARSE_DIRT,
            Items.GRAVEL,
            Items.TUFF,
            Items.ANDESITE,
            Items.DIORITE,
            Items.GRANITE,
            Items.BASALT,
            Items.BLACKSTONE,
            Items.SOUL_SAND,
            Items.SOUL_SOIL,
            Items.DEEPSLATE,
            Items.STONE,
            Items.CALCITE,
            Items.DRIPSTONE_BLOCK,
            Items.MUD,
            Items.ROTTEN_FLESH,
            Items.POISONOUS_POTATO,
            Items.WHEAT_SEEDS
    );

    public static boolean isMiningJunk(ItemStack stack, Set<Item> protectedItems) {
        if (stack == null || stack.isEmpty()) return false;
        if (isEssentialBotItem(stack)) return false;
        if (protectedItems != null && protectedItems.contains(stack.getItem())) return false;
        return MINING_JUNK_ITEMS.contains(stack.getItem());
    }

    public static int findBestJunkSlotToDrop(Inventory inv, Set<Item> protectedItems) {
        if (inv == null) return -1;
        int bestSlot = -1;
        int bestScore = Integer.MIN_VALUE;
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (!isMiningJunk(st, protectedItems)) continue;
            // Prefer main inventory (9..35) over hotbar (0..8), and larger stacks first
            int score = (i >= 9 ? 1000 : 0) + st.getCount();
            if (score > bestScore) {
                bestScore = score;
                bestSlot = i;
            }
        }
        return bestSlot;
    }

    public static boolean dropSlotStackAway(Minecraft mc, int invSlot) {
        if (mc == null || mc.player == null || mc.gameMode == null) return false;
        if (invSlot < 0 || invSlot >= 36) return false;
        if (mc.player.containerMenu != mc.player.inventoryMenu) return false;
        ItemStack st = mc.player.getInventory().getItem(invSlot);
        if (st.isEmpty()) return false;

        float prevYaw = mc.player.getYRot();
        float prevPitch = mc.player.getXRot();
        mc.player.setYRot(Mth.wrapDegrees(prevYaw + 180.0f));
        mc.player.setXRot(-8.0f);
        try {
            int menuSlot = invSlot < 9 ? 36 + invSlot : invSlot;
            mc.gameMode.handleContainerInput(
                    mc.player.inventoryMenu.containerId,
                    menuSlot,
                    1,
                    ContainerInput.THROW,
                    mc.player
            );
            return true;
        } finally {
            mc.player.setYRot(prevYaw);
            mc.player.setXRot(prevPitch);
        }
    }

    public static int findBestShovelSlot(LocalPlayer player) {
        if (player == null) return -1;
        Inventory inv = player.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && s.is(ItemTags.SHOVELS)) {
                return i;
            }
        }
        return -1;
    }

    public static Item itemById(String itemId) {
        if (itemId == null || itemId.isEmpty()) return null;
        Identifier rl = Identifier.tryParse(VanillaRecipeCatalog.normalizeId(itemId));
        if (rl == null) return null;
        Item item = BuiltInRegistries.ITEM.getValue(rl);
        return item == Items.AIR ? null : item;
    }

    public static Block blockById(String blockId) {
        if (blockId == null || blockId.isEmpty()) return null;
        Identifier rl = Identifier.tryParse(VanillaRecipeCatalog.normalizeId(blockId));
        if (rl == null) return null;
        Block block = BuiltInRegistries.BLOCK.getValue(rl);
        return block == Blocks.AIR ? null : block;
    }

    public static int countItemById(LocalPlayer player, String itemId) {
        if (player == null) return 0;
        Item target = itemById(itemId);
        if (target == null) return 0;
        Inventory inv = player.getInventory();
        int total = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && s.is(target)) {
                total += s.getCount();
            }
        }
        return total;
    }

    public static int findItemSlotById(LocalPlayer player, String itemId) {
        if (player == null) return -1;
        Item target = itemById(itemId);
        if (target == null) return -1;
        Inventory inv = player.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && s.is(target)) {
                return i;
            }
        }
        return -1;
    }

    public static Map<String, Integer> snapshotInventoryCounts(LocalPlayer player) {
        if (player == null) return Map.of();
        Map<String, Integer> map = new HashMap<>();
        Inventory inv = player.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty()) {
                String id = BuiltInRegistries.ITEM.getKey(s.getItem()).toString();
                map.merge(id, s.getCount(), Integer::sum);
            }
        }
        return map;
    }
}
