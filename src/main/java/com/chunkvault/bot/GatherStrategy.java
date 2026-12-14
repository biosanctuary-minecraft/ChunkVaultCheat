package com.chunkvault.bot;

/**
 * Pluggable gathering strategy executed by {@link GathererBot}.
 */
public interface GatherStrategy {
    record HudProgress(
            String title,
            String countText,
            String phaseLine,
            String detailLine,
            double barRatio
    ) {}

    GatherRequest.ResourceKind kind();

    boolean start(GatherRequest request, BotContext ctx);

    BotTask.Status tick(BotContext ctx);

    void stop(BotContext ctx, String reason);

    String statusText();

    int collectedCount();

    default HudProgress hudProgress(int queueRemaining) {
        return new HudProgress(statusText(), String.valueOf(collectedCount()), statusText(), "", -1.0);
    }
}
