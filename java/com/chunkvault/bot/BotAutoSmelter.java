package com.chunkvault.bot;

import com.chunkvault.autopilot.BaritoneBridge;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.AbstractFurnaceMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Multiplayer-safe multi-tick furnace smelting helper: walks to a base {@code Furnace},
 * loads raw input + fuel (coal/charcoal), collects finished output, and handles >64 batches cleanly.
 */
public final class BotAutoSmelter {
    public enum State {
        IDLE,
        WALK_TO_FURNACE,
        OPEN_FURNACE,
        WAIT_OPEN,
        LOAD_INPUT,
        LOAD_FUEL,
        WAIT_SMELT,
        CLOSE,
        DONE,
        FAILED
    }

    private final Minecraft mc;
    private State state = State.IDLE;
    private BlockPos furnacePos;
    private String inputItemId;
    private String outputItemId;
    private String fuelItemId;
    private Item inputItem;
    private Item fuelItem;
    private int targetCount;
    private int fuelTargetCount;
    private int initialOutputCount;
    private int clickDelayTicks = 2;
    private int cooldown;
    private int stateTicks;
    private int openAttempts;
    private int idleSmeltTicks;
    private boolean pathIssued;

    public BotAutoSmelter(Minecraft mc) {
        this.mc = mc;
    }

    public void reset() {
        if (mc.player != null && mc.player.containerMenu != mc.player.inventoryMenu) {
            mc.player.closeContainer();
        }
        BotDirectWalker.stop();
        BaritoneBridge.stop();
        state = State.IDLE;
        furnacePos = null;
        inputItemId = null;
        outputItemId = null;
        fuelItemId = null;
        inputItem = null;
        fuelItem = null;
        targetCount = 0;
        fuelTargetCount = 0;
        initialOutputCount = 0;
        cooldown = 0;
        stateTicks = 0;
        openAttempts = 0;
        idleSmeltTicks = 0;
        pathIssued = false;
    }

    public boolean isFinished() {
        return state == State.DONE || state == State.FAILED;
    }

    public State state() {
        return state;
    }

    public int producedCount() {
        if (mc.player == null || outputItemId == null) return 0;
        return Math.max(0, BotInventoryHelper.countItemById(mc.player, outputItemId) - initialOutputCount);
    }

    public void start(
            String inputItemId,
            String outputItemId,
            int targetCount,
            String fuelItemId,
            int fuelCount,
            BlockPos furnacePos,
            int clickDelayTicks
    ) {
        reset();
        if (mc.player == null || furnacePos == null || inputItemId == null || outputItemId == null || targetCount <= 0) {
            state = State.FAILED;
            return;
        }
        this.inputItem = BotInventoryHelper.itemById(inputItemId);
        this.fuelItem = BotInventoryHelper.itemById(fuelItemId != null ? fuelItemId : "minecraft:coal");
        if (this.inputItem == null || this.fuelItem == null) {
            state = State.FAILED;
            return;
        }
        this.inputItemId = inputItemId;
        this.outputItemId = outputItemId;
        this.fuelItemId = fuelItemId != null ? fuelItemId : "minecraft:coal";
        this.targetCount = targetCount;
        this.fuelTargetCount = Math.max(1, fuelCount);
        this.furnacePos = furnacePos.immutable();
        this.clickDelayTicks = Math.max(1, clickDelayTicks);
        this.initialOutputCount = BotInventoryHelper.countItemById(mc.player, outputItemId);
        transition(State.WALK_TO_FURNACE);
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
            case WALK_TO_FURNACE -> tickWalkToFurnace();
            case OPEN_FURNACE -> tickOpenFurnace();
            case WAIT_OPEN -> tickWaitOpen();
            case LOAD_INPUT -> tickLoadInput();
            case LOAD_FUEL -> tickLoadFuel();
            case WAIT_SMELT -> tickWaitSmelt();
            case CLOSE -> tickClose();
            default -> {}
        }
        return state;
    }

    private void tickWalkToFurnace() {
        if (mc.player.containerMenu instanceof AbstractFurnaceMenu) {
            BotDirectWalker.stop();
            BaritoneBridge.stop();
            transition(State.LOAD_INPUT);
            return;
        }
        if (mc.player.distanceToSqr(Vec3.atCenterOf(furnacePos)) <= 12.0) {
            BotDirectWalker.stop();
            BaritoneBridge.stop();
            transition(State.OPEN_FURNACE);
            return;
        }
        double distXZ = Math.hypot(furnacePos.getX() + 0.5 - mc.player.getX(), furnacePos.getZ() + 0.5 - mc.player.getZ());
        if (distXZ <= TravelService.DIRECT_WALK_MAX_DIST && stateTicks < 100) {
            if (BotDirectWalker.walkToward(mc.player, mc.level, Vec3.atCenterOf(furnacePos), 2.5)
                    == BotDirectWalker.WalkResult.STUCK) {
                BotDirectWalker.stop();
                BaritoneBridge.gotoNear(furnacePos, 2);
                pathIssued = true;
            }
        } else {
            BotDirectWalker.stop();
            if (!pathIssued || !BaritoneBridge.isBusy()) {
                BaritoneBridge.gotoNear(furnacePos, 2);
                pathIssued = true;
            }
        }
        if (stateTicks > 600) {
            BotDirectWalker.stop();
            BaritoneBridge.stop();
            transition(State.FAILED);
        }
    }

    private void tickOpenFurnace() {
        if (mc.player.containerMenu instanceof AbstractFurnaceMenu) {
            transition(State.LOAD_INPUT);
            return;
        }
        if (mc.player.containerMenu != mc.player.inventoryMenu) {
            mc.player.closeContainer();
            cooldown = clickDelayTicks;
            return;
        }
        Vec3 hitVec = Vec3.atCenterOf(furnacePos);
        BotInventoryHelper.lookAt(mc.player, hitVec);
        mc.gameMode.useItemOn(
                mc.player,
                InteractionHand.MAIN_HAND,
                new BlockHitResult(hitVec, Direction.UP, furnacePos, false)
        );
        openAttempts++;
        transition(State.WAIT_OPEN);
    }

    private void tickWaitOpen() {
        if (mc.player.containerMenu instanceof AbstractFurnaceMenu) {
            transition(State.LOAD_INPUT);
            return;
        }
        if (stateTicks > 30) {
            if (openAttempts < 4) {
                transition(State.OPEN_FURNACE);
            } else {
                transition(State.FAILED);
            }
        }
    }

    private void tickLoadInput() {
        if (!(mc.player.containerMenu instanceof AbstractFurnaceMenu menu)) {
            transition(State.OPEN_FURNACE);
            return;
        }
        ItemStack inSlot = menu.getSlot(AbstractFurnaceMenu.INGREDIENT_SLOT).getItem();
        int desiredInFurnace = Math.min(64, Math.max(0, targetCount - producedCount()));
        if (!inSlot.isEmpty() && !inSlot.is(inputItem)) {
            mc.gameMode.handleContainerInput(menu.containerId, AbstractFurnaceMenu.INGREDIENT_SLOT, 0,
                    ContainerInput.QUICK_MOVE, mc.player);
            cooldown = clickDelayTicks;
            return;
        }
        if (inSlot.getCount() >= desiredInFurnace) {
            returnCarried(menu);
            transition(State.LOAD_FUEL);
            return;
        }

        int need = desiredInFurnace - inSlot.getCount();
        ItemStack carried = menu.getCarried();
        if (!carried.isEmpty() && !carried.is(inputItem)) {
            returnCarried(menu);
            return;
        }
        if (carried.isEmpty()) {
            int src = findFurnaceInvSlot(menu, inputItem);
            if (src < 0) {
                if (inSlot.isEmpty() && !menu.isLit() && menu.getSlot(AbstractFurnaceMenu.RESULT_SLOT).getItem().isEmpty()) {
                    transition(producedCount() >= targetCount ? State.CLOSE : State.FAILED);
                } else {
                    transition(State.LOAD_FUEL);
                }
                return;
            }
            mc.gameMode.handleContainerInput(menu.containerId, src, 0, ContainerInput.PICKUP, mc.player);
            cooldown = clickDelayTicks;
            return;
        }
        if (carried.getCount() <= need) {
            mc.gameMode.handleContainerInput(menu.containerId, AbstractFurnaceMenu.INGREDIENT_SLOT, 0,
                    ContainerInput.PICKUP, mc.player);
        } else {
            mc.gameMode.handleContainerInput(menu.containerId, AbstractFurnaceMenu.INGREDIENT_SLOT, 1,
                    ContainerInput.PICKUP, mc.player);
        }
        cooldown = clickDelayTicks;
        if (stateTicks > 200) {
            returnCarried(menu);
            transition(State.LOAD_FUEL);
        }
    }

    private void tickLoadFuel() {
        if (!(mc.player.containerMenu instanceof AbstractFurnaceMenu menu)) {
            transition(State.OPEN_FURNACE);
            return;
        }
        ItemStack fuelSlot = menu.getSlot(AbstractFurnaceMenu.FUEL_SLOT).getItem();
        if (!fuelSlot.isEmpty() && !fuelSlot.is(fuelItem)) {
            mc.gameMode.handleContainerInput(menu.containerId, AbstractFurnaceMenu.FUEL_SLOT, 0,
                    ContainerInput.QUICK_MOVE, mc.player);
            cooldown = clickDelayTicks;
            return;
        }
        int remainingToSmelt = Math.max(0, targetCount - producedCount());
        int neededFuelTotal = Math.max(1, (remainingToSmelt + 7) / 8);
        int wantInSlot = Math.min(fuelTargetCount, neededFuelTotal);
        if (fuelSlot.getCount() >= wantInSlot || (menu.isLit() && remainingToSmelt <= 8)) {
            returnCarried(menu);
            idleSmeltTicks = 0;
            transition(State.WAIT_SMELT);
            return;
        }

        int need = wantInSlot - fuelSlot.getCount();
        ItemStack carried = menu.getCarried();
        if (!carried.isEmpty() && !carried.is(fuelItem)) {
            returnCarried(menu);
            return;
        }
        if (carried.isEmpty()) {
            int src = findFurnaceInvSlot(menu, fuelItem);
            if (src < 0) {
                transition(State.WAIT_SMELT);
                return;
            }
            mc.gameMode.handleContainerInput(menu.containerId, src, 0, ContainerInput.PICKUP, mc.player);
            cooldown = clickDelayTicks;
            return;
        }
        if (carried.getCount() <= need) {
            mc.gameMode.handleContainerInput(menu.containerId, AbstractFurnaceMenu.FUEL_SLOT, 0,
                    ContainerInput.PICKUP, mc.player);
        } else {
            mc.gameMode.handleContainerInput(menu.containerId, AbstractFurnaceMenu.FUEL_SLOT, 1,
                    ContainerInput.PICKUP, mc.player);
        }
        cooldown = clickDelayTicks;
    }

    private void tickWaitSmelt() {
        if (!(mc.player.containerMenu instanceof AbstractFurnaceMenu menu)) {
            if (producedCount() >= targetCount) {
                transition(State.DONE);
            } else {
                transition(State.OPEN_FURNACE);
            }
            return;
        }
        returnCarried(menu);
        ItemStack result = menu.getSlot(AbstractFurnaceMenu.RESULT_SLOT).getItem();
        if (!result.isEmpty()) {
            mc.gameMode.handleContainerInput(menu.containerId, AbstractFurnaceMenu.RESULT_SLOT, 0,
                    ContainerInput.QUICK_MOVE, mc.player);
            cooldown = clickDelayTicks;
            idleSmeltTicks = 0;
            return;
        }

        if (producedCount() >= targetCount) {
            transition(State.CLOSE);
            return;
        }

        ItemStack inSlot = menu.getSlot(AbstractFurnaceMenu.INGREDIENT_SLOT).getItem();
        if (inSlot.isEmpty() && !menu.isLit() && BotInventoryHelper.countItemById(mc.player, inputItemId) > 0) {
            transition(State.LOAD_INPUT);
            return;
        }
        if (inSlot.isEmpty() && !menu.isLit()) {
            idleSmeltTicks++;
            if (idleSmeltTicks > 40) {
                transition(State.CLOSE);
            }
            return;
        }
        if (!menu.isLit() && menu.getSlot(AbstractFurnaceMenu.FUEL_SLOT).getItem().isEmpty()
                && BotInventoryHelper.countItemById(mc.player, fuelItemId) > 0) {
            transition(State.LOAD_FUEL);
            return;
        }
        if (stateTicks > 24000) {
            transition(State.CLOSE);
        }
    }

    private void tickClose() {
        if (mc.player.containerMenu != mc.player.inventoryMenu) {
            mc.player.closeContainer();
        }
        transition(producedCount() > 0 ? State.DONE : State.FAILED);
    }

    private void returnCarried(AbstractFurnaceMenu menu) {
        if (menu.getCarried().isEmpty()) return;
        for (int s = 3; s < menu.slots.size(); s++) {
            if (menu.getSlot(s).getItem().isEmpty()) {
                mc.gameMode.handleContainerInput(menu.containerId, s, 0, ContainerInput.PICKUP, mc.player);
                cooldown = clickDelayTicks;
                return;
            }
        }
    }

    private static int findFurnaceInvSlot(AbstractFurnaceMenu menu, Item item) {
        for (int s = 3; s < menu.slots.size(); s++) {
            ItemStack st = menu.getSlot(s).getItem();
            if (!st.isEmpty() && st.is(item)) {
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
