package com.chunkvault.bot;

import com.chunkvault.state.BaseAreaStore;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Reliable client-side block breaker for ChunkVault bots.
 * Keeps block destruction active across ticks while SuppressVanillaStop prevents vanilla's
 * {@code continueAttack(false)} from aborting progress every tick when the mouse button isn't held.
 */
public final class BotBlockBreaker {
    public enum BreakResult {
        IN_PROGRESS,
        BROKEN,
        OUT_OF_REACH,
        BLOCKED
    }

    private static volatile BlockPos activeTarget;
    private static volatile long tickClock;
    private static volatile long lastActiveTick = -100L;
    private static volatile boolean botStopping;
    private static boolean startedOnTarget;
    private static int slotWaitTicks;

    private BotBlockBreaker() {}

    /** Advances internal clock and clears stale break ownership after inactivity. */
    public static void onClientTick() {
        tickClock++;
        if (activeTarget != null && (tickClock - lastActiveTick) > 4L) {
            activeTarget = null;
            startedOnTarget = false;
            slotWaitTicks = 0;
        }
    }

    /** Called by {@link com.chunkvault.mixin.BlockInteractionMixin} on {@code stopDestroyBlock}. */
    public static boolean shouldSuppressVanillaStop() {
        return !botStopping && activeTarget != null && (tickClock - lastActiveTick) <= 2L;
    }

    /** Explicitly stops bot-driven block breaking and notifies vanilla gameMode. */
    public static void stop(Minecraft mc) {
        botStopping = true;
        try {
            activeTarget = null;
            startedOnTarget = false;
            slotWaitTicks = 0;
            if (mc != null && mc.gameMode != null) {
                mc.gameMode.stopDestroyBlock();
            }
        } finally {
            botStopping = false;
        }
    }

    public static BlockPos activeTarget() {
        return activeTarget;
    }

    /** Clamps {@code eyePos} onto the target block's slightly inset AABB for accurate reach & facing. */
    public static Vec3 closestPointOnBlock(Vec3 eyePos, BlockPos pos) {
        if (eyePos == null || pos == null) return Vec3.ZERO;
        double x = Mth.clamp(eyePos.x, pos.getX() + 0.05, pos.getX() + 0.95);
        double y = Mth.clamp(eyePos.y, pos.getY() + 0.05, pos.getY() + 0.95);
        double z = Mth.clamp(eyePos.z, pos.getZ() + 0.05, pos.getZ() + 0.95);
        return new Vec3(x, y, z);
    }

    public static boolean isWithinReach(LocalPlayer player, BlockPos pos, double maxReach) {
        if (player == null || pos == null) return false;
        double playerReach = Math.max(3.5, player.blockInteractionRange() - 0.15);
        double eff = Math.min(maxReach, playerReach);
        Vec3 eye = player.getEyePosition();
        Vec3 closest = closestPointOnBlock(eye, pos);
        return eye.distanceToSqr(closest) <= eff * eff;
    }

    /** Checks whether {@code targetPos} can be reached by eye position when standing on {@code standPos}. */
    public static boolean canReachFromStandPos(BlockPos standPos, BlockPos targetPos, double maxReach) {
        if (standPos == null || targetPos == null) return false;
        Vec3 eye = new Vec3(standPos.getX() + 0.5, standPos.getY() + 1.62, standPos.getZ() + 0.5);
        Vec3 closest = closestPointOnBlock(eye, targetPos);
        return eye.distanceToSqr(closest) <= maxReach * maxReach;
    }

    /**
     * Checks if a soft foliage/replaceable block (leaves, vines, replaceable plants) blocks
     * the line of sight between the player's eyes and {@code targetPos}.
     */
    public static BlockPos findObstructingSoftBlock(ClientLevel level, LocalPlayer player, BlockPos targetPos) {
        if (level == null || player == null || targetPos == null) return null;
        Vec3 eye = player.getEyePosition();
        Vec3 aim = closestPointOnBlock(eye, targetPos);
        BlockHitResult hit = level.clip(new ClipContext(
                eye, aim, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player
        ));
        if (hit.getType() != HitResult.Type.BLOCK) return null;
        BlockPos hitPos = hit.getBlockPos();
        if (hitPos.equals(targetPos) || BaseAreaStore.shouldBlockBreak(hitPos)) return null;
        BlockState st = level.getBlockState(hitPos);
        if (st.is(BlockTags.LEAVES) || st.is(Blocks.VINE) || st.is(Blocks.WEEPING_VINES)
                || st.is(Blocks.TWISTING_VINES) || st.canBeReplaced()) {
            return hitPos.immutable();
        }
        return null;
    }

    /** Breaks {@code targetPos} for one client tick using the requested hotbar slot. */
    public static BreakResult tickBreak(Minecraft mc, BlockPos targetPos, int preferredHotbarSlot, double maxReach) {
        if (mc == null || mc.player == null || mc.level == null || mc.gameMode == null || targetPos == null) {
            return BreakResult.BLOCKED;
        }
        ClientLevel level = mc.level;
        LocalPlayer player = mc.player;

        if (level.getBlockState(targetPos).isAir()) {
            stop(mc);
            return BreakResult.BROKEN;
        }
        if (BaseAreaStore.shouldBlockBreak(targetPos)) {
            stop(mc);
            return BreakResult.BLOCKED;
        }
        if (!isWithinReach(player, targetPos, maxReach)) {
            stop(mc);
            return BreakResult.OUT_OF_REACH;
        }

        lastActiveTick = tickClock;

        if (preferredHotbarSlot >= 0 && preferredHotbarSlot < 9
                && player.getInventory().getSelectedSlot() != preferredHotbarSlot) {
            if (startedOnTarget) {
                stop(mc);
                lastActiveTick = tickClock;
            }
            player.getInventory().setSelectedSlot(preferredHotbarSlot);
            slotWaitTicks = 1;
            return BreakResult.IN_PROGRESS;
        }
        if (slotWaitTicks > 0) {
            slotWaitTicks--;
            return BreakResult.IN_PROGRESS;
        }

        if (activeTarget != null && !activeTarget.equals(targetPos)) {
            stop(mc);
            lastActiveTick = tickClock;
        }

        Vec3 eye = player.getEyePosition();
        Vec3 aimPoint = closestPointOnBlock(eye, targetPos);
        BotInventoryHelper.lookAt(player, aimPoint);
        Direction face = Direction.getApproximateNearest(
                eye.x - aimPoint.x,
                eye.y - aimPoint.y,
                eye.z - aimPoint.z
        );

        activeTarget = targetPos.immutable();
        if (!startedOnTarget || !mc.gameMode.isDestroying()) {
            mc.gameMode.startDestroyBlock(targetPos, face);
            startedOnTarget = true;
        } else {
            mc.gameMode.continueDestroyBlock(targetPos, face);
        }
        player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, false);

        if (level.getBlockState(targetPos).isAir()) {
            stop(mc);
            return BreakResult.BROKEN;
        }
        return BreakResult.IN_PROGRESS;
    }

    /** Test-only helper to simulate an active bot break lock without a full game world. */
    public static void setActiveForTest(BlockPos pos) {
        if (pos == null) {
            activeTarget = null;
            startedOnTarget = false;
            lastActiveTick = -100L;
        } else {
            activeTarget = pos.immutable();
            lastActiveTick = tickClock;
        }
    }
}
