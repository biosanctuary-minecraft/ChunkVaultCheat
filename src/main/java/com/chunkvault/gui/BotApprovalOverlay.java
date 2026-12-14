package com.chunkvault.gui;

import com.chunkvault.ChunkVaultClient;
import com.chunkvault.Lang;
import com.chunkvault.bot.BotApprovalManager;
import com.chunkvault.bot.GatherStrategy;
import com.chunkvault.bot.GathererBot;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.resources.Identifier;

/**
 * Renders two lightweight HUD elements:
 * 1. Top-center Antigravity-style pending approval card when {@link BotApprovalManager} awaits confirmation.
 * 2. Top-right active gatherer progress card when {@link GathererBot} is running (positioned cleanly below AreaHudOverlay).
 */
public final class BotApprovalOverlay {
    private static final Identifier HUD_ID = Identifier.fromNamespaceAndPath("chunkvault", "bot_hud");

    private BotApprovalOverlay() {}

    public static void register() {
        HudElementRegistry.attachElementBefore(VanillaHudElements.CHAT, HUD_ID, BotApprovalOverlay::render);
    }

    private static void render(GuiGraphicsExtractor g, DeltaTracker deltaTracker) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || mc.gui.hud.isHidden()) return;
        Font font = mc.font;
        int sw = mc.getWindow().getGuiScaledWidth();

        GathererBot gatherer = GathererBot.get();
        if (gatherer.isActive()) {
            GatherStrategy.HudProgress prog = gatherer.hudProgress();
            if (prog != null) {
                renderGathererProgressHud(g, font, sw, prog);
            }
        }

        BotApprovalManager.PendingAction pending = BotApprovalManager.get().pending();
        if (pending != null) {
            renderPendingApprovalCard(g, font, sw, pending);
        }
    }

    private static void renderGathererProgressHud(GuiGraphicsExtractor g, Font font, int sw,
                                                GatherStrategy.HudProgress prog) {
        String title = Lang.s("bot.hud.gatherer_title", prog.title());
        String countText = prog.countText() != null ? prog.countText() : "";
        String phaseLine = prog.phaseLine() != null ? prog.phaseLine() : "";
        String detailLine = prog.detailLine() != null ? prog.detailLine() : "";

        int headerW = font.width(title) + (countText.isEmpty() ? 0 : font.width(countText) + 12);
        int maxW = Math.max(headerW, Math.max(font.width(phaseLine), font.width(detailLine)));
        int w = Math.max(176, Math.min(260, maxW + 18));
        boolean hasDetail = !detailLine.isEmpty();
        int h = hasDetail ? 48 : 37;

        int x0 = sw - w - 8;
        int areaBottom = AreaHudOverlay.lastBottomY();
        int y0 = areaBottom > 0 ? areaBottom + 6 : 8;

        g.fill(x0 - 1, y0 - 1, x0 + w + 1, y0 + h + 1, 0xFF2B4A3B);
        g.fill(x0, y0, x0 + w, y0 + h, 0xD8121921);
        g.fill(x0, y0, x0 + 2, y0 + h, 0xFF50E088);

        g.text(font, font.plainSubstrByWidth(title, w - (countText.isEmpty() ? 16 : font.width(countText) + 24)),
                x0 + 8, y0 + 5, 0xFF50E088, true);
        if (!countText.isEmpty()) {
            g.text(font, countText, x0 + w - font.width(countText) - 8, y0 + 5, 0xFFFFFFFF, true);
        }

        int barX0 = x0 + 8;
        int barX1 = x0 + w - 8;
        int barY0 = y0 + 16;
        int barY1 = barY0 + 4;
        g.fill(barX0, barY0, barX1, barY1, 0xFF0A1014);
        int barW = barX1 - barX0;
        if (prog.barRatio() >= 0.0) {
            int fillW = (int) Math.round(barW * Math.max(0.0, Math.min(1.0, prog.barRatio())));
            if (fillW > 0) {
                int barCol = prog.barRatio() >= 0.999 ? 0xFF70FF90 : 0xFF38D8FF;
                g.fill(barX0, barY0, barX0 + fillW, barY1, barCol);
            }
        } else {
            int segW = Math.max(18, barW / 4);
            double phase = ((System.currentTimeMillis() % 1400L) / 1400.0);
            int sx = barX0 + (int) Math.round((barW - segW) * phase);
            g.fill(sx, barY0, Math.min(barX1, sx + segW), barY1, 0xFF50E088);
        }

        g.text(font, font.plainSubstrByWidth(phaseLine, w - 16), x0 + 8, y0 + 23, 0xFFD8EDE2, false);
        if (hasDetail) {
            g.text(font, font.plainSubstrByWidth(detailLine, w - 16), x0 + 8, y0 + 35, 0xFF8FB0A0, false);
        }
    }

    private static void renderPendingApprovalCard(GuiGraphicsExtractor g, Font font, int sw,
                                                  BotApprovalManager.PendingAction pending) {
        String header = Lang.s("bot.approval.hud_header", Lang.s(pending.type().langKey()));
        String title = pending.title();
        String details = pending.details() != null ? pending.details() : "";

        String kAllow = ChunkVaultClient.botApproveKeyLabel();
        String kAlways = ChunkVaultClient.botAlwaysKeyLabel();
        String kDeny = ChunkVaultClient.botDenyKeyLabel();
        String hints = "[" + kAllow + "] " + Lang.s("bot.approval.btn_allow")
                + "   [" + kAlways + "] " + Lang.s("bot.approval.btn_always")
                + "   [" + kDeny + "] " + Lang.s("bot.approval.btn_deny");

        int maxLineW = Math.max(
                Math.max(font.width(header), font.width(title)),
                Math.max(font.width(details), font.width(hints))
        );
        int cardW = Math.min(sw - 20, Math.max(240, maxLineW + 22));
        boolean hasDetails = !details.isBlank();
        int cardH = hasDetails ? 62 : 50;
        int x0 = (sw - cardW) / 2;
        int y0 = 10;

        g.fill(x0 - 1, y0 - 1, x0 + cardW + 1, y0 + cardH + 1, 0xFF7B4FD6);
        g.fill(x0, y0, x0 + cardW, y0 + cardH, 0xE614141F);
        g.fill(x0, y0, x0 + cardW, y0 + 2, 0xFFB084FF);

        g.text(font, header, x0 + 9, y0 + 6, 0xFFCBA6FF, true);
        g.text(font, font.plainSubstrByWidth(title, cardW - 18), x0 + 9, y0 + 18, 0xFFFFFFFF, true);
        int hintY = y0 + 33;
        if (hasDetails) {
            g.text(font, font.plainSubstrByWidth(details, cardW - 18), x0 + 9, y0 + 30, 0xFFAAB4C4, false);
            hintY = y0 + 44;
        }
        g.text(font, hints, x0 + 9, hintY, 0xFF7CE8A8, true);
    }
}
