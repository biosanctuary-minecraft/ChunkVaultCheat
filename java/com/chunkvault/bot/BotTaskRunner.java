package com.chunkvault.bot;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Stack-based multi-tick task runner with per-task timeouts and retries.
 */
public final class BotTaskRunner {
    private static final class Frame {
        final BotTask task;
        int elapsedTicks;
        int retriesUsed;

        Frame(BotTask task) {
            this.task = task;
        }
    }

    private final Deque<Frame> stack = new ArrayDeque<>();
    private String lastFailure = "";

    public void push(BotTask task) {
        if (task != null) {
            stack.push(new Frame(task));
        }
    }

    public boolean isEmpty() {
        return stack.isEmpty();
    }

    public int size() {
        return stack.size();
    }

    public String currentLabel() {
        Frame top = stack.peek();
        return top != null ? top.task.label() : "";
    }

    public String lastFailure() {
        return lastFailure;
    }

    public void clear(BotContext ctx) {
        while (!stack.isEmpty()) {
            Frame frame = stack.pop();
            frame.task.onCancel(ctx);
        }
    }

    /**
     * Advances the active top-of-stack task by one tick.
     * Returns the status observed after updating timeouts/retries.
     */
    public BotTask.Status tick(BotContext ctx) {
        Frame top = stack.peek();
        if (top == null) {
            return BotTask.Status.SUCCEEDED;
        }

        int timeout = top.task.timeoutTicks();
        top.elapsedTicks++;
        BotTask.Status status = (timeout > 0 && top.elapsedTicks > timeout)
                ? BotTask.Status.FAILED
                : top.task.tick(ctx);

        switch (status) {
            case RUNNING -> {
                return BotTask.Status.RUNNING;
            }
            case SUCCEEDED -> {
                stack.pop();
                lastFailure = "";
                return stack.isEmpty() ? BotTask.Status.SUCCEEDED : BotTask.Status.RUNNING;
            }
            case CANCELLED -> {
                stack.pop();
                top.task.onCancel(ctx);
                return stack.isEmpty() ? BotTask.Status.CANCELLED : BotTask.Status.RUNNING;
            }
            case FAILED -> {
                top.task.onCancel(ctx);
                if (top.retriesUsed < top.task.maxRetries()) {
                    top.retriesUsed++;
                    top.elapsedTicks = 0;
                    return BotTask.Status.RUNNING;
                }
                stack.pop();
                lastFailure = top.task.label();
                return BotTask.Status.FAILED;
            }
        }
        return BotTask.Status.RUNNING;
    }
}
