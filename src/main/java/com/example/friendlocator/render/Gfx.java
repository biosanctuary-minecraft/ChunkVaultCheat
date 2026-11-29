package com.example.friendlocator.render;

import net.minecraft.client.gui.GuiGraphicsExtractor;

/** Единственное место, где используется матрица GUI (масштабирование текста). */
final class Gfx {
    private Gfx() {}

    static void pushScaled(GuiGraphicsExtractor graphics, float x, float y, float s) {
        graphics.pose().pushMatrix();
        graphics.pose().translate(x, y);
        graphics.pose().scale(s, s);
    }

    static void pop(GuiGraphicsExtractor graphics) {
        graphics.pose().popMatrix();
    }
}
