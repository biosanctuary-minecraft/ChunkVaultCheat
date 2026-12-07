package com.chunkvault.bot;

import com.chunkvault.autopilot.BaritoneBridge;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.SmithingMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Multiplayer-safe multi-tick Smithing Table helper ({@link SmithingMenu})
 * for upgrading diamond gear with Netherite Ingots + Upgrade Smithing Templates.
 */
public final class BotAutoSmither {
    public enum State {
        IDLE,
        WALK_TO_TABLE,
        OPEN_TABLE,
        WAIT_OPEN,
        CLEAR_INPUTS,
        PLACE_TEMPLATE,
        PLACE_BASE,
        PLACE_ADDITION,
        WAIT_RESULT,
        TAKE_RESULT,
        CLOSE,
        DONE,
        FAILED
    }

    private final Minecraft mc;
    private State state = State.IDLE;
    private BlockPos tablePos;
    private Item templateItem;
    private Item baseItem;
    private Item additionItem;
    private String outputItemId;
    private int remainingCount;
    private int resultCountBefore;
    private int clickDelayTicks = 2;
    private int cooldown;
    private int stateTicks;
    private int openAttempts;
    private boolean pathIssued;

    public BotAutoSmither(Minecraft mc) {
        this.mc = mc;
    }

    public void reset() {
        if (mc.player != null && mc.player.containerMenu != mc.player.inventoryMenu) {
            mc.player.closeContainer();
        }
        BotDirectWalker.stop();
        BaritoneBridge.stop();
        state = State.IDLE;
        tablePos = null;
        templateItem = null;
        baseItem = null;
        additionItem = null;
        outputItemId = null;
        remainingCount = 0;
        resultCountBefore = 0;
        cooldown = 0;
        stateTicks = 0;
        openAttempts = 0;
        pathIssued = false;
    }

    public boolean isFinished() {
        return state == State.DONE || state == State.FAILED;
    }

    public State state() {
        return state;
    }

    public void start(
            String templateItemId,
            String baseItemId,
            String additionItemId,
            String outputItemId,
            int count,
            BlockPos tablePos,
            int clickDelayTicks
    ) {
        reset();
        if (mc.player == null || tablePos == null || count <= 0) {
            state = State.FAILED;
            return;
        }
        this.templateItem = BotInventoryHelper.itemById(templateItemId);
        this.baseItem = BotInventoryHelper.itemById(baseItemId);
        this.additionItem = BotInventoryHelper.itemById(additionItemId);
        this.outputItemId = outputItemId;
        if (this.templateItem == null || this.baseItem == null || this.additionItem == null || this.outputItemId == null) {
            state = State.FAILED;
            return;
        }
        this.remainingCount = count;
        this.tablePos = tablePos.immutable();
        this.clickDelayTicks = Math.max(1, clickDelayTicks);
        transition(State.WALK_TO_TABLE);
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
            case CLEAR_INPUTS -> tickClearInputs();
            case PLACE_TEMPLATE -> tickPlaceSingle(SmithingMenu.TEMPLATE_SLOT, templateItem, State.PLACE_BASE);
            case PLACE_BASE -> tickPlaceSingle(SmithingMenu.BASE_SLOT, baseItem, State.PLACE_ADDITION);
            case PLACE_ADDITION -> tickPlaceSingle(SmithingMenu.ADDITIONAL_SLOT, additionItem, State.WAIT_RESULT);
            case WAIT_RESULT -> tickWaitResult();
            case TAKE_RESULT -> tickTakeResult();
            case CLOSE -> tickClose();
            default -> {}
        }
        return state;
    }

    private void tickWalkToTable() {
        if (mc.player.containerMenu instanceof SmithingMenu) {
            BotDirectWalker.stop();
            BaritoneBridge.stop();
            transition(State.CLEAR_INPUTS);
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
        if (mc.player.containerMenu instanceof SmithingMenu) {
            transition(State.CLEAR_INPUTS);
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
        if (mc.player.containerMenu instanceof SmithingMenu) {
            transition(State.CLEAR_INPUTS);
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

    private void tickClearInputs() {
        if (!(mc.player.containerMenu instanceof SmithingMenu menu)) {
            transition(State.OPEN_TABLE);
            return;
        }
        if (!returnCarried(menu)) {
            transition(State.FAILED);
            return;
        }
        if (!menu.getCarried().isEmpty()) return;

        for (int s = 0; s <= SmithingMenu.ADDITIONAL_SLOT; s++) {
            if (!menu.getSlot(s).getItem().isEmpty()) {
                mc.gameMode.handleContainerInput(menu.containerId, s, 0, ContainerInput.QUICK_MOVE, mc.player);
                cooldown = clickDelayTicks;
                return;
            }
        }
        transition(remainingCount > 0 ? State.PLACE_TEMPLATE : State.CLOSE);
    }

    private void tickPlaceSingle(int targetSlot, Item item, State nextState) {
        if (!(mc.player.containerMenu instanceof SmithingMenu menu)) {
            transition(State.FAILED);
            return;
        }
        ItemStack inSlot = menu.getSlot(targetSlot).getItem();
        if (!inSlot.isEmpty() && inSlot.is(item)) {
            if (returnCarried(menu) && menu.getCarried().isEmpty()) {
                transition(nextState);
            }
            return;
        }
        if (!inSlot.isEmpty()) {
            mc.gameMode.handleContainerInput(menu.containerId, targetSlot, 0, ContainerInput.QUICK_MOVE, mc.player);
            cooldown = clickDelayTicks;
            return;
        }

        ItemStack carried = menu.getCarried();
        if (!carried.isEmpty() && !carried.is(item)) {
            returnCarried(menu);
            return;
        }
        if (carried.isEmpty()) {
            int src = findSmithingInvSlot(menu, item);
            if (src < 0) {
                transition(State.FAILED);
                return;
            }
            mc.gameMode.handleContainerInput(menu.containerId, src, 0, ContainerInput.PICKUP, mc.player);
            cooldown = clickDelayTicks;
            return;
        }

        int button = carried.getCount() == 1 ? 0 : 1;
        mc.gameMode.handleContainerInput(menu.containerId, targetSlot, button, ContainerInput.PICKUP, mc.player);
        cooldown = clickDelayTicks;
    }

    private void tickWaitResult() {
        if (!(mc.player.containerMenu instanceof SmithingMenu menu)) {
            transition(State.FAILED);
            return;
        }
        if (!returnCarried(menu)) {
            transition(State.FAILED);
            return;
        }
        if (!menu.getCarried().isEmpty()) return;

        ItemStack out = menu.getSlot(SmithingMenu.RESULT_SLOT).getItem();
        if (!out.isEmpty()) {
            resultCountBefore = BotInventoryHelper.countItemById(mc.player, outputItemId);
            mc.gameMode.handleContainerInput(menu.containerId, SmithingMenu.RESULT_SLOT, 0,
                    ContainerInput.QUICK_MOVE, mc.player);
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
        int nowCount = BotInventoryHelper.countItemById(mc.player, outputItemId);
        int gained = Math.max(0, nowCount - resultCountBefore);
        remainingCount = Math.max(0, remainingCount - Math.max(1, gained));
        transition(remainingCount > 0 ? State.CLEAR_INPUTS : State.CLOSE);
    }

    private void tickClose() {
        if (mc.player.containerMenu instanceof SmithingMenu menu) {
            returnCarried(menu);
            for (int s = 0; s <= SmithingMenu.ADDITIONAL_SLOT; s++) {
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

    private boolean returnCarried(SmithingMenu menu) {
        if (menu.getCarried().isEmpty()) return true;
        for (int s = 4; s < menu.slots.size(); s++) {
            if (menu.getSlot(s).getItem().isEmpty()) {
                mc.gameMode.handleContainerInput(menu.containerId, s, 0, ContainerInput.PICKUP, mc.player);
                cooldown = clickDelayTicks;
                return true;
            }
        }
        return false;
    }

    private static int findSmithingInvSlot(SmithingMenu menu, Item item) {
        for (int s = 4; s < menu.slots.size(); s++) {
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
