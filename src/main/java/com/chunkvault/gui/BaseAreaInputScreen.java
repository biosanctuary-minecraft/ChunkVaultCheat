package com.chunkvault.gui;

import com.chunkvault.Lang;
import com.chunkvault.bot.BaseScanner;
import com.chunkvault.state.BaseAreaStore;
import com.chunkvault.state.ChunkVaultSettings;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

/**
 * Coordinate input dialog for adding a Base Zone (corners or center + block radius),
 * matching ChunkVault's dark card aesthetic with an emerald accent.
 */
public class BaseAreaInputScreen extends Screen {
    private static final int CARD_W = 330;
    private static final int CARD_H = 228;
    private static final int ACCENT = 0xFF50E088;

    private final Screen parent;
    private boolean radiusMode;
    private EditBox nameBox;
    private EditBox x1Box, z1Box, x2Box, z2Box;
    private EditBox cxBox, czBox, radiusBox;
    private String errorMsg = "";

    private int cardX0, cardY0;
    private int modeCornersX0, modeCornersX1, modeRadiusX0, modeRadiusX1, modeY0, modeY1;
    private int myPosX0, myPosX1, myPosY0, myPosY1;
    private int okX0, okX1, cancelX0, cancelX1, btnY0, btnY1;

    public BaseAreaInputScreen(Screen parent) {
        super(Lang.c("base.input.title"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        super.init();
        Minecraft mc = Minecraft.getInstance();
        String dim = mc.level != null ? mc.level.dimension().identifier().toString() : "minecraft:overworld";
        cardX0 = (this.width - CARD_W) / 2;
        cardY0 = (this.height - CARD_H) / 2;

        String defaultName = BaseAreaStore.state().nextZoneName("База", dim);
        int px = mc.player != null ? (int) Math.floor(mc.player.getX()) : 0;
        int pz = mc.player != null ? (int) Math.floor(mc.player.getZ()) : 0;

        String prevName = nameBox != null ? nameBox.getValue() : defaultName;
        String prevX1 = x1Box != null ? x1Box.getValue() : Integer.toString(px - 64);
        String prevZ1 = z1Box != null ? z1Box.getValue() : Integer.toString(pz - 64);
        String prevX2 = x2Box != null ? x2Box.getValue() : Integer.toString(px + 64);
        String prevZ2 = z2Box != null ? z2Box.getValue() : Integer.toString(pz + 64);
        String prevCx = cxBox != null ? cxBox.getValue() : Integer.toString(px);
        String prevCz = czBox != null ? czBox.getValue() : Integer.toString(pz);
        String prevR = radiusBox != null ? radiusBox.getValue() : "64";

        nameBox = addRenderableWidget(new EditBox(this.font, cardX0 + 14, cardY0 + 36, CARD_W - 28, 18,
                Component.literal("name")));
        nameBox.setMaxLength(32);
        nameBox.setValue(prevName);

        modeY0 = cardY0 + 62;
        modeY1 = modeY0 + 18;
        int halfW = (CARD_W - 34) / 2;
        modeCornersX0 = cardX0 + 14;
        modeCornersX1 = modeCornersX0 + halfW;
        modeRadiusX0 = modeCornersX1 + 6;
        modeRadiusX1 = modeRadiusX0 + halfW;

        int fieldW = (CARD_W - 40) / 2;
        int leftX = cardX0 + 14;
        int rightX = cardX0 + 14 + fieldW + 12;
        int row1Y = cardY0 + 100;
        int row2Y = cardY0 + 138;

        x1Box = addRenderableWidget(new EditBox(this.font, leftX, row1Y, fieldW, 18, Component.literal("x1")));
        z1Box = addRenderableWidget(new EditBox(this.font, rightX, row1Y, fieldW, 18, Component.literal("z1")));
        x2Box = addRenderableWidget(new EditBox(this.font, leftX, row2Y, fieldW, 18, Component.literal("x2")));
        z2Box = addRenderableWidget(new EditBox(this.font, rightX, row2Y, fieldW, 18, Component.literal("z2")));
        x1Box.setValue(prevX1);
        z1Box.setValue(prevZ1);
        x2Box.setValue(prevX2);
        z2Box.setValue(prevZ2);

        cxBox = addRenderableWidget(new EditBox(this.font, leftX, row1Y, fieldW, 18, Component.literal("cx")));
        czBox = addRenderableWidget(new EditBox(this.font, rightX, row1Y, fieldW, 18, Component.literal("cz")));
        radiusBox = addRenderableWidget(new EditBox(this.font, leftX, row2Y, fieldW, 18, Component.literal("radius")));
        cxBox.setValue(prevCx);
        czBox.setValue(prevCz);
        radiusBox.setValue(prevR);

        myPosX0 = rightX;
        myPosX1 = rightX + fieldW;
        myPosY0 = row2Y;
        myPosY1 = row2Y + 18;

        btnY0 = cardY0 + CARD_H - 30;
        btnY1 = btnY0 + 20;
        cancelX0 = cardX0 + 14;
        cancelX1 = cancelX0 + 110;
        okX1 = cardX0 + CARD_W - 14;
        okX0 = okX1 - 120;

        syncVisibility();
    }

    private void syncVisibility() {
        x1Box.setVisible(!radiusMode);
        x1Box.active = !radiusMode;
        z1Box.setVisible(!radiusMode);
        z1Box.active = !radiusMode;
        x2Box.setVisible(!radiusMode);
        x2Box.active = !radiusMode;
        z2Box.setVisible(!radiusMode);
        z2Box.active = !radiusMode;
        cxBox.setVisible(radiusMode);
        cxBox.active = radiusMode;
        czBox.setVisible(radiusMode);
        czBox.active = radiusMode;
        radiusBox.setVisible(radiusMode);
        radiusBox.active = radiusMode;
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        g.fill(0, 0, this.width, this.height, 0xAA000000);

        g.fill(cardX0 - 1, cardY0 - 1, cardX0 + CARD_W + 1, cardY0 + CARD_H + 1, 0xFF2D5944);
        g.fill(cardX0, cardY0, cardX0 + CARD_W, cardY0 + CARD_H, 0xFF141820);
        g.fill(cardX0, cardY0, cardX0 + CARD_W, cardY0 + 2, ACCENT);

        g.text(this.font, Lang.s("base.input.title"), cardX0 + 14, cardY0 + 9, ACCENT, true);
        g.text(this.font, Lang.s("base.input.name"), cardX0 + 14, cardY0 + 25, 0xFFB8C4D4, false);

        drawTabBtn(g, modeCornersX0, modeY0, modeCornersX1, modeY1, Lang.s("area.input.mode_corners"), !radiusMode, mouseX, mouseY);
        drawTabBtn(g, modeRadiusX0, modeY0, modeRadiusX1, modeY1, Lang.s("area.input.mode_radius"), radiusMode, mouseX, mouseY);

        int fieldW = (CARD_W - 40) / 2;
        int leftX = cardX0 + 14;
        int rightX = cardX0 + 14 + fieldW + 12;
        if (!radiusMode) {
            g.text(this.font, Lang.s("area.input.x1"), leftX, cardY0 + 89, 0xFFAAB4C4, false);
            g.text(this.font, Lang.s("area.input.z1"), rightX, cardY0 + 89, 0xFFAAB4C4, false);
            g.text(this.font, Lang.s("area.input.x2"), leftX, cardY0 + 127, 0xFFAAB4C4, false);
            g.text(this.font, Lang.s("area.input.z2"), rightX, cardY0 + 127, 0xFFAAB4C4, false);
        } else {
            g.text(this.font, Lang.s("area.input.center_x"), leftX, cardY0 + 89, 0xFFAAB4C4, false);
            g.text(this.font, Lang.s("area.input.center_z"), rightX, cardY0 + 89, 0xFFAAB4C4, false);
            g.text(this.font, Lang.s("base.input.radius"), leftX, cardY0 + 127, 0xFFAAB4C4, false);
            drawStyledButton(g, myPosX0, myPosY0, myPosX1, myPosY1, Lang.s("base.input.my_pos"),
                    0xFF284359, 0xFF345875, mouseX, mouseY);
        }

        if (!errorMsg.isEmpty()) {
            g.text(this.font, errorMsg, cardX0 + 14, btnY0 - 15, 0xFFFF6666, false);
        }

        drawStyledButton(g, cancelX0, btnY0, cancelX1, btnY1, Lang.s("common.cancel"),
                0xFF333944, 0xFF47505E, mouseX, mouseY);
        drawStyledButton(g, okX0, btnY0, okX1, btnY1, Lang.s("base.input.save"),
                0xFF1F7A4D, 0xFF2AA367, mouseX, mouseY);

        super.extractRenderState(g, mouseX, mouseY, partialTick);
    }

    private void drawTabBtn(GuiGraphicsExtractor g, int x0, int y0, int x1, int y1,
                            String label, boolean active, int mx, int my) {
        int bg = active ? 0xFF1F6E48 : 0xFF242B35;
        int hover = active ? 0xFF288E5E : 0xFF323C4A;
        drawStyledButton(g, x0, y0, x1, y1, label, bg, hover, mx, my);
    }

    private void drawStyledButton(GuiGraphicsExtractor g, int x0, int y0, int x1, int y1,
                                  String label, int bg, int bgHover, int mx, int my) {
        boolean hovered = mx >= x0 && mx < x1 && my >= y0 && my < y1;
        g.fill(x0, y0, x1, y1, hovered ? bgHover : bg);
        g.centeredText(this.font, this.font.plainSubstrByWidth(label, (x1 - x0) - 8),
                (x0 + x1) / 2, y0 + (y1 - y0 - 8) / 2, 0xFFFFFFFF);
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean isDoubleClick) {
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            double mx = event.x();
            double my = event.y();
            if (mx >= modeCornersX0 && mx < modeCornersX1 && my >= modeY0 && my < modeY1) {
                UiSound.click();
                radiusMode = false;
                errorMsg = "";
                syncVisibility();
                return true;
            }
            if (mx >= modeRadiusX0 && mx < modeRadiusX1 && my >= modeY0 && my < modeY1) {
                UiSound.click();
                radiusMode = true;
                errorMsg = "";
                syncVisibility();
                return true;
            }
            if (radiusMode && mx >= myPosX0 && mx < myPosX1 && my >= myPosY0 && my < myPosY1) {
                UiSound.click();
                Minecraft mc = Minecraft.getInstance();
                if (mc.player != null) {
                    cxBox.setValue(Integer.toString((int) Math.floor(mc.player.getX())));
                    czBox.setValue(Integer.toString((int) Math.floor(mc.player.getZ())));
                }
                return true;
            }
            if (mx >= cancelX0 && mx < cancelX1 && my >= btnY0 && my < btnY1) {
                UiSound.click();
                onClose();
                return true;
            }
            if (mx >= okX0 && mx < okX1 && my >= btnY0 && my < btnY1) {
                UiSound.click();
                applyAndClose();
                return true;
            }
        }
        return super.mouseClicked(event, isDoubleClick);
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (event.isEscape()) {
            onClose();
            return true;
        }
        if (event.key() == InputConstants.KEY_RETURN || event.key() == 335) {
            applyAndClose();
            return true;
        }
        return super.keyPressed(event);
    }

    private void applyAndClose() {
        Minecraft mc = Minecraft.getInstance();
        String dim = mc.level != null ? mc.level.dimension().identifier().toString() : "minecraft:overworld";
        String zoneName = nameBox.getValue() != null ? nameBox.getValue().trim() : "";

        try {
            BaseAreaStore.BaseZone added;
            if (!radiusMode) {
                int x1 = Integer.parseInt(x1Box.getValue().trim());
                int z1 = Integer.parseInt(z1Box.getValue().trim());
                int x2 = Integer.parseInt(x2Box.getValue().trim());
                int z2 = Integer.parseInt(z2Box.getValue().trim());
                added = BaseAreaStore.addZoneFromBlocks(dim, zoneName, x1, z1, x2, z2);
            } else {
                int cx = Integer.parseInt(cxBox.getValue().trim());
                int cz = Integer.parseInt(czBox.getValue().trim());
                int r = Integer.parseInt(radiusBox.getValue().trim());
                if (r < 8 || r > 20000) {
                    errorMsg = Lang.s("base.input.bad_radius");
                    return;
                }
                added = BaseAreaStore.addZoneRadius(dim, zoneName, cx, cz, r);
            }
            if (parent instanceof MapScreen mapScreen && added != null) {
                mapScreen.showToast(Lang.s("base.toast.added", added.name()));
            }
            if (ChunkVaultSettings.get().botAutoScanBase()) {
                BaseScanner.scanNow(mc, false);
            }
            onClose();
        } catch (NumberFormatException e) {
            errorMsg = Lang.s("area.input.invalid");
        }
    }

    @Override
    public void onClose() {
        Minecraft.getInstance().setScreenAndShow(parent);
    }
}
