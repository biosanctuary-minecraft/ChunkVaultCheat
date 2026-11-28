package com.example.friendlocator.gui;

import com.example.friendlocator.FriendLocatorClient;
import com.example.friendlocator.config.FriendConfig;
import com.example.friendlocator.render.FriendHud;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

import java.util.Locale;

/**
 * Отдельный экран редактирования позиции и масштаба панелей HUD поверх игрового мира
 * (по аналогии с MinimapLayoutScreen в ChunkVault).
 */
public class HudLayoutScreen extends Screen {

    private final Screen parent;

    private enum DragTarget { NONE, MAIN, HP }
    private DragTarget dragTarget = DragTarget.NONE;
    private double grabDX;
    private double grabDY;

    private int barX0, barY0, barX1, barY1;
    private int btnY0, btnY1;
    private int minusX0, minusX1;
    private int valX0, valX1;
    private int plusX0, plusX1;
    private int resetX0, resetX1;
    private int doneX0, doneX1;

    public HudLayoutScreen(Screen parent) {
        super(Component.literal("Позиция HUD"));
        this.parent = parent;
    }

    private static float snapScale(float v) {
        return Math.max(0.5f, Math.min(3.0f, Math.round(v * 4.0f) / 4.0f));
    }

    private static void stepScale(int dir) {
        FriendConfig cfg = FriendLocatorClient.config;
        cfg.hudScale = snapScale(cfg.hudScale + dir * 0.25f);
        cfg.save();
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        // Лёгкое затемнение, чтобы хорошо видеть игровой мир и положение HUD
        g.fill(0, 0, this.width, this.height, 0x55080A0F);

        FriendConfig cfg = FriendLocatorClient.config;
        FriendHud.drawMain(g, this.minecraft, true);
        if (FriendConfig.LAYOUT_SEPARATE.equals(cfg.layout)) {
            FriendHud.drawHp(g, this.minecraft, true);
        } else {
            FriendHud.clearHpBounds();
        }

        // Компактная плавающая карточка управления внизу по центру
        int barW = Math.min(this.width - 16, 380);
        int barH = 44;
        barX0 = (this.width - barW) / 2;
        barX1 = barX0 + barW;
        barY1 = this.height - 12;
        barY0 = barY1 - barH;

        g.fill(barX0 - 1, barY0 - 1, barX1 + 1, barY1 + 1, 0xFF3A3A48);
        g.fill(barX0, barY0, barX1, barY1, 0xEB14161C);

        String hint = FriendConfig.LAYOUT_SEPARATE.equals(cfg.layout)
                ? "Перетащите панели HUD и HP мышью • Колесо — масштаб"
                : "Перетащите панель HUD мышью • Колесо — масштаб";
        g.centeredText(this.font, hint, this.width / 2, barY0 + 5, 0xFFB8C0D0);

        btnY0 = barY0 + 20;
        btnY1 = barY1 - 5;
        int x = barX0 + 8;

        String scaleLbl = "Масштаб:";
        g.text(this.font, scaleLbl, x, btnY0 + 5, 0xFF9AA0B0, true);
        x += this.font.width(scaleLbl) + 6;

        minusX0 = x;
        minusX1 = x + 18;
        drawStepBtn(g, minusX0, minusX1, btnY0, btnY1, "-", mouseX, mouseY, cfg.hudScale > 0.501f);
        x = minusX1 + 2;

        String scaleVal = String.format(Locale.US, "%.2fx", cfg.hudScale);
        int valW = Math.max(44, this.font.width(scaleVal) + 10);
        valX0 = x;
        valX1 = x + valW;
        boolean valHover = mouseX >= valX0 && mouseX < valX1 && mouseY >= btnY0 && mouseY < btnY1;
        g.fill(valX0, btnY0, valX1, btnY1, valHover ? 0xFFFFFFFF : 0xFF3A3E4C);
        g.fill(valX0 + 1, btnY0 + 1, valX1 - 1, btnY1 - 1, 0xFF141720);
        g.centeredText(this.font, scaleVal, (valX0 + valX1) / 2, btnY0 + 5, 0xFFE0F4FF);
        x = valX1 + 2;

        plusX0 = x;
        plusX1 = x + 18;
        drawStepBtn(g, plusX0, plusX1, btnY0, btnY1, "+", mouseX, mouseY, cfg.hudScale < 2.999f);

        String doneTxt = "Готово";
        int doneW = Math.max(58, this.font.width(doneTxt) + 16);
        doneX1 = barX1 - 8;
        doneX0 = doneX1 - doneW;
        drawActionBtn(g, doneX0, doneX1, btnY0, btnY1, doneTxt, mouseX, mouseY,
                0xFF50C878, 0xFF1F5236, 0xFF2D6B48, 0xFF90FFB0);

        String resetTxt = "Сброс";
        int resetW = Math.max(52, this.font.width(resetTxt) + 14);
        resetX1 = doneX0 - 5;
        resetX0 = resetX1 - resetW;
        drawActionBtn(g, resetX0, resetX1, btnY0, btnY1, resetTxt, mouseX, mouseY,
                0xFF9A3838, 0xFF4A2020, 0xFF6B2C2C, 0xFFFFB0B0);

        super.extractRenderState(g, mouseX, mouseY, partialTick);
    }

    private void drawStepBtn(GuiGraphicsExtractor g, int x0, int x1, int y0, int y1,
                             String label, int mouseX, int mouseY, boolean enabled) {
        boolean hover = enabled && mouseX >= x0 && mouseX < x1 && mouseY >= y0 && mouseY < y1;
        g.fill(x0, y0, x1, y1, !enabled ? 0xFF282C36 : (hover ? 0xFFFFFFFF : 0xFF3B6E80));
        g.fill(x0 + 1, y0 + 1, x1 - 1, y1 - 1, !enabled ? 0xFF181A22 : (hover ? 0xFF284858 : 0xFF1A2E3A));
        g.centeredText(this.font, label, (x0 + x1) / 2, y0 + 5, enabled ? 0xFFFFFFFF : 0xFF555B6A);
    }

    private void drawActionBtn(GuiGraphicsExtractor g, int x0, int x1, int y0, int y1,
                               String label, int mouseX, int mouseY,
                               int border, int bg, int bgHover, int textCol) {
        boolean hover = mouseX >= x0 && mouseX < x1 && mouseY >= y0 && mouseY < y1;
        g.fill(x0, y0, x1, y1, hover ? 0xFFFFFFFF : border);
        g.fill(x0 + 1, y0 + 1, x1 - 1, y1 - 1, hover ? bgHover : bg);
        g.centeredText(this.font, label, (x0 + x1) / 2, y0 + 5, textCol);
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean isDoubleClick) {
        if (event.button() != InputConstants.MOUSE_BUTTON_LEFT) {
            return super.mouseClicked(event, isDoubleClick);
        }
        double mx = event.x();
        double my = event.y();
        FriendConfig cfg = FriendLocatorClient.config;

        if (my >= btnY0 && my < btnY1) {
            if (mx >= minusX0 && mx < minusX1) {
                if (cfg.hudScale > 0.501f) {
                    UiSound.click();
                    stepScale(-1);
                }
                return true;
            }
            if (mx >= valX0 && mx < valX1) {
                UiSound.click();
                cfg.hudScale = 1.0f;
                cfg.save();
                return true;
            }
            if (mx >= plusX0 && mx < plusX1) {
                if (cfg.hudScale < 2.999f) {
                    UiSound.click();
                    stepScale(1);
                }
                return true;
            }
            if (mx >= resetX0 && mx < resetX1) {
                UiSound.click();
                cfg.hudX = 4;
                cfg.hudY = 4;
                cfg.hpX = 4;
                cfg.hpY = 90;
                cfg.hudScale = 1.0f;
                cfg.save();
                return true;
            }
            if (mx >= doneX0 && mx < doneX1) {
                UiSound.click();
                this.onClose();
                return true;
            }
        }

        // Не даём клику по карточке управления захватить панель HUD под ней
        if (mx >= barX0 && mx < barX1 && my >= barY0 && my < barY1) {
            return true;
        }

        if (FriendHud.hpPanelVisible() && FriendHud.hpContains(mx, my)) {
            dragTarget = DragTarget.HP;
            cfg.hpX = FriendHud.hpPanelX();
            cfg.hpY = FriendHud.hpPanelY();
            grabDX = mx - cfg.hpX;
            grabDY = my - cfg.hpY;
            return true;
        }
        if (FriendHud.mainContains(mx, my)) {
            dragTarget = DragTarget.MAIN;
            cfg.hudX = FriendHud.mainPanelX();
            cfg.hudY = FriendHud.mainPanelY();
            grabDX = mx - cfg.hudX;
            grabDY = my - cfg.hudY;
            return true;
        }

        return super.mouseClicked(event, isDoubleClick);
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double dragX, double dragY) {
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT && dragTarget != DragTarget.NONE) {
            int nx = Math.max(0, (int) Math.round(event.x() - grabDX));
            int ny = Math.max(0, (int) Math.round(event.y() - grabDY));
            FriendConfig cfg = FriendLocatorClient.config;
            if (dragTarget == DragTarget.HP) {
                cfg.hpX = nx;
                cfg.hpY = ny;
            } else {
                cfg.hudX = nx;
                cfg.hudY = ny;
            }
            return true;
        }
        return super.mouseDragged(event, dragX, dragY);
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT && dragTarget != DragTarget.NONE) {
            dragTarget = DragTarget.NONE;
            FriendLocatorClient.config.save();
            return true;
        }
        return super.mouseReleased(event);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (scrollY != 0) {
            stepScale(scrollY > 0 ? 1 : -1);
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        int key = event.key();
        if (key == InputConstants.KEY_EQUALS || key == InputConstants.KEY_ADD) {
            stepScale(1);
            return true;
        }
        if (key == InputConstants.KEY_MINUS || key == 333) {
            stepScale(-1);
            return true;
        }
        return super.keyPressed(event);
    }

    @Override
    public void onClose() {
        FriendLocatorClient.config.save();
        Minecraft mc = this.minecraft != null ? this.minecraft : Minecraft.getInstance();
        if (parent != null) {
            mc.gui.setScreen(parent);
        } else {
            super.onClose();
        }
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
