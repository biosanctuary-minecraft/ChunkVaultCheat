package com.chunkvault.bot;

import com.chunkvault.Lang;
import com.chunkvault.autopilot.BaritoneBridge;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * «Строитель» module backend: scans local {@code .litematic} files, compares their Material List
 * against indexed base storage in {@link StorageService}, queues missing gatherable resources into
 * {@link GathererBot}, and triggers Baritone's schematic builder.
 */
public final class BuilderModule {
    public record MaterialEntry(String itemId, int needed, int inBase, int missing, boolean gatherable) {}

    private static final BuilderModule INSTANCE = new BuilderModule();

    private final List<Path> schematics = new ArrayList<>();
    private final List<MaterialEntry> materials = new ArrayList<>();
    private int selectedIndex;
    private String lastError = "";
    private int totalNeeded;
    private int totalMissing;

    private BuilderModule() {}

    public static BuilderModule get() {
        return INSTANCE;
    }

    public synchronized void refresh(Minecraft mc) {
        schematics.clear();
        materials.clear();
        lastError = "";
        totalNeeded = 0;
        totalMissing = 0;
        if (mc == null) return;

        List<Path> dirs = List.of(
                mc.gameDirectory.toPath().resolve("schematics"),
                mc.gameDirectory.toPath().resolve("chunkvault").resolve("schematics")
        );
        for (Path dir : dirs) {
            if (!Files.isDirectory(dir)) continue;
            try (Stream<Path> s = Files.list(dir)) {
                s.filter(p -> Files.isRegularFile(p)
                                && p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".litematic"))
                        .sorted(Comparator.comparing(p -> p.getFileName().toString().toLowerCase(Locale.ROOT)))
                        .forEach(schematics::add);
            } catch (Exception e) {
                lastError = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            }
        }
        if (schematics.isEmpty()) {
            selectedIndex = 0;
            return;
        }
        selectedIndex = Math.max(0, Math.min(selectedIndex, schematics.size() - 1));
        loadSelected(mc);
    }

    public synchronized void cycleSelected(Minecraft mc, int delta) {
        if (schematics.isEmpty()) {
            refresh(mc);
            return;
        }
        selectedIndex = Math.floorMod(selectedIndex + delta, schematics.size());
        loadSelected(mc);
    }

    private void loadSelected(Minecraft mc) {
        materials.clear();
        totalNeeded = 0;
        totalMissing = 0;
        lastError = "";
        if (schematics.isEmpty()) return;
        Path file = schematics.get(selectedIndex);
        try {
            Map<String, Integer> parsed = LitematicMaterialReader.parse(file);
            Map<String, Integer> storage = mc.level != null
                    ? StorageService.get().countItemsInBaseStorage(mc.level)
                    : Map.of();
            for (Map.Entry<String, Integer> e : parsed.entrySet()) {
                int needed = e.getValue();
                int inBase = storage.getOrDefault(e.getKey(), 0);
                int missing = Math.max(0, needed - inBase);
                boolean gatherable = LitematicMaterialReader.toGatherRequest(e.getKey(), Math.max(1, needed)) != null;
                materials.add(new MaterialEntry(e.getKey(), needed, inBase, missing, gatherable));
                totalNeeded += needed;
                totalMissing += missing;
            }
            materials.sort(Comparator.<MaterialEntry>comparingInt(MaterialEntry::missing).reversed()
                    .thenComparingInt(MaterialEntry::needed).reversed());
        } catch (Exception e) {
            lastError = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        }
    }

    public synchronized List<Path> schematics() {
        return List.copyOf(schematics);
    }

    public synchronized String selectedName() {
        if (schematics.isEmpty()) return Lang.s("bot.builder.none");
        return schematics.get(selectedIndex).getFileName().toString();
    }

    public synchronized List<MaterialEntry> materials() {
        return List.copyOf(materials);
    }

    public synchronized int totalNeeded() {
        return totalNeeded;
    }

    public synchronized int totalMissing() {
        return totalMissing;
    }

    public synchronized String lastError() {
        return lastError;
    }

    public synchronized int enqueueMissingToGatherer() {
        int added = 0;
        for (MaterialEntry entry : materials) {
            if (entry.missing() <= 0) continue;
            GatherRequest req = LitematicMaterialReader.toGatherRequest(entry.itemId(), entry.missing());
            if (req != null) {
                GathererBot.get().enqueue(req);
                added++;
            }
        }
        return added;
    }

    public void requestBuild(Minecraft mc) {
        if (mc == null || mc.player == null) return;
        if (!BaritoneBridge.isAvailable()) {
            mc.player.sendSystemMessage(Component.literal("§c[ChunkVault] " + Lang.s("bot.msg.no_baritone")));
            return;
        }
        String name = selectedName();
        if (schematics.isEmpty()) {
            mc.player.sendSystemMessage(Component.literal("§e[ChunkVault] " + Lang.s("bot.builder.no_files")));
            return;
        }
        BotApprovalManager.get().request(
                BotApprovalManager.ActionType.WALK_TO_TARGET,
                Lang.s("bot.builder.approve_build", name),
                Lang.s("bot.builder.summary_counts", totalNeeded, totalMissing),
                () -> {
                    boolean ok = BaritoneBridge.execute("litematica");
                    if (!ok) {
                        ok = BaritoneBridge.execute("build " + name);
                    }
                    if (mc.player != null) {
                        mc.player.sendSystemMessage(Component.literal((ok ? "§a" : "§e") + "[ChunkVault] "
                                + Lang.s(ok ? "bot.builder.started" : "bot.builder.baritone_hint", name)));
                    }
                },
                () -> {
                    if (mc.player != null) {
                        mc.player.sendSystemMessage(Component.literal("§e[ChunkVault] "
                                + Lang.s("bot.msg.denied_stop", name)));
                    }
                }
        );
    }
}
