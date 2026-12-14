package com.chunkvault.gui;

import com.chunkvault.Lang;
import com.chunkvault.state.WaypointStore;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Xaero-style waypoint create / edit modal dialog.
 */
public class WaypointEditScreen extends Screen {

    private static final int CARD_W = 312;
    private static final int CARD_H = 218;
    private static final Pattern INT_PATTERN = Pattern.compile("-?\\d+");

    private final MapScreen parent;
    private final WaypointStore.Waypoint editing;
    private final String dimension;

    private String valName;
    private String valX;
    private String valY;
    private String valZ;
    private int selectedColor;
    private boolean visible;
    private String error;
    private boolean updatingPaste;

    private EditBox boxName;
    private EditBox boxX;
    private EditBox boxY;
    private EditBox boxZ;

    private int myPosX0;
    private int myPosX1;
    private int myPosY0;
    private int myPosY1;

    private int swY0;
    private int swY1;
    private int swX0;
    private int visY0;
    private int visY1;
    private int visX0;
    private int visX1;

    private int btnY0;
    private int btnY1;
    private int saveX0;
    private int saveX1;
    private int delX0;
    private int delX1;
    private int cancelX0;
    private int cancelX1;

    public WaypointEditScreen(MapScreen parent, String dimension, int bx, int by, int bz) {
        super(Lang.c("wp.title_new"));
        this.parent = parent;
        this.editing = null;
        this.dimension = dimension;
        this.valName = Lang.s("wp.default_name");
        this.valX = String.valueOf(bx);
        this.valY = String.valueOf(by);
        this.valZ = String.valueOf(bz);
        this.selectedColor = WaypointStore.PRESET_COLORS[5];
        this.visible = true;
    }

    public WaypointEditScreen(MapScreen parent, WaypointStore.Waypoint wp) {
        super(Lang.c("wp.title_edit"));
        this.parent = parent;
        this.editing = wp;
        this.dimension = wp.dimension();
        this.valName = wp.name();
        this.valX = String.valueOf(wp.x());
        this.valY = String.valueOf(wp.y());
        this.valZ = String.valueOf(wp.z());
        this.selectedColor = wp.color();
        this.visible = wp.visible();
    }

    @Override
    protected void init() {
        super.init();
        int x0 = (this.width - CARD_W) / 2;
        int y0 = (this.height - CARD_H) / 2;
        int innerX = x0 + 14;
        int innerW = CARD_W - 28;

        boxName = new EditBox(this.font, innerX, y0 + 45, innerW, 18, Component.empty());
        boxName.setMaxLength(48);
        boxName.setValue(valName);
        boxName.setResponder(s -> valName = s);
        this.addRenderableWidget(boxName);

        int myPosW = 62;
        int gap = 6;
        int coordW = (innerW - myPosW - gap * 3) / 3;

        boxX = new EditBox(this.font, innerX, y0 + 82, coordW, 18, Component.empty());
        boxX.setMaxLength(40);
        boxX.setValue(valX);
        boxX.setResponder(this::onXChanged);
        this.addRenderableWidget(boxX);

        boxY = new EditBox(this.font, innerX + coordW + gap, y0 + 82, coordW, 18, Component.empty());
        boxY.setMaxLength(12);
        boxY.setValue(valY);
        boxY.setResponder(s -> {
            valY = s;
            error = null;
        });
        this.addRenderableWidget(boxY);

        boxZ = new EditBox(this.font, innerX + (coordW + gap) * 2, y0 + 82, coordW, 18, Component.empty());
        boxZ.setMaxLength(16);
        boxZ.setValue(valZ);
        boxZ.setResponder(s -> {
            valZ = s;
            error = null;
        });
        this.addRenderableWidget(boxZ);

        myPosX1 = innerX + innerW;
        myPosX0 = myPosX1 - myPosW;
        myPosY0 = y0 + 82;
        myPosY1 = myPosY0 + 18;

        swX0 = innerX;
        swY0 = y0 + 118;
        swY1 = swY0 + 16;

        visX0 = innerX;
        visX1 = innerX + innerW;
        visY0 = y0 + 142;
        visY1 = visY0 + 18;

        btnY0 = y0 + CARD_H - 28;
        btnY1 = y0 + CARD_H - 10;
        if (editing != null) {
            int bw = (innerW - 12) / 3;
            saveX0 = innerX;
            saveX1 = saveX0 + bw;
            delX0 = saveX1 + 6;
            delX1 = delX0 + bw;
            cancelX0 = delX1 + 6;
            cancelX1 = innerX + innerW;
        } else {
            int bw = (innerW - 8) / 2;
            saveX0 = innerX;
            saveX1 = saveX0 + bw;
            delX0 = 0;
            delX1 = 0;
            cancelX0 = saveX1 + 8;
            cancelX1 = innerX + innerW;
        }
        this.setInitialFocus(boxName);
    }

    private void onXChanged(String raw) {
        valX = raw;
        error = null;
        if (updatingPaste || raw == null) {
            return;
        }
        if (raw.contains(" ") || raw.contains(",") || raw.contains(";")) {
            List<String> nums = new ArrayList<>(3);
            Matcher m = INT_PATTERN.matcher(raw);
            while (m.find() && nums.size() < 4) {
                nums.add(m.group());
            }
            if (nums.size() == 2 || nums.size() == 3) {
                updatingPaste = true;
                try {
                    valX = nums.get(0);
                    boxX.setValue(valX);
                    if (nums.size() == 2) {
                        valZ = nums.get(1);
                        boxZ.setValue(valZ);
                    } else {
                        valY = nums.get(1);
                        boxY.setValue(valY);
                        valZ = nums.get(2);
                        boxZ.setValue(valZ);
                    }
                } finally {
                    updatingPaste = false;
                }
            }
        }
    }

    private void fillMyPos() {
        var player = Minecraft.getInstance().player;
        if (player == null) {
            return;
        }
        updatingPaste = true;
        try {
            valX = String.valueOf((int) Math.floor(player.getX()));
            valY = String.valueOf((int) Math.floor(player.getY()));
            valZ = String.valueOf((int) Math.floor(player.getZ()));
            boxX.setValue(valX);
            boxY.setValue(valY);
            boxZ.setValue(valZ);
            error = null;
        } finally {
            updatingPaste = false;
        }
    }

    private void trySave() {
        try {
            int x = Integer.parseInt(valX.trim());
            int z = Integer.parseInt(valZ.trim());
            int y;
            String rawY = valY == null ? "" : valY.trim();
            if (rawY.isEmpty()) {
                var player = Minecraft.getInstance().player;
                y = player != null ? (int) Math.floor(player.getY()) : 64;
            } else {
                y = Integer.parseInt(rawY);
            }
            String name = valName == null ? "" : valName.trim();
            if (editing != null) {
                WaypointStore.update(editing.id(), name, x, y, z, selectedColor, visible);
            } else {
                WaypointStore.Waypoint created = WaypointStore.add(dimension, name, x, y, z, selectedColor);
                if (!visible) {
                    WaypointStore.update(created.id(), name, x, y, z, selectedColor, false);
                }
            }
            if (parent != null) {
                parent.showToast(Lang.s("wp.saved", name.isEmpty() ? (x + ", " + z) : name));
            }
            Minecraft.getInstance().setScreenAndShow(parent);
        } catch (NumberFormatException ex) {
            error = Lang.s("area.input.err_number");
        }
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        g.fill(0, 0, this.width, this.height, 0xB8080A10);
        int x0 = (this.width - CARD_W) / 2;
        int y0 = (this.height - CARD_H) / 2;
        int x1 = x0 + CARD_W;
        int y1 = y0 + CARD_H;

        g.fill(x0 - 1, y0 - 1, x1 + 1, y1 + 1, 0xFF38D8FF);
        g.fill(x0, y0, x1, y1, 0xF5141822);

        g.centeredText(this.font, editing != null ? Lang.s("wp.title_edit") : Lang.s("wp.title_new"),
                this.width / 2, y0 + 8, 0xFFFFFFFF);
        String shortDim = dimension != null ? dimension.replace("minecraft:", "") : "overworld";
        g.centeredText(this.font, Lang.s("wp.dim_label", shortDim), this.width / 2, y0 + 20, 0xFF70809A);

        int innerX = x0 + 14;
        int innerW = CARD_W - 28;
        g.text(this.font, Lang.s("wp.name"), innerX, y0 + 34, 0xFF9AA4B8, false);
        int gap = 6;
        int coordW = (innerW - 62 - gap * 3) / 3;
        g.text(this.font, "X", innerX, y0 + 71, 0xFF9AA4B8, false);
        g.text(this.font, "Y", innerX + coordW + gap, y0 + 71, 0xFF9AA4B8, false);
        g.text(this.font, "Z", innerX + (coordW + gap) * 2, y0 + 71, 0xFF9AA4B8, false);
        drawBtn(g, myPosX0, myPosX1, myPosY0, myPosY1, Lang.s("wp.my_pos"), mouseX, mouseY, 0xFF223044, 0xFF324866);

        g.text(this.font, Lang.s("wp.color"), innerX, y0 + 106, 0xFF9AA4B8, false);
        int cell = 16;
        int swGap = 4;
        for (int i = 0; i < WaypointStore.PRESET_COLORS.length; i++) {
            int cx0 = swX0 + i * (cell + swGap);
            int c = WaypointStore.PRESET_COLORS[i];
            boolean sel = (c & 0xFFFFFF) == (selectedColor & 0xFFFFFF);
            boolean hov = mouseX >= cx0 && mouseX < cx0 + cell && mouseY >= swY0 && mouseY < swY1;
            g.fill(cx0 - 1, swY0 - 1, cx0 + cell + 1, swY1 + 1, sel ? 0xFFFFFFFF : (hov ? 0xFFB0B8CC : 0xFF2C3242));
            g.fill(cx0, swY0, cx0 + cell, swY1, c);
        }

        boolean visHov = mouseX >= visX0 && mouseX < visX1 && mouseY >= visY0 && mouseY < visY1;
        g.fill(visX0 - 1, visY0 - 1, visX1 + 1, visY1 + 1, visHov ? 0xFFFFFFFF : 0xFF3A4254);
        g.fill(visX0, visY0, visX1, visY1, visible ? 0xFF1A2F28 : 0xFF242430);
        String visTxt = Lang.s("wp.visible", visible ? Lang.s("common.on") : Lang.s("common.off"));
        g.centeredText(this.font, visTxt, (visX0 + visX1) / 2, visY0 + 5, visible ? 0xFF70FF90 : 0xFFCCCCCC);

        if (error != null) {
            g.centeredText(this.font, error, this.width / 2, y0 + 166, 0xFFFF6060);
        }

        drawBtn(g, saveX0, saveX1, btnY0, btnY1, Lang.s("wp.save"), mouseX, mouseY, 0xFF2E8B4E, 0xFF3FB365);
        if (editing != null) {
            drawBtn(g, delX0, delX1, btnY0, btnY1, Lang.s("wp.delete"), mouseX, mouseY, 0xFF8B2E2E, 0xFFB33F3F);
        }
        drawBtn(g, cancelX0, cancelX1, btnY0, btnY1, Lang.s("common.cancel"), mouseX, mouseY, 0xFF3A4254, 0xFF4E5870);

        super.extractRenderState(g, mouseX, mouseY, partialTick);
    }

    private void drawBtn(GuiGraphicsExtractor g, int x0, int x1, int y0, int y1, String txt,
                         int mx, int my, int bg, int bgHover) {
        boolean hov = mx >= x0 && mx < x1 && my >= y0 && my < y1;
        g.fill(x0 - 1, y0 - 1, x1 + 1, y1 + 1, hov ? 0xFFFFFFFF : 0xFF3A4254);
        g.fill(x0, y0, x1, y1, hov ? bgHover : bg);
        g.centeredText(this.font, txt, (x0 + x1) / 2, y0 + 5, 0xFFFFFFFF);
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean isDoubleClick) {
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            double mx = event.x();
            double my = event.y();
            if (mx >= myPosX0 && mx < myPosX1 && my >= myPosY0 && my < myPosY1) {
                UiSound.click();
                fillMyPos();
                return true;
            }
            if (my >= swY0 && my < swY1) {
                int cell = 16;
                int gap = 4;
                for (int i = 0; i < WaypointStore.PRESET_COLORS.length; i++) {
                    int cx0 = swX0 + i * (cell + gap);
                    if (mx >= cx0 && mx < cx0 + cell) {
                        UiSound.click();
                        selectedColor = WaypointStore.PRESET_COLORS[i];
                        return true;
                    }
                }
            }
            if (mx >= visX0 && mx < visX1 && my >= visY0 && my < visY1) {
                UiSound.click();
                visible = !visible;
                return true;
            }
            if (my >= btnY0 && my < btnY1) {
                if (mx >= saveX0 && mx < saveX1) {
                    UiSound.click();
                    trySave();
                    return true;
                }
                if (editing != null && mx >= delX0 && mx < delX1) {
                    UiSound.click();
                    WaypointStore.remove(editing.id());
                    if (parent != null) {
                        parent.showToast(Lang.s("wp.deleted", editing.name()));
                    }
                    Minecraft.getInstance().setScreenAndShow(parent);
                    return true;
                }
                if (mx >= cancelX0 && mx < cancelX1) {
                    UiSound.click();
                    this.onClose();
                    return true;
                }
            }
        }
        return super.mouseClicked(event, isDoubleClick);
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (event.key() == InputConstants.KEY_TAB) {
            boolean back = event.hasShiftDown();
            EditBox[] order = {boxName, boxX, boxY, boxZ};
            int cur = -1;
            for (int i = 0; i < order.length; i++) {
                if (order[i].isFocused()) {
                    cur = i;
                    break;
                }
            }
            int next = cur < 0 ? 0 : Math.floorMod(cur + (back ? -1 : 1), order.length);
            for (EditBox b : order) {
                b.setFocused(false);
            }
            order[next].setFocused(true);
            this.setFocused(order[next]);
            return true;
        }
        if (event.key() == InputConstants.KEY_RETURN || event.key() == InputConstants.KEY_NUMPADENTER) {
            UiSound.click();
            trySave();
            return true;
        }
        if (event.key() == InputConstants.KEY_ESCAPE) {
            this.onClose();
            return true;
        }
        return super.keyPressed(event);
    }

    @Override
    public void onClose() {
        Minecraft.getInstance().setScreenAndShow(parent);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
