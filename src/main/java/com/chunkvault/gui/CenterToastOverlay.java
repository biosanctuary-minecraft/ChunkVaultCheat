package com.chunkvault.gui;

import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.resources.Identifier;

public final class CenterToastOverlay {

    private static final long SHOW_DURATION_MS = 2600L;
    private static final long FADE_DURATION_MS = 600L;

    private static volatile String currentText = "";
    private static volatile long showUntilMs = 0L;

    private CenterToastOverlay() {}

    public static void register() {
        HudElementRegistry.attachElementBefore(
                VanillaHudElements.CHAT,
                Identifier.fromNamespaceAndPath("chunkvault", "center_toast"),
                CenterToastOverlay::extract
        );
    }

    public static void show(String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        currentText = text;
        showUntilMs = System.currentTimeMillis() + SHOW_DURATION_MS;
    }

    public static void clear() {
        currentText = "";
        showUntilMs = 0L;
    }

    private static void extract(GuiGraphicsExtractor g, DeltaTracker deltaTracker) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || mc.gui.hud.isHidden()) {
            return;
        }
        String text = currentText;
        long remaining = showUntilMs - System.currentTimeMillis();
        if (text == null || text.isEmpty() || remaining <= 0L) {
            return;
        }
        float alpha = remaining < FADE_DURATION_MS ? Math.max(0.0f, remaining / (float) FADE_DURATION_MS) : 1.0f;
        int a = Math.round(alpha * 255.0f);
        if (a <= 4) {
            return;
        }
        int color = (a << 24) | 0x00FFFFFF;
        Font font = mc.font;
        int screenW = mc.getWindow().getGuiScaledWidth();
        int screenH = mc.getWindow().getGuiScaledHeight();
        int x = (screenW - font.width(text)) / 2;
        int y = Math.min(screenH - 64, screenH / 2 + 56);
        g.text(font, text, x, y, color, true);
    }
}
