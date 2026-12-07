package com.chunkvault.mixin;

import com.chunkvault.Lang;
import com.chunkvault.gui.CenterToastOverlay;
import com.chunkvault.gui.UiSound;
import com.chunkvault.save.WorldSaveManager;
import com.chunkvault.state.AreaPlan;
import com.chunkvault.state.BaseAreaStore;
import com.chunkvault.state.ChunkVaultSettings;
import com.chunkvault.state.LastInteraction;
import com.chunkvault.state.RecordingState;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.AbstractFurnaceMenu;
import net.minecraft.world.inventory.BrewingStandMenu;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.CrafterMenu;
import net.minecraft.world.inventory.DispenserMenu;
import net.minecraft.world.inventory.HopperMenu;
import net.minecraft.world.inventory.ShulkerBoxMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.EnderChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(AbstractContainerScreen.class)
public abstract class ContainerCaptureMixin {

    @Shadow
    protected AbstractContainerMenu menu;

    @Shadow
    @Final
    protected int imageWidth;

    @Shadow
    @Final
    protected int imageHeight;

    @Shadow
    protected int leftPos;

    @Shadow
    protected int topPos;

    @Unique
    private boolean chunkvault$checked;

    @Unique
    private BlockPos chunkvault$targetPos;

    @Unique
    private BlockPos chunkvault$bufferPos;

    @Unique
    private BlockPos chunkvault$bufferOtherHalf;

    @Unique
    private String chunkvault$bufferDim;

    @Unique
    private boolean chunkvault$consumedBufferPress;

    @Inject(method = "init", at = @At("HEAD"))
    private void chunkvault$onContainerOpened(CallbackInfo ci) {
        if (chunkvault$checked) {
            return;
        }
        chunkvault$checked = true;

        BlockPos pos = LastInteraction.consumeRecent();
        Minecraft client = Minecraft.getInstance();
        if (pos == null && this.menu instanceof ChestMenu
                && client.hitResult instanceof BlockHitResult bhr
                && bhr.getType() == HitResult.Type.BLOCK) {
            pos = bhr.getBlockPos();
        }
        if (pos == null || client.player == null || client.level == null
                || client.player.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5) > 64.0) {
            return;
        }

        if (this.menu instanceof ChestMenu) {
            BlockState state = client.level.getBlockState(pos);
            BlockEntity be = client.level.getBlockEntity(pos);
            if (!(be instanceof EnderChestBlockEntity)
                    && (state.getBlock() instanceof ChestBlock || state.getBlock() instanceof BarrelBlock)) {
                chunkvault$bufferPos = pos.immutable();
                BlockPos other = findOtherHalf(client.level, state, pos);
                chunkvault$bufferOtherHalf = other != null ? other.immutable() : null;
                chunkvault$bufferDim = client.level.dimension().identifier().toString();
            }
        }

        ChunkVaultSettings settings = ChunkVaultSettings.get();
        ChunkVaultSettings.ContainerCategory category = categoryOf(this.menu);
        boolean canCaptureAny = (settings.saveContainers() && category != null && settings.isContainerEnabled(category))
                || (settings.saveEnderChest() && this.menu instanceof ChestMenu);
        if (!RecordingState.get().isActive() || !canCaptureAny) {
            return;
        }
        chunkvault$targetPos = pos.immutable();
    }

    @Unique
    private int[] chunkvault$bufferBtnRect(Font font) {
        String label = Lang.s("bot.chest.buffer_btn");
        int btnW = Math.max(58, font.width(label) + 20);
        int btnH = 16;
        int bx;
        int by;
        if (this.topPos >= btnH + 4) {
            bx = this.leftPos + this.imageWidth - btnW;
            by = this.topPos - btnH - 2;
        } else {
            bx = this.leftPos + this.imageWidth + 4;
            by = this.topPos + 2;
        }
        return new int[]{bx, by, btnW, btnH};
    }

    @Inject(method = "extractRenderState", at = @At("TAIL"))
    private void chunkvault$renderBufferButton(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick, CallbackInfo ci) {
        if (chunkvault$bufferPos == null || chunkvault$bufferDim == null) {
            return;
        }
        Font font = Minecraft.getInstance().font;
        int[] rect = chunkvault$bufferBtnRect(font);
        int bx = rect[0];
        int by = rect[1];
        int btnW = rect[2];
        int btnH = rect[3];
        boolean hovered = mouseX >= bx && mouseX < bx + btnW && mouseY >= by && mouseY < by + btnH;
        boolean active = BaseAreaStore.state().isBufferChest(chunkvault$bufferPos, chunkvault$bufferOtherHalf);

        int border = active ? 0xFF55FF99 : (hovered ? 0xFF7B85A3 : 0xFF4F576E);
        int bg = active
                ? (hovered ? 0xFF28A462 : 0xFF1E844C)
                : (hovered ? 0xFF333A4D : 0xFF212634);
        int dot = active ? 0xFF7BFFB5 : 0xFF757E94;
        int textColor = active ? 0xFFFFFFFF : 0xFFD0D6E4;

        g.fill(bx, by, bx + btnW, by + btnH, border);
        g.fill(bx + 1, by + 1, bx + btnW - 1, by + btnH - 1, bg);
        int dotY = by + (btnH - 4) / 2;
        g.fill(bx + 5, dotY, bx + 9, dotY + 4, dot);
        String label = Lang.s("bot.chest.buffer_btn");
        g.centeredText(font, label, bx + 12 + (btnW - 15) / 2, by + (btnH - 8) / 2, textColor);
    }

    @Inject(method = "mouseClicked", at = @At("HEAD"), cancellable = true)
    private void chunkvault$onMouseClicked(MouseButtonEvent event, boolean isDoubleClick, CallbackInfoReturnable<Boolean> cir) {
        if (chunkvault$bufferPos == null || chunkvault$bufferDim == null) {
            return;
        }
        if (event.button() != InputConstants.MOUSE_BUTTON_LEFT) {
            return;
        }
        Font font = Minecraft.getInstance().font;
        int[] rect = chunkvault$bufferBtnRect(font);
        int bx = rect[0];
        int by = rect[1];
        int btnW = rect[2];
        int btnH = rect[3];
        if (event.x() >= bx && event.x() < bx + btnW && event.y() >= by && event.y() < by + btnH) {
            BaseAreaStore.state().toggleBufferChest(chunkvault$bufferPos, chunkvault$bufferOtherHalf, chunkvault$bufferDim);
            UiSound.click();
            chunkvault$consumedBufferPress = true;
            cir.setReturnValue(true);
        }
    }

    @Inject(method = "mouseReleased", at = @At("HEAD"), cancellable = true)
    private void chunkvault$onMouseReleased(MouseButtonEvent event, CallbackInfoReturnable<Boolean> cir) {
        if (chunkvault$consumedBufferPress && event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            chunkvault$consumedBufferPress = false;
            cir.setReturnValue(true);
        }
    }

    @Inject(method = "removed", at = @At("HEAD"))
    private void chunkvault$onContainerClosed(CallbackInfo ci) {
        chunkvault$consumedBufferPress = false;
        try {
            chunkvault$capture();
        } catch (Throwable t) {
            System.err.println("[ChunkVault] Container capture failed: " + t);
            t.printStackTrace();
        }
    }

    private void chunkvault$capture() {
        BlockPos pos = chunkvault$targetPos;
        chunkvault$targetPos = null;
        ChunkVaultSettings settings = ChunkVaultSettings.get();
        ChunkVaultSettings.ContainerCategory category = categoryOf(this.menu);
        if (!RecordingState.get().isActive() || pos == null) {
            return;
        }

        Minecraft client = Minecraft.getInstance();
        ClientLevel level = client.level;
        WorldSaveManager manager = RecordingState.get().saveManager();
        if (level == null || manager == null) {
            return;
        }

        Container source = sourceContainer(this.menu);
        if (source == null) {
            return;
        }
        int sourceSize = source.getContainerSize();

        BlockEntity primary = level.getBlockEntity(pos);
        BlockState state = level.getBlockState(pos);
        if (primary instanceof EnderChestBlockEntity) {
            if (sourceSize != 27) {
                return;
            }
            if (settings.saveEnderChest() && client.player != null) {
                copyItems(source, 0, client.player.getEnderChestInventory(), 0, 27);
            }
            if ((settings.saveContainers() && settings.isContainerEnabled(ChunkVaultSettings.ContainerCategory.CHESTS))
                    || settings.saveEnderChest()) {
                manager.rememberEnderChest(level, primary, source);
                manager.notifyChestCaptured();
                if (client.player != null) {
                    int filled = 0;
                    for (int i = 0; i < 27; i++) {
                        if (!source.getItem(i).isEmpty()) {
                            filled++;
                        }
                    }
                    chunkvault$notifySaved(client, settings, state, pos, filled, 27);
                }
            }
            return;
        }

        if (category == null || !settings.saveContainers() || !settings.isContainerEnabled(category)) {
            return;
        }
        if (!(primary instanceof Container primaryContainer)) {
            return;
        }
        int half = primaryContainer.getContainerSize();
        String dim = level.dimension().identifier().toString();

        if (state.getBlock() instanceof ChestBlock) {
            ChestType chestType = state.getValue(ChestBlock.TYPE);
            if (chestType == ChestType.SINGLE) {
                if (sourceSize != half) {
                    return;
                }
                if (!AreaPlan.allowsBlock(dim, pos.getX(), pos.getZ())) {
                    return;
                }
                copyItems(source, 0, primaryContainer, 0, half);
                manager.rememberContainer(level, primary);
            } else {
                BlockPos otherPos = findOtherHalf(level, state, pos);
                BlockEntity other = otherPos == null ? null : level.getBlockEntity(otherPos);
                if (other instanceof Container otherContainer) {
                    if (sourceSize != half * 2) {
                        return;
                    }
                    boolean primaryAllowed = AreaPlan.allowsBlock(dim, pos.getX(), pos.getZ());
                    boolean otherAllowed = AreaPlan.allowsBlock(dim, otherPos.getX(), otherPos.getZ());
                    if (!primaryAllowed && !otherAllowed) {
                        return;
                    }
                    boolean primaryIsFirst = chestType == ChestType.RIGHT;
                    BlockEntity firstBe = primaryIsFirst ? primary : other;
                    BlockEntity secondBe = primaryIsFirst ? other : primary;
                    Container firstContainer = primaryIsFirst ? primaryContainer : otherContainer;
                    Container secondContainer = primaryIsFirst ? otherContainer : primaryContainer;
                    copyItems(source, 0, firstContainer, 0, half);
                    copyItems(source, half, secondContainer, 0, half);
                    manager.rememberContainer(level, firstBe);
                    manager.rememberContainer(level, secondBe);
                    resaveChunkContaining(level, manager, otherPos);
                } else {
                    if (sourceSize != half) {
                        return;
                    }
                    if (!AreaPlan.allowsBlock(dim, pos.getX(), pos.getZ())) {
                        return;
                    }
                    copyItems(source, 0, primaryContainer, 0, half);
                    manager.rememberContainer(level, primary);
                }
            }
        } else {
            if (!AreaPlan.allowsBlock(dim, pos.getX(), pos.getZ())) {
                return;
            }
            copyItems(source, 0, primaryContainer, 0, Math.min(sourceSize, half));
            manager.rememberContainer(level, primary);
        }

        manager.notifyChestCaptured();
        resaveChunkContaining(level, manager, pos);

        if (client.player != null) {
            int filled = 0;
            for (int i = 0; i < sourceSize; i++) {
                if (!source.getItem(i).isEmpty()) {
                    filled++;
                }
            }
            chunkvault$notifySaved(client, settings, state, pos, filled, sourceSize);
        }
    }

    private static void chunkvault$notifySaved(Minecraft client, ChunkVaultSettings settings,
                                               BlockState state, BlockPos pos, int filled, int total) {
        if (client.player == null) {
            return;
        }
        ChunkVaultSettings.ContainerNotifyMode mode = settings.containerNotifyMode();
        if (mode == ChunkVaultSettings.ContainerNotifyMode.OFF) {
            return;
        }
        if (mode == ChunkVaultSettings.ContainerNotifyMode.SCREEN) {
            CenterToastOverlay.show(Lang.s("chest.saved", state.getBlock().getName().getString(),
                    pos.getX(), pos.getY(), pos.getZ(), filled, total));
            return;
        }
        client.player.sendSystemMessage(Component.literal("§a[ChunkVault] ").append(
                Lang.c("chest.saved", state.getBlock().getName(),
                        pos.getX(), pos.getY(), pos.getZ(), filled, total)));
    }

    private static void copyItems(Container from, int fromStart, Container to, int toStart, int count) {
        for (int i = 0; i < count; i++) {
            try {
                to.setItem(toStart + i, from.getItem(fromStart + i).copy());
            } catch (Throwable t) {
                System.err.println("[ChunkVault] Failed to copy slot " + (toStart + i) + ": " + t);
            }
        }
    }

    private static ChunkVaultSettings.ContainerCategory categoryOf(AbstractContainerMenu m) {
        if (m instanceof ChestMenu) {
            return ChunkVaultSettings.ContainerCategory.CHESTS;
        }
        if (m instanceof ShulkerBoxMenu) {
            return ChunkVaultSettings.ContainerCategory.SHULKERS;
        }
        if (m instanceof HopperMenu) {
            return ChunkVaultSettings.ContainerCategory.HOPPERS;
        }
        if (m instanceof DispenserMenu) {
            return ChunkVaultSettings.ContainerCategory.DISPENSERS;
        }
        if (m instanceof AbstractFurnaceMenu) {
            return ChunkVaultSettings.ContainerCategory.FURNACES;
        }
        if (m instanceof BrewingStandMenu) {
            return ChunkVaultSettings.ContainerCategory.BREWING;
        }
        if (m instanceof CrafterMenu) {
            return ChunkVaultSettings.ContainerCategory.CRAFTERS;
        }
        return null;
    }

    private static Container sourceContainer(AbstractContainerMenu m) {
        if (m instanceof ChestMenu chestMenu) {
            return chestMenu.getContainer();
        }
        for (Slot slot : m.slots) {
            if (!(slot.container instanceof Inventory)) {
                return slot.container;
            }
        }
        return null;
    }

    private static BlockPos findOtherHalf(ClientLevel level, BlockState state, BlockPos pos) {
        if (state.getBlock() instanceof ChestBlock) {
            if (state.getValue(ChestBlock.TYPE) == ChestType.SINGLE) {
                return null;
            }
            return pos.relative(ChestBlock.getConnectedDirection(state));
        }
        return null;
    }

    private static void resaveChunkContaining(ClientLevel level, WorldSaveManager manager, BlockPos pos) {
        var chunk = level.getChunk(pos);
        if (chunk instanceof LevelChunk levelChunk) {
            manager.saveChunk(level, levelChunk);
        }
    }
}
