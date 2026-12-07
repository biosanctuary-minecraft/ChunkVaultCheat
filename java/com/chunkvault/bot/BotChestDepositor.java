package com.chunkvault.bot;

import com.chunkvault.autopilot.BaritoneBridge;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * Walks through base chests and deposits matching items using vanilla container packets.
 */
public final class BotChestDepositor {
    public enum State {
        IDLE,
        WALKING_TO_CHEST,
        OPENING_CHEST,
        WAITING_OPEN,
        TRANSFERRING,
        CLOSING,
        DONE,
        ALL_FULL,
        FAILED
    }

    private final Minecraft mc;
    private final List<BlockPos> chests = new ArrayList<>();
    private Predicate<ItemStack> filter = s -> false;
    private int clickDelayTicks = 2;

    private State state = State.IDLE;
    private boolean mainInvOnly;
    private int chestIndex;
    private int stateTicks;
    private int transferCooldown;
    private int lastMovedSlot = -1;
    private int lastMovedCount = -1;
    private int depositedTotal;
    private boolean pathIssued;
    private int pathAttempts;
    private int noMoveTicks;
    private BlockPos lastWalkPos;
    private int openAttempts;
    private final List<BlockPos> failedChests = new ArrayList<>();

    public BotChestDepositor(Minecraft mc) {
        this.mc = mc;
    }

    public void start(List<BlockPos> chestPositions, Predicate<ItemStack> itemFilter, int clickDelayTicks) {
        start(chestPositions, itemFilter, clickDelayTicks, false);
    }

    public void start(List<BlockPos> chestPositions, Predicate<ItemStack> itemFilter, int clickDelayTicks, boolean mainInvOnly) {
        reset();
        if (chestPositions == null || chestPositions.isEmpty()) {
            state = State.FAILED;
            return;
        }
        this.chests.addAll(chestPositions);
        this.filter = itemFilter != null ? itemFilter : s -> false;
        this.clickDelayTicks = Math.max(1, clickDelayTicks);
        this.mainInvOnly = mainInvOnly;
        this.chestIndex = 0;
        this.depositedTotal = 0;
        this.state = State.WALKING_TO_CHEST;
    }

    public void reset() {
        if (mc.player != null && mc.player.containerMenu != mc.player.inventoryMenu) {
            mc.player.closeContainer();
        }
        chests.clear();
        state = State.IDLE;
        mainInvOnly = false;
        chestIndex = 0;
        stateTicks = 0;
        transferCooldown = 0;
        lastMovedSlot = -1;
        lastMovedCount = -1;
        depositedTotal = 0;
        pathIssued = false;
        pathAttempts = 0;
        noMoveTicks = 0;
        lastWalkPos = null;
        openAttempts = 0;
        failedChests.clear();
    }

    public List<BlockPos> getFailedChests() {
        return List.copyOf(failedChests);
    }

    private boolean isValidLoadedContainer(BlockPos pos) {
        return BotInventoryHelper.isValidLoadedContainer(mc.level, pos);
    }

    public int getDepositedTotal() {
        return depositedTotal;
    }

    public boolean isFinished() {
        return state == State.DONE || state == State.ALL_FULL || state == State.FAILED;
    }

    public State tick() {
        if (mc.player == null || mc.level == null || mc.gameMode == null) {
            state = State.FAILED;
            return state;
        }
        if (state == State.IDLE || isFinished()) return state;

        if (!hasMatchingItemsInPlayerInv()) {
            if (mc.player.containerMenu != mc.player.inventoryMenu) mc.player.closeContainer();
            BaritoneBridge.stop();
            state = State.DONE;
            return state;
        }

        if (chestIndex >= chests.size()) {
            if (mc.player.containerMenu != mc.player.inventoryMenu) mc.player.closeContainer();
            BaritoneBridge.stop();
            state = State.ALL_FULL;
            return state;
        }

        BlockPos targetChest = chests.get(chestIndex);
        stateTicks++;

        switch (state) {
            case WALKING_TO_CHEST -> tickWalking(targetChest);
            case OPENING_CHEST -> tickOpening(targetChest);
            case WAITING_OPEN -> tickWaitingOpen();
            case TRANSFERRING -> tickTransferring();
            case CLOSING -> tickClosing();
            default -> {}
        }
        return state;
    }

    private void tickWalking(BlockPos targetChest) {
        if (mc.player.distanceToSqr(Vec3.atCenterOf(targetChest)) <= 14.0) {
            BaritoneBridge.stop();
            state = State.OPENING_CHEST;
            stateTicks = 0;
            openAttempts = 0;
            return;
        }
        if (stateTicks == 1) {
            if (Math.hypot(mc.player.getX() - targetChest.getX(), mc.player.getZ() - targetChest.getZ()) > 160.0
                    || !isValidLoadedContainer(targetChest)) {
                failedChests.add(targetChest);
                advanceToNextChest();
                return;
            }
        }
        BlockPos curPos = mc.player.blockPosition();
        if (lastWalkPos == null) {
            lastWalkPos = curPos;
        } else if (curPos.distSqr(lastWalkPos) >= 2.25) {
            lastWalkPos = curPos;
            noMoveTicks = 0;
            pathAttempts = 0;
        } else {
            noMoveTicks++;
        }

        if (!pathIssued) {
            BaritoneBridge.gotoNear(targetChest, 2);
            pathIssued = true;
            pathAttempts++;
        } else if (!BaritoneBridge.isBusy()) {
            if (pathAttempts >= 2 || noMoveTicks >= 20) {
                BaritoneBridge.stop();
                failedChests.add(targetChest);
                advanceToNextChest();
                return;
            }
            if (stateTicks % 10 == 0) {
                BaritoneBridge.gotoNear(targetChest, 2);
                pathAttempts++;
            }
        }
        if (noMoveTicks > 140 || stateTicks > 600) {
            BaritoneBridge.stop();
            failedChests.add(targetChest);
            advanceToNextChest();
        }
    }

    private void tickOpening(BlockPos targetChest) {
        if (mc.player.containerMenu != mc.player.inventoryMenu) {
            state = State.TRANSFERRING;
            stateTicks = 0;
            transferCooldown = 0;
            lastMovedSlot = -1;
            lastMovedCount = -1;
            return;
        }
        if (!mc.level.isLoaded(targetChest) || mc.player.distanceToSqr(Vec3.atCenterOf(targetChest)) > 25.0) {
            state = State.WALKING_TO_CHEST;
            stateTicks = 0;
            return;
        }
        Vec3 center = Vec3.atCenterOf(targetChest);
        BotInventoryHelper.lookAt(mc.player, center);
        mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND,
                new BlockHitResult(center, Direction.UP, targetChest, false));
        state = State.WAITING_OPEN;
        stateTicks = 0;
    }

    private void tickWaitingOpen() {
        if (mc.player.containerMenu != mc.player.inventoryMenu) {
            state = State.TRANSFERRING;
            stateTicks = 0;
            transferCooldown = 0;
            lastMovedSlot = -1;
            lastMovedCount = -1;
            return;
        }
        if (stateTicks > 25) {
            if (openAttempts >= 2) {
                if (chestIndex < chests.size()) failedChests.add(chests.get(chestIndex));
                advanceToNextChest();
            } else {
                openAttempts++;
                state = State.OPENING_CHEST;
                stateTicks = 0;
            }
        }
    }

    private void tickTransferring() {
        AbstractContainerMenu menu = mc.player.containerMenu;
        if (menu == mc.player.inventoryMenu) {
            state = State.OPENING_CHEST;
            stateTicks = 0;
            return;
        }
        if (transferCooldown > 0) {
            transferCooldown--;
            return;
        }

        if (lastMovedSlot >= 0 && lastMovedSlot < menu.slots.size()) {
            int nowCount = menu.slots.get(lastMovedSlot).getItem().getCount();
            if (nowCount >= lastMovedCount && lastMovedCount > 0) {
                lastMovedSlot = -1;
                lastMovedCount = -1;
                mc.player.closeContainer();
                state = State.CLOSING;
                stateTicks = 0;
                return;
            }
            depositedTotal += Math.max(0, lastMovedCount - nowCount);
            lastMovedSlot = -1;
            lastMovedCount = -1;
        }

        int playerStart = Math.max(0, menu.slots.size() - 36);
        int playerEnd = mainInvOnly ? Math.min(menu.slots.size(), playerStart + 27) : menu.slots.size();
        int slotToMove = -1;
        for (int i = playerStart; i < playerEnd; i++) {
            ItemStack s = menu.slots.get(i).getItem();
            if (!s.isEmpty() && filter.test(s)) {
                slotToMove = i;
                break;
            }
        }

        if (slotToMove == -1) {
            mc.player.closeContainer();
            state = State.DONE;
            return;
        }

        lastMovedSlot = slotToMove;
        lastMovedCount = menu.slots.get(slotToMove).getItem().getCount();
        mc.gameMode.handleContainerInput(menu.containerId, slotToMove, 0, ContainerInput.QUICK_MOVE, mc.player);
        transferCooldown = clickDelayTicks;
    }

    private void tickClosing() {
        if (mc.player.containerMenu == mc.player.inventoryMenu || stateTicks > 10) {
            advanceToNextChest();
        } else {
            mc.player.closeContainer();
        }
    }

    private void advanceToNextChest() {
        chestIndex++;
        stateTicks = 0;
        lastMovedSlot = -1;
        lastMovedCount = -1;
        pathIssued = false;
        pathAttempts = 0;
        noMoveTicks = 0;
        lastWalkPos = null;
        openAttempts = 0;
        if (chestIndex >= chests.size()) {
            if (depositedTotal == 0 && failedChests.size() >= chests.size()) {
                state = State.FAILED;
            } else {
                state = hasMatchingItemsInPlayerInv() ? State.ALL_FULL : State.DONE;
            }
        } else {
            state = State.WALKING_TO_CHEST;
        }
    }

    private boolean hasMatchingItemsInPlayerInv() {
        var inv = mc.player.getInventory();
        int startIdx = mainInvOnly ? 9 : 0;
        for (int i = startIdx; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && filter.test(s)) return true;
        }
        return false;
    }
}
