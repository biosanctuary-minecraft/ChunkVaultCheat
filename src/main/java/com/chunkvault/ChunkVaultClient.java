package com.chunkvault;

import com.chunkvault.autopilot.ElytraAutopilot;
import com.chunkvault.autopilot.GhastAutopilot;
import com.chunkvault.autopilot.RouteMode;
import com.chunkvault.autopilot.SafetyMonitor;
import com.chunkvault.gui.AreaHudOverlay;
import com.chunkvault.gui.CenterToastOverlay;
import com.chunkvault.gui.AreaInputScreen;
import com.chunkvault.gui.ContainerDatabaseScreen;
import com.chunkvault.gui.ExplorerScreen;
import com.chunkvault.gui.MapCache;
import com.chunkvault.gui.MapScreen;
import com.chunkvault.gui.MinimapOverlay;
import com.chunkvault.gui.ProjectMap;
import com.chunkvault.gui.SettingsScreen;
import com.chunkvault.save.MapPngExporter;
import com.chunkvault.save.PlayerDataWriter;
import com.chunkvault.save.VoidWorldGenBuilder;
import com.chunkvault.state.AreaEtaTracker;
import com.chunkvault.state.AreaPlan;
import com.chunkvault.state.AutoRecord;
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
    private static List<HotkeyEntry> hotkeys = List.of();

    private static volatile boolean openMapNextTick;
    private static volatile boolean openSettingsNextTick;
    private static volatile boolean openChestsNextTick;
    private static volatile boolean openAreaInputNextTick;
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

    @Override
    public void onInitializeClient() {
        openMapKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.chunkvault.open_map",
                InputConstants.Type.KEYBOARD,
                InputConstants.KEY_V,
                KEY_CATEGORY
        ));
        toggleRecordKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.chunkvault.toggle_record",
                InputConstants.Type.KEYBOARD,
                InputConstants.UNKNOWN.getValue(),
                KEY_CATEGORY
        ));
        openChestsKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.chunkvault.open_chests",
                InputConstants.Type.KEYBOARD,
                InputConstants.UNKNOWN.getValue(),
                KEY_CATEGORY
        ));
        openProjectsKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.chunkvault.open_projects",
                InputConstants.Type.KEYBOARD,
                InputConstants.UNKNOWN.getValue(),
                KEY_CATEGORY
        ));
        areaCoordsKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.chunkvault.area_coords",
                InputConstants.Type.KEYBOARD,
                InputConstants.UNKNOWN.getValue(),
                KEY_CATEGORY
        ));
        toggleHudKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.chunkvault.toggle_hud",
                InputConstants.Type.KEYBOARD,
                InputConstants.UNKNOWN.getValue(),
                KEY_CATEGORY
        ));
        toggleMinimapKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.chunkvault.toggle_minimap",
                InputConstants.Type.KEYBOARD,
                InputConstants.UNKNOWN.getValue(),
                KEY_CATEGORY
        ));
        openSettingsKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.chunkvault.open_settings",
                InputConstants.Type.KEYBOARD,
                InputConstants.UNKNOWN.getValue(),
                KEY_CATEGORY
        ));
        toggleAutopilotKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.chunkvault.toggle_autopilot",
                InputConstants.Type.KEYBOARD,
                InputConstants.UNKNOWN.getValue(),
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
                new HotkeyEntry(toggleAutopilotKey, "hotkeys.toggle_autopilot", "hotkeys.toggle_autopilot.desc", 0xFF70FF90, false)
        );

        AreaHudOverlay.register();
        MinimapOverlay.register();
        CenterToastOverlay.register();

        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            Runnable cleanup = () -> {
                LastInteraction.clear();
                AreaEtaTracker.reset();
                DirtyChunkTracker.clear();
                GhastAutopilot.get().onDisconnect();
                ElytraAutopilot.get().onDisconnect();
                SafetyMonitor.get().onDisconnect();
                UiInputGuard.clear();
                CenterToastOverlay.clear();
                if (RecordingState.get().isActive()) {
                    stopRecordingSync();
                } else {
                    RecordingState.get().awaitFinished();
                }
                ProjectMap.close();
            };
            if (client.isSameThread()) {
                cleanup.run();
            } else {
                client.execute(cleanup);
            }
        });

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            AreaEtaTracker.tickSpeed();
            AutoRecord.tick();
            ProjectMap.tick();
            SafetyMonitor.get().tick(client);
            GhastAutopilot.get().tick(client);
            ElytraAutopilot.get().tick(client);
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

            tickCounter++;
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

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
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
                )
        );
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
        if (!RecordingState.get().isActive()) {
            return null;
        }
        var manager = RecordingState.get().saveManager();
        if (manager == null) {
            return null;
        }
        var player = Minecraft.getInstance().player;
        var level = Minecraft.getInstance().level;
        if (level != null) {
            snapshotAlreadyLoadedChunks();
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
        Path dir = RecordingState.get().stopAsync(spawnPos, uuid, playerTag, ProjectMap::save);
        return new StopResult(chunks, chests, entities, dir);
    }

    public static StopResult stopRecordingSync() {
        if (!RecordingState.get().isActive()) {
            RecordingState.get().awaitFinished();
            return null;
        }
        var manager = RecordingState.get().saveManager();
        if (manager == null) {
            return null;
        }
        var player = Minecraft.getInstance().player;
        var level = Minecraft.getInstance().level;
        if (level != null) {
            snapshotAlreadyLoadedChunks();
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
        Path dir = RecordingState.get().stop(spawnPos, uuid, playerTag);
        ProjectMap.save();
        return new StopResult(chunks, chests, entities, dir);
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
                        MapCache.update(level, levelChunk);
                        ProjectMap.onChunkRecorded(dimensionId, cx, cz);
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
        if (GhastAutopilot.get().isActive()) {
            GhastAutopilot.get().stop();
            return true;
        }
        if (ElytraAutopilot.get().isActive()) {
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
        if (GhastAutopilot.get().isActive()) {
            GhastAutopilot.get().stop();
        }
        if (ElytraAutopilot.get().isActive()) {
            ElytraAutopilot.get().stop();
        }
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
}
