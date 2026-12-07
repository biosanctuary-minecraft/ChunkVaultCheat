package com.chunkvault.bot;

import com.chunkvault.Lang;
import com.chunkvault.autopilot.BaritoneBridge;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * Utility {@link BotTask} that walks through unopened non-natural containers inside
 * defined {@link com.chunkvault.state.BaseAreaStore.BaseZone}s and briefly opens each
 * so {@link com.chunkvault.mixin.ContainerCaptureMixin} indexes their contents for {@link StorageService}.
 */
public final class IndexBaseChestsTask implements BotTask {
    private enum Phase {
        INIT,
        WALK,
        OPEN,
        WAIT_OPEN,
        CLOSE,
        DONE
    }

    private final List<BlockPos> targets = new ArrayList<>();
    private Phase phase = Phase.INIT;
    private int index;
    private int phaseTicks;
    private int indexedCount;
    private int openAttempts;
    private boolean pathIssued;
    private int pathAttempts;
    private int noMoveTicks;
    private BlockPos lastWalkPos;

    @Override
    public String id() {
        return "index_base_chests";
    }

    @Override
    public String label() {
        return Lang.s("bot.index.label", index, targets.size());
    }

    @Override
    public Status tick(BotContext ctx) {
        Minecraft mc = ctx.mc();
        if (mc == null || mc.player == null || mc.level == null || mc.gameMode == null) {
            return Status.FAILED;
        }

        if (phase == Phase.INIT) {
            String dim = mc.level.dimension().identifier().toString();
            targets.clear();
            targets.addAll(ctx.storage().findUnopenedBaseChests(dim, mc.player.blockPosition()));
            index = 0;
            indexedCount = 0;
            if (targets.isEmpty()) {
                mc.player.sendSystemMessage(Component.literal("§7[ChunkVault] " + Lang.s("bot.index.none")));
                return Status.SUCCEEDED;
            }
            mc.player.sendSystemMessage(Component.literal("§b[ChunkVault] " + Lang.s("bot.index.started", targets.size())));
            resetPerChest();
            phase = Phase.WALK;
        }

        if (index >= targets.size()) {
            finish(mc);
            return Status.SUCCEEDED;
        }

        BlockPos target = targets.get(index);
        phaseTicks++;

        switch (phase) {
            case WALK -> {
                if (mc.player.distanceToSqr(Vec3.atCenterOf(target)) <= 14.0) {
                    BaritoneBridge.stop();
                    phase = Phase.OPEN;
                    phaseTicks = 0;
                    openAttempts = 0;
                    return Status.RUNNING;
                }
                if (phaseTicks == 1 && (!BotInventoryHelper.isValidLoadedContainer(mc.level, target)
                        || Math.hypot(mc.player.getX() - target.getX(), mc.player.getZ() - target.getZ()) > 160.0)) {
                    nextChest();
                    return Status.RUNNING;
                }
                BlockPos cur = mc.player.blockPosition();
                if (lastWalkPos == null) lastWalkPos = cur;
                else if (cur.distSqr(lastWalkPos) >= 2.25) {
                    lastWalkPos = cur;
                    noMoveTicks = 0;
                    pathAttempts = 0;
                } else {
                    noMoveTicks++;
                }

                if (!pathIssued) {
                    BaritoneBridge.gotoNear(target, 2);
                    pathIssued = true;
                    pathAttempts++;
                } else if (!BaritoneBridge.isBusy()) {
                    if (pathAttempts >= 2 || noMoveTicks >= 20) {
                        BaritoneBridge.stop();
                        nextChest();
                        return Status.RUNNING;
                    }
                    if (phaseTicks % 10 == 0) {
                        BaritoneBridge.gotoNear(target, 2);
                        pathAttempts++;
                    }
                }
                if (noMoveTicks > 120 || phaseTicks > 400) {
                    BaritoneBridge.stop();
                    nextChest();
                }
            }
            case OPEN -> {
                if (mc.player.containerMenu != mc.player.inventoryMenu) {
                    indexedCount++;
                    mc.player.closeContainer();
                    phase = Phase.CLOSE;
                    phaseTicks = 0;
                    return Status.RUNNING;
                }
                if (!mc.level.isLoaded(target) || mc.player.distanceToSqr(Vec3.atCenterOf(target)) > 25.0) {
                    phase = Phase.WALK;
                    phaseTicks = 0;
                    return Status.RUNNING;
                }
                Vec3 center = Vec3.atCenterOf(target);
                BotInventoryHelper.lookAt(mc.player, center);
                mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND,
                        new BlockHitResult(center, Direction.UP, target, false));
                phase = Phase.WAIT_OPEN;
                phaseTicks = 0;
            }
            case WAIT_OPEN -> {
                if (mc.player.containerMenu != mc.player.inventoryMenu) {
                    indexedCount++;
                    mc.player.closeContainer();
                    phase = Phase.CLOSE;
                    phaseTicks = 0;
                    return Status.RUNNING;
                }
                if (phaseTicks > 25) {
                    if (openAttempts >= 2) {
                        nextChest();
                    } else {
                        openAttempts++;
                        phase = Phase.OPEN;
                        phaseTicks = 0;
                    }
                }
            }
            case CLOSE -> {
                if (mc.player.containerMenu == mc.player.inventoryMenu || phaseTicks > 8) {
                    nextChest();
                } else {
                    mc.player.closeContainer();
                }
            }
            default -> {}
        }
        return Status.RUNNING;
    }

    private void nextChest() {
        index++;
        resetPerChest();
        phase = index >= targets.size() ? Phase.DONE : Phase.WALK;
    }

    private void resetPerChest() {
        phaseTicks = 0;
        openAttempts = 0;
        pathIssued = false;
        pathAttempts = 0;
        noMoveTicks = 0;
        lastWalkPos = null;
    }

    private void finish(Minecraft mc) {
        BaritoneBridge.stop();
        if (mc.player != null) {
            if (mc.player.containerMenu != mc.player.inventoryMenu) {
                mc.player.closeContainer();
            }
            mc.player.sendSystemMessage(Component.literal("§a[ChunkVault] "
                    + Lang.s("bot.index.done", indexedCount, targets.size())));
        }
    }

    @Override
    public void onCancel(BotContext ctx) {
        BaritoneBridge.stop();
        if (ctx != null && ctx.mc() != null && ctx.mc().player != null
                && ctx.mc().player.containerMenu != ctx.mc().player.inventoryMenu) {
            ctx.mc().player.closeContainer();
        }
    }
}
