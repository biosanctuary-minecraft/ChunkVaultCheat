package com.chunkvault.bot;

import com.chunkvault.autopilot.BaritoneBridge;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Multiplayer-safe multi-tick crafting state machine supporting both 2x2 {@link InventoryMenu}
 * and 3x3 {@link CraftingMenu} crafting tables.
 */
public final class BotAutoCrafter {
    public enum State {
        IDLE,
        WALK_TO_TABLE,
        OPEN_TABLE,
        WAIT_OPEN,
        CLEAR_GRID,
        PLACE_SLOT,
        WAIT_RESULT,
        TAKE_RESULT,
        CLEANUP,
        DONE,
        FAILED
    }

    private record GridPlacement(int menuSlot, Item item) {}

    private final Minecraft mc;
    private State state = State.IDLE;
    private VanillaRecipeCatalog.RecipeDef recipe;
    private boolean requiresTable;
    private BlockPos tablePos;
    private Map<Integer, String> slotItemIds = Map.of();
    private final List<GridPlacement> placements = new ArrayList<>();
    private int placementIdx;
    private int placedForSlot;
    private int remainingBatches;
    private int currentWave;
    private int clickDelayTicks = 2;
    private int cooldown;
    private int stateTicks;
    private int openAttempts;
    private int resultCountBefore;
    private boolean pathIssued;

    public BotAutoCrafter(Minecraft mc) {
        this.mc = mc;
    }

    public void reset() {
        if (mc.player != null && mc.player.containerMenu != mc.player.inventoryMenu) {
            mc.player.closeContainer();
        }
        BotDirectWalker.stop();
        BaritoneBridge.stop();
        state = State.IDLE;
        recipe = null;
        requiresTable = false;
        tablePos = null;
        slotItemIds = Map.of();
        placements.clear();
        placementIdx = 0;
        placedForSlot = 0;
        remainingBatches = 0;
        currentWave = 0;
        cooldown = 0;
        stateTicks = 0;
        openAttempts = 0;
        resultCountBefore = 0;
        pathIssued = false;
    }

    public boolean isFinished() {
        return state == State.DONE || state == State.FAILED;
    }

    public State state() {
        return state;
    }

    public void start(
            VanillaRecipeCatalog.RecipeDef recipe,
            int batches,
            boolean requiresTable,
            Map<Integer, String> slotItemIds,
            BlockPos tablePos,
            int clickDelayTicks
    ) {
        reset();
        if (recipe == null || batches <= 0 || mc.player == null) {
            state = State.FAILED;
            return;
        }
        if (requiresTable && tablePos == null) {
            state = State.FAILED;
            return;
        }
        this.recipe = recipe;
        this.requiresTable = requiresTable;
        this.tablePos = tablePos != null ? tablePos.immutable() : null;
        this.slotItemIds = slotItemIds != null ? slotItemIds : Map.of();
        this.remainingBatches = batches;
        this.clickDelayTicks = Math.max(1, clickDelayTicks);

        int gridWidth = requiresTable ? 3 : 2;
        for (Map.Entry<Integer, String> e : this.slotItemIds.entrySet()) {
            Item item = BotInventoryHelper.itemById(e.getValue());
            if (item == null) {
                state = State.FAILED;
                return;
            }
            int idx = e.getKey();
            int menuSlot;
            if (recipe.type() == VanillaRecipeCatalog.RecipeType.CRAFTING_SHAPED) {
                int r = idx / recipe.width();
                int c = idx % recipe.width();
                if (r >= gridWidth || c >= gridWidth) {
                    state = State.FAILED;
                    return;
                }
                menuSlot = 1 + r * gridWidth + c;
            } else {
                menuSlot = 1 + idx;
            }
            placements.add(new GridPlacement(menuSlot, item));
        }

        if (placements.isEmpty()) {
            state = State.FAILED;
            return;
        }

        if (requiresTable) {
            transition(State.WALK_TO_TABLE);
        } else if (mc.player.containerMenu != mc.player.inventoryMenu) {
            mc.player.closeContainer();
            transition(State.CLEAR_GRID);
        } else {
            transition(State.CLEAR_GRID);
        }
    }

    public State tick() {
        if (mc.player == null || mc.level == null || mc.gameMode == null) {
            state = State.FAILED;
            return state;
        }
        if (state == State.IDLE || isFinished()) return state;

        stateTicks++;
        if (cooldown > 0) {
            cooldown--;
            return state;
        }

        switch (state) {
            case WALK_TO_TABLE -> tickWalkToTable();
            case OPEN_TABLE -> tickOpenTable();
            case WAIT_OPEN -> tickWaitOpen();
            case CLEAR_GRID -> tickClearGrid();
            case PLACE_SLOT -> tickPlaceSlot();
            case WAIT_RESULT -> tickWaitResult();
            case TAKE_RESULT -> tickTakeResult();
            case CLEANUP -> tickCleanup();
            default -> {}
        }
        return state;
    }

    private void tickWalkToTable() {
        if (mc.player.containerMenu instanceof CraftingMenu) {
            BotDirectWalker.stop();
            BaritoneBridge.stop();
            transition(State.CLEAR_GRID);
            return;
        }
        if (mc.player.distanceToSqr(Vec3.atCenterOf(tablePos)) <= 12.0) {
            BotDirectWalker.stop();
            BaritoneBridge.stop();
            transition(State.OPEN_TABLE);
            return;
        }
        double distXZ = Math.hypot(tablePos.getX() + 0.5 - mc.player.getX(), tablePos.getZ() + 0.5 - mc.player.getZ());
        if (distXZ <= TravelService.DIRECT_WALK_MAX_DIST && stateTicks < 100) {
            if (BotDirectWalker.walkToward(mc.player, mc.level, Vec3.atCenterOf(tablePos), 2.5)
                    == BotDirectWalker.WalkResult.STUCK) {
                BotDirectWalker.stop();
                BaritoneBridge.gotoNear(tablePos, 2);
                pathIssued = true;
            }
        } else {
            BotDirectWalker.stop();
            if (!pathIssued || !BaritoneBridge.isBusy()) {
                BaritoneBridge.gotoNear(tablePos, 2);
                pathIssued = true;
            }
        }
        if (stateTicks > 600) {
            BotDirectWalker.stop();
            BaritoneBridge.stop();
            transition(State.FAILED);
        }
    }

    private void tickOpenTable() {
        if (mc.player.containerMenu instanceof CraftingMenu) {
            transition(State.CLEAR_GRID);
            return;
        }
        if (mc.player.containerMenu != mc.player.inventoryMenu) {
            mc.player.closeContainer();
            cooldown = clickDelayTicks;
            return;
        }
        Vec3 hitVec = Vec3.atCenterOf(tablePos);
        BotInventoryHelper.lookAt(mc.player, hitVec);
        mc.gameMode.useItemOn(
                mc.player,
                InteractionHand.MAIN_HAND,
                new BlockHitResult(hitVec, Direction.UP, tablePos, false)
        );
        openAttempts++;
        transition(State.WAIT_OPEN);
    }

    private void tickWaitOpen() {
        if (mc.player.containerMenu instanceof CraftingMenu) {
            transition(State.CLEAR_GRID);
            return;
        }
        if (stateTicks > 30) {
            if (openAttempts < 4) {
                transition(State.OPEN_TABLE);
            } else {
                transition(State.FAILED);
            }
        }
    }

    private void tickClearGrid() {
        AbstractContainerMenu menu = activeCraftMenu();
        if (menu == null) {
            transition(requiresTable ? State.OPEN_TABLE : State.FAILED);
            return;
        }
        int gridEnd = requiresTable ? 9 : 4;
        if (!menu.getCarried().isEmpty()) {
            int empty = findEmptyInvMenuSlot(menu);
            if (empty >= 0) {
                mc.gameMode.handleContainerInput(menu.containerId, empty, 0, ContainerInput.PICKUP, mc.player);
                cooldown = clickDelayTicks;
                return;
            }
            transition(State.FAILED);
            return;
        }
        for (int s = 1; s <= gridEnd; s++) {
            if (!menu.getSlot(s).getItem().isEmpty()) {
                mc.gameMode.handleContainerInput(menu.containerId, s, 0, ContainerInput.QUICK_MOVE, mc.player);
                cooldown = clickDelayTicks;
                return;
            }
        }

        if (remainingBatches <= 0) {
            transition(State.CLEANUP);
            return;
        }

        currentWave = computeSafeWave(menu);
        if (currentWave <= 0) {
            transition(State.FAILED);
            return;
        }
        placementIdx = 0;
        placedForSlot = 0;
        transition(State.PLACE_SLOT);
    }

    private int computeSafeWave(AbstractContainerMenu menu) {
        Map<Item, Integer> neededPerBatch = new HashMap<>();
        for (GridPlacement p : placements) {
            neededPerBatch.merge(p.item(), 1, Integer::sum);
        }
        int invStart = requiresTable ? 10 : 9;
        int invEnd = menu.slots.size();
        Map<Item, Integer> available = new HashMap<>();
        for (int s = invStart; s < invEnd; s++) {
            ItemStack st = menu.getSlot(s).getItem();
            if (!st.isEmpty()) {
                available.merge(st.getItem(), st.getCount(), Integer::sum);
            }
        }
        int maxByOut = Math.max(1, 64 / Math.max(1, recipe.outputCount()));
        int wave = Math.min(remainingBatches, Math.min(16, maxByOut));
        for (Map.Entry<Item, Integer> e : neededPerBatch.entrySet()) {
            int have = available.getOrDefault(e.getKey(), 0);
            int maxForItem = have / Math.max(1, e.getValue());
            wave = Math.min(wave, maxForItem);
        }
        return wave;
    }

    private void tickPlaceSlot() {
        AbstractContainerMenu menu = activeCraftMenu();
        if (menu == null) {
            transition(State.FAILED);
            return;
        }
        if (placementIdx >= placements.size()) {
            if (!menu.getCarried().isEmpty()) {
                int empty = findEmptyInvMenuSlot(menu);
                if (empty >= 0) {
                    mc.gameMode.handleContainerInput(menu.containerId, empty, 0, ContainerInput.PICKUP, mc.player);
                    cooldown = clickDelayTicks;
                    return;
                }
            }
            transition(State.WAIT_RESULT);
            return;
        }

        GridPlacement gp = placements.get(placementIdx);
        int alreadyInSlot = menu.getSlot(gp.menuSlot()).getItem().is(gp.item())
                ? menu.getSlot(gp.menuSlot()).getItem().getCount()
                : 0;
        if (alreadyInSlot >= currentWave) {
            placementIdx++;
            placedForSlot = 0;
            return;
        }

        int needMore = currentWave - alreadyInSlot;
        ItemStack carried = menu.getCarried();
        if (!carried.isEmpty() && !carried.is(gp.item())) {
            int empty = findEmptyInvMenuSlot(menu);
            if (empty >= 0) {
                mc.gameMode.handleContainerInput(menu.containerId, empty, 0, ContainerInput.PICKUP, mc.player);
                cooldown = clickDelayTicks;
                return;
            }
            transition(State.FAILED);
            return;
        }

        if (carried.isEmpty()) {
            int srcSlot = findInvMenuSlotForItem(menu, gp.item());
            if (srcSlot < 0) {
                transition(State.FAILED);
                return;
            }
            mc.gameMode.handleContainerInput(menu.containerId, srcSlot, 0, ContainerInput.PICKUP, mc.player);
            cooldown = clickDelayTicks;
            return;
        }

        if (carried.getCount() <= needMore) {
            mc.gameMode.handleContainerInput(menu.containerId, gp.menuSlot(), 0, ContainerInput.PICKUP, mc.player);
        } else {
            mc.gameMode.handleContainerInput(menu.containerId, gp.menuSlot(), 1, ContainerInput.PICKUP, mc.player);
        }
        placedForSlot++;
        cooldown = clickDelayTicks;
        if (stateTicks > 300) {
            transition(State.FAILED);
        }
    }

    private void tickWaitResult() {
        AbstractContainerMenu menu = activeCraftMenu();
        if (menu == null) {
            transition(State.FAILED);
            return;
        }
        ItemStack out = menu.getSlot(0).getItem();
        if (!out.isEmpty()) {
            resultCountBefore = BotInventoryHelper.countItemById(mc.player, recipe.outputItemId());
            mc.gameMode.handleContainerInput(menu.containerId, 0, 0, ContainerInput.QUICK_MOVE, mc.player);
            cooldown = clickDelayTicks;
            transition(State.TAKE_RESULT);
            return;
        }
        if (stateTicks > 30) {
            transition(State.FAILED);
        }
    }

    private void tickTakeResult() {
        if (stateTicks < 2) return;
        int nowCount = BotInventoryHelper.countItemById(mc.player, recipe.outputItemId());
        int gained = Math.max(0, nowCount - resultCountBefore);
        int craftedBatches = gained > 0
                ? Math.max(1, gained / Math.max(1, recipe.outputCount()))
                : currentWave;
        remainingBatches = Math.max(0, remainingBatches - craftedBatches);
        transition(remainingBatches > 0 ? State.CLEAR_GRID : State.CLEANUP);
    }

    private void tickCleanup() {
        AbstractContainerMenu menu = activeCraftMenu();
        if (menu != null) {
            if (!menu.getCarried().isEmpty()) {
                int empty = findEmptyInvMenuSlot(menu);
                if (empty >= 0) {
                    mc.gameMode.handleContainerInput(menu.containerId, empty, 0, ContainerInput.PICKUP, mc.player);
                    cooldown = clickDelayTicks;
                    return;
                }
            }
            int gridEnd = requiresTable ? 9 : 4;
            for (int s = 1; s <= gridEnd; s++) {
                if (!menu.getSlot(s).getItem().isEmpty()) {
                    mc.gameMode.handleContainerInput(menu.containerId, s, 0, ContainerInput.QUICK_MOVE, mc.player);
                    cooldown = clickDelayTicks;
                    return;
                }
            }
        }
        if (mc.player.containerMenu != mc.player.inventoryMenu) {
            mc.player.closeContainer();
        }
        transition(State.DONE);
    }

    private AbstractContainerMenu activeCraftMenu() {
        LocalPlayer p = mc.player;
        if (p == null) return null;
        if (requiresTable) {
            return p.containerMenu instanceof CraftingMenu cm ? cm : null;
        }
        return p.containerMenu == p.inventoryMenu ? p.inventoryMenu : null;
    }

    private int findInvMenuSlotForItem(AbstractContainerMenu menu, Item item) {
        int start = requiresTable ? 10 : 9;
        int end = menu.slots.size();
        int best = -1;
        int bestCount = 0;
        for (int s = start; s < end; s++) {
            ItemStack st = menu.getSlot(s).getItem();
            if (!st.isEmpty() && st.is(item) && st.getCount() > bestCount) {
                bestCount = st.getCount();
                best = s;
            }
        }
        return best;
    }

    private int findEmptyInvMenuSlot(AbstractContainerMenu menu) {
        int start = requiresTable ? 10 : 9;
        int end = menu.slots.size();
        for (int s = start; s < end; s++) {
            if (menu.getSlot(s).getItem().isEmpty()) {
                return s;
            }
        }
        return -1;
    }

    private void transition(State next) {
        this.state = next;
        this.stateTicks = 0;
    }
}
