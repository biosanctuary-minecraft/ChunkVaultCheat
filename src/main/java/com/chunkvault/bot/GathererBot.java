package com.chunkvault.bot;

import com.chunkvault.Lang;
import com.chunkvault.state.ChunkVaultSettings;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Coordinator for the «Добытчик» module: manages queued {@link GatherRequest}s
 * (persisted across relogs/restarts) and delegates execution to the matching {@link GatherStrategy}.
 */
public final class GathererBot {
    private static final GathererBot INSTANCE = new GathererBot();

    private final List<GatherRequest> queue = new ArrayList<>();
    private final List<GatherRequest> activeBatch = new ArrayList<>();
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
        loadQueue();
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
        enqueueInternal(req);
        saveQueue();
    }

    public synchronized void enqueueAll(List<GatherRequest> requests) {
        if (requests == null || requests.isEmpty()) return;
        for (GatherRequest req : requests) {
            enqueueInternal(req);
        }
        saveQueue();
    }

    public synchronized void clearQueue() {
        queue.clear();
        saveQueue();
    }

    public synchronized void replaceQueue(List<GatherRequest> requests) {
        queue.clear();
        if (requests != null) {
            for (GatherRequest req : requests) {
                enqueueInternal(req);
            }
        }
        saveQueue();
    }

    public synchronized void removeAt(int index) {
        if (index >= 0 && index < queue.size()) {
            queue.remove(index);
            saveQueue();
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

    public GatherStrategy.HudProgress hudProgress() {
        int qSize;
        synchronized (this) {
            qSize = queue.size();
        }
        if (!utilityRunner.isEmpty()) {
            String lbl = utilityRunner.currentLabel();
            String qDetail = qSize > 0 ? Lang.s("bot.hud.queue", qSize) : "";
            return new GatherStrategy.HudProgress(lbl, "", lbl, qDetail, -1.0);
        }
        if (active && currentStrategy != null) {
            return currentStrategy.hudProgress(qSize);
        }
        if (WoodcutterBot.get().isActive()) {
            return TreeHarvestStrategy.buildWoodHudProgress(qSize);
        }
        return null;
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
        restoreActiveBatchToQueue();
        currentRequest = null;
        nullWorldGraceTicks = 0;
    }

    public void onDisconnect() {
        active = false;
        utilityRunner.clear(null);
        currentStrategy = null;
        restoreActiveBatchToQueue();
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
        if (status == BotTask.Status.SUCCEEDED) {
            synchronized (this) {
                activeBatch.clear();
                saveQueue();
            }
            if (!queue.isEmpty()) {
                advanceNext(ctx);
            } else {
                active = false;
            }
        } else {
            restoreActiveBatchToQueue();
            active = false;
        }
    }

    private boolean advanceNext(BotContext ctx) {
        GatherRequest next;
        List<GatherRequest> itemBatch = null;
        synchronized (this) {
            activeBatch.clear();
            if (!queue.isEmpty()) {
                next = queue.remove(0);
                activeBatch.add(next);
                if (next.kind() == GatherRequest.ResourceKind.ITEM) {
                    List<GatherRequest> batch = new ArrayList<>();
                    batch.add(next);
                    while (!queue.isEmpty() && queue.get(0).kind() == GatherRequest.ResourceKind.ITEM) {
                        GatherRequest extra = queue.remove(0);
                        batch.add(extra);
                        activeBatch.add(extra);
                    }
                    if (batch.size() > 1) {
                        itemBatch = batch;
                    }
                }
                saveQueue();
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
            restoreActiveBatchToQueue();
            active = false;
            return false;
        }
        currentRequest = next;
        currentStrategy = strategy;
        boolean started = (itemBatch != null && strategy instanceof UniversalGatherStrategy univ)
                ? univ.startBatch(itemBatch, ctx)
                : strategy.start(next, ctx);
        if (!started) {
            restoreActiveBatchToQueue();
            currentRequest = null;
            currentStrategy = null;
            active = false;
            return false;
        }
        return true;
    }

    private void enqueueInternal(GatherRequest req) {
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

    private synchronized void restoreActiveBatchToQueue() {
        if (activeBatch.isEmpty()) return;
        for (int i = activeBatch.size() - 1; i >= 0; i--) {
            GatherRequest req = activeBatch.get(i);
            int existingIdx = -1;
            for (int j = 0; j < queue.size(); j++) {
                if (queue.get(j).sameTarget(req)) {
                    existingIdx = j;
                    break;
                }
            }
            if (existingIdx >= 0) {
                GatherRequest ex = queue.remove(existingIdx);
                int merged = (ex.targetCount() <= 0 || req.targetCount() <= 0)
                        ? 0
                        : ex.targetCount() + req.targetCount();
                queue.add(0, new GatherRequest(req.kind(), req.variant(), merged));
            } else {
                queue.add(0, req);
            }
        }
        activeBatch.clear();
        saveQueue();
    }

    // --- Persistence across relogs and restarts ---

    private static Path queueFile() {
        try {
            FabricLoader loader = FabricLoader.getInstance();
            if (loader == null) return null;
            Path cfgDir = loader.getConfigDir();
            return cfgDir != null ? cfgDir.resolve("chunkvault_queue.txt") : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private synchronized void loadQueue() {
        Path file = queueFile();
        if (file == null || !Files.isRegularFile(file)) {
            return;
        }
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            queue.clear();
            for (String raw : lines) {
                String line = raw.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] parts = line.split("\\|", 3);
                if (parts.length < 3) continue;
                try {
                    GatherRequest.ResourceKind kind = GatherRequest.ResourceKind.valueOf(parts[0].trim());
                    String variant = parts[1].trim();
                    int count = Math.max(0, Integer.parseInt(parts[2].trim()));
                    if (!variant.isEmpty()) {
                        enqueueInternal(new GatherRequest(kind, variant, count));
                    }
                } catch (IllegalArgumentException ignored) {
                    // skip malformed line
                }
            }
        } catch (Exception e) {
            System.err.println("[ChunkVault] Failed to load gather queue: " + e);
        }
    }

    private synchronized void saveQueue() {
        Path f = queueFile();
        if (f == null) return;
        List<String> lines = new ArrayList<>(activeBatch.size() + queue.size());
        for (GatherRequest req : activeBatch) {
            lines.add(formatRequest(req));
        }
        for (GatherRequest req : queue) {
            lines.add(formatRequest(req));
        }
        try {
            Files.createDirectories(f.getParent());
            Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
            Files.write(tmp, lines, StandardCharsets.UTF_8);
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            System.err.println("[ChunkVault] Failed to save gather queue: " + e);
        }
    }

    private static String formatRequest(GatherRequest req) {
        String variant = req.variant() == null ? "" : req.variant().replace("|", "").trim();
        return req.kind().name() + "|" + variant + "|" + Math.max(0, req.targetCount());
    }
}
