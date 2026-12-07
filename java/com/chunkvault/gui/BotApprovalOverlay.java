package com.chunkvault.gui;

import com.chunkvault.ChunkVaultClient;
import com.chunkvault.Lang;
import com.chunkvault.bot.BotApprovalManager;
import com.chunkvault.bot.WoodType;
import com.chunkvault.bot.WoodcutterBot;
import com.chunkvault.state.AreaPlan;
import com.chunkvault.state.BaseAreaStore;
import com.chunkvault.state.ChunkVaultSettings;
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
 * 2. Top-right active bot status pill when {@link WoodcutterBot} is running (positioned cleanly below AreaHudOverlay).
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

        WoodcutterBot bot = WoodcutterBot.get();
        if (bot.isActive()) {
            renderBotStatusPill(g, font, sw, bot);
        }

        BotApprovalManager.PendingAction pending = BotApprovalManager.get().pending();
        if (pending != null) {
            renderPendingApprovalCard(g, font, sw, pending);
        }
    }

    private static void renderBotStatusPill(GuiGraphicsExtractor g, Font font, int sw, WoodcutterBot bot) {
        String stateText = Lang.s(bot.stateLangKey());
        WoodType wt = WoodType.byName(ChunkVaultSettings.get().botWoodType());
        int target = ChunkVaultSettings.get().botTargetLogs();
        String countText = target > 0 ? (bot.choppedLogs() + "/" + target) : Integer.toString(bot.choppedLogs());
        String line1 = Lang.s("bot.hud.title", Lang.s(wt.langKey()), countText);
        String line2 = stateText + " • " + Lang.s("bot.hud.zones", BaseAreaStore.zones().size());

        int w = Math.max(150, Math.max(font.width(line1), font.width(line2)) + 16);
        int h = 30;
        int x0 = sw - w - 8;
        int areaBottom = AreaHudOverlay.lastBottomY();
        int y0 = areaBottom > 0 ? areaBottom + 6 : 8;

        g.fill(x0, y0, x0 + w, y0 + h, 0xCC121921);
        g.fill(x0, y0, x0 + 2, y0 + h, 0xFF50E088);
        g.fill(x0, y0, x0 + w, y0 + 1, 0xFF2B4A3B);
        g.fill(x0, y0 + h - 1, x0 + w, y0 + h, 0xFF2B4A3B);
        g.fill(x0 + w - 1, y0, x0 + w, y0 + h, 0xFF2B4A3B);

        g.text(font, line1, x0 + 8, y0 + 5, 0xFF50E088, true);
        g.text(font, line2, x0 + 8, y0 + 17, 0xFFD0E4DA, false);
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
