package com.chunkvault.bot;

import com.chunkvault.autopilot.BaritoneBridge;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * Walks to candidate storage chests and pulls matching items (e.g. Elytra, rockets).
 */
public final class BotStorageFetcher {
    public enum State {
        IDLE,
        WALKING_TO_CHEST,
        OPENING_CHEST,
        WAITING_OPEN,
        TAKING,
        CLOSING,
        DONE,
        NOT_FOUND,
        FAILED
    }

    private final Minecraft mc;
    private final List<BlockPos> chests = new ArrayList<>();
    private Predicate<ItemStack> matcher = s -> false;
    private int desiredCount = 1;
    private int clickDelayTicks = 2;

    private State state = State.IDLE;
    private int chestIndex;
    private int stateTicks;
    private int transferCooldown;
    private int initialCount;
    private int prevClickCount = -1;
    private int stalledClicks;
    private boolean pathIssued;
    private int pathAttempts;
    private int noMoveTicks;
    private BlockPos lastWalkPos;
    private int openAttempts;
    private final List<BlockPos> failedChests = new ArrayList<>();

    public BotStorageFetcher(Minecraft mc) {
        this.mc = mc;
    }

    public void start(List<BlockPos> candidateChests, Predicate<ItemStack> itemMatcher, int desiredCount, int clickDelayTicks) {
        reset();
        if (mc.player == null || candidateChests == null || candidateChests.isEmpty()) {
            state = State.NOT_FOUND;
            return;
        }
        this.chests.addAll(candidateChests);
        this.matcher = itemMatcher != null ? itemMatcher : s -> false;
        this.desiredCount = Math.max(1, desiredCount);
        this.clickDelayTicks = Math.max(1, clickDelayTicks);
        this.initialCount = countMatchingInPlayer();
        this.chestIndex = 0;
        this.state = State.WALKING_TO_CHEST;
    }

    public void reset() {
        if (mc.player != null && mc.player.containerMenu != mc.player.inventoryMenu) {
            mc.player.closeContainer();
        }
        chests.clear();
        state = State.IDLE;
        chestIndex = 0;
        stateTicks = 0;
        transferCooldown = 0;
        initialCount = 0;
        prevClickCount = -1;
        stalledClicks = 0;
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

    public int getTakenCount() {
        if (mc.player == null) return 0;
        return Math.max(0, countMatchingInPlayer() - initialCount);
    }

    public boolean isFinished() {
        return state == State.DONE || state == State.NOT_FOUND || state == State.FAILED;
    }

    public State tick() {
        if (mc.player == null || mc.level == null || mc.gameMode == null) {
            state = State.FAILED;
            return state;
        }
        if (state == State.IDLE || isFinished()) return state;

        if (getTakenCount() >= desiredCount) {
            if (mc.player.containerMenu != mc.player.inventoryMenu) mc.player.closeContainer();
            BaritoneBridge.stop();
            state = State.DONE;
            return state;
        }

        if (chestIndex >= chests.size()) {
            if (mc.player.containerMenu != mc.player.inventoryMenu) mc.player.closeContainer();
            BaritoneBridge.stop();
            state = getTakenCount() > 0 ? State.DONE : State.NOT_FOUND;
            return state;
        }

        BlockPos targetChest = chests.get(chestIndex);
        stateTicks++;

        switch (state) {
            case WALKING_TO_CHEST -> tickWalking(targetChest);
            case OPENING_CHEST -> tickOpening(targetChest);
            case WAITING_OPEN -> tickWaitingOpen();
            case TAKING -> tickTaking();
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
            state = State.TAKING;
            stateTicks = 0;
            transferCooldown = 0;
            prevClickCount = -1;
            stalledClicks = 0;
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
            state = State.TAKING;
            stateTicks = 0;
            transferCooldown = 0;
            prevClickCount = -1;
            stalledClicks = 0;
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

    private void tickTaking() {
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

        int currentCount = countMatchingInPlayer();
        if (prevClickCount >= 0) {
            if (currentCount <= prevClickCount) {
                stalledClicks++;
                if (stalledClicks >= 2) {
                    mc.player.closeContainer();
                    state = State.CLOSING;
                    stateTicks = 0;
                    return;
                }
            } else {
                stalledClicks = 0;
            }
        }

        if (getTakenCount() >= desiredCount) {
            mc.player.closeContainer();
            state = State.DONE;
            return;
        }

        int containerSlots = Math.max(0, menu.slots.size() - 36);
        int slotToTake = -1;
        for (int i = 0; i < containerSlots; i++) {
            ItemStack s = menu.slots.get(i).getItem();
            if (!s.isEmpty() && matcher.test(s)) {
                slotToTake = i;
                break;
            }
        }

        if (slotToTake == -1) {
            mc.player.closeContainer();
            state = State.CLOSING;
            stateTicks = 0;
            return;
        }

        prevClickCount = currentCount;
        mc.gameMode.handleContainerInput(menu.containerId, slotToTake, 0, ContainerInput.QUICK_MOVE, mc.player);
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
        prevClickCount = -1;
        stalledClicks = 0;
        pathIssued = false;
        pathAttempts = 0;
        noMoveTicks = 0;
        lastWalkPos = null;
        openAttempts = 0;
        if (chestIndex >= chests.size()) {
            state = getTakenCount() > 0 ? State.DONE : State.NOT_FOUND;
        } else {
            state = State.WALKING_TO_CHEST;
        }
    }

    private int countMatchingInPlayer() {
        Inventory inv = mc.player.getInventory();
        int total = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && matcher.test(s)) total += s.getCount();
        }
        return total;
    }
}
