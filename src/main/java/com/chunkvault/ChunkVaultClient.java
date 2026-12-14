package com.chunkvault;

import com.chunkvault.autopilot.ElytraAutopilot;
import com.chunkvault.autopilot.GhastAutopilot;
import com.chunkvault.autopilot.RouteMode;
import com.chunkvault.autopilot.SafetyMonitor;
import com.chunkvault.bot.BaseScanner;
import com.chunkvault.bot.BotApprovalManager;
import com.chunkvault.bot.BotBlockBreaker;
import com.chunkvault.bot.BotDirectWalker;
import com.chunkvault.bot.BotSeedOracle;
import com.chunkvault.bot.GathererBot;
import com.chunkvault.bot.WoodType;
import com.chunkvault.bot.WoodcutterBot;
import com.chunkvault.gui.AreaHudOverlay;
import com.chunkvault.gui.BaseAreaInputScreen;
import com.chunkvault.gui.BotApprovalOverlay;
import com.chunkvault.gui.BotScreen;
import com.chunkvault.gui.CenterToastOverlay;
import com.chunkvault.gui.ChunkDiffRenderer;
import com.chunkvault.gui.AreaInputScreen;
import com.chunkvault.gui.ContainerDatabaseScreen;
import com.chunkvault.gui.ExplorerScreen;
import com.chunkvault.gui.GotoCoordsScreen;
import com.chunkvault.gui.MapCache;
import com.chunkvault.gui.MapScreen;
import com.chunkvault.gui.MinimapOverlay;
import com.chunkvault.gui.ProjectMap;
import com.chunkvault.gui.SettingsScreen;
import com.chunkvault.save.ChunkBlockDiffTracker;
import com.chunkvault.save.MapPngExporter;
import com.chunkvault.save.PlayerDataWriter;
import com.chunkvault.save.VoidWorldGenBuilder;
import com.chunkvault.state.AreaEtaTracker;
import com.chunkvault.state.AreaPlan;
import com.chunkvault.state.AutoRecord;
import com.chunkvault.state.BaseAreaStore;
import com.chunkvault.state.ChunkVaultSettings;
import com.chunkvault.state.DirtyChunkTracker;
import com.chunkvault.state.LastInteraction;
import com.chunkvault.state.PreviewModeState;
import com.chunkvault.state.RecordingState;
import com.chunkvault.state.UiInputGuard;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.EmptyLevelChunk;
import net.minecraft.world.level.chunk.LevelChunk;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.literal;

public class ChunkVaultClient implements ClientModInitializer {

    public record StopResult(int chunks, int chests, int entities, Path dir) {}

    public record HotkeyEntry(KeyMapping mapping, String labelKey, String descKey, int accentColor, boolean comboDefault) {}

    private static final KeyMapping.Category KEY_CATEGORY =
            KeyMapping.Category.register(Identifier.fromNamespaceAndPath("chunkvault", "main"));

    private static KeyMapping openMapKey;
    private static KeyMapping toggleRecordKey;
    private static KeyMapping openChestsKey;
    private static KeyMapping openProjectsKey;
    private static KeyMapping areaCoordsKey;
    private static KeyMapping toggleHudKey;
    private static KeyMapping toggleMinimapKey;
    private static KeyMapping openSettingsKey;
    private static KeyMapping toggleAutopilotKey;
    private static KeyMapping stopAutopilotKey;
    private static KeyMapping cvGotoKey;
    private static KeyMapping toggleDiffHighlightKey;
    private static KeyMapping openBotKey;
    private static KeyMapping botApproveKey;
    private static KeyMapping botAlwaysKey;
    private static KeyMapping botDenyKey;
    private static List<HotkeyEntry> hotkeys = List.of();

    private static volatile boolean openMapNextTick;
    private static volatile boolean openSettingsNextTick;
    private static volatile boolean openChestsNextTick;
    private static volatile boolean openAreaInputNextTick;
    private static volatile boolean openBotNextTick;
    private static volatile boolean openBaseInputNextTick;
    private static volatile boolean openGotoCoordsNextTick;
    private static int tickCounter;

    public static List<HotkeyEntry> hotkeys() {
        return hotkeys;
    }

    public static boolean matchesOpenMap(KeyEvent event) {
        if (openMapKey == null || openMapKey.isUnbound()) {
            return false;
        }
        if (openMapKey.isDefault()) {
            var win = Minecraft.getInstance().getWindow();
            return (event.key() == InputConstants.KEY_V && InputConstants.isKeyDown(win, InputConstants.KEY_C))
                    || (event.key() == InputConstants.KEY_C && InputConstants.isKeyDown(win, InputConstants.KEY_V));
        }
        return openMapKey.matches(event);
    }

    public static boolean matchesToggleRecord(KeyEvent event) {
        return toggleRecordKey != null && !toggleRecordKey.isUnbound() && toggleRecordKey.matches(event);
    }

    public static boolean matchesOpenChests(KeyEvent event) {
        return openChestsKey != null && !openChestsKey.isUnbound() && openChestsKey.matches(event);
    }

    public static boolean matchesOpenProjects(KeyEvent event) {
        return openProjectsKey != null && !openProjectsKey.isUnbound() && openProjectsKey.matches(event);
    }

    public static boolean matchesAreaCoords(KeyEvent event) {
        return areaCoordsKey != null && !areaCoordsKey.isUnbound() && areaCoordsKey.matches(event);
    }

    public static boolean matchesToggleHud(KeyEvent event) {
        return toggleHudKey != null && !toggleHudKey.isUnbound() && toggleHudKey.matches(event);
    }

    public static boolean matchesToggleMinimap(KeyEvent event) {
        return toggleMinimapKey != null && !toggleMinimapKey.isUnbound() && toggleMinimapKey.matches(event);
    }

    public static boolean matchesOpenSettings(KeyEvent event) {
        return openSettingsKey != null && !openSettingsKey.isUnbound() && openSettingsKey.matches(event);
    }

    public static boolean matchesToggleAutopilot(KeyEvent event) {
        return toggleAutopilotKey != null && !toggleAutopilotKey.isUnbound() && toggleAutopilotKey.matches(event);
    }

    public static boolean matchesStopAutopilot(KeyEvent event) {
        return stopAutopilotKey != null && !stopAutopilotKey.isUnbound() && stopAutopilotKey.matches(event);
    }

    public static boolean matchesCvGoto(KeyEvent event) {
        return cvGotoKey != null && !cvGotoKey.isUnbound() && cvGotoKey.matches(event);
    }

    public static boolean matchesToggleDiffHighlight(KeyEvent event) {
        return toggleDiffHighlightKey != null && !toggleDiffHighlightKey.isUnbound() && toggleDiffHighlightKey.matches(event);
    }

    public static boolean matchesOpenBot(KeyEvent event) {
        return openBotKey != null && !openBotKey.isUnbound() && openBotKey.matches(event);
    }

    private static String keyLabel(KeyMapping m, String fallback) {
        if (m == null || m.isUnbound()) return fallback;
        return m.getTranslatedKeyMessage().getString();
    }

    public static String botApproveKeyLabel() {
        return keyLabel(botApproveKey, "F7");
    }

    public static String botAlwaysKeyLabel() {
        return keyLabel(botAlwaysKey, "F8");
    }

    public static String botDenyKeyLabel() {
        return keyLabel(botDenyKey, "F9");
    }

    @Override
    public void onInitializeClient() {
        openMapKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.chunkvault.open_map",
                InputConstants.Type.KEYSYM,
                InputConstants.KEY_V,
                KEY_CATEGORY
        ));
        toggleRecordKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.chunkvault.toggle_record",
                InputConstants.Type.KEYSYM,
                InputConstants.UNKNOWN.getValue(),
                KEY_CATEGORY
        ));
        openChestsKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.chunkvault.open_chests",
                InputConstants.Type.KEYSYM,
                InputConstants.UNKNOWN.getValue(),
                KEY_CATEGORY
        ));
        openProjectsKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.chunkvault.open_projects",
                InputConstants.Type.KEYSYM,
                InputConstants.UNKNOWN.getValue(),
                KEY_CATEGORY
        ));
        areaCoordsKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.chunkvault.area_coords",
                InputConstants.Type.KEYSYM,
                InputConstants.UNKNOWN.getValue(),
                KEY_CATEGORY
        ));
        toggleHudKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.chunkvault.toggle_hud",
                InputConstants.Type.KEYSYM,
                InputConstants.UNKNOWN.getValue(),
                KEY_CATEGORY
        ));
        toggleMinimapKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.chunkvault.toggle_minimap",
                InputConstants.Type.KEYSYM,
                InputConstants.UNKNOWN.getValue(),
                KEY_CATEGORY
        ));
        openSettingsKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.chunkvault.open_settings",
                InputConstants.Type.KEYSYM,
                InputConstants.UNKNOWN.getValue(),
                KEY_CATEGORY
        ));
        toggleAutopilotKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.chunkvault.toggle_autopilot",
                InputConstants.Type.KEYSYM,
                InputConstants.UNKNOWN.getValue(),
                KEY_CATEGORY
        ));
        stopAutopilotKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.chunkvault.stop_autopilot",
                InputConstants.Type.KEYSYM,
                InputConstants.UNKNOWN.getValue(),
                KEY_CATEGORY
        ));
        cvGotoKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.chunkvault.cv_goto",
                InputConstants.Type.KEYSYM,
                InputConstants.UNKNOWN.getValue(),
                KEY_CATEGORY
        ));
        toggleDiffHighlightKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.chunkvault.toggle_diff_highlight",
                InputConstants.Type.KEYSYM,
                InputConstants.UNKNOWN.getValue(),
                KEY_CATEGORY
        ));
        openBotKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.chunkvault.open_bot",
                InputConstants.Type.KEYSYM,
                InputConstants.UNKNOWN.getValue(),
                KEY_CATEGORY
        ));
        botApproveKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.chunkvault.bot_approve",
                InputConstants.Type.KEYSYM,
                InputConstants.KEY_F7,
                KEY_CATEGORY
        ));
        botAlwaysKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.chunkvault.bot_always",
                InputConstants.Type.KEYSYM,
                InputConstants.KEY_F8,
                KEY_CATEGORY
        ));
        botDenyKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.chunkvault.bot_deny",
                InputConstants.Type.KEYSYM,
                InputConstants.KEY_F9,
                KEY_CATEGORY
        ));

        hotkeys = List.of(
                new HotkeyEntry(openMapKey, "hotkeys.open_map", "hotkeys.open_map.desc", 0xFF38D8FF, true),
                new HotkeyEntry(toggleRecordKey, "hotkeys.toggle_record", "hotkeys.toggle_record.desc", 0xFFFF6060, false),
                new HotkeyEntry(openChestsKey, "hotkeys.open_chests", "hotkeys.open_chests.desc", 0xFFFFB830, false),
                new HotkeyEntry(openProjectsKey, "hotkeys.open_projects", "hotkeys.open_projects.desc", 0xFFD9AE2C, false),
                new HotkeyEntry(areaCoordsKey, "hotkeys.area_coords", "hotkeys.area_coords.desc", 0xFF2AA8C4, false),
                new HotkeyEntry(toggleHudKey, "hotkeys.toggle_hud", "hotkeys.toggle_hud.desc", 0xFF70FF90, false),
                new HotkeyEntry(toggleMinimapKey, "hotkeys.toggle_minimap", "hotkeys.toggle_minimap.desc", 0xFF38D8FF, false),
                new HotkeyEntry(openSettingsKey, "hotkeys.open_settings", "hotkeys.open_settings.desc", 0xFF7B90BD, false),
                new HotkeyEntry(toggleAutopilotKey, "hotkeys.toggle_autopilot", "hotkeys.toggle_autopilot.desc", 0xFF70FF90, false),
                new HotkeyEntry(stopAutopilotKey, "hotkeys.stop_autopilot", "hotkeys.stop_autopilot.desc", 0xFFFF6B6B, false),
                new HotkeyEntry(cvGotoKey, "hotkeys.cv_goto", "hotkeys.cv_goto.desc", 0xFF5EEAD4, false),
                new HotkeyEntry(toggleDiffHighlightKey, "hotkeys.toggle_diff_highlight", "hotkeys.toggle_diff_highlight.desc", 0xFFF59E0B, false),
                new HotkeyEntry(openBotKey, "hotkeys.open_bot", "hotkeys.open_bot.desc", 0xFF50E088, false),
                new HotkeyEntry(botApproveKey, "hotkeys.bot_approve", "hotkeys.bot_approve.desc", 0xFF7CE8A8, false),
                new HotkeyEntry(botAlwaysKey, "hotkeys.bot_always", "hotkeys.bot_always.desc", 0xFF38BDF8, false),
                new HotkeyEntry(botDenyKey, "hotkeys.bot_deny", "hotkeys.bot_deny.desc", 0xFFFF6B6B, false)
        );

        AreaHudOverlay.register();
        MinimapOverlay.register();
        CenterToastOverlay.register();
        BotApprovalOverlay.register();
        ChunkDiffRenderer.register();

        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            Runnable cleanup = () -> {
                LastInteraction.clear();
                com.chunkvault.state.PlayerPlacementTracker.clear();
                AreaEtaTracker.reset();
                WoodcutterBot.get().onDisconnect();
                BotDirectWalker.stop();
                BotApprovalManager.get().clearPending();
                BaseScanner.clearSession();
                BaseAreaStore.flushNow();
                GhastAutopilot.get().onDisconnect();
                ElytraAutopilot.get().onDisconnect();
                GathererBot.get().onDisconnect();
                SafetyMonitor.get().onDisconnect();
                ChunkBlockDiffTracker.get().clear();
                UiInputGuard.clear();
                CenterToastOverlay.clear();
                if (RecordingState.get().isActive()) {
                    stopRecordingOnDisconnect();
                } else {
                    DirtyChunkTracker.clear();
                }
                ProjectMap.closeAsync();
            };
            if (client.isSameThread()) {
                cleanup.run();
            } else {
                client.execute(cleanup);
            }
        });

        ClientTickEvents.START_CLIENT_TICK.register(client -> {
            SafetyMonitor.get().tick(client);
            GhastAutopilot.get().tick(client);
            ElytraAutopilot.get().tick(client);
        });

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            AreaEtaTracker.tickSpeed();
            AutoRecord.tick();
            ProjectMap.tick();
            BaseScanner.tick(client);
            BotBlockBreaker.onClientTick();
            BotDirectWalker.onClientTick();
            GathererBot.get().tick(client);
            WoodcutterBot.get().tick(client);
            while (openMapKey.consumeClick()) {
                if (client.player != null) {
                    if (!openMapKey.isDefault() || InputConstants.isKeyDown(client.getWindow(), InputConstants.KEY_C)) {
                        client.setScreenAndShow(new MapScreen());
                    }
                }
            }
            while (toggleRecordKey.consumeClick()) {
                if (client.player != null) {
                    if (RecordingState.get().isActive()) {
                        StopResult res = stopRecording();
                        if (res != null) {
                            client.player.sendSystemMessage(Component.literal("§a[ChunkVault] "
                                    + Lang.s("toast.stopped", res.chunks(), res.chests(), res.entities())));
                        }
                    } else if (PreviewModeState.isInPreviewWorld()) {
                        client.player.sendSystemMessage(Component.literal("§c[ChunkVault] " + Lang.s("preview.record_blocked")));
                    } else if (ProjectMap.isOpen()) {
                        int captured = startRecording(ProjectMap.name());
                        if (captured >= 0) {
                            AutoRecord.setWorld(AutoRecord.serverKey(), ProjectMap.name());
                            client.player.sendSystemMessage(Component.literal("§a[ChunkVault] "
                                    + Lang.s("toast.started", captured)));
                        }
                    } else {
                        client.player.sendSystemMessage(Component.literal("§c[ChunkVault] " + Lang.s("db.no_project")));
                    }
                }
            }
            while (openChestsKey.consumeClick()) {
                if (client.player != null) {
                    if (ProjectMap.isOpen()) {
                        client.setScreenAndShow(new ContainerDatabaseScreen(null));
                    } else {
                        client.player.sendSystemMessage(Component.literal("§c[ChunkVault] " + Lang.s("db.no_project")));
                    }
                }
            }
            while (openProjectsKey.consumeClick()) {
                if (client.player != null) {
                    client.setScreenAndShow(new ExplorerScreen(null));
                }
            }
            while (areaCoordsKey.consumeClick()) {
                if (client.player != null) {
                    if (ProjectMap.isOpen()) {
                        client.setScreenAndShow(new AreaInputScreen(null));
                    } else {
                        client.player.sendSystemMessage(Component.literal("§c[ChunkVault] " + Lang.s("db.no_project")));
                    }
                }
            }
            while (toggleHudKey.consumeClick()) {
                if (client.player != null) {
                    boolean on = AreaPlan.toggleHud();
                    client.player.sendSystemMessage(Component.literal("§b[ChunkVault] "
                            + Lang.s("area.btn_hud", on ? Lang.s("common.on") : Lang.s("common.off"))));
                }
            }
            while (toggleMinimapKey.consumeClick()) {
                if (client.player != null) {
                    boolean on = !ChunkVaultSettings.get().minimapEnabled();
                    ChunkVaultSettings.get().setMinimapEnabled(on);
                    client.player.sendSystemMessage(Component.literal("§b[ChunkVault] "
                            + Lang.s("minimap.toggle_msg", on ? Lang.s("common.on") : Lang.s("common.off"))));
                }
            }
            while (openSettingsKey.consumeClick()) {
                if (client.player != null) {
                    client.setScreenAndShow(new SettingsScreen());
                }
            }
            while (toggleAutopilotKey.consumeClick()) {
                if (client.player != null) {
                    toggleAutopilot();
                }
            }
            while (stopAutopilotKey.consumeClick()) {
                if (client.player != null) {
                    stopAutopilotWithFeedback();
                }
            }
            while (cvGotoKey.consumeClick()) {
                if (client.player != null) {
                    client.setScreenAndShow(new GotoCoordsScreen(null));
                }
            }
            while (toggleDiffHighlightKey.consumeClick()) {
                if (client.player != null) {
                    boolean next = !ChunkVaultSettings.get().highlightChunkChanges();
                    ChunkVaultSettings.get().setHighlightChunkChanges(next);
                    client.player.sendSystemMessage(Component.literal("§b[ChunkVault] "
                            + Lang.s("diff.toggle_msg", next ? Lang.s("common.on") : Lang.s("common.off"))));
                }
            }
            while (openBotKey.consumeClick()) {
                if (client.player != null) {
                    client.setScreenAndShow(new BotScreen(null));
                }
            }
            while (botApproveKey.consumeClick()) {
                if (client.player != null && UiInputGuard.activeScreen() == null && BotApprovalManager.get().hasPending()) {
                    BotApprovalManager.get().approveOnce();
                }
            }
            while (botAlwaysKey.consumeClick()) {
                if (client.player != null && UiInputGuard.activeScreen() == null && BotApprovalManager.get().hasPending()) {
                    BotApprovalManager.get().approveAlways();
                }
            }
            while (botDenyKey.consumeClick()) {
                if (client.player != null && UiInputGuard.activeScreen() == null && BotApprovalManager.get().hasPending()) {
                    BotApprovalManager.get().deny();
                }
            }

            if (openMapNextTick) {
                openMapNextTick = false;
                Minecraft.getInstance().setScreenAndShow(new MapScreen());
            }
            if (openSettingsNextTick) {
                openSettingsNextTick = false;
                Minecraft.getInstance().setScreenAndShow(new SettingsScreen());
            }
            if (openChestsNextTick) {
                openChestsNextTick = false;
                if (ProjectMap.isOpen()) {
                    Minecraft.getInstance().setScreenAndShow(new ContainerDatabaseScreen(null));
                } else {
                    Minecraft.getInstance().setScreenAndShow(new MapScreen());
                }
            }
            if (openAreaInputNextTick) {
                openAreaInputNextTick = false;
                if (ProjectMap.isOpen()) {
                    Minecraft.getInstance().setScreenAndShow(new AreaInputScreen(null));
                }
            }
            if (openBotNextTick) {
                openBotNextTick = false;
                Minecraft.getInstance().setScreenAndShow(new BotScreen(null));
            }
            if (openBaseInputNextTick) {
                openBaseInputNextTick = false;
                Minecraft.getInstance().setScreenAndShow(new BaseAreaInputScreen(null));
            }
            if (openGotoCoordsNextTick) {
                openGotoCoordsNextTick = false;
                Minecraft.getInstance().setScreenAndShow(new GotoCoordsScreen(null));
            }

            tickCounter++;
            ChunkBlockDiffTracker.get().tick(client);
            if (tickCounter % 10 == 0 && RecordingState.get().isActive()) {
                AreaPlan.checkAutoStop();
            }
            if (tickCounter % 5 == 0 && RecordingState.get().isActive()) {
                var manager = RecordingState.get().saveManager();
                var level = Minecraft.getInstance().level;
                if (manager != null && level != null) {
                    manager.snapshotEntities(level);
                }
            }
            if (tickCounter % 3600 == 0 && RecordingState.get().isActive()) {
                var manager = RecordingState.get().saveManager();
                var level = Minecraft.getInstance().level;
                var player = Minecraft.getInstance().player;
                if (manager != null && level != null) {
                    manager.snapshotEntities(level);
                    UUID uuid = null;
                    CompoundTag playerTag = null;
                    boolean inOverworld = level.dimension().equals(Level.OVERWORLD);
                    var spawnPos = (player != null && inOverworld) ? player.blockPosition() : null;
                    if (player != null) {
                        uuid = Minecraft.getInstance().getUser().getProfileId();
                        playerTag = PlayerDataWriter.buildPlayerTag(
                                player, level, ChunkVaultSettings.get().savePlayerInventory(), ChunkVaultSettings.get().saveEnderChest());
                    }
                    manager.checkpointAsync(spawnPos, uuid, playerTag);
                }
            }
        });

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
                dispatcher.register(literal("chunkvault")
                        .then(literal("start")
                                .then(argument("name", StringArgumentType.greedyString())
                                        .executes(ctx -> start(ctx.getSource(), StringArgumentType.getString(ctx, "name")))))
                        .then(literal("stop").executes(ctx -> stop(ctx.getSource())))
                        .then(literal("status").executes(ctx -> status(ctx.getSource())))
                        .then(literal("map").executes(ctx -> map(ctx.getSource())))
                        .then(literal("chests").executes(ctx -> chests(ctx.getSource())))
                        .then(literal("settings").executes(ctx -> settings(ctx.getSource())))
                        .then(literal("exportpng").executes(ctx -> exportPng(ctx.getSource())))
                        .then(literal("area")
                                .then(literal("set")
                                        .executes(ctx -> areaSetGui(ctx.getSource()))
                                        .then(argument("x1", IntegerArgumentType.integer())
                                                .then(argument("z1", IntegerArgumentType.integer())
                                                        .then(argument("x2", IntegerArgumentType.integer())
                                                                .then(argument("z2", IntegerArgumentType.integer())
                                                                        .executes(ctx -> areaSet(ctx.getSource(),
                                                                                IntegerArgumentType.getInteger(ctx, "x1"),
                                                                                IntegerArgumentType.getInteger(ctx, "z1"),
                                                                                IntegerArgumentType.getInteger(ctx, "x2"),
                                                                                IntegerArgumentType.getInteger(ctx, "z2"))))))))
                                .then(literal("radius")
                                        .then(argument("blocks", IntegerArgumentType.integer(16, AreaPlan.WORLD_BORDER))
                                                .executes(ctx -> areaRadius(ctx.getSource(),
                                                        IntegerArgumentType.getInteger(ctx, "blocks")))))
                                .then(literal("clear").executes(ctx -> areaClear(ctx.getSource())))
                                .then(literal("hud").executes(ctx -> areaHud(ctx.getSource())))
                                .then(literal("autostop").executes(ctx -> areaAutoStop(ctx.getSource())))
                                .then(literal("clip").executes(ctx -> areaClip(ctx.getSource())))
                                .then(literal("trim").executes(ctx -> areaTrim(ctx.getSource()))))
                        .then(literal("fixworld")
                                .then(argument("name", StringArgumentType.greedyString())
                                        .executes(ctx -> fixWorld(ctx.getSource(), StringArgumentType.getString(ctx, "name")))))
                        .then(literal("auto")
                                .then(literal("start").executes(ctx -> autoStart(ctx.getSource())))
                                .then(literal("stop").executes(ctx -> autoStop(ctx.getSource())))
                                .then(literal("mode")
                                        .then(argument("mode", StringArgumentType.word())
                                                .executes(ctx -> autoMode(ctx.getSource(), StringArgumentType.getString(ctx, "mode")))))
                                .then(literal("y")
                                        .then(argument("height", IntegerArgumentType.integer(35, 318))
                                                .executes(ctx -> autoHeight(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "height"))))))
                );
                dispatcher.register(literal("cv")
                        .executes(ctx -> cvUsage(ctx.getSource()))
                        .then(argument("x", IntegerArgumentType.integer())
                                .then(argument("b", IntegerArgumentType.integer())
                                        .executes(ctx -> cvGoto(ctx.getSource(),
                                                IntegerArgumentType.getInteger(ctx, "x"),
                                                null,
                                                IntegerArgumentType.getInteger(ctx, "b"),
                                                true))
                                        .then(argument("z", IntegerArgumentType.integer())
                                                .executes(ctx -> cvGoto(ctx.getSource(),
                                                        IntegerArgumentType.getInteger(ctx, "x"),
                                                        IntegerArgumentType.getInteger(ctx, "b"),
                                                        IntegerArgumentType.getInteger(ctx, "z"),
                                                        true)))))
                        .then(literal("goto")
                                .then(argument("x", IntegerArgumentType.integer())
                                        .then(argument("b", IntegerArgumentType.integer())
                                                .executes(ctx -> cvGoto(ctx.getSource(),
                                                        IntegerArgumentType.getInteger(ctx, "x"),
                                                        null,
                                                        IntegerArgumentType.getInteger(ctx, "b"),
                                                        true))
                                                .then(argument("z", IntegerArgumentType.integer())
                                                        .executes(ctx -> cvGoto(ctx.getSource(),
                                                                IntegerArgumentType.getInteger(ctx, "x"),
                                                                IntegerArgumentType.getInteger(ctx, "b"),
                                                                IntegerArgumentType.getInteger(ctx, "z"),
                                                                true))))))
                        .then(literal("hover")
                                .then(argument("x", IntegerArgumentType.integer())
                                        .then(argument("b", IntegerArgumentType.integer())
                                                .executes(ctx -> cvGoto(ctx.getSource(),
                                                        IntegerArgumentType.getInteger(ctx, "x"),
                                                        null,
                                                        IntegerArgumentType.getInteger(ctx, "b"),
                                                        false))
                                                .then(argument("z", IntegerArgumentType.integer())
                                                        .executes(ctx -> cvGoto(ctx.getSource(),
                                                                IntegerArgumentType.getInteger(ctx, "x"),
                                                                IntegerArgumentType.getInteger(ctx, "b"),
                                                                IntegerArgumentType.getInteger(ctx, "z"),
                                                                false))))))
                        .then(literal("land")
                                .executes(ctx -> cvLandHere(ctx.getSource()))
                                .then(argument("x", IntegerArgumentType.integer())
                                        .then(argument("b", IntegerArgumentType.integer())
                                                .executes(ctx -> cvGoto(ctx.getSource(),
                                                        IntegerArgumentType.getInteger(ctx, "x"),
                                                        null,
                                                        IntegerArgumentType.getInteger(ctx, "b"),
                                                        true))
                                                .then(argument("z", IntegerArgumentType.integer())
                                                        .executes(ctx -> cvGoto(ctx.getSource(),
                                                                IntegerArgumentType.getInteger(ctx, "x"),
                                                                IntegerArgumentType.getInteger(ctx, "b"),
                                                                IntegerArgumentType.getInteger(ctx, "z"),
                                                                true))))))
                        .then(literal("gui").executes(ctx -> cvGui(ctx.getSource())))
                        .then(literal("netherseed")
                                .then(argument("value", StringArgumentType.greedyString())
                                        .executes(ctx -> cvNetherSeed(ctx.getSource(), StringArgumentType.getString(ctx, "value")))))
                        .then(literal("diff")
                                .executes(ctx -> cvDiffToggle(ctx.getSource()))
                                .then(literal("xray").executes(ctx -> cvDiffXray(ctx.getSource())))
                                .then(literal("clear").executes(ctx -> cvDiffClear(ctx.getSource()))))
                        .then(literal("stop").executes(ctx -> autoStop(ctx.getSource())))
                        .then(literal("map").executes(ctx -> map(ctx.getSource())))
                        .then(literal("bot")
                                .executes(ctx -> cvBotGui(ctx.getSource()))
                                .then(literal("start").executes(ctx -> cvBotStart(ctx.getSource())))
                                .then(literal("stop").executes(ctx -> cvBotStop(ctx.getSource())))
                                .then(literal("status").executes(ctx -> cvBotStatus(ctx.getSource())))
                                .then(literal("approve").executes(ctx -> cvBotApprove(ctx.getSource(), false)))
                                .then(literal("always").executes(ctx -> cvBotApprove(ctx.getSource(), true)))
                                .then(literal("deny").executes(ctx -> cvBotDeny(ctx.getSource())))
                                .then(literal("wood")
                                        .then(argument("type", StringArgumentType.word())
                                                .executes(ctx -> cvBotWood(ctx.getSource(), StringArgumentType.getString(ctx, "type")))))
                                .then(literal("seed")
                                        .then(argument("value", StringArgumentType.greedyString())
                                                .executes(ctx -> cvBotSeed(ctx.getSource(), StringArgumentType.getString(ctx, "value")))))
                                .then(literal("scan").executes(ctx -> cvBaseScan(ctx.getSource())))
                                .then(literal("bed").executes(ctx -> cvBotSetBed(ctx.getSource())))
                                .then(literal("chest").executes(ctx -> cvBotAddChest(ctx.getSource(), false)))
                                .then(literal("gear").executes(ctx -> cvBotAddChest(ctx.getSource(), true)))
                                .then(literal("buffer").executes(ctx -> cvBotAddBufferChest(ctx.getSource())))
                                .then(literal("forest").executes(ctx -> cvBotSetForest(ctx.getSource()))))
                        .then(literal("base")
                                .executes(ctx -> cvBaseGui(ctx.getSource()))
                                .then(literal("add")
                                        .then(argument("radius", IntegerArgumentType.integer(8, 20000))
                                                .executes(ctx -> cvBaseAddRadius(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "radius")))))
                                .then(literal("list").executes(ctx -> cvBaseList(ctx.getSource())))
                                .then(literal("clear").executes(ctx -> cvBaseClear(ctx.getSource())))
                                .then(literal("protect").executes(ctx -> cvBaseProtectToggle(ctx.getSource())))
                                .then(literal("scan").executes(ctx -> cvBaseScan(ctx.getSource()))))
                        .then(literal("portal")
                                .then(literal("list").executes(ctx -> cvPortalList(ctx.getSource())))
                                .then(literal("add")
                                        .executes(ctx -> cvPortalAdd(ctx.getSource(), null))
                                        .then(argument("name", StringArgumentType.greedyString())
                                                .executes(ctx -> cvPortalAdd(ctx.getSource(), StringArgumentType.getString(ctx, "name")))))
                                .then(literal("radius")
                                        .then(argument("blocks", IntegerArgumentType.integer(8, 2048))
                                                .executes(ctx -> cvPortalRadius(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "blocks")))))
                                .then(literal("toggle").executes(ctx -> cvPortalToggle(ctx.getSource())))
                                .then(literal("pin")
                                        .executes(ctx -> cvPortalPin(ctx.getSource(), null))
                                        .then(argument("radius", IntegerArgumentType.integer(8, 2048))
                                                .executes(ctx -> cvPortalPin(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "radius")))))
                                .then(literal("unpin").executes(ctx -> cvPortalUnpin(ctx.getSource()))))
                );
        });
    }

    public static int startRecording(String name) {
        if (PreviewModeState.isInPreviewWorld()) {
            return -1;
        }
        Path gameDir = FabricLoader.getInstance().getGameDir();
        if (!RecordingState.get().start(gameDir, name)) {
            return -1;
        }
        DirtyChunkTracker.clear();
        ProjectMap.ensureOpen(RecordingState.sanitize(name));
        AreaPlan.resetAutoStopTrigger();
        var level = Minecraft.getInstance().level;
        if (level != null) {
            try {
                var worldGen = VoidWorldGenBuilder.build(level);
                VoidWorldGenBuilder.writeToWorld(RecordingState.get().saveManager().rootDir(), worldGen);
            } catch (Exception e) {
                System.err.println("[ChunkVault] Failed to build world_gen_settings.dat: " + e);
            }
            var manager = RecordingState.get().saveManager();
            var player = Minecraft.getInstance().player;
            if (manager != null) {
                boolean inOverworld = level.dimension().equals(Level.OVERWORLD);
                var spawnPos = (player != null && inOverworld) ? player.blockPosition() : null;
                UUID uuid = player != null ? Minecraft.getInstance().getUser().getProfileId() : null;
                manager.writeInitialLevelDatAsync(spawnPos, uuid);
            }
        }
        return snapshotAlreadyLoadedChunks();
    }

    public static StopResult stopRecording() {
        return stopRecordingInternal(true, ProjectMap::save);
    }

    private static void stopRecordingOnDisconnect() {
        stopRecordingInternal(true, null);
    }

    private static StopResult stopRecordingInternal(boolean async, Runnable onDone) {
        if (!RecordingState.get().isActive()) {
            if (!async) {
                RecordingState.get().awaitFinished();
            }
            return null;
        }
        var manager = RecordingState.get().saveManager();
        if (manager == null) {
            return null;
        }
        var player = Minecraft.getInstance().player;
        var level = Minecraft.getInstance().level;
        if (level != null) {
            snapshotDirtyOrUnsavedLoadedChunks();
            manager.snapshotEntities(level);
        }
        int chunks = manager.chunksSaved();
        int chests = manager.chestsSeen();
        int entities = manager.entitiesSeen();

        UUID uuid = null;
        CompoundTag playerTag = null;
        boolean inOverworld = level != null && level.dimension().equals(Level.OVERWORLD);
        var spawnPos = (player != null && inOverworld) ? player.blockPosition() : null;

        if (player != null && level != null) {
            uuid = Minecraft.getInstance().getUser().getProfileId();
            playerTag = PlayerDataWriter.buildPlayerTag(
                    player, level, ChunkVaultSettings.get().savePlayerInventory(), ChunkVaultSettings.get().saveEnderChest());
        }

        LastInteraction.clear();
        DirtyChunkTracker.clear();
        Path dir;
        if (async) {
            dir = RecordingState.get().stopAsync(spawnPos, uuid, playerTag, onDone);
        } else {
            dir = RecordingState.get().stop(spawnPos, uuid, playerTag);
            if (onDone != null) {
                onDone.run();
            }
        }
        return new StopResult(chunks, chests, entities, dir);
    }

    public static StopResult stopRecordingSync() {
        return stopRecordingInternal(false, ProjectMap::save);
    }

    private static int snapshotAlreadyLoadedChunks() {
        var level = Minecraft.getInstance().level;
        var player = Minecraft.getInstance().player;
        var manager = RecordingState.get().saveManager();
        if (level == null || player == null || manager == null) {
            return 0;
        }
        int centerX = player.blockPosition().getX() >> 4;
        int centerZ = player.blockPosition().getZ() >> 4;
        int radius = Minecraft.getInstance().options.getEffectiveRenderDistance() + 2;
        int count = 0;
        String dimensionId = level.dimension().identifier().toString();
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                int cx = centerX + dx;
                int cz = centerZ + dz;
                var chunk = level.getChunk(cx, cz);
                if (chunk instanceof LevelChunk levelChunk && !(chunk instanceof EmptyLevelChunk)) {
                    if (manager.saveChunk(level, levelChunk)) {
                        int[] px = MapCache.update(level, levelChunk);
                        if (px != null) {
                            ProjectMap.onChunkRecorded(dimensionId, cx, cz, px);
                        }
                        count++;
                    }
                }
            }
        }
        return count;
    }

    private static int snapshotDirtyOrUnsavedLoadedChunks() {
        var level = Minecraft.getInstance().level;
        var player = Minecraft.getInstance().player;
        var manager = RecordingState.get().saveManager();
        if (level == null || player == null || manager == null) {
            return 0;
        }
        int centerX = player.blockPosition().getX() >> 4;
        int centerZ = player.blockPosition().getZ() >> 4;
        int radius = Minecraft.getInstance().options.getEffectiveRenderDistance() + 2;
        int count = 0;
        String dimensionId = level.dimension().identifier().toString();
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                int cx = centerX + dx;
                int cz = centerZ + dz;
                boolean dirty = DirtyChunkTracker.consume(dimensionId, cx, cz);
                if (!dirty && manager.hasRecordedChunk(dimensionId, cx, cz)) {
                    continue;
                }
                var chunk = level.getChunk(cx, cz);
                if (chunk instanceof LevelChunk levelChunk && !(chunk instanceof EmptyLevelChunk)) {
                    if (manager.saveChunk(level, levelChunk)) {
                        int[] px = MapCache.update(level, levelChunk);
                        if (px != null) {
                            ProjectMap.onChunkRecorded(dimensionId, cx, cz, px);
                        }
                        count++;
                    }
                }
            }
        }
        return count;
    }

    private int areaSetGui(FabricClientCommandSource source) {
        if (!ProjectMap.isOpen()) {
            source.sendFeedback(Component.literal("§c[ChunkVault] " + Lang.s("db.no_project")));
            return 0;
        }
        openAreaInputNextTick = true;
        return 1;
    }

    private int areaSet(FabricClientCommandSource source, int x1, int z1, int x2, int z2) {
        if (!ProjectMap.isOpen()) {
            source.sendFeedback(Component.literal("§c[ChunkVault] " + Lang.s("db.no_project")));
            return 0;
        }
        var level = Minecraft.getInstance().level;
        if (level == null) {
            return 0;
        }
        AreaPlan.setFromBlocks(level.dimension().identifier().toString(), x1, z1, x2, z2);
        source.sendFeedback(Component.literal("§a[ChunkVault] " + Lang.s("area.set_toast", AreaPlan.totalChunks())));
        return 1;
    }

    private int areaRadius(FabricClientCommandSource source, int radiusBlocks) {
        if (!ProjectMap.isOpen()) {
            source.sendFeedback(Component.literal("§c[ChunkVault] " + Lang.s("db.no_project")));
            return 0;
        }
        var mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) {
            return 0;
        }
        AreaPlan.setRadiusBlocks(mc.level.dimension().identifier().toString(),
                mc.player.blockPosition().getX(), mc.player.blockPosition().getZ(), radiusBlocks);
        source.sendFeedback(Component.literal("§a[ChunkVault] " + Lang.s("area.set_toast", AreaPlan.totalChunks())));
        return 1;
    }

    private int areaClear(FabricClientCommandSource source) {
        AreaPlan.clearPlan();
        source.sendFeedback(Component.literal("§e[ChunkVault] " + Lang.s("area.cleared")));
        return 1;
    }

    private int areaHud(FabricClientCommandSource source) {
        boolean on = AreaPlan.toggleHud();
        source.sendFeedback(Component.literal("§b[ChunkVault] "
                + Lang.s("area.btn_hud", on ? Lang.s("common.on") : Lang.s("common.off"))));
        return 1;
    }

    private int areaAutoStop(FabricClientCommandSource source) {
        boolean on = AreaPlan.toggleAutoStop();
        source.sendFeedback(Component.literal("§b[ChunkVault] "
                + Lang.s("area.btn_autostop", on ? Lang.s("common.on") : Lang.s("common.off"))));
        return 1;
    }

    private int areaClip(FabricClientCommandSource source) {
        boolean on = AreaPlan.toggleClipToArea();
        source.sendFeedback(Component.literal("§b[ChunkVault] "
                + Lang.s("area.btn_clip", on ? Lang.s("common.on") : Lang.s("common.off"))));
        return 1;
    }

    private int areaTrim(FabricClientCommandSource source) {
        if (RecordingState.get().isActive()) {
            source.sendFeedback(Component.literal("§c[ChunkVault] " + Lang.s("toast.stop_first")));
            return 0;
        }
        if (!AreaPlan.isActive()) {
            source.sendFeedback(Component.literal("§e[ChunkVault] " + Lang.s("area.trim_empty")));
            return 0;
        }
        var res = AreaPlan.trimProjectToArea();
        if (res.removedChunks() == 0 && res.removedContainers() == 0) {
            source.sendFeedback(Component.literal("§e[ChunkVault] " + Lang.s("area.trim_empty")));
        } else {
            source.sendFeedback(Component.literal("§a[ChunkVault] "
                    + Lang.s("area.trimmed", res.removedChunks(), res.removedContainers())));
        }
        return 1;
    }

    private int fixWorld(FabricClientCommandSource source, String name) {
        var level = Minecraft.getInstance().level;
        if (level == null) {
            source.sendFeedback(Component.literal("§c[ChunkVault] " + Lang.s("cmd.need_world")));
            return 0;
        }
        Path gameDir = FabricLoader.getInstance().getGameDir();
        Path[] targets = {
                gameDir.resolve("saves").resolve(name),
                gameDir.resolve("chunkvault").resolve(name)
        };

        int fixed = 0;
        try {
            var settings = VoidWorldGenBuilder.build(level);
            for (Path target : targets) {
                if (Files.isDirectory(target)) {
                    VoidWorldGenBuilder.writeToWorld(target, settings);
                    fixed++;
                    source.sendFeedback(Component.literal("§a[ChunkVault] " + Lang.s("cmd.fixed", target.toString())));
                }
            }
        } catch (Exception e) {
            source.sendFeedback(Component.literal("§c[ChunkVault] " + Lang.s("cmd.fix_failed", String.valueOf(e))));
            return 0;
        }
        if (fixed == 0) {
            source.sendFeedback(Component.literal("§c[ChunkVault] " + Lang.s("cmd.world_not_found", name)));
            return 0;
        }
        return 1;
    }

    private int map(FabricClientCommandSource source) {
        openMapNextTick = true;
        return 1;
    }

    private int chests(FabricClientCommandSource source) {
        if (!ProjectMap.isOpen()) {
            source.sendFeedback(Component.literal("§c[ChunkVault] " + Lang.s("db.no_project")));
            return 0;
        }
        openChestsNextTick = true;
        return 1;
    }

    private int exportPng(FabricClientCommandSource source) {
        var level = Minecraft.getInstance().level;
        if (level == null) {
            return 0;
        }
        String dim = level.dimension().identifier().toString();
        return MapPngExporter.exportCurrentDimensionAsync(dim, null) ? 1 : 0;
    }

    private int settings(FabricClientCommandSource source) {
        openSettingsNextTick = true;
        return 1;
    }

    public static boolean toggleAutopilot() {
        if (GhastAutopilot.get().isActive()
                || GhastAutopilot.get().state() == GhastAutopilot.State.PAUSED_ALERT) {
            GhastAutopilot.get().stop();
            return true;
        }
        if (ElytraAutopilot.get().isActive()
                || ElytraAutopilot.get().state() == ElytraAutopilot.State.PAUSED_ALERT) {
            ElytraAutopilot.get().stop();
            return true;
        }
        return startAutopilot();
    }

    public static boolean startAutopilot() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) {
            return false;
        }
        if (GhastAutopilot.activeGhast(mc.player) != null) {
            return GhastAutopilot.get().start();
        }
        if (mc.player.getItemBySlot(EquipmentSlot.CHEST).is(Items.ELYTRA)) {
            return ElytraAutopilot.get().start();
        }
        mc.player.sendSystemMessage(Component.literal("§c[ChunkVault] " + Lang.s("autopilot.need_mount_or_elytra")));
        return false;
    }

    public static void stopAutopilot() {
        if (GhastAutopilot.get().isActive()
                || GhastAutopilot.get().state() == GhastAutopilot.State.PAUSED_ALERT) {
            GhastAutopilot.get().stop();
        }
        if (ElytraAutopilot.get().isActive()
                || ElytraAutopilot.get().state() == ElytraAutopilot.State.PAUSED_ALERT) {
            ElytraAutopilot.get().stop();
        }
    }

    public static boolean stopAutopilotWithFeedback() {
        boolean stopped = false;
        if (GhastAutopilot.get().isActive()
                || GhastAutopilot.get().state() == GhastAutopilot.State.PAUSED_ALERT) {
            GhastAutopilot.get().stop();
            stopped = true;
        }
        if (ElytraAutopilot.get().isActive()
                || ElytraAutopilot.get().state() == ElytraAutopilot.State.PAUSED_ALERT) {
            ElytraAutopilot.get().stop();
            stopped = true;
        }
        if (!stopped) {
            Minecraft mc = Minecraft.getInstance();
            if (mc.player != null) {
                mc.player.sendSystemMessage(Component.literal("§7[ChunkVault] " + Lang.s("autopilot.none_active")));
            }
        }
        return stopped;
    }

    private int cvGui(FabricClientCommandSource source) {
        openGotoCoordsNextTick = true;
        return 1;
    }

    private int cvNetherSeed(FabricClientCommandSource source, String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        if (trimmed.isEmpty() || "clear".equalsIgnoreCase(trimmed)
                || "none".equalsIgnoreCase(trimmed) || "off".equalsIgnoreCase(trimmed)) {
            ChunkVaultSettings.get().clearBotNetherSeedOverride();
            source.sendFeedback(Component.literal("§e[ChunkVault] " + Lang.s("autopilot.nether.seed_cleared")));
            return 1;
        }
        var parsed = BotSeedOracle.parseSeedString(trimmed);
        if (parsed.isEmpty()) {
            source.sendFeedback(Component.literal("§c[ChunkVault] " + Lang.s("area.input.err_number")));
            return 0;
        }
        long seed = parsed.getAsLong();
        ChunkVaultSettings.get().setBotNetherSeedOverride(seed);
        source.sendFeedback(Component.literal("§a[ChunkVault] " + Lang.s("autopilot.nether.seed_set", seed)));
        return 1;
    }

    private int cvDiffToggle(FabricClientCommandSource source) {
        boolean next = !ChunkVaultSettings.get().highlightChunkChanges();
        ChunkVaultSettings.get().setHighlightChunkChanges(next);
        source.sendFeedback(Component.literal("§b[ChunkVault] "
                + Lang.s("diff.toggle_msg", next ? Lang.s("common.on") : Lang.s("common.off"))));
        return 1;
    }

    private int cvDiffXray(FabricClientCommandSource source) {
        boolean next = !ChunkVaultSettings.get().highlightChunkChangesThroughWalls();
        ChunkVaultSettings.get().setHighlightChunkChangesThroughWalls(next);
        source.sendFeedback(Component.literal("§b[ChunkVault] "
                + Lang.s("diff.xray_msg", next ? Lang.s("common.on") : Lang.s("common.off"))));
        return 1;
    }

    private int cvDiffClear(FabricClientCommandSource source) {
        ChunkBlockDiffTracker.get().clear();
        source.sendFeedback(Component.literal("§e[ChunkVault] " + Lang.s("diff.cleared")));
        return 1;
    }

    private int cvUsage(FabricClientCommandSource source) {
        source.sendFeedback(Component.literal("§b[ChunkVault] §f" + Lang.s("cmd.cv.usage")));
        return 1;
    }

    private int cvGoto(FabricClientCommandSource source, int x, Integer y, int z, boolean land) {
        return ElytraAutopilot.get().startGoto(x, y, z, land) ? 1 : 0;
    }

    private int cvLandHere(FabricClientCommandSource source) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) {
            return 0;
        }
        return ElytraAutopilot.get().startGoto(
                Mth.floor(mc.player.getX()),
                null,
                Mth.floor(mc.player.getZ()),
                true) ? 1 : 0;
    }

    private int autoStart(FabricClientCommandSource source) {
        return startAutopilot() ? 1 : 0;
    }

    private int autoStop(FabricClientCommandSource source) {
        stopAutopilot();
        return 1;
    }

    private int autoMode(FabricClientCommandSource source, String raw) {
        RouteMode mode = RouteMode.byId(raw);
        ChunkVaultSettings.get().setAutopilotRouteMode(mode);
        source.sendFeedback(Component.literal("§a[ChunkVault] "
                + Lang.s("autopilot.mode_set", Lang.s("autopilot.mode." + mode.id()))));
        return 1;
    }

    private int autoHeight(FabricClientCommandSource source, int y) {
        var level = Minecraft.getInstance().level;
        String dim = level != null ? level.dimension().identifier().toString() : "minecraft:overworld";
        ChunkVaultSettings.get().setAutopilotTargetY(dim, y);
        source.sendFeedback(Component.literal("§a[ChunkVault] "
                + Lang.s("autopilot.height_set", ChunkVaultSettings.get().autopilotTargetY(dim))));
        return 1;
    }

    private int start(FabricClientCommandSource source, String name) {
        if (PreviewModeState.isInPreviewWorld()) {
            source.sendFeedback(Component.literal("§c[ChunkVault] " + Lang.s("preview.record_blocked")));
            return 0;
        }
        int snapshotted = startRecording(name);
        if (snapshotted >= 0) {
            source.sendFeedback(Component.literal(
                    "§a[ChunkVault] " + Lang.s("cmd.started", name, snapshotted)));
        } else {
            source.sendFeedback(Component.literal(
                    "§c[ChunkVault] " + Lang.s("cmd.already", RecordingState.get().sessionName())));
        }
        return 1;
    }

    private int stop(FabricClientCommandSource source) {
        StopResult result = stopRecording();
        if (result == null) {
            source.sendFeedback(Component.literal("§c[ChunkVault] " + Lang.s("cmd.not_active")));
            return 0;
        }
        source.sendFeedback(Component.literal(
                "§a[ChunkVault] " + Lang.s("cmd.done", result.chunks(), result.chests(), result.entities(), result.dir().toString())));
        source.sendFeedback(Component.literal("§b[ChunkVault] " + Lang.s("cmd.hint_spawn")));
        return 1;
    }

    private int status(FabricClientCommandSource source) {
        if (!RecordingState.get().isActive()) {
            source.sendFeedback(Component.literal("§7[ChunkVault] " + Lang.s("cmd.inactive")));
            return 0;
        }
        var manager = RecordingState.get().saveManager();
        source.sendFeedback(Component.literal(
                "§b[ChunkVault] " + Lang.s("cmd.status",
                        RecordingState.get().sessionName(),
                        manager.chunksSaved(),
                        manager.chestsSeen(),
                        manager.entitiesSeen())));
        return 1;
    }

    private int cvBotGui(FabricClientCommandSource source) {
        openBotNextTick = true;
        return 1;
    }

    private int cvBotStart(FabricClientCommandSource source) {
        return WoodcutterBot.get().start() ? 1 : 0;
    }

    private int cvBotStop(FabricClientCommandSource source) {
        WoodcutterBot.get().stop(Lang.s("bot.msg.stopped_user"));
        return 1;
    }

    private int cvBotStatus(FabricClientCommandSource source) {
        WoodcutterBot bot = WoodcutterBot.get();
        source.sendFeedback(Component.literal("§b[ChunkVault] " + Lang.s("bot.cmd.status",
                Lang.s(bot.stateLangKey()),
                bot.choppedLogs(),
                BaseAreaStore.zones().size(),
                BaseAreaStore.state().portals.size())));
        return 1;
    }

    private int cvBotApprove(FabricClientCommandSource source, boolean always) {
        boolean ok = always ? BotApprovalManager.get().approveAlways() : BotApprovalManager.get().approveOnce();
        if (!ok) {
            source.sendFeedback(Component.literal("§7[ChunkVault] " + Lang.s("bot.approval.none_pending")));
            return 0;
        }
        return 1;
    }

    private int cvBotDeny(FabricClientCommandSource source) {
        if (!BotApprovalManager.get().deny()) {
            source.sendFeedback(Component.literal("§7[ChunkVault] " + Lang.s("bot.approval.none_pending")));
            return 0;
        }
        return 1;
    }

    private int cvBotWood(FabricClientCommandSource source, String rawType) {
        WoodType wt = WoodType.byName(rawType);
        ChunkVaultSettings.get().setBotWoodType(wt.name());
        source.sendFeedback(Component.literal("§a[ChunkVault] " + Lang.s("bot.cmd.wood_set", Lang.s(wt.langKey()))));
        return 1;
    }

    private int cvBotSeed(FabricClientCommandSource source, String value) {
        var opt = BotSeedOracle.parseSeedString(value);
        if (opt.isEmpty()) {
            ChunkVaultSettings.get().clearBotSeedOverride();
            source.sendFeedback(Component.literal("§e[ChunkVault] " + Lang.s("bot.cmd.seed_cleared")));
            return 1;
        }
        ChunkVaultSettings.get().setBotSeedOverride(opt.getAsLong());
        source.sendFeedback(Component.literal("§a[ChunkVault] " + Lang.s("bot.cmd.seed_set", opt.getAsLong())));
        return 1;
    }

    private int cvBotSetBed(FabricClientCommandSource source) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) return 0;
        BlockPos pos = BaseScanner.lookTargetOrPlayer(mc);
        String dim = mc.level.dimension().identifier().toString();
        BaseAreaStore.state().setManualBedPos(pos, dim);
        source.sendFeedback(Component.literal("§a[ChunkVault] " + Lang.s("bot.cmd.bed_set", pos.toShortString())));
        return 1;
    }

    private int cvBotAddChest(FabricClientCommandSource source, boolean gear) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) return 0;
        BlockPos pos = BaseScanner.lookTargetOrPlayer(mc);
        String dim = mc.level.dimension().identifier().toString();
        if (gear) BaseAreaStore.state().addGearChest(pos, dim);
        else BaseAreaStore.state().addDepositChest(pos, dim);
        source.sendFeedback(Component.literal("§a[ChunkVault] " + Lang.s(gear ? "bot.cmd.gear_added" : "bot.cmd.chest_added", pos.toShortString())));
        return 1;
    }

    private int cvBotAddBufferChest(FabricClientCommandSource source) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) return 0;
        BlockPos pos = BaseScanner.lookTargetOrPlayer(mc);
        String dim = mc.level.dimension().identifier().toString();
        BaseAreaStore.state().addBufferChest(pos, dim);
        source.sendFeedback(Component.literal("§a[ChunkVault] " + Lang.s("bot.cmd.buffer_added", pos.toShortString())));
        return 1;
    }

    private int cvBotSetForest(FabricClientCommandSource source) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return 0;
        BlockPos pos = mc.player.blockPosition();
        BaseAreaStore.state().setManualForestPos(pos);
        BaseAreaStore.activeForestTarget = pos;
        source.sendFeedback(Component.literal("§a[ChunkVault] " + Lang.s("bot.toast.forest_set", pos.getX(), pos.getZ())));
        return 1;
    }

    private int cvBaseGui(FabricClientCommandSource source) {
        openBaseInputNextTick = true;
        return 1;
    }

    private int cvBaseAddRadius(FabricClientCommandSource source, int radius) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) return 0;
        String dim = mc.level.dimension().identifier().toString();
        BaseAreaStore.BaseZone added = BaseAreaStore.addZoneRadius(dim, null,
                (int) Math.floor(mc.player.getX()),
                (int) Math.floor(mc.player.getZ()), radius);
        if (added != null) {
            source.sendFeedback(Component.literal("§a[ChunkVault] " + Lang.s("base.toast.added", added.name())));
            if (ChunkVaultSettings.get().botAutoScanBase()) BaseScanner.scanNow(mc, false);
        }
        return 1;
    }

    private int cvBaseList(FabricClientCommandSource source) {
        List<BaseAreaStore.BaseZone> zones = BaseAreaStore.zones();
        if (zones.isEmpty()) {
            source.sendFeedback(Component.literal("§7[ChunkVault] " + Lang.s("base.zones.empty")));
            return 1;
        }
        for (BaseAreaStore.BaseZone z : zones) {
            source.sendFeedback(Component.literal("§a[ChunkVault] §f" + z.name() + " §7[" + z.dimension()
                    + "] X:" + z.minX() + ".." + z.maxX() + " Z:" + z.minZ() + ".." + z.maxZ()
                    + (z.protectBreak() ? " §e(protect)" : "")));
        }
        return 1;
    }

    private int cvBaseClear(FabricClientCommandSource source) {
        Minecraft mc = Minecraft.getInstance();
        String dim = mc.level != null ? mc.level.dimension().identifier().toString() : null;
        BaseAreaStore.state().clearZonesForDimension(dim);
        source.sendFeedback(Component.literal("§e[ChunkVault] " + Lang.s("base.toast.cleared")));
        return 1;
    }

    private int cvBaseProtectToggle(FabricClientCommandSource source) {
        boolean next = !BaseAreaStore.state().baseProtectBreak;
        BaseAreaStore.state().setBaseProtectBreak(next);
        source.sendFeedback(Component.literal("§b[ChunkVault] " + Lang.s("base.bar.protect",
                next ? Lang.s("common.on") : Lang.s("common.off"))));
        return 1;
    }

    private int cvBaseScan(FabricClientCommandSource source) {
        Minecraft mc = Minecraft.getInstance();
        BaseScanner.scanNow(mc, true);
        return 1;
    }

    private int cvPortalList(FabricClientCommandSource source) {
        List<BaseAreaStore.PortalEntry> list = BaseAreaStore.state().portals;
        if (list.isEmpty()) {
            source.sendFeedback(Component.literal("§7[ChunkVault] " + Lang.s("portal.list.empty")));
            return 1;
        }
        for (BaseAreaStore.PortalEntry p : list) {
            source.sendFeedback(Component.literal("§d[ChunkVault] §f" + p.name() + " §7[" + p.dimension() + "] "
                    + p.pos().toShortString()
                    + (p.linkedPos() != null ? " -> " + p.linkedPos().toShortString() : "")));
        }
        return 1;
    }

    private int cvPortalAdd(FabricClientCommandSource source, String rawName) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) return 0;
        String dim = mc.level.dimension().identifier().toString();
        BaseAreaStore.BaseState base = BaseAreaStore.state();
        String name = (rawName == null || rawName.isBlank()) ? base.nextAutoPortalName(dim) : rawName.trim();
        BlockPos pos = mc.player.blockPosition();
        base.addOrUpdatePortal(new BaseAreaStore.PortalEntry(name, dim, pos, null, false, System.currentTimeMillis()));
        source.sendFeedback(Component.literal("§d[ChunkVault] " + Lang.s("bot.portal.remembered", pos.toShortString())));
        return 1;
    }

    private int cvPortalRadius(FabricClientCommandSource source, int radius) {
        BaseAreaStore.BaseState base = BaseAreaStore.state();
        base.setNoPortalPlayerRadius(radius);
        base.setForbidPortalNearPlayer(true);
        source.sendFeedback(Component.literal("§a[ChunkVault] " + Lang.s("portal.cmd.radius_set", base.noPortalPlayerRadius)));
        return 1;
    }

    private int cvPortalToggle(FabricClientCommandSource source) {
        BaseAreaStore.BaseState base = BaseAreaStore.state();
        boolean next = !base.forbidPortalNearPlayer;
        base.setForbidPortalNearPlayer(next);
        source.sendFeedback(Component.literal("§b[ChunkVault] " + Lang.s("portal.cmd.toggled",
                next ? Lang.s("common.on") : Lang.s("common.off"), base.noPortalPlayerRadius)));
        return 1;
    }

    private int cvPortalPin(FabricClientCommandSource source, Integer radius) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) return 0;
        BaseAreaStore.BaseState base = BaseAreaStore.state();
        int r = radius != null ? radius : base.noPortalPlayerRadius;
        String dim = mc.level.dimension().identifier().toString();
        BlockPos pos = mc.player.blockPosition();
        base.setPinnedNoPortalAnchor(pos, dim, r);
        source.sendFeedback(Component.literal("§a[ChunkVault] " + Lang.s("portal.cmd.pinned", pos.toShortString(), r)));
        return 1;
    }

    private int cvPortalUnpin(FabricClientCommandSource source) {
        BaseAreaStore.state().clearPinnedNoPortalAnchor();
        source.sendFeedback(Component.literal("§e[ChunkVault] " + Lang.s("portal.cmd.unpinned")));
        return 1;
    }
}
