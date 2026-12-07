package com.chunkvault.bot;

import com.chunkvault.autopilot.BaritoneBridge;
import com.chunkvault.save.ContainerContentReader;
import com.chunkvault.state.BaseAreaStore;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * Walks to candidate storage chests and pulls matching items (direct slots or nested shulker boxes).
 */
public final class BotStorageFetcher {
    public enum State {
        IDLE,
        WALKING_TO_CHEST,
        OPENING_CHEST,
        WAITING_OPEN,
        TAKING,
        CLOSING,
        SHULKER_CLOSE_CHEST,
        SHULKER_PLACE,
        SHULKER_OPEN,
        SHULKER_WAIT_OPEN,
        SHULKER_TAKE,
        SHULKER_BREAK,
        SHULKER_PICKUP,
        SHULKER_RETURN_OPEN,
        SHULKER_RETURN_WAIT,
        SHULKER_RETURN_PUT,
        SHULKER_RETURN_CLOSE,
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
    private String failReason = "";

    // Nested shulker unpacking state
    private BlockPos shulkerReturnChest;
    private BlockPos shulkerPlacePos;
    private Item shulkerItem;
    private int shulkerCountBefore;
    private int shulkerOpenAttempts;

    public BotStorageFetcher(Minecraft mc) {
        this.mc = mc;
    }

    public void start(List<BlockPos> candidateChests, Predicate<ItemStack> itemMatcher, int desiredCount, int clickDelayTicks) {
        reset();
        if (mc.player == null || candidateChests == null || candidateChests.isEmpty()) {
            failReason = "нет сундуков-кандидатов";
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
        BotBlockBreaker.stop(mc);
        BotDirectWalker.stop();
        BaritoneBridge.stop();
        BaseAreaStore.setTempShulkerBreakPos(null);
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
        failReason = "";
        clearShulkerState();
    }

    public List<BlockPos> getFailedChests() {
        return List.copyOf(failedChests);
    }

    public State state() {
        return state;
    }

    public int getDesiredCount() {
        return desiredCount;
    }

    public String failReason() {
        return failReason;
    }

    private boolean isValidLoadedContainer(BlockPos pos) {
        return BotInventoryHelper.isValidLoadedContainer(mc.level, pos);
    }

    public int getTakenCount() {
        if (mc.player == null) return 0;
        return Math.max(0, countMatchingInPlayer() - initialCount);
    }

    public boolean isFulfilled() {
        return getTakenCount() >= desiredCount;
    }

    public boolean isFinished() {
        return state == State.DONE || state == State.NOT_FOUND || state == State.FAILED;
    }

    private boolean isInShulkerCycle() {
        return switch (state) {
            case SHULKER_CLOSE_CHEST,
                 SHULKER_PLACE,
                 SHULKER_OPEN,
                 SHULKER_WAIT_OPEN,
                 SHULKER_TAKE,
                 SHULKER_BREAK,
                 SHULKER_PICKUP,
                 SHULKER_RETURN_OPEN,
                 SHULKER_RETURN_WAIT,
                 SHULKER_RETURN_PUT,
                 SHULKER_RETURN_CLOSE -> true;
            default -> false;
        };
    }

    public State tick() {
        if (mc.player == null || mc.level == null || mc.gameMode == null) {
            BaseAreaStore.setTempShulkerBreakPos(null);
            failReason = "клиент или мир недоступен";
            state = State.FAILED;
            return state;
        }
        if (state == State.IDLE || isFinished()) return state;

        // Never abort mid-shulker cycle: always break, pick up, and return the shulker to its chest first.
        if (!isInShulkerCycle()) {
            if (getTakenCount() >= desiredCount) {
                if (mc.player.containerMenu != mc.player.inventoryMenu) mc.player.closeContainer();
                BaritoneBridge.stop();
                failReason = "";
                state = State.DONE;
                return state;
            }
            if (chestIndex >= chests.size()) {
                if (mc.player.containerMenu != mc.player.inventoryMenu) mc.player.closeContainer();
                BaritoneBridge.stop();
                finishOutOfChests();
                return state;
            }
        }

        BlockPos targetChest = chestIndex < chests.size() ? chests.get(chestIndex) : shulkerReturnChest;
        stateTicks++;

        switch (state) {
            case WALKING_TO_CHEST -> tickWalking(targetChest);
            case OPENING_CHEST -> tickOpening(targetChest);
            case WAITING_OPEN -> tickWaitingOpen();
            case TAKING -> tickTaking(targetChest);
            case CLOSING -> tickClosing();
            case SHULKER_CLOSE_CHEST -> tickShulkerCloseChest();
            case SHULKER_PLACE -> tickShulkerPlace();
            case SHULKER_OPEN -> tickShulkerOpen();
            case SHULKER_WAIT_OPEN -> tickShulkerWaitOpen();
            case SHULKER_TAKE -> tickShulkerTake();
            case SHULKER_BREAK -> tickShulkerBreak();
            case SHULKER_PICKUP -> tickShulkerPickup();
            case SHULKER_RETURN_OPEN -> tickShulkerReturnOpen();
            case SHULKER_RETURN_WAIT -> tickShulkerReturnWait();
            case SHULKER_RETURN_PUT -> tickShulkerReturnPut();
            case SHULKER_RETURN_CLOSE -> tickShulkerReturnClose();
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
        double distXZ = Math.hypot(mc.player.getX() - targetChest.getX(), mc.player.getZ() - targetChest.getZ());
        if (stateTicks == 1) {
            if (distXZ > 512.0) {
                failReason = "сундук слишком далеко (" + Math.round(distXZ) + " бл.)";
                failedChests.add(targetChest);
                advanceToNextChest();
                return;
            }
            if (mc.level.isLoaded(targetChest) && !isValidLoadedContainer(targetChest)) {
                failReason = "на координатах склада нет контейнера";
                failedChests.add(targetChest);
                advanceToNextChest();
                return;
            }
        }
        if (mc.level.isLoaded(targetChest) && !isValidLoadedContainer(targetChest)) {
            BaritoneBridge.stop();
            failReason = "на координатах склада нет контейнера";
            failedChests.add(targetChest);
            advanceToNextChest();
            return;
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
                failReason = "не удалось дойти до сундука";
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
            failReason = "таймаут пути к сундуку";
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
                failReason = "сундук не открылся";
                if (chestIndex < chests.size()) failedChests.add(chests.get(chestIndex));
                advanceToNextChest();
            } else {
                openAttempts++;
                state = State.OPENING_CHEST;
                stateTicks = 0;
            }
        }
    }

    private void tickTaking(BlockPos targetChest) {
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
                    failReason = "инвентарь полон или перенос отклонён сервером";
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
            failReason = "";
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

        if (slotToTake != -1) {
            prevClickCount = currentCount;
            mc.gameMode.handleContainerInput(menu.containerId, slotToTake, 0, ContainerInput.QUICK_MOVE, mc.player);
            transferCooldown = clickDelayTicks;
            return;
        }

        // No direct match in chest: look for a nested shulker box containing the target item.
        int shulkerSlot = -1;
        ItemStack shulkerStack = ItemStack.EMPTY;
        for (int i = 0; i < containerSlots; i++) {
            ItemStack s = menu.slots.get(i).getItem();
            if (shulkerContainsMatch(s)) {
                shulkerSlot = i;
                shulkerStack = s;
                break;
            }
        }

        if (shulkerSlot != -1 && targetChest != null) {
            if (countEmptyPlayerSlots() < 2) {
                failReason = "инвентарь полон (нужно минимум 2 свободных слота для распаковки шалкера)";
            } else {
                BlockPos placeSpot = findShulkerPlaceSpot();
                if (placeSpot == null) {
                    failReason = "рядом нет свободного места для установки шалкера";
                } else {
                    shulkerReturnChest = targetChest.immutable();
                    shulkerPlacePos = placeSpot.immutable();
                    shulkerItem = shulkerStack.getItem();
                    shulkerCountBefore = countItemInPlayer(shulkerItem);
                    shulkerOpenAttempts = 0;
                    mc.gameMode.handleContainerInput(menu.containerId, shulkerSlot, 0, ContainerInput.QUICK_MOVE, mc.player);
                    transferCooldown = clickDelayTicks;
                    state = State.SHULKER_CLOSE_CHEST;
                    stateTicks = 0;
                    return;
                }
            }
        } else if (failReason.isEmpty()) {
            failReason = "предмет отсутствует в сундуке (кэш склада устарел)";
        }

        mc.player.closeContainer();
        state = State.CLOSING;
        stateTicks = 0;
    }

    private void tickClosing() {
        if (mc.player.containerMenu == mc.player.inventoryMenu || stateTicks > 10) {
            advanceToNextChest();
        } else {
            mc.player.closeContainer();
        }
    }

    // --- Nested Shulker Unpacking Cycle ---

    private void tickShulkerCloseChest() {
        boolean gotShulker = shulkerItem != null && countItemInPlayer(shulkerItem) > shulkerCountBefore;
        if (!gotShulker && stateTicks < 12) {
            return;
        }
        if (mc.player.containerMenu != mc.player.inventoryMenu) {
            mc.player.closeContainer();
            return;
        }
        if (!gotShulker) {
            failReason = "не удалось забрать шалкер из сундука";
            clearShulkerState();
            advanceToNextChest();
            return;
        }
        state = State.SHULKER_PLACE;
        stateTicks = 0;
    }

    private void tickShulkerPlace() {
        if (shulkerPlacePos != null && mc.level.getBlockState(shulkerPlacePos).getBlock() instanceof ShulkerBoxBlock) {
            state = State.SHULKER_OPEN;
            stateTicks = 0;
            shulkerOpenAttempts = 0;
            return;
        }

        if (shulkerPlacePos == null || !isValidShulkerSpot(shulkerPlacePos)) {
            shulkerPlacePos = findShulkerPlaceSpot();
            if (shulkerPlacePos == null) {
                failReason = "не найдено место для установки шалкера";
                state = State.SHULKER_RETURN_OPEN;
                stateTicks = 0;
                shulkerOpenAttempts = 0;
                return;
            }
        }

        int slot = findShulkerSlotInPlayer(true);
        if (slot < 0) {
            slot = findShulkerSlotInPlayer(false);
        }
        if (slot < 0) {
            clearShulkerState();
            advanceToNextChest();
            return;
        }

        if (slot >= 9) {
            int hotbar = BotInventoryHelper.findSpareHotbarSlot(mc.player.getInventory());
            BotInventoryHelper.moveSlotToHotbar(mc, slot, hotbar);
            return;
        }
        if (mc.player.getInventory().getSelectedSlot() != slot) {
            mc.player.getInventory().setSelectedSlot(slot);
        }

        if (stateTicks % 6 == 2) {
            BlockPos floor = shulkerPlacePos.below();
            Vec3 hitPos = Vec3.atCenterOf(floor).add(0.0, 0.5, 0.0);
            BotInventoryHelper.lookAt(mc.player, hitPos);
            mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND,
                    new BlockHitResult(hitPos, Direction.UP, floor, false));
        }

        if (stateTicks > 60) {
            failReason = "не удалось поставить шалкер";
            state = State.SHULKER_RETURN_OPEN;
            stateTicks = 0;
            shulkerOpenAttempts = 0;
        }
    }

    private void tickShulkerOpen() {
        if (mc.player.containerMenu != mc.player.inventoryMenu) {
            state = State.SHULKER_TAKE;
            stateTicks = 0;
            transferCooldown = 0;
            prevClickCount = -1;
            stalledClicks = 0;
            return;
        }
        if (shulkerPlacePos == null || !(mc.level.getBlockState(shulkerPlacePos).getBlock() instanceof ShulkerBoxBlock)) {
            state = State.SHULKER_PICKUP;
            stateTicks = 0;
            return;
        }
        Vec3 center = Vec3.atCenterOf(shulkerPlacePos);
        BotInventoryHelper.lookAt(mc.player, center);
        mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND,
                new BlockHitResult(center, Direction.UP, shulkerPlacePos, false));
        state = State.SHULKER_WAIT_OPEN;
        stateTicks = 0;
    }

    private void tickShulkerWaitOpen() {
        if (mc.player.containerMenu != mc.player.inventoryMenu) {
            state = State.SHULKER_TAKE;
            stateTicks = 0;
            transferCooldown = 0;
            prevClickCount = -1;
            stalledClicks = 0;
            return;
        }
        if (stateTicks > 25) {
            if (shulkerOpenAttempts >= 2) {
                failReason = "не удалось открыть шалкер";
                state = State.SHULKER_BREAK;
                stateTicks = 0;
            } else {
                shulkerOpenAttempts++;
                state = State.SHULKER_OPEN;
                stateTicks = 0;
            }
        }
    }

    private void tickShulkerTake() {
        AbstractContainerMenu menu = mc.player.containerMenu;
        if (menu == mc.player.inventoryMenu) {
            state = State.SHULKER_BREAK;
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
                    state = State.SHULKER_BREAK;
                    stateTicks = 0;
                    return;
                }
            } else {
                stalledClicks = 0;
            }
        }

        if (getTakenCount() >= desiredCount) {
            mc.player.closeContainer();
            state = State.SHULKER_BREAK;
            stateTicks = 0;
            return;
        }

        int containerSlots = Math.max(0, menu.slots.size() - 36);
        int slotToTake = -1;
        ItemStack foundStack = ItemStack.EMPTY;
        for (int i = 0; i < containerSlots; i++) {
            ItemStack s = menu.slots.get(i).getItem();
            if (!s.isEmpty() && matcher.test(s)) {
                slotToTake = i;
                foundStack = s;
                break;
            }
        }

        // Keep at least 1 empty slot free so the broken shulker box can always be picked back up.
        if (slotToTake != -1 && countEmptyPlayerSlots() <= 1 && !canMergeIntoExistingPlayerStack(foundStack)) {
            failReason = "инвентарь почти полон (оставлен слот под возврат шалкера)";
            slotToTake = -1;
        }

        if (slotToTake == -1) {
            mc.player.closeContainer();
            state = State.SHULKER_BREAK;
            stateTicks = 0;
            return;
        }

        prevClickCount = currentCount;
        mc.gameMode.handleContainerInput(menu.containerId, slotToTake, 0, ContainerInput.QUICK_MOVE, mc.player);
        transferCooldown = clickDelayTicks;
    }

    private void tickShulkerBreak() {
        if (mc.player.containerMenu != mc.player.inventoryMenu) {
            mc.player.closeContainer();
            return;
        }
        if (shulkerPlacePos == null || !(mc.level.getBlockState(shulkerPlacePos).getBlock() instanceof ShulkerBoxBlock)) {
            BotBlockBreaker.stop(mc);
            BotDirectWalker.stop();
            BaseAreaStore.setTempShulkerBreakPos(null);
            state = State.SHULKER_PICKUP;
            stateTicks = 0;
            return;
        }

        BaseAreaStore.setTempShulkerBreakPos(shulkerPlacePos);
        int pickHotbar = ensurePickaxeInHotbar();
        BotBlockBreaker.BreakResult br = BotBlockBreaker.tickBreak(mc, shulkerPlacePos, pickHotbar, 4.5);
        if (br == BotBlockBreaker.BreakResult.BROKEN) {
            BotBlockBreaker.stop(mc);
            BotDirectWalker.stop();
            BaseAreaStore.setTempShulkerBreakPos(null);
            state = State.SHULKER_PICKUP;
            stateTicks = 0;
            return;
        }
        if (br == BotBlockBreaker.BreakResult.OUT_OF_REACH) {
            BotDirectWalker.walkToward(mc.player, mc.level, Vec3.atCenterOf(shulkerPlacePos), 2.5);
        } else {
            BotDirectWalker.stop();
        }
        if (stateTicks > 120) {
            BotBlockBreaker.stop(mc);
            BotDirectWalker.stop();
            BaseAreaStore.setTempShulkerBreakPos(null);
            state = State.SHULKER_PICKUP;
            stateTicks = 0;
        }
    }

    private void tickShulkerPickup() {
        if (shulkerItem != null && countItemInPlayer(shulkerItem) > shulkerCountBefore) {
            BotDirectWalker.stop();
            state = State.SHULKER_RETURN_OPEN;
            stateTicks = 0;
            shulkerOpenAttempts = 0;
            return;
        }

        ItemEntity drop = findDroppedShulker();
        if (drop != null) {
            BotDirectWalker.walkToward(mc.player, mc.level, drop.position(), 0.8);
        } else if (shulkerPlacePos != null && stateTicks < 20) {
            BotDirectWalker.walkToward(mc.player, mc.level, Vec3.atCenterOf(shulkerPlacePos), 0.8);
        } else {
            BotDirectWalker.stop();
        }

        if (stateTicks > 80 || (drop == null && stateTicks > 25)) {
            BotDirectWalker.stop();
            if (shulkerItem != null && countItemInPlayer(shulkerItem) > shulkerCountBefore) {
                state = State.SHULKER_RETURN_OPEN;
                stateTicks = 0;
                shulkerOpenAttempts = 0;
            } else {
                clearShulkerState();
                finishAfterShulkerCycle();
            }
        }
    }

    private void tickShulkerReturnOpen() {
        if (shulkerReturnChest == null || shulkerItem == null || countItemInPlayer(shulkerItem) <= shulkerCountBefore) {
            BotDirectWalker.stop();
            clearShulkerState();
            finishAfterShulkerCycle();
            return;
        }
        if (mc.player.containerMenu != mc.player.inventoryMenu) {
            BotDirectWalker.stop();
            state = State.SHULKER_RETURN_PUT;
            stateTicks = 0;
            transferCooldown = 0;
            return;
        }
        if (mc.player.distanceToSqr(Vec3.atCenterOf(shulkerReturnChest)) > 18.0) {
            BotDirectWalker.walkToward(mc.player, mc.level, Vec3.atCenterOf(shulkerReturnChest), 2.5);
            if (stateTicks > 120) {
                BotDirectWalker.stop();
                clearShulkerState();
                finishAfterShulkerCycle();
            }
            return;
        }
        BotDirectWalker.stop();
        Vec3 center = Vec3.atCenterOf(shulkerReturnChest);
        BotInventoryHelper.lookAt(mc.player, center);
        mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND,
                new BlockHitResult(center, Direction.UP, shulkerReturnChest, false));
        state = State.SHULKER_RETURN_WAIT;
        stateTicks = 0;
    }

    private void tickShulkerReturnWait() {
        if (mc.player.containerMenu != mc.player.inventoryMenu) {
            state = State.SHULKER_RETURN_PUT;
            stateTicks = 0;
            transferCooldown = 0;
            return;
        }
        if (stateTicks > 25) {
            if (shulkerOpenAttempts >= 2) {
                clearShulkerState();
                finishAfterShulkerCycle();
            } else {
                shulkerOpenAttempts++;
                state = State.SHULKER_RETURN_OPEN;
                stateTicks = 0;
            }
        }
    }

    private void tickShulkerReturnPut() {
        AbstractContainerMenu menu = mc.player.containerMenu;
        if (menu == mc.player.inventoryMenu) {
            state = State.SHULKER_RETURN_OPEN;
            stateTicks = 0;
            return;
        }
        if (transferCooldown > 0) {
            transferCooldown--;
            return;
        }
        if (shulkerItem == null || countItemInPlayer(shulkerItem) <= shulkerCountBefore) {
            mc.player.closeContainer();
            state = State.SHULKER_RETURN_CLOSE;
            stateTicks = 0;
            return;
        }

        int containerSlots = Math.max(0, menu.slots.size() - 36);
        int playerShulkerSlot = -1;
        for (int i = containerSlots; i < menu.slots.size(); i++) {
            ItemStack s = menu.slots.get(i).getItem();
            if (!s.isEmpty() && s.is(shulkerItem)) {
                playerShulkerSlot = i;
                break;
            }
        }
        if (playerShulkerSlot >= 0) {
            mc.gameMode.handleContainerInput(menu.containerId, playerShulkerSlot, 0, ContainerInput.QUICK_MOVE, mc.player);
            transferCooldown = clickDelayTicks;
        }
        if (playerShulkerSlot < 0 || stateTicks > 30) {
            mc.player.closeContainer();
            state = State.SHULKER_RETURN_CLOSE;
            stateTicks = 0;
        }
    }

    private void tickShulkerReturnClose() {
        if (mc.player.containerMenu == mc.player.inventoryMenu || stateTicks > 10) {
            clearShulkerState();
            finishAfterShulkerCycle();
        } else {
            mc.player.closeContainer();
        }
    }

    private void finishAfterShulkerCycle() {
        if (getTakenCount() >= desiredCount) {
            BaritoneBridge.stop();
            failReason = "";
            state = State.DONE;
            return;
        }
        advanceToNextChest();
    }

    private void clearShulkerState() {
        BaseAreaStore.setTempShulkerBreakPos(null);
        shulkerReturnChest = null;
        shulkerPlacePos = null;
        shulkerItem = null;
        shulkerCountBefore = 0;
        shulkerOpenAttempts = 0;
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
            finishOutOfChests();
        } else {
            state = State.WALKING_TO_CHEST;
        }
    }

    private void finishOutOfChests() {
        int taken = getTakenCount();
        if (taken > 0) {
            if (taken < desiredCount && failReason.isEmpty()) {
                failReason = "в сундуках оказалось меньше предметов, чем нужно";
            }
            state = State.DONE;
        } else {
            if (failReason.isEmpty()) {
                failReason = "предмет не найден в сундуках склада";
            }
            state = State.NOT_FOUND;
        }
    }

    // --- Helpers ---

    private boolean shulkerContainsMatch(ItemStack stack) {
        if (!ContainerContentReader.isShulkerStack(stack)) return false;
        ItemContainerContents contents = stack.get(DataComponents.CONTAINER);
        if (contents == null) return false;
        return contents.nonEmptyItemCopyStream().anyMatch(s -> s != null && !s.isEmpty() && matcher.test(s));
    }

    private int findShulkerSlotInPlayer(boolean requireMatch) {
        if (mc.player == null || shulkerItem == null) return -1;
        Inventory inv = mc.player.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && s.is(shulkerItem)) {
                if (!requireMatch || shulkerContainsMatch(s)) {
                    return i;
                }
            }
        }
        return -1;
    }

    private int ensurePickaxeInHotbar() {
        if (mc.player == null) return -1;
        int slot = BotInventoryHelper.findNonSilkPickaxeSlot(mc.player);
        if (slot < 0) {
            slot = BotInventoryHelper.findSilkTouchPickaxeSlot(mc.player);
        }
        if (slot < 0) return -1;
        if (slot < 9) return slot;
        int spare = BotInventoryHelper.findSpareHotbarSlot(mc.player.getInventory());
        BotInventoryHelper.moveSlotToHotbar(mc, slot, spare);
        return spare;
    }

    private ItemEntity findDroppedShulker() {
        if (mc.level == null || shulkerItem == null) return null;
        BlockPos anchor = shulkerPlacePos != null ? shulkerPlacePos : mc.player.blockPosition();
        AABB box = new AABB(anchor).inflate(5.0, 3.0, 5.0);
        List<ItemEntity> drops = mc.level.getEntitiesOfClass(ItemEntity.class, box,
                e -> e != null && e.isAlive() && e.getItem().is(shulkerItem));
        return drops.isEmpty() ? null : drops.get(0);
    }

    private BlockPos findShulkerPlaceSpot() {
        if (mc.level == null || mc.player == null) return null;
        BlockPos origin = mc.player.blockPosition();
        for (int r = 1; r <= 3; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (dx == 0 && dz == 0) continue;
                    for (int dy = -1; dy <= 1; dy++) {
                        BlockPos pos = origin.offset(dx, dy, dz);
                        if (isValidShulkerSpot(pos)) {
                            return pos.immutable();
                        }
                    }
                }
            }
        }
        return null;
    }

    private boolean isValidShulkerSpot(BlockPos pos) {
        if (mc.level == null || mc.player == null || pos == null) return false;
        if (mc.player.distanceToSqr(Vec3.atCenterOf(pos)) > 16.0) return false;
        if (!mc.level.getBlockState(pos).canBeReplaced()) return false;
        // Shulker lid requires the block above to be non-blocking so it can open.
        if (!mc.level.getBlockState(pos.above()).canBeReplaced()) return false;
        if (!LocalPathfinder.isSafeSolidFloor(mc.level, pos.below())) return false;
        return mc.level.getEntities(null, new AABB(pos)).isEmpty();
    }

    private int countEmptyPlayerSlots() {
        if (mc.player == null) return 0;
        Inventory inv = mc.player.getInventory();
        int empty = 0;
        for (int i = 0; i < 36; i++) {
            if (inv.getItem(i).isEmpty()) empty++;
        }
        return empty;
    }

    private boolean canMergeIntoExistingPlayerStack(ItemStack incoming) {
        if (mc.player == null || incoming == null || incoming.isEmpty() || !incoming.isStackable()) return false;
        Inventory inv = mc.player.getInventory();
        int remaining = incoming.getCount();
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && ItemStack.isSameItemSameComponents(s, incoming)) {
                int space = s.getMaxStackSize() - s.getCount();
                if (space > 0) {
                    remaining -= space;
                    if (remaining <= 0) return true;
                }
            }
        }
        return false;
    }

    private int countItemInPlayer(Item item) {
        if (mc.player == null || item == null) return 0;
        Inventory inv = mc.player.getInventory();
        int total = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && s.is(item)) total += s.getCount();
        }
        return total;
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
