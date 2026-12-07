package com.chunkvault.bot;

/**
 * Pluggable gathering strategy executed by {@link GathererBot}.
 */
public interface GatherStrategy {
    GatherRequest.ResourceKind kind();

    boolean start(GatherRequest request, BotContext ctx);

    BotTask.Status tick(BotContext ctx);

    void stop(BotContext ctx, String reason);

    String statusText();

    int collectedCount();
}
