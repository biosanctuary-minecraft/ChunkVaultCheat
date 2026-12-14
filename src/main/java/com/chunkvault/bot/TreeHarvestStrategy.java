package com.chunkvault.bot;

import com.chunkvault.Lang;
import com.chunkvault.state.ChunkVaultSettings;

/**
 * {@link GatherStrategy} for harvesting logs, delegating autonomous chopping/flight/deposit
 * to {@link WoodcutterBot}.
 */
public final class TreeHarvestStrategy implements GatherStrategy {
    private boolean sawActive;

    @Override
    public GatherRequest.ResourceKind kind() {
        return GatherRequest.ResourceKind.WOOD;
    }

    @Override
    public boolean start(GatherRequest request, BotContext ctx) {
        ChunkVaultSettings cfg = ctx.settings();
        if (request != null && request.variant() != null && !request.variant().isBlank()) {
            cfg.setBotWoodType(WoodType.byName(request.variant()).name());
        }
        if (request != null) {
            cfg.setBotTargetLogs(Math.max(0, request.targetCount()));
        }
        sawActive = WoodcutterBot.get().start();
        return sawActive;
    }

    @Override
    public BotTask.Status tick(BotContext ctx) {
        WoodcutterBot bot = WoodcutterBot.get();
        if (bot.isActive()) {
            sawActive = true;
            return BotTask.Status.RUNNING;
        }
        if (sawActive) {
            sawActive = false;
            return BotTask.Status.SUCCEEDED;
        }
        return BotTask.Status.FAILED;
    }

    @Override
    public void stop(BotContext ctx, String reason) {
        sawActive = false;
        WoodcutterBot.get().stop(reason);
    }

    @Override
    public String statusText() {
        WoodcutterBot bot = WoodcutterBot.get();
        return Lang.s(bot.stateLangKey()) + " (" + bot.choppedLogs() + ")";
    }

    @Override
    public int collectedCount() {
        return WoodcutterBot.get().choppedLogs();
    }

    @Override
    public HudProgress hudProgress(int queueRemaining) {
        return buildWoodHudProgress(queueRemaining);
    }

    public static HudProgress buildWoodHudProgress(int queueRemaining) {
        WoodcutterBot bot = WoodcutterBot.get();
        WoodType wt = WoodType.byName(ChunkVaultSettings.get().botWoodType());
        int target = ChunkVaultSettings.get().botTargetLogs();
        int chopped = bot.choppedLogs();
        String countText = target > 0 ? (chopped + "/" + target) : Integer.toString(chopped);
        String phaseLine = Lang.s(bot.stateLangKey());
        String detail = Lang.s("bot.hud.zones", com.chunkvault.state.BaseAreaStore.zones().size());
        if (queueRemaining > 0) {
            detail += " • " + Lang.s("bot.hud.queue", queueRemaining);
        }
        double ratio = target > 0 ? Math.max(0.0, Math.min(1.0, (double) chopped / target)) : -1.0;
        return new HudProgress(Lang.s(wt.langKey()), countText, phaseLine, detail, ratio);
    }
}
