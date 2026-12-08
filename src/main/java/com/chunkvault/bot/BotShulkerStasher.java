package com.chunkvault.bot;

import com.chunkvault.autopilot.BaritoneBridge;
import com.chunkvault.state.BaseAreaStore;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.ShulkerBoxMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.function.Predicate;

/**
 * Safely places a buffer Shulker Box, transfers non-essential main-inventory clutter (slots 9..35),
 * breaks the Shulker Box with a pickaxe, and collects the drop.
 */
public final class BotShulkerStasher {
    public enum State {
        IDLE,
        FIND_SPOT,
        PLACE_SHULKER,
        OPEN_SHULKER,
        TRANSFER,
        CLOSE_SHULKER,
        BREAK_SHULKER,
        PICKUP_SHULKER,
        DONE,
        FAILED
    }

    private final Minecraft mc;
    private State state = State.IDLE;
    private int stateTicks;
    private int transferCooldown;
    private int clickDelayTicks = 2;
    private Predicate<ItemStack> itemFilter = s -> !BotInventoryHelper.isEssentialBotItem(s);
    private BlockPos placePos;
    private int shulkerCountBefore;
    private int lastMovedSlot = -1;
    private int lastMovedCount = -1;
    private int movedTotal;
    private boolean breakingStarted;

    public BotShulkerStasher(Minecraft mc) {
        this.mc = mc;
    }

    public void reset() {
        if (mc.player != null && mc.player.containerMenu != mc.player.inventoryMenu) {
            mc.player.closeContainer();
        }
        if (breakingStarted) {
            BotBlockBreaker.stop(mc);
        }
        BaseAreaStore.setTempShulkerBreakPos(null);
        BaritoneBridge.stop();
        state = State.IDLE;
        stateTicks = 0;
        transferCooldown = 0;
        itemFilter = s -> !BotInventoryHelper.isEssentialBotItem(s);
        placePos = null;
        shulkerCountBefore = 0;
        lastMovedSlot = -1;
        lastMovedCount = -1;
        movedTotal = 0;
        breakingStarted = false;
    }

    public boolean isFinished() {
        return state == State.DONE || state == State.FAILED;
    }

    public State state() {
        return state;
    }

    public int movedTotal() {
        return movedTotal;
    }

    public void start(int clickDelayTicks) {
        start(clickDelayTicks, s -> !BotInventoryHelper.isEssentialBotItem(s));
    }

    public void start(int clickDelayTicks, Predicate<ItemStack> customFilter) {
        reset();
        LocalPlayer player = mc.player;
        if (player == null || mc.level == null) {
            state = State.FAILED;
            return;
        }
        if (BotInventoryHelper.findBufferShulkerSlot(player) < 0 || BotInventoryHelper.findAnyPickaxeSlot(player) < 0) {
            state = State.FAILED;
            return;
        }
        this.clickDelayTicks = Math.max(1, clickDelayTicks);
        this.itemFilter = customFilter != null ? customFilter : s -> !BotInventoryHelper.isEssentialBotItem(s);
        this.shulkerCountBefore = countAllShulkers(player);
        this.state = State.FIND_SPOT;
    }

    public State tick() {
        LocalPlayer player = mc.player;
        ClientLevel level = mc.level;
        if (player == null || level == null || mc.gameMode == null) {
            state = State.FAILED;
            return state;
        }
        if (state == State.IDLE || isFinished()) return state;
        stateTicks++;

        switch (state) {
            case FIND_SPOT -> tickFindSpot(level, player);
            case PLACE_SHULKER -> tickPlace(level, player);
            case OPEN_SHULKER -> tickOpen(level, player);
            case TRANSFER -> tickTransfer(player);
            case CLOSE_SHULKER -> tickClose(player);
            case BREAK_SHULKER -> tickBreak(level, player);
            case PICKUP_SHULKER -> tickPickup(level, player);
            default -> {}
        }
        return state;
    }

    private void tickFindSpot(ClientLevel level, LocalPlayer player) {
        if (player.containerMenu != player.inventoryMenu) {
            player.closeContainer();
            return;
        }
        BlockPos base = player.blockPosition();
        int[][] offsets = {
                {1, 0}, {-1, 0}, {0, 1}, {0, -1},
                {1, 1}, {-1, 1}, {1, -1}, {-1, -1},
                {2, 0}, {-2, 0}, {0, 2}, {0, -2}
        };
        for (int[] off : offsets) {
            for (int dy : new int[]{0, -1, 1}) {
                BlockPos cand = base.offset(off[0], dy, off[1]);
                if (Vec3.atCenterOf(cand).distanceToSqr(player.getEyePosition()) > 3.6 * 3.6) continue;
                if (player.getBoundingBox().intersects(new AABB(cand))) continue;
                BlockState candState = level.getBlockState(cand);
                if ((!candState.isAir() && !candState.canBeReplaced()) || !candState.getFluidState().isEmpty()) continue;
                if (!level.getBlockState(cand.below()).isSolidRender()) continue;
                BlockState aboveState = level.getBlockState(cand.above());
                if ((!aboveState.isAir() && !aboveState.canBeReplaced()) || !aboveState.getFluidState().isEmpty()) continue;
                placePos = cand.immutable();
                state = State.PLACE_SHULKER;
                stateTicks = 0;
                return;
            }
        }
        state = State.FAILED;
    }

    private void tickPlace(ClientLevel level, LocalPlayer player) {
        if (placePos == null) {
            state = State.FAILED;
            return;
        }
        if (level.getBlockState(placePos).getBlock() instanceof ShulkerBoxBlock) {
            state = State.OPEN_SHULKER;
            stateTicks = 0;
            return;
        }
        if (stateTicks == 1 || stateTicks % 10 == 0) {
            int slot = BotInventoryHelper.findBufferShulkerSlot(player);
            if (slot < 0) {
                state = State.FAILED;
                return;
            }
            int hb = slot < 9 ? slot : BotInventoryHelper.findSpareHotbarSlot(player.getInventory());
            if (slot >= 9 && !BotInventoryHelper.moveSlotToHotbar(mc, slot, hb)) {
                state = State.FAILED;
                return;
            }
            player.getInventory().setSelectedSlot(hb);
            Vec3 hitVec = Vec3.atCenterOf(placePos.below()).add(0, 0.5, 0);
            BotInventoryHelper.lookAt(player, hitVec);
            mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND,
                    new BlockHitResult(hitVec, Direction.UP, placePos.below(), false));
        }
        if (stateTicks > 60) {
            state = State.FAILED;
        }
    }

    private void tickOpen(ClientLevel level, LocalPlayer player) {
        if (player.containerMenu instanceof ShulkerBoxMenu) {
            state = State.TRANSFER;
            stateTicks = 0;
            transferCooldown = 0;
            lastMovedSlot = -1;
            lastMovedCount = -1;
            return;
        }
        if (!(level.getBlockState(placePos).getBlock() instanceof ShulkerBoxBlock)) {
            state = State.PICKUP_SHULKER;
            stateTicks = 0;
            return;
        }
        if (stateTicks == 2 || stateTicks % 15 == 0) {
            Vec3 center = Vec3.atCenterOf(placePos);
            BotInventoryHelper.lookAt(player, center);
            mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND,
                    new BlockHitResult(center, Direction.UP, placePos, false));
        }
        if (stateTicks > 80) {
            state = State.BREAK_SHULKER;
            stateTicks = 0;
        }
    }

    private void tickTransfer(LocalPlayer player) {
        if (!(player.containerMenu instanceof ShulkerBoxMenu menu)) {
            state = State.BREAK_SHULKER;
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
                player.closeContainer();
                state = State.CLOSE_SHULKER;
                stateTicks = 0;
                return;
            }
            movedTotal += Math.max(0, lastMovedCount - nowCount);
            lastMovedSlot = -1;
            lastMovedCount = -1;
        }

        int playerStart = Math.max(0, menu.slots.size() - 36);
        int playerEnd = Math.min(menu.slots.size(), playerStart + 27); // main inv only (never hotbar)
        int slotToMove = -1;
        for (int i = playerStart; i < playerEnd; i++) {
            ItemStack s = menu.slots.get(i).getItem();
            if (!s.isEmpty() && !BotInventoryHelper.isShulkerBox(s) && itemFilter.test(s)) {
                slotToMove = i;
                break;
            }
        }

        if (slotToMove < 0) {
            player.closeContainer();
            state = State.CLOSE_SHULKER;
            stateTicks = 0;
            return;
        }

        lastMovedSlot = slotToMove;
        lastMovedCount = menu.slots.get(slotToMove).getItem().getCount();
        mc.gameMode.handleContainerInput(menu.containerId, slotToMove, 0, ContainerInput.QUICK_MOVE, player);
        transferCooldown = clickDelayTicks;
    }

    private void tickClose(LocalPlayer player) {
        if (player.containerMenu == player.inventoryMenu || stateTicks > 10) {
            state = State.BREAK_SHULKER;
            stateTicks = 0;
            breakingStarted = false;
        } else {
            player.closeContainer();
        }
    }

    private void tickBreak(ClientLevel level, LocalPlayer player) {
        if (!(level.getBlockState(placePos).getBlock() instanceof ShulkerBoxBlock)) {
            BaseAreaStore.setTempShulkerBreakPos(null);
            if (breakingStarted) {
                BotBlockBreaker.stop(mc);
                breakingStarted = false;
            }
            state = State.PICKUP_SHULKER;
            stateTicks = 0;
            return;
        }
        int pickSlot = BotInventoryHelper.findAnyPickaxeSlot(player);
        int hb = -1;
        if (pickSlot >= 0) {
            hb = pickSlot < 9 ? pickSlot : BotInventoryHelper.findSpareHotbarSlot(player.getInventory());
            if (pickSlot >= 9 && !BotInventoryHelper.moveSlotToHotbar(mc, pickSlot, hb)) {
                hb = -1;
            }
        }
        BaseAreaStore.setTempShulkerBreakPos(placePos);
        BotBlockBreaker.tickBreak(mc, placePos, hb, 4.25);
        breakingStarted = true;
        if (stateTicks > 200) {
            BaseAreaStore.setTempShulkerBreakPos(null);
            if (breakingStarted) {
                BotBlockBreaker.stop(mc);
                breakingStarted = false;
            }
            state = State.FAILED;
        }
    }

    private void tickPickup(ClientLevel level, LocalPlayer player) {
        if (level.getBlockState(placePos).getBlock() instanceof ShulkerBoxBlock) {
            state = State.BREAK_SHULKER;
            stateTicks = 0;
            return;
        }
        ItemEntity drop = findNearbyShulkerDrop(level, player);
        if (countAllShulkers(player) >= shulkerCountBefore && drop == null) {
            BaritoneBridge.stop();
            state = State.DONE;
            return;
        }
        if (drop != null) {
            if (!BaritoneBridge.isBusy()) {
                BaritoneBridge.gotoNear(drop.blockPosition(), 0);
            }
        } else if (placePos != null && !BaritoneBridge.isBusy()) {
            BaritoneBridge.gotoNear(placePos, 0);
        }
        if (stateTicks > 240) {
            BaritoneBridge.stop();
            state = countAllShulkers(player) >= shulkerCountBefore ? State.DONE : State.FAILED;
        }
    }

    private static int countAllShulkers(LocalPlayer player) {
        if (player == null) return 0;
        var inv = player.getInventory();
        int count = 0;
        for (int i = 0; i < 36; i++) {
            if (BotInventoryHelper.isShulkerBox(inv.getItem(i))) count++;
        }
        return count;
    }

    private ItemEntity findNearbyShulkerDrop(ClientLevel level, LocalPlayer player) {
        BlockPos anchor = placePos != null ? placePos : player.blockPosition();
        AABB box = new AABB(anchor).inflate(10.0);
        for (Entity e : level.getEntities(player, box, ent -> ent instanceof ItemEntity ie && BotInventoryHelper.isShulkerBox(ie.getItem()))) {
            return (ItemEntity) e;
        }
        return null;
    }
}
