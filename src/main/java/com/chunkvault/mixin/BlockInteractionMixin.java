package com.chunkvault.mixin;

import com.chunkvault.bot.BotBlockBreaker;
import com.chunkvault.save.ContainerDatabase;
import com.chunkvault.state.BaseAreaStore;
import com.chunkvault.state.LastInteraction;
import com.chunkvault.state.PlayerPlacementTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.BlockHitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(MultiPlayerGameMode.class)
public abstract class BlockInteractionMixin {

    @Inject(method = "startDestroyBlock", at = @At("HEAD"), cancellable = true)
    private void chunkvault$onStartDestroyBlock(BlockPos pos, Direction direction, CallbackInfoReturnable<Boolean> cir) {
        if (BaseAreaStore.shouldBlockBreak(pos)) {
            cir.setReturnValue(false);
        }
    }

    @Inject(method = "continueDestroyBlock", at = @At("HEAD"), cancellable = true)
    private void chunkvault$onContinueDestroyBlock(BlockPos pos, Direction direction, CallbackInfoReturnable<Boolean> cir) {
        if (BaseAreaStore.shouldBlockBreak(pos)) {
            cir.setReturnValue(false);
        }
    }

    @Inject(method = "stopDestroyBlock", at = @At("HEAD"), cancellable = true)
    private void chunkvault$onStopDestroyBlock(CallbackInfo ci) {
        if (BotBlockBreaker.shouldSuppressVanillaStop()) {
            ci.cancel();
        }
    }

    @Inject(method = "useItemOn", at = @At("HEAD"), cancellable = true)
    private void chunkvault$onUseItemOn(LocalPlayer player, InteractionHand hand, BlockHitResult hitResult,
                                        CallbackInfoReturnable<InteractionResult> cir) {
        if (BaseAreaStore.shouldBlockPortalIgnite(player, hand, hitResult)) {
            cir.setReturnValue(InteractionResult.FAIL);
            return;
        }
        LastInteraction.set(hitResult.getBlockPos());
    }

    @Inject(method = "useItemOn", at = @At("RETURN"))
    private void chunkvault$onUseItemOnReturn(LocalPlayer player, InteractionHand hand, BlockHitResult hitResult,
                                              CallbackInfoReturnable<InteractionResult> cir) {
        InteractionResult res = cir.getReturnValue();
        if (res == null || !res.consumesAction() || player == null || hitResult == null) {
            return;
        }
        ItemStack held = player.getItemInHand(hand);
        if (held.isEmpty() || !(held.getItem() instanceof BlockItem)) {
            return;
        }
        ClientLevel level = Minecraft.getInstance().level;
        if (level == null) {
            return;
        }
        String dim = level.dimension().identifier().toString();
        BlockPos clicked = hitResult.getBlockPos();
        BlockPos placed = clicked.relative(hitResult.getDirection());
        PlayerPlacementTracker.markPlaced(dim, clicked);
        PlayerPlacementTracker.markPlaced(dim, placed);
    }

    @Inject(method = "destroyBlock", at = @At("RETURN"))
    private void chunkvault$onDestroyBlock(BlockPos pos, CallbackInfoReturnable<Boolean> cir) {
        if (!Boolean.TRUE.equals(cir.getReturnValue()) || pos == null) {
            return;
        }
        ClientLevel level = Minecraft.getInstance().level;
        if (level == null) {
            return;
        }
        String dim = level.dimension().identifier().toString();
        PlayerPlacementTracker.markBroken(dim, pos);
        ContainerDatabase.removeAt(dim, pos);
        BaseAreaStore.state().removeBufferChest(pos);
    }
}
