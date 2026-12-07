package com.chunkvault.autopilot;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/**
 * Multiplayer-safe multi-tick helper that crafts Firework Rockets (Paper + Gunpowder)
 * using the player's own 2x2 InventoryMenu crafting grid.
 */
public final class FireworkCrafter {
    public enum Step {
        IDLE,
        CLOSE_CONTAINER,
        CLEAR_GRID,
        PLACE_PAPER,
        PLACE_GUNPOWDER,
        WAIT_RESULT,
        TAKE_RESULT,
        CLEANUP_GRID,
        DONE
    }

    private Step step = Step.IDLE;
    private int stepTicks;
    private int batchCount;
    private int targetTotalRockets;
    private int craftedCount;
    private int rocketsBeforeTake;
    private boolean active;
    private boolean finished;

    public static int computeCraftableRockets(int paperCount, int gunpowderCount) {
        return Math.max(0, Math.min(paperCount, gunpowderCount)) * 3;
    }

    public static int countItem(LocalPlayer player, Item item) {
        if (player == null || item == null) return 0;
        Inventory inv = player.getInventory();
        int total = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && s.is(item)) {
                total += s.getCount();
            }
        }
        return total;
    }

    public static boolean canCraft(LocalPlayer player) {
        return countItem(player, Items.PAPER) >= 1 && countItem(player, Items.GUNPOWDER) >= 1;
    }

    public static int countCraftableRockets(LocalPlayer player) {
        return computeCraftableRockets(
                countItem(player, Items.PAPER),
                countItem(player, Items.GUNPOWDER)
        );
    }

    public void reset() {
        step = Step.IDLE;
        stepTicks = 0;
        batchCount = 0;
        targetTotalRockets = 0;
        craftedCount = 0;
        rocketsBeforeTake = 0;
        active = false;
        finished = false;
    }

    public boolean isActive() {
        return active;
    }

    public boolean isFinished() {
        return finished;
    }

    public int craftedCount() {
        return craftedCount;
    }

    public void start(int targetTotalRockets) {
        reset();
        this.targetTotalRockets = Math.max(3, targetTotalRockets);
        this.active = true;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null && mc.player.containerMenu != mc.player.inventoryMenu) {
            setStep(Step.CLOSE_CONTAINER);
        } else {
            setStep(Step.CLEAR_GRID);
        }
    }

    public void tick(Minecraft mc, LocalPlayer player) {
        if (!active || finished) return;
        if (mc == null || player == null || mc.gameMode == null) {
            finishNow();
            return;
        }
        stepTicks++;
        InventoryMenu menu = player.inventoryMenu;

        switch (step) {
            case CLOSE_CONTAINER -> {
                if (player.containerMenu != menu) {
                    if (stepTicks == 1) player.closeContainer();
                    if (stepTicks > 20) setStep(Step.CLEANUP_GRID);
                } else {
                    setStep(Step.CLEAR_GRID);
                }
            }
            case CLEAR_GRID -> {
                if (!menu.getCarried().isEmpty()) {
                    setStep(Step.CLEANUP_GRID);
                    return;
                }
                for (int slot = 1; slot <= 4; slot++) {
                    if (!menu.getSlot(slot).getItem().isEmpty()) {
                        mc.gameMode.handleContainerInput(menu.containerId, slot, 0, ContainerInput.QUICK_MOVE, player);
                        return;
                    }
                }
                if (stepTicks >= 2) {
                    if (!canCraft(player) || batchCount >= 6 || ElytraAutopilot.countSafeRockets(player) >= targetTotalRockets) {
                        setStep(Step.CLEANUP_GRID);
                    } else {
                        setStep(Step.PLACE_PAPER);
                    }
                }
            }
            case PLACE_PAPER -> {
                if (stepTicks == 1) {
                    int invSlot = findLargestSlot(player, Items.PAPER);
                    if (invSlot < 0) {
                        setStep(Step.CLEANUP_GRID);
                        return;
                    }
                    int menuSlot = toMenuSlot(invSlot);
                    mc.gameMode.handleContainerInput(menu.containerId, menuSlot, 0, ContainerInput.PICKUP, player);
                    mc.gameMode.handleContainerInput(menu.containerId, 1, 0, ContainerInput.PICKUP, player);
                    if (!menu.getCarried().isEmpty()) {
                        mc.gameMode.handleContainerInput(menu.containerId, menuSlot, 0, ContainerInput.PICKUP, player);
                    }
                }
                if (stepTicks >= 2) {
                    setStep(Step.PLACE_GUNPOWDER);
                }
            }
            case PLACE_GUNPOWDER -> {
                if (stepTicks == 1) {
                    int invSlot = findLargestSlot(player, Items.GUNPOWDER);
                    if (invSlot < 0) {
                        setStep(Step.CLEANUP_GRID);
                        return;
                    }
                    int menuSlot = toMenuSlot(invSlot);
                    mc.gameMode.handleContainerInput(menu.containerId, menuSlot, 0, ContainerInput.PICKUP, player);
                    mc.gameMode.handleContainerInput(menu.containerId, 2, 0, ContainerInput.PICKUP, player);
                    if (!menu.getCarried().isEmpty()) {
                        mc.gameMode.handleContainerInput(menu.containerId, menuSlot, 0, ContainerInput.PICKUP, player);
                    }
                }
                if (stepTicks >= 2) {
                    setStep(Step.WAIT_RESULT);
                }
            }
            case WAIT_RESULT -> {
                if (menu.getSlot(0).getItem().is(Items.FIREWORK_ROCKET)) {
                    rocketsBeforeTake = ElytraAutopilot.countSafeRockets(player);
                    mc.gameMode.handleContainerInput(menu.containerId, 0, 0, ContainerInput.QUICK_MOVE, player);
                    setStep(Step.TAKE_RESULT);
                } else if (stepTicks >= 25) {
                    setStep(Step.CLEANUP_GRID);
                }
            }
            case TAKE_RESULT -> {
                if (stepTicks >= 3) {
                    int after = ElytraAutopilot.countSafeRockets(player);
                    craftedCount += Math.max(0, after - rocketsBeforeTake);
                    batchCount++;
                    if (after < targetTotalRockets && batchCount < 6 && canCraft(player)) {
                        setStep(Step.CLEAR_GRID);
                    } else {
                        setStep(Step.CLEANUP_GRID);
                    }
                }
            }
            case CLEANUP_GRID -> {
                if (!menu.getCarried().isEmpty()) {
                    int emptySlot = findEmptyMenuSlot(menu);
                    if (emptySlot >= 0) {
                        mc.gameMode.handleContainerInput(menu.containerId, emptySlot, 0, ContainerInput.PICKUP, player);
                    }
                    return;
                }
                for (int slot = 1; slot <= 4; slot++) {
                    if (!menu.getSlot(slot).getItem().isEmpty()) {
                        mc.gameMode.handleContainerInput(menu.containerId, slot, 0, ContainerInput.QUICK_MOVE, player);
                        return;
                    }
                }
                finishNow();
            }
            case IDLE, DONE -> finishNow();
        }
    }

    private void setStep(Step next) {
        this.step = next;
        this.stepTicks = 0;
    }

    private void finishNow() {
        step = Step.DONE;
        active = false;
        finished = true;
    }

    private static int findLargestSlot(LocalPlayer player, Item item) {
        Inventory inv = player.getInventory();
        int bestSlot = -1;
        int bestCount = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && s.is(item) && s.getCount() > bestCount) {
                bestCount = s.getCount();
                bestSlot = i;
            }
        }
        return bestSlot;
    }

    private static int toMenuSlot(int invSlot) {
        return invSlot < 9 ? 36 + invSlot : invSlot;
    }

    private static int findEmptyMenuSlot(InventoryMenu menu) {
        for (int i = 9; i <= 44; i++) {
            if (menu.getSlot(i).getItem().isEmpty()) {
                return i;
            }
        }
        return -1;
    }
}
