package com.chunkvault.bot;

/**
 * Unit of resumable multi-tick work executed on {@link BotTaskRunner}.
 */
public interface BotTask {
    enum Status {
        RUNNING,
        SUCCEEDED,
        FAILED,
        CANCELLED
    }

    String id();

    String label();

    Status tick(BotContext ctx);

    default void onCancel(BotContext ctx) {}

    default int timeoutTicks() {
        return 0;
    }

    default int maxRetries() {
        return 0;
    }
}
