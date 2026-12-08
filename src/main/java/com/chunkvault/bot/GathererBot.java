package com.chunkvault.bot;

import com.chunkvault.Lang;
import com.chunkvault.state.ChunkVaultSettings;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Coordinator for the «Добытчик» module: manages queued {@link GatherRequest}s
 * and delegates execution to the matching {@link GatherStrategy}.
 */
public final class GathererBot {
    private static final GathererBot INSTANCE = new GathererBot();

    private final List<GatherRequest> queue = new ArrayList<>();
    private final Map<GatherRequest.ResourceKind, GatherStrategy> strategies = new EnumMap<>(GatherRequest.ResourceKind.class);
    private final BotTaskRunner utilityRunner = new BotTaskRunner();

    private volatile boolean active;
    private GatherRequest currentRequest;
    private GatherStrategy currentStrategy;
    private int nullWorldGraceTicks;

    private GathererBot() {
        registerStrategy(new TreeHarvestStrategy());
        registerStrategy(new NetherQuartzStrategy());
        registerStrategy(new UniversalGatherStrategy());
    }

    public static GathererBot get() {
        return INSTANCE;
    }

    public void registerStrategy(GatherStrategy strategy) {
        if (strategy != null) {
            strategies.put(strategy.kind(), strategy);
        }
    }

    public synchronized List<GatherRequest> queue() {
        return List.copyOf(queue);
    }

    public synchronized void enqueue(GatherRequest req) {
        if (req == null) return;
        for (int i = 0; i < queue.size(); i++) {
            GatherRequest existing = queue.get(i);
            if (existing.sameTarget(req)) {
                int merged = (existing.targetCount() <= 0 || req.targetCount() <= 0)
                        ? 0
                        : existing.targetCount() + req.targetCount();
                queue.set(i, new GatherRequest(existing.kind(), existing.variant(), merged));
                return;
            }
        }
        queue.add(req);
    }

    public synchronized void enqueueAll(List<GatherRequest> requests) {
        if (requests == null) return;
        for (GatherRequest req : requests) {
            enqueue(req);
        }
    }

    public synchronized void clearQueue() {
        queue.clear();
    }

    public synchronized void replaceQueue(List<GatherRequest> requests) {
        queue.clear();
        enqueueAll(requests);
    }

    public synchronized void removeAt(int index) {
        if (index >= 0 && index < queue.size()) {
            queue.remove(index);
        }
    }

    public synchronized GatherRequest currentRequest() {
        return currentRequest;
    }

    public boolean isActive() {
        return active || WoodcutterBot.get().isActive() || !utilityRunner.isEmpty();
    }

    public boolean runUtilityTask(BotTask task) {
        if (task == null || isActive()) return false;
        utilityRunner.push(task);
        return true;
    }

    public String statusText() {
        if (!utilityRunner.isEmpty()) {
            return utilityRunner.currentLabel();
        }
        if (currentStrategy != null && active) {
            return currentStrategy.statusText();
        }
        if (WoodcutterBot.get().isActive()) {
            return Lang.s(WoodcutterBot.get().stateLangKey()) + " (" + WoodcutterBot.get().choppedLogs() + ")";
        }
        return Lang.s("bot.state.idle") + " [" + queue.size() + "]";
    }

    public boolean toggle() {
        if (isActive()) {
            stop(Lang.s("bot.msg.stopped_user"));
            return false;
        }
        return start();
    }

    public boolean start() {
        if (isActive()) return true;
        active = true;
        return advanceNext(BotContext.current());
    }

    public void stop(String reason) {
        active = false;
        BotContext ctx = BotContext.current();
        utilityRunner.clear(ctx);
        if (currentStrategy != null) {
            currentStrategy.stop(ctx, reason);
            currentStrategy = null;
        } else if (WoodcutterBot.get().isActive()) {
            WoodcutterBot.get().stop(reason);
        } else if (reason != null && !reason.isEmpty() && Minecraft.getInstance().player != null) {
            Minecraft.getInstance().player.sendSystemMessage(Component.literal("§e[ChunkVault] " + reason));
        }
        currentRequest = null;
        nullWorldGraceTicks = 0;
    }

    public void onDisconnect() {
        active = false;
        utilityRunner.clear(null);
        currentStrategy = null;
        currentRequest = null;
        nullWorldGraceTicks = 0;
        WoodcutterBot.get().onDisconnect();
    }

    public void tick(Minecraft client) {
        if (!utilityRunner.isEmpty()) {
            if (client == null || client.player == null || client.level == null) {
                if (client != null && TravelService.isTransientDimensionSwitch(
                        client.getConnection() != null, true, nullWorldGraceTicks)) {
                    nullWorldGraceTicks++;
                    return;
                }
                onDisconnect();
                return;
            }
            nullWorldGraceTicks = 0;
            utilityRunner.tick(BotContext.current());
            return;
        }
        if (!active) return;
        if (client == null || client.player == null || client.level == null) {
            if (client != null && TravelService.isTransientDimensionSwitch(
                    client.getConnection() != null, true, nullWorldGraceTicks)) {
                nullWorldGraceTicks++;
                return;
            }
            onDisconnect();
            return;
        }
        nullWorldGraceTicks = 0;
        if (currentStrategy == null) {
            advanceNext(BotContext.current());
            return;
        }
        BotContext ctx = BotContext.current();
        BotTask.Status status = currentStrategy.tick(ctx);
        if (status == BotTask.Status.RUNNING) {
            return;
        }
        currentStrategy = null;
        currentRequest = null;
        if (status == BotTask.Status.SUCCEEDED && !queue.isEmpty()) {
            advanceNext(ctx);
        } else {
            active = false;
        }
    }

    private boolean advanceNext(BotContext ctx) {
        GatherRequest next;
        List<GatherRequest> itemBatch = null;
        synchronized (this) {
            if (!queue.isEmpty()) {
                next = queue.remove(0);
                if (next.kind() == GatherRequest.ResourceKind.ITEM) {
                    List<GatherRequest> batch = new ArrayList<>();
                    batch.add(next);
                    while (!queue.isEmpty() && queue.get(0).kind() == GatherRequest.ResourceKind.ITEM) {
                        batch.add(queue.remove(0));
                    }
                    if (batch.size() > 1) {
                        itemBatch = batch;
                    }
                }
            } else {
                ChunkVaultSettings cfg = ctx.settings();
                next = new GatherRequest(GatherRequest.ResourceKind.WOOD, cfg.botWoodType(), cfg.botTargetLogs());
            }
        }
        GatherStrategy strategy = strategies.get(next.kind());
        if (strategy == null) {
            String msg = Lang.s("bot.gather.no_strategy", next.kind().name());
            if (ctx.mc().player != null) {
                ctx.mc().player.sendSystemMessage(Component.literal("§e[ChunkVault] " + msg));
            }
            active = false;
            return false;
        }
        currentRequest = next;
        currentStrategy = strategy;
        boolean started = (itemBatch != null && strategy instanceof UniversalGatherStrategy univ)
                ? univ.startBatch(itemBatch, ctx)
                : strategy.start(next, ctx);
        if (!started) {
            currentRequest = null;
            currentStrategy = null;
            active = false;
            return false;
        }
        return true;
    }
}
