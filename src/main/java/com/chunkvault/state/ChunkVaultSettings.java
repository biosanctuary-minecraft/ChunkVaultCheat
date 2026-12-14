package com.chunkvault.state;

import com.chunkvault.autopilot.ElytraFlightMode;
import com.chunkvault.autopilot.ElytraLandingMode;
import com.chunkvault.autopilot.NetherSeedTerrain;
import com.chunkvault.autopilot.RouteMode;
import com.chunkvault.autopilot.SeedStructureLocator;
import com.chunkvault.autopilot.StructureTargetType;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.OptionalLong;
import java.util.Properties;
import java.util.Set;

public final class ChunkVaultSettings {

    public enum ContainerNotifyMode {
        SCREEN("screen"),
        CHAT("chat"),
        OFF("off");

        private final String id;

        ContainerNotifyMode(String id) {
            this.id = id;
        }

        public String id() {
            return id;
        }

        public static ContainerNotifyMode byId(String id) {
            if (id != null) {
                for (ContainerNotifyMode m : values()) {
                    if (m.id.equalsIgnoreCase(id)) {
                        return m;
                    }
                }
            }
            return CHAT;
        }

        public ContainerNotifyMode next() {
            return switch (this) {
                case CHAT -> SCREEN;
                case SCREEN -> OFF;
                case OFF -> CHAT;
            };
        }
    }

    public enum ContainerCategory {
        CHESTS("chests"),
        SHULKERS("shulkers"),
        HOPPERS("hoppers"),
        DISPENSERS("dispensers"),
        FURNACES("furnaces"),
        BREWING("brewing"),
        CRAFTERS("crafters");

        private final String key;

        ContainerCategory(String key) {
            this.key = key;
        }

        public String key() {
            return key;
        }
    }

    public enum MinimapHudItem {
        STATUS("status", true),
        CHUNKS("chunks", true),
        COORDS("coords", true),
        PROJECT("project", false),
        PROJECT_SIZE("project_size", false),
        CONTAINERS("containers", false),
        ENTITIES("entities", false),
        AREA("area", false),
        DIMENSION("dimension", false),
        BIOME("biome", false);

        private final String key;
        private final boolean defaultOn;

        MinimapHudItem(String key, boolean defaultOn) {
            this.key = key;
            this.defaultOn = defaultOn;
        }

        public String key() {
            return key;
        }

        public boolean defaultOn() {
            return defaultOn;
        }
    }

    public static final int MINIMAP_MIN_SIZE = 64;
    public static final int MINIMAP_MAX_SIZE = 260;
    public static final int MINIMAP_SIZE_STEP = 8;
    public static final double[] MINIMAP_ZOOMS = {0.25, 0.35, 0.5, 0.75, 1.0, 1.5, 2.0, 3.0, 4.0};

    private static final ChunkVaultSettings INSTANCE = new ChunkVaultSettings();

    private volatile boolean saveEntities = true;
    private volatile boolean pruneDeadEntities = true;
    private volatile boolean saveContainers = true;
    private volatile boolean savePlayerInventory = true;
    private volatile boolean saveEnderChest = true;
    private volatile boolean highlightChunkChanges = true;
    private volatile boolean highlightChunkChangesThroughWalls = false;
    private volatile ContainerNotifyMode containerNotifyMode = ContainerNotifyMode.CHAT;
    private volatile boolean preventMobSpawning = true;
    private volatile boolean useSeed = false;
    private volatile long seed = 0L;
    private volatile boolean minimapEnabled = true;
    private volatile double minimapX = 0.0;
    private volatile double minimapY = 0.0;
    private volatile int minimapSize = 112;
    private volatile double minimapZoom = 0.5;
    private volatile boolean minimapHudEnabled = true;
    private volatile boolean minimapHudAbove = false;
    private volatile RouteMode autopilotRouteMode = RouteMode.SPIRAL;
    private volatile int autopilotOverlap = 1;
    private volatile int autopilotHeightOverworld = 300;
    private volatile int autopilotHeightEnd = 220;
    private volatile int autopilotHeightNether = 100;
    private volatile int autopilotTurnSpeed = 1;
    private volatile boolean autopilotNoPauseBg = true;
    private volatile boolean autopilotEcoFps = true;
    private volatile boolean autopilotShowRoute = true;
    private volatile boolean autopilotAutoMlg = true;
    private volatile boolean autopilotMlgPickup = true;
    private volatile boolean autopilotAutoSwapSword = true;
    private volatile int autopilotSwordMinDurability = 25;
    private volatile boolean autopilotArmorCheck = true;
    private volatile boolean autopilotLandOnWear = false;
    private volatile boolean autopilotStopLowPlayerHp = true;
    private volatile boolean autopilotStopLowGhastHp = true;
    private volatile boolean autopilotStopForeignPlayer = false;
    private volatile boolean autopilotAutoEat = true;
    private volatile long autopilotStructureSeed = 0L;
    private volatile boolean autopilotStructureSeedSet = false;
    private volatile StructureTargetType autopilotStructureType = StructureTargetType.END_SHIPS;
    private volatile int autopilotEndCitySalt = SeedStructureLocator.DEFAULT_END_CITY_SALT;
    private volatile boolean autopilotShowStructuresOnMap = true;
    private volatile ElytraFlightMode autopilotElytraMode = ElytraFlightMode.ROCKETS;
    private volatile ElytraLandingMode autopilotLandingMode = ElytraLandingMode.FAST_DIVE;
    private volatile int autopilotElytraSpeed = 24;
    private volatile boolean autopilotElytraAutoSwap = true;
    private volatile boolean autopilotBaritoneRepair = true;
    private volatile int autopilotElytraRepairPercent = 5;
    private volatile boolean autopilotAutoRestock = true;
    private volatile boolean autopilotAutoLog = false;
    private volatile boolean botAskBeforeActions = true;
    private final Set<String> botAutoAllowTypes = new HashSet<>();
    private volatile boolean botSeedOverrideSet = false;
    private volatile long botSeedOverride = 0L;
    private volatile boolean botNetherSeedOverrideSet = false;
    private volatile long botNetherSeedOverride = 0L;
    private volatile boolean botEndSeedOverrideSet = false;
    private volatile long botEndSeedOverride = 0L;
    private volatile String botWoodType = "ANY";
    private volatile int botTargetLogs = 0;
    private volatile int botScanRadius = 48;
    private volatile int botMaxChopHeight = 6;
    private volatile boolean botReplantSaplings = true;
    private volatile boolean botCollectDrops = true;
    private volatile boolean botDepositSaplings = false;
    private volatile boolean botUseSeedSearch = true;
    private volatile int botSeedSearchRadius = 4000;
    private volatile int botBaseExcludeMargin = 32;
    private volatile int botZoneSafetyBuffer = 3;
    private volatile boolean botAllowBaritoneBreakOutside = false;
    private volatile boolean botUseElytra = true;
    private volatile int botElytraMinDist = 70;
    private volatile int botElytraMinDurability = 40;
    private volatile int botMinRockets = 4;
    private volatile boolean botFetchGearFromBase = true;
    private volatile boolean botSwapChestplateOnLand = true;
    private volatile int botMinFreeSlots = 4;
    private volatile int botMinAxeDurability = 25;
    private volatile boolean botAutoSwapAxe = true;
    private volatile int botChestClickDelay = 2;
    private volatile boolean botAutoEat = true;
    private volatile int botMinHunger = 14;
    private volatile boolean botSleepAtNight = true;
    private volatile int botSleepIntervalDays = 2;
    private volatile String botEnemyAction = "PAUSE";
    private volatile int botEnemyRange = 48;
    private volatile boolean botLowHpDisconnect = true;
    private volatile double botMinHealth = 8.0;
    private volatile boolean botAutoScanBase = true;
    private volatile String botSmartCleanupMode = "AUTO";
    private volatile boolean botFetchTotems = true;
    private volatile int botTotemTargetCount = 2;
    private volatile boolean botAskIfNoTotems = true;
    private volatile boolean botPauseForCombat = true;
    private volatile double botCombatPauseRange = 4.8;
    private volatile String botBaseStorageMode = "AUTO";
    private final EnumSet<ContainerCategory> enabledContainers = EnumSet.allOf(ContainerCategory.class);
    private final EnumSet<MinimapHudItem> enabledHudItems = defaultHudItems();

    private static EnumSet<MinimapHudItem> defaultHudItems() {
        EnumSet<MinimapHudItem> set = EnumSet.noneOf(MinimapHudItem.class);
        for (MinimapHudItem item : MinimapHudItem.values()) {
            if (item.defaultOn()) {
                set.add(item);
            }
        }
        return set;
    }

    private ChunkVaultSettings() {
        load();
    }

    public static ChunkVaultSettings get() {
        return INSTANCE;
    }

    public boolean saveEntities() {
        return saveEntities;
    }

    public void setSaveEntities(boolean value) {
        this.saveEntities = value;
        save();
    }

    public boolean pruneDeadEntities() {
        return pruneDeadEntities;
    }

    public void setPruneDeadEntities(boolean value) {
        this.pruneDeadEntities = value;
        save();
    }

    public boolean saveContainers() {
        return saveContainers;
    }

    public void setSaveContainers(boolean value) {
        this.saveContainers = value;
        save();
    }

    public boolean savePlayerInventory() {
        return savePlayerInventory;
    }

    public void setSavePlayerInventory(boolean value) {
        this.savePlayerInventory = value;
        save();
    }

    public boolean saveEnderChest() {
        return saveEnderChest;
    }

    public void setSaveEnderChest(boolean value) {
        this.saveEnderChest = value;
        save();
    }

    public boolean highlightChunkChanges() {
        return highlightChunkChanges;
    }

    public void setHighlightChunkChanges(boolean value) {
        this.highlightChunkChanges = value;
        save();
    }

    public boolean highlightChunkChangesThroughWalls() {
        return highlightChunkChangesThroughWalls;
    }

    public void setHighlightChunkChangesThroughWalls(boolean value) {
        this.highlightChunkChangesThroughWalls = value;
        save();
    }

    public ContainerNotifyMode containerNotifyMode() {
        return containerNotifyMode;
    }

    public void setContainerNotifyMode(ContainerNotifyMode mode) {
        this.containerNotifyMode = mode == null ? ContainerNotifyMode.CHAT : mode;
        save();
    }

    public synchronized boolean isContainerEnabled(ContainerCategory category) {
        return enabledContainers.contains(category);
    }

    public synchronized void setContainerEnabled(ContainerCategory category, boolean enabled) {
        if (enabled) {
            enabledContainers.add(category);
        } else {
            enabledContainers.remove(category);
        }
        save();
    }

    public synchronized void setAllContainers(boolean enabled) {
        if (enabled) {
            enabledContainers.addAll(EnumSet.allOf(ContainerCategory.class));
        } else {
            enabledContainers.clear();
        }
        save();
    }

    public boolean preventMobSpawning() {
        return preventMobSpawning;
    }

    public void setPreventMobSpawning(boolean value) {
        this.preventMobSpawning = value;
        save();
    }

    public boolean useSeed() {
        return useSeed;
    }

    public void setUseSeed(boolean value) {
        this.useSeed = value;
        save();
    }

    public long seed() {
        return seed;
    }

    public void setSeed(long value) {
        if (this.seed != value) {
            NetherSeedTerrain.invalidate();
        }
        this.seed = value;
        save();
    }

    public boolean minimapEnabled() {
        return minimapEnabled;
    }

    public void setMinimapEnabled(boolean value) {
        this.minimapEnabled = value;
        save();
    }

    public double minimapX() {
        return minimapX;
    }

    public double minimapY() {
        return minimapY;
    }

    public void setMinimapPosition(double rx, double ry) {
        this.minimapX = clamp01(rx);
        this.minimapY = clamp01(ry);
        save();
    }

    public int minimapSize() {
        return minimapSize;
    }

    public void setMinimapSize(int size) {
        this.minimapSize = clampSize(size);
        save();
    }

    public void stepMinimapSize(int dir) {
        setMinimapSize(minimapSize + dir * MINIMAP_SIZE_STEP);
    }

    public double minimapZoom() {
        return minimapZoom;
    }

    public void stepMinimapZoom(int dir) {
        int idx = 2;
        for (int i = 0; i < MINIMAP_ZOOMS.length; i++) {
            if (Math.abs(MINIMAP_ZOOMS[i] - minimapZoom) < 0.001) {
                idx = i;
                break;
            }
        }
        int next = Math.max(0, Math.min(MINIMAP_ZOOMS.length - 1, idx + dir));
        minimapZoom = MINIMAP_ZOOMS[next];
        save();
    }

    public boolean minimapHudEnabled() {
        return minimapHudEnabled;
    }

    public void setMinimapHudEnabled(boolean value) {
        this.minimapHudEnabled = value;
        save();
    }

    public boolean minimapHudAbove() {
        return minimapHudAbove;
    }

    public void setMinimapHudAbove(boolean value) {
        this.minimapHudAbove = value;
        save();
    }

    public synchronized boolean isMinimapHudItemEnabled(MinimapHudItem item) {
        return enabledHudItems.contains(item);
    }

    public synchronized void setMinimapHudItemEnabled(MinimapHudItem item, boolean enabled) {
        if (enabled) {
            enabledHudItems.add(item);
        } else {
            enabledHudItems.remove(item);
        }
        save();
    }

    public RouteMode autopilotRouteMode() {
        return autopilotRouteMode;
    }

    public void setAutopilotRouteMode(RouteMode mode) {
        this.autopilotRouteMode = mode == null ? RouteMode.SPIRAL : mode;
        save();
    }

    public int autopilotOverlap() {
        return autopilotOverlap;
    }

    public void setAutopilotOverlap(int overlap) {
        this.autopilotOverlap = Math.max(0, Math.min(4, overlap));
        save();
    }

    public int autopilotHeightOverworld() {
        return autopilotHeightOverworld;
    }

    public void setAutopilotHeightOverworld(int y) {
        this.autopilotHeightOverworld = Math.max(64, Math.min(318, y));
        save();
    }

    public int autopilotHeightEnd() {
        return autopilotHeightEnd;
    }

    public void setAutopilotHeightEnd(int y) {
        this.autopilotHeightEnd = Math.max(64, Math.min(250, y));
        save();
    }

    public int autopilotHeightNether() {
        return autopilotHeightNether;
    }

    public void setAutopilotHeightNether(int y) {
        this.autopilotHeightNether = Math.max(35, Math.min(120, y));
        save();
    }

    public int autopilotTargetY(String dimensionId) {
        if ("minecraft:the_end".equals(dimensionId)) {
            return autopilotHeightEnd;
        }
        if ("minecraft:the_nether".equals(dimensionId)) {
            return autopilotHeightNether;
        }
        return autopilotHeightOverworld;
    }

    public void setAutopilotTargetY(String dimensionId, int y) {
        if ("minecraft:the_end".equals(dimensionId)) {
            setAutopilotHeightEnd(y);
        } else if ("minecraft:the_nether".equals(dimensionId)) {
            setAutopilotHeightNether(y);
        } else {
            setAutopilotHeightOverworld(y);
        }
    }

    public int autopilotTurnSpeed() {
        return autopilotTurnSpeed;
    }

    public void setAutopilotTurnSpeed(int speed) {
        this.autopilotTurnSpeed = Math.max(0, Math.min(2, speed));
        save();
    }

    public float autopilotMaxTurnDeg() {
        return switch (autopilotTurnSpeed) {
            case 0 -> 5.0f;
            case 2 -> 14.0f;
            default -> 9.0f;
        };
    }

    public boolean autopilotNoPauseBg() {
        return autopilotNoPauseBg;
    }

    public void setAutopilotNoPauseBg(boolean value) {
        this.autopilotNoPauseBg = value;
        save();
    }

    public boolean autopilotEcoFps() {
        return autopilotEcoFps;
    }

    public void setAutopilotEcoFps(boolean value) {
        this.autopilotEcoFps = value;
        save();
    }

    public boolean autopilotShowRoute() {
        return autopilotShowRoute;
    }

    public void setAutopilotShowRoute(boolean value) {
        this.autopilotShowRoute = value;
        save();
    }

    public boolean autopilotAutoMlg() {
        return autopilotAutoMlg;
    }

    public void setAutopilotAutoMlg(boolean value) {
        this.autopilotAutoMlg = value;
        save();
    }

    public boolean autopilotMlgPickup() {
        return autopilotMlgPickup;
    }

    public void setAutopilotMlgPickup(boolean value) {
        this.autopilotMlgPickup = value;
        save();
    }

    public boolean autopilotAutoSwapSword() {
        return autopilotAutoSwapSword;
    }

    public void setAutopilotAutoSwapSword(boolean value) {
        this.autopilotAutoSwapSword = value;
        save();
    }

    public int autopilotSwordMinDurability() {
        return autopilotSwordMinDurability;
    }

    public void setAutopilotSwordMinDurability(int value) {
        this.autopilotSwordMinDurability = value <= 15 ? 15 : (value >= 50 ? 50 : 25);
        save();
    }

    public void cycleAutopilotSwordMinDurability() {
        int next = autopilotSwordMinDurability <= 15 ? 25 : (autopilotSwordMinDurability <= 25 ? 50 : 15);
        setAutopilotSwordMinDurability(next);
    }

    public boolean autopilotArmorCheck() {
        return autopilotArmorCheck;
    }

    public void setAutopilotArmorCheck(boolean value) {
        this.autopilotArmorCheck = value;
        save();
    }

    public boolean autopilotLandOnWear() {
        return autopilotLandOnWear;
    }

    public void setAutopilotLandOnWear(boolean value) {
        this.autopilotLandOnWear = value;
        save();
    }

    public boolean autopilotStopLowPlayerHp() {
        return autopilotStopLowPlayerHp;
    }

    public void setAutopilotStopLowPlayerHp(boolean value) {
        this.autopilotStopLowPlayerHp = value;
        save();
    }

    public boolean autopilotStopLowGhastHp() {
        return autopilotStopLowGhastHp;
    }

    public void setAutopilotStopLowGhastHp(boolean value) {
        this.autopilotStopLowGhastHp = value;
        save();
    }

    public boolean autopilotStopForeignPlayer() {
        return autopilotStopForeignPlayer;
    }

    public void setAutopilotStopForeignPlayer(boolean value) {
        this.autopilotStopForeignPlayer = value;
        save();
    }

    public boolean autopilotAutoEat() {
        return autopilotAutoEat;
    }

    public void setAutopilotAutoEat(boolean value) {
        this.autopilotAutoEat = value;
        save();
    }

    public long autopilotStructureSeed() {
        if (autopilotStructureType.isOverworld()) {
            if (botSeedOverrideSet) return botSeedOverride;
            return autopilotStructureSeed;
        }
        if (botEndSeedOverrideSet) {
            return botEndSeedOverride;
        }
        return autopilotStructureSeed;
    }

    public void setAutopilotStructureSeed(long value) {
        boolean changed = this.autopilotStructureSeed != value || !this.autopilotStructureSeedSet;
        this.autopilotStructureSeed = value;
        this.autopilotStructureSeedSet = true;
        if (changed) {
            SeedStructureLocator.get().invalidate();
        }
        save();
    }

    public boolean autopilotStructureSeedSet() {
        if (autopilotStructureType.isOverworld()) {
            return autopilotStructureSeedSet || botSeedOverrideSet;
        }
        return autopilotStructureSeedSet || botEndSeedOverrideSet;
    }

    public void setAutopilotStructureSeedSet(boolean value) {
        boolean changed = this.autopilotStructureSeedSet != value;
        this.autopilotStructureSeedSet = value;
        if (changed) {
            SeedStructureLocator.get().invalidate();
        }
        save();
    }

    public void clearAutopilotStructureSeed() {
        boolean changed = this.autopilotStructureSeedSet || this.autopilotStructureSeed != 0L;
        this.autopilotStructureSeed = 0L;
        this.autopilotStructureSeedSet = false;
        if (changed) {
            SeedStructureLocator.get().invalidate();
        }
        save();
    }

    public StructureTargetType autopilotStructureType() {
        return autopilotStructureType;
    }

    public void setAutopilotStructureType(StructureTargetType type) {
        StructureTargetType next = type == null ? StructureTargetType.END_SHIPS : type;
        boolean changed = this.autopilotStructureType != next;
        this.autopilotStructureType = next;
        if (changed) {
            SeedStructureLocator.get().invalidate();
        }
        save();
    }

    public int autopilotEndCitySalt() {
        return autopilotEndCitySalt;
    }

    public void setAutopilotEndCitySalt(int salt) {
        boolean changed = this.autopilotEndCitySalt != salt;
        this.autopilotEndCitySalt = salt;
        if (changed) {
            SeedStructureLocator.get().invalidate();
        }
        save();
    }

    public boolean autopilotShowStructuresOnMap() {
        return autopilotShowStructuresOnMap;
    }

    public void setAutopilotShowStructuresOnMap(boolean value) {
        this.autopilotShowStructuresOnMap = value;
        save();
    }

    public ElytraFlightMode autopilotElytraMode() {
        return autopilotElytraMode;
    }

    public void setAutopilotElytraMode(ElytraFlightMode mode) {
        this.autopilotElytraMode = mode == null ? ElytraFlightMode.ROCKETS : mode;
        save();
    }

    public ElytraLandingMode autopilotLandingMode() {
        return autopilotLandingMode;
    }

    public void setAutopilotLandingMode(ElytraLandingMode mode) {
        this.autopilotLandingMode = mode == null ? ElytraLandingMode.FAST_DIVE : mode;
        save();
    }

    public int autopilotElytraSpeed() {
        return autopilotElytraSpeed;
    }

    public void setAutopilotElytraSpeed(int speed) {
        this.autopilotElytraSpeed = speed <= 18 ? 18 : (speed >= 29 ? 29 : 24);
        save();
    }

    public void cycleAutopilotElytraSpeed() {
        int next = autopilotElytraSpeed <= 18 ? 24 : (autopilotElytraSpeed <= 24 ? 29 : 18);
        setAutopilotElytraSpeed(next);
    }

    public boolean autopilotElytraAutoSwap() {
        return autopilotElytraAutoSwap;
    }

    public void setAutopilotElytraAutoSwap(boolean value) {
        this.autopilotElytraAutoSwap = value;
        save();
    }

    public boolean autopilotBaritoneRepair() {
        return autopilotBaritoneRepair;
    }

    public void setAutopilotBaritoneRepair(boolean value) {
        this.autopilotBaritoneRepair = value;
        save();
    }

    public int autopilotElytraRepairPercent() {
        return autopilotElytraRepairPercent;
    }

    public void setAutopilotElytraRepairPercent(int value) {
        this.autopilotElytraRepairPercent = Math.max(3, Math.min(20, value));
        save();
    }

    public boolean autopilotAutoRestock() {
        return autopilotAutoRestock;
    }

    public void setAutopilotAutoRestock(boolean value) {
        this.autopilotAutoRestock = value;
        save();
    }

    public boolean autopilotAutoLog() {
        return autopilotAutoLog;
    }

    public void setAutopilotAutoLog(boolean value) {
        this.autopilotAutoLog = value;
        save();
    }

    // --- FarmBot / Base Bot settings ---

    public boolean botAskBeforeActions() {
        return botAskBeforeActions;
    }

    public void setBotAskBeforeActions(boolean value) {
        this.botAskBeforeActions = value;
        save();
    }

    public synchronized boolean isBotActionAutoAllowed(String actionId) {
        return actionId != null && botAutoAllowTypes.contains(actionId);
    }

    public synchronized void setBotActionAutoAllowed(String actionId, boolean allowed) {
        if (actionId == null) return;
        if (allowed) botAutoAllowTypes.add(actionId);
        else botAutoAllowTypes.remove(actionId);
        save();
    }

    public synchronized void resetAllBotAutoAllows() {
        if (!botAutoAllowTypes.isEmpty()) {
            botAutoAllowTypes.clear();
            save();
        }
    }

    public boolean botSeedOverrideSet() {
        return botSeedOverrideSet;
    }

    public long botSeedOverride() {
        return botSeedOverride;
    }

    public void setBotSeedOverride(long seed) {
        boolean changed = !this.botSeedOverrideSet || this.botSeedOverride != seed;
        this.botSeedOverride = seed;
        this.botSeedOverrideSet = true;
        if (changed) {
            SeedStructureLocator.get().invalidate();
            NetherSeedTerrain.invalidate();
        }
        save();
    }

    public void clearBotSeedOverride() {
        boolean changed = this.botSeedOverrideSet || this.botSeedOverride != 0L;
        this.botSeedOverrideSet = false;
        this.botSeedOverride = 0L;
        if (changed) {
            SeedStructureLocator.get().invalidate();
            NetherSeedTerrain.invalidate();
        }
        save();
    }

    public boolean botNetherSeedOverrideSet() {
        return botNetherSeedOverrideSet;
    }

    public long botNetherSeedOverride() {
        return botNetherSeedOverride;
    }

    public void setBotNetherSeedOverride(long seed) {
        boolean changed = !this.botNetherSeedOverrideSet || this.botNetherSeedOverride != seed;
        this.botNetherSeedOverride = seed;
        this.botNetherSeedOverrideSet = true;
        if (changed) {
            NetherSeedTerrain.invalidate();
        }
        save();
    }

    public void clearBotNetherSeedOverride() {
        boolean changed = this.botNetherSeedOverrideSet || this.botNetherSeedOverride != 0L;
        this.botNetherSeedOverrideSet = false;
        this.botNetherSeedOverride = 0L;
        if (changed) {
            NetherSeedTerrain.invalidate();
        }
        save();
    }

    public boolean botEndSeedOverrideSet() {
        return botEndSeedOverrideSet;
    }

    public long botEndSeedOverride() {
        return botEndSeedOverride;
    }

    public void setBotEndSeedOverride(long seed) {
        boolean changed = !this.botEndSeedOverrideSet || this.botEndSeedOverride != seed;
        this.botEndSeedOverride = seed;
        this.botEndSeedOverrideSet = true;
        if (changed) {
            SeedStructureLocator.get().invalidate();
        }
        save();
    }

    public void clearBotEndSeedOverride() {
        boolean changed = this.botEndSeedOverrideSet || this.botEndSeedOverride != 0L;
        this.botEndSeedOverrideSet = false;
        this.botEndSeedOverride = 0L;
        if (changed) {
            SeedStructureLocator.get().invalidate();
        }
        save();
    }

    public OptionalLong effectiveBotSeed() {
        if (botSeedOverrideSet) return OptionalLong.of(botSeedOverride);
        if (autopilotStructureSeedSet) return OptionalLong.of(autopilotStructureSeed);
        if (useSeed) return OptionalLong.of(seed);
        return OptionalLong.empty();
    }

    public OptionalLong effectiveNetherSeed() {
        if (botNetherSeedOverrideSet) return OptionalLong.of(botNetherSeedOverride);
        return effectiveBotSeed();
    }

    public OptionalLong effectiveEndSeed() {
        if (botEndSeedOverrideSet) return OptionalLong.of(botEndSeedOverride);
        if (autopilotStructureSeedSet) return OptionalLong.of(autopilotStructureSeed);
        return effectiveBotSeed();
    }

    public OptionalLong effectiveSeedForDimension(String dimensionId) {
        if ("minecraft:the_nether".equals(dimensionId)) {
            return effectiveNetherSeed();
        }
        if ("minecraft:the_end".equals(dimensionId)) {
            return effectiveEndSeed();
        }
        return effectiveBotSeed();
    }

    public boolean hasEffectiveNetherSeed() {
        return effectiveNetherSeed().isPresent();
    }

    public String botWoodType() {
        return botWoodType;
    }

    public void setBotWoodType(String woodType) {
        this.botWoodType = woodType == null || woodType.isBlank() ? "ANY" : woodType;
        save();
    }

    public int botTargetLogs() {
        return botTargetLogs;
    }

    public void setBotTargetLogs(int targetLogs) {
        this.botTargetLogs = Math.max(0, targetLogs);
        save();
    }

    public int botScanRadius() {
        return botScanRadius;
    }

    public void setBotScanRadius(int radius) {
        this.botScanRadius = Math.max(16, Math.min(96, radius));
        save();
    }

    public int botMaxChopHeight() {
        return botMaxChopHeight;
    }

    public void setBotMaxChopHeight(int height) {
        this.botMaxChopHeight = Math.max(3, Math.min(16, height));
        save();
    }

    public boolean botReplantSaplings() {
        return botReplantSaplings;
    }

    public void setBotReplantSaplings(boolean value) {
        this.botReplantSaplings = value;
        save();
    }

    public boolean botCollectDrops() {
        return botCollectDrops;
    }

    public void setBotCollectDrops(boolean value) {
        this.botCollectDrops = value;
        save();
    }

    public boolean botDepositSaplings() {
        return botDepositSaplings;
    }

    public void setBotDepositSaplings(boolean value) {
        this.botDepositSaplings = value;
        save();
    }

    public boolean botUseSeedSearch() {
        return botUseSeedSearch;
    }

    public void setBotUseSeedSearch(boolean value) {
        this.botUseSeedSearch = value;
        save();
    }

    public int botSeedSearchRadius() {
        return botSeedSearchRadius;
    }

    public void setBotSeedSearchRadius(int radius) {
        this.botSeedSearchRadius = Math.max(256, Math.min(20000, radius));
        save();
    }

    public int botBaseExcludeMargin() {
        return botBaseExcludeMargin;
    }

    public void setBotBaseExcludeMargin(int margin) {
        this.botBaseExcludeMargin = Math.max(0, Math.min(256, margin));
        save();
    }

    public int botZoneSafetyBuffer() {
        return botZoneSafetyBuffer;
    }

    public void setBotZoneSafetyBuffer(int buffer) {
        this.botZoneSafetyBuffer = Math.max(0, Math.min(32, buffer));
        save();
    }

    public boolean botAllowBaritoneBreakOutside() {
        return botAllowBaritoneBreakOutside;
    }

    public void setBotAllowBaritoneBreakOutside(boolean value) {
        this.botAllowBaritoneBreakOutside = value;
        save();
    }

    public boolean botUseElytra() {
        return botUseElytra;
    }

    public void setBotUseElytra(boolean value) {
        this.botUseElytra = value;
        save();
    }

    public int botElytraMinDist() {
        return botElytraMinDist;
    }

    public void setBotElytraMinDist(int dist) {
        this.botElytraMinDist = Math.max(32, Math.min(2000, dist));
        save();
    }

    public int botElytraMinDurability() {
        return botElytraMinDurability;
    }

    public void setBotElytraMinDurability(int dur) {
        this.botElytraMinDurability = Math.max(10, Math.min(400, dur));
        save();
    }

    public int botMinRockets() {
        return botMinRockets;
    }

    public void setBotMinRockets(int count) {
        this.botMinRockets = Math.max(1, Math.min(64, count));
        save();
    }

    public boolean botFetchGearFromBase() {
        return botFetchGearFromBase;
    }

    public void setBotFetchGearFromBase(boolean value) {
        this.botFetchGearFromBase = value;
        save();
    }

    public boolean botSwapChestplateOnLand() {
        return botSwapChestplateOnLand;
    }

    public void setBotSwapChestplateOnLand(boolean value) {
        this.botSwapChestplateOnLand = value;
        save();
    }

    public int botMinFreeSlots() {
        return botMinFreeSlots;
    }

    public void setBotMinFreeSlots(int slots) {
        this.botMinFreeSlots = Math.max(1, Math.min(20, slots));
        save();
    }

    public int botMinAxeDurability() {
        return botMinAxeDurability;
    }

    public void setBotMinAxeDurability(int dur) {
        this.botMinAxeDurability = Math.max(5, Math.min(200, dur));
        save();
    }

    public boolean botAutoSwapAxe() {
        return botAutoSwapAxe;
    }

    public void setBotAutoSwapAxe(boolean value) {
        this.botAutoSwapAxe = value;
        save();
    }

    public int botChestClickDelay() {
        return botChestClickDelay;
    }

    public void setBotChestClickDelay(int delay) {
        this.botChestClickDelay = Math.max(1, Math.min(10, delay));
        save();
    }

    public boolean botAutoEat() {
        return botAutoEat;
    }

    public void setBotAutoEat(boolean value) {
        this.botAutoEat = value;
        save();
    }

    public int botMinHunger() {
        return botMinHunger;
    }

    public void setBotMinHunger(int hunger) {
        this.botMinHunger = Math.max(2, Math.min(19, hunger));
        save();
    }

    public boolean botSleepAtNight() {
        return botSleepAtNight;
    }

    public void setBotSleepAtNight(boolean value) {
        this.botSleepAtNight = value;
        save();
    }

    public int botSleepIntervalDays() {
        return botSleepIntervalDays;
    }

    public void setBotSleepIntervalDays(int days) {
        this.botSleepIntervalDays = Math.max(1, Math.min(3, days));
        save();
    }

    public String botEnemyAction() {
        return botEnemyAction;
    }

    public void setBotEnemyAction(String action) {
        this.botEnemyAction = ("OFF".equals(action) || "DISCONNECT".equals(action)) ? action : "PAUSE";
        save();
    }

    public int botEnemyRange() {
        return botEnemyRange;
    }

    public void setBotEnemyRange(int range) {
        this.botEnemyRange = Math.max(8, Math.min(128, range));
        save();
    }

    public boolean botLowHpDisconnect() {
        return botLowHpDisconnect;
    }

    public void setBotLowHpDisconnect(boolean value) {
        this.botLowHpDisconnect = value;
        save();
    }

    public double botMinHealth() {
        return botMinHealth;
    }

    public void setBotMinHealth(double hp) {
        this.botMinHealth = Math.max(1.0, Math.min(19.0, hp));
        save();
    }

    public boolean botAutoScanBase() {
        return botAutoScanBase;
    }

    public void setBotAutoScanBase(boolean value) {
        this.botAutoScanBase = value;
        save();
    }

    public String botSmartCleanupMode() {
        return botSmartCleanupMode;
    }

    public void setBotSmartCleanupMode(String mode) {
        if ("BASE_CHEST".equals(mode) || "SHULKER".equals(mode) || "OFF".equals(mode)) {
            this.botSmartCleanupMode = mode;
        } else {
            this.botSmartCleanupMode = "AUTO";
        }
        save();
    }

    public boolean botFetchTotems() {
        return botFetchTotems;
    }

    public void setBotFetchTotems(boolean value) {
        this.botFetchTotems = value;
        save();
    }

    public int botTotemTargetCount() {
        return botTotemTargetCount;
    }

    public void setBotTotemTargetCount(int count) {
        this.botTotemTargetCount = Math.max(0, Math.min(6, count));
        save();
    }

    public boolean botAskIfNoTotems() {
        return botAskIfNoTotems;
    }

    public void setBotAskIfNoTotems(boolean value) {
        this.botAskIfNoTotems = value;
        save();
    }

    public boolean botPauseForCombat() {
        return botPauseForCombat;
    }

    public void setBotPauseForCombat(boolean value) {
        this.botPauseForCombat = value;
        save();
    }

    public double botCombatPauseRange() {
        return botCombatPauseRange;
    }

    public void setBotCombatPauseRange(double range) {
        this.botCombatPauseRange = Math.max(3.0, Math.min(8.0, Math.round(range * 10.0) / 10.0));
        save();
    }

    public String botBaseStorageMode() {
        return botBaseStorageMode;
    }

    public void setBotBaseStorageMode(String mode) {
        if ("ASK".equals(mode) || "OFF".equals(mode)) {
            this.botBaseStorageMode = mode;
        } else {
            this.botBaseStorageMode = "AUTO";
        }
        save();
    }

    public void resetMinimapLayout() {
        this.minimapX = 0.0;
        this.minimapY = 0.0;
        this.minimapSize = 112;
        this.minimapZoom = 0.5;
        save();
    }

    private static double clamp01(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return 0.0;
        }
        return Math.max(0.0, Math.min(1.0, v));
    }

    private static int clampSize(int v) {
        int clamped = Math.max(MINIMAP_MIN_SIZE, Math.min(MINIMAP_MAX_SIZE, v));
        int offset = clamped - MINIMAP_MIN_SIZE;
        return MINIMAP_MIN_SIZE + Math.round((float) offset / MINIMAP_SIZE_STEP) * MINIMAP_SIZE_STEP;
    }

    private static double snapZoom(double v) {
        double best = MINIMAP_ZOOMS[2];
        double bestDiff = Double.MAX_VALUE;
        for (double z : MINIMAP_ZOOMS) {
            double d = Math.abs(z - v);
            if (d < bestDiff) {
                bestDiff = d;
                best = z;
            }
        }
        return best;
    }

    private Path file() {
        return FabricLoader.getInstance().getConfigDir().resolve("chunkvault.properties");
    }

    private synchronized void load() {
        Path file = file();
        if (!Files.isRegularFile(file)) {
            return;
        }
        Properties p = new Properties();
        try (var in = Files.newInputStream(file)) {
            p.load(in);
            saveEntities = Boolean.parseBoolean(p.getProperty("saveEntities", "true"));
            pruneDeadEntities = Boolean.parseBoolean(p.getProperty("pruneDeadEntities", "true"));
            saveContainers = Boolean.parseBoolean(p.getProperty("saveContainers", "true"));
            savePlayerInventory = Boolean.parseBoolean(p.getProperty("savePlayerInventory", "true"));
            saveEnderChest = Boolean.parseBoolean(p.getProperty("saveEnderChest", "true"));
            highlightChunkChanges = Boolean.parseBoolean(p.getProperty("highlightChunkChanges", "true"));
            highlightChunkChangesThroughWalls = Boolean.parseBoolean(p.getProperty("highlightChunkChangesThroughWalls", "false"));
            containerNotifyMode = ContainerNotifyMode.byId(p.getProperty("containerNotifyMode", "chat"));
            preventMobSpawning = Boolean.parseBoolean(p.getProperty("preventMobSpawning", "true"));
            useSeed = Boolean.parseBoolean(p.getProperty("useSeed", "false"));
            seed = Long.parseLong(p.getProperty("seed", "0"));
            minimapEnabled = Boolean.parseBoolean(p.getProperty("minimapEnabled", "true"));
            if (p.containsKey("minimapX") && p.containsKey("minimapY")) {
                minimapX = clamp01(Double.parseDouble(p.getProperty("minimapX", "0.0")));
                minimapY = clamp01(Double.parseDouble(p.getProperty("minimapY", "0.0")));
            } else {
                String legacy = p.getProperty("minimapPosition", "top_left");
                if ("top_right".equals(legacy)) {
                    minimapX = 1.0;
                    minimapY = 0.0;
                } else if ("bottom_left".equals(legacy)) {
                    minimapX = 0.0;
                    minimapY = 1.0;
                } else if ("bottom_right".equals(legacy)) {
                    minimapX = 1.0;
                    minimapY = 1.0;
                } else {
                    minimapX = 0.0;
                    minimapY = 0.0;
                }
            }
            minimapSize = clampSize(Integer.parseInt(p.getProperty("minimapSize", "112")));
            minimapZoom = snapZoom(Double.parseDouble(p.getProperty("minimapZoom", "0.5")));
            minimapHudEnabled = Boolean.parseBoolean(p.getProperty("minimapHudEnabled", "true"));
            minimapHudAbove = Boolean.parseBoolean(p.getProperty("minimapHudAbove", "false"));
            autopilotRouteMode = RouteMode.byId(p.getProperty("autopilotRouteMode", "spiral"));
            autopilotOverlap = Math.max(0, Math.min(4, Integer.parseInt(p.getProperty("autopilotOverlap", "1"))));
            autopilotHeightOverworld = Math.max(64, Math.min(318, Integer.parseInt(p.getProperty("autopilotHeightOverworld", "300"))));
            autopilotHeightEnd = Math.max(64, Math.min(250, Integer.parseInt(p.getProperty("autopilotHeightEnd", "220"))));
            autopilotHeightNether = Math.max(35, Math.min(120, Integer.parseInt(p.getProperty("autopilotHeightNether", "100"))));
            autopilotTurnSpeed = Math.max(0, Math.min(2, Integer.parseInt(p.getProperty("autopilotTurnSpeed", "1"))));
            autopilotNoPauseBg = Boolean.parseBoolean(p.getProperty("autopilotNoPauseBg", "true"));
            autopilotEcoFps = Boolean.parseBoolean(p.getProperty("autopilotEcoFps", "true"));
            autopilotShowRoute = Boolean.parseBoolean(p.getProperty("autopilotShowRoute", "true"));
            autopilotAutoMlg = Boolean.parseBoolean(p.getProperty("autopilotAutoMlg", "true"));
            autopilotMlgPickup = Boolean.parseBoolean(p.getProperty("autopilotMlgPickup", "true"));
            autopilotAutoSwapSword = Boolean.parseBoolean(p.getProperty("autopilotAutoSwapSword", "true"));
            int rawSword = Integer.parseInt(p.getProperty("autopilotSwordMinDurability", "25"));
            autopilotSwordMinDurability = rawSword <= 15 ? 15 : (rawSword >= 50 ? 50 : 25);
            autopilotArmorCheck = Boolean.parseBoolean(p.getProperty("autopilotArmorCheck", "true"));
            autopilotLandOnWear = Boolean.parseBoolean(p.getProperty("autopilotLandOnWear", "false"));
            autopilotStopLowPlayerHp = Boolean.parseBoolean(p.getProperty("autopilotStopLowPlayerHp", "true"));
            autopilotStopLowGhastHp = Boolean.parseBoolean(p.getProperty("autopilotStopLowGhastHp", "true"));
            autopilotStopForeignPlayer = Boolean.parseBoolean(p.getProperty("autopilotStopForeignPlayer", "false"));
            autopilotAutoEat = Boolean.parseBoolean(p.getProperty("autopilotAutoEat", "true"));
            autopilotStructureSeed = Long.parseLong(p.getProperty("autopilotStructureSeed", "0"));
            autopilotStructureSeedSet = Boolean.parseBoolean(p.getProperty("autopilotStructureSeedSet", "false"));
            autopilotStructureType = StructureTargetType.byId(p.getProperty("autopilotStructureType", "end_ships"));
            autopilotEndCitySalt = Integer.parseInt(p.getProperty("autopilotEndCitySalt", Integer.toString(SeedStructureLocator.DEFAULT_END_CITY_SALT)));
            autopilotShowStructuresOnMap = Boolean.parseBoolean(p.getProperty("autopilotShowStructuresOnMap", "true"));
            autopilotElytraMode = ElytraFlightMode.byId(p.getProperty("autopilotElytraMode", "rockets"));
            autopilotLandingMode = ElytraLandingMode.byId(p.getProperty("autopilotLandingMode", "fast_dive"));
            int rawElytraSpd = Integer.parseInt(p.getProperty("autopilotElytraSpeed", "24"));
            autopilotElytraSpeed = rawElytraSpd <= 18 ? 18 : (rawElytraSpd >= 29 ? 29 : 24);
            autopilotElytraAutoSwap = Boolean.parseBoolean(p.getProperty("autopilotElytraAutoSwap", "true"));
            autopilotBaritoneRepair = Boolean.parseBoolean(p.getProperty("autopilotBaritoneRepair", "true"));
            autopilotElytraRepairPercent = Math.max(3, Math.min(20, Integer.parseInt(p.getProperty("autopilotElytraRepairPercent", "5"))));
            autopilotAutoRestock = Boolean.parseBoolean(p.getProperty("autopilotAutoRestock", "true"));
            autopilotAutoLog = Boolean.parseBoolean(p.getProperty("autopilotAutoLog", "false"));
            botAskBeforeActions = Boolean.parseBoolean(p.getProperty("botAskBeforeActions", "true"));
            botAutoAllowTypes.clear();
            String allowRaw = p.getProperty("botAutoAllowTypes", "");
            if (!allowRaw.isBlank()) {
                for (String token : allowRaw.split(",")) {
                    String t = token.trim();
                    if (!t.isEmpty()) botAutoAllowTypes.add(t);
                }
            }
            botSeedOverrideSet = Boolean.parseBoolean(p.getProperty("botSeedOverrideSet", "false"));
            botSeedOverride = Long.parseLong(p.getProperty("botSeedOverride", "0"));
            botNetherSeedOverrideSet = Boolean.parseBoolean(p.getProperty("botNetherSeedOverrideSet", "false"));
            botNetherSeedOverride = Long.parseLong(p.getProperty("botNetherSeedOverride", "0"));
            botEndSeedOverrideSet = Boolean.parseBoolean(p.getProperty("botEndSeedOverrideSet", "false"));
            botEndSeedOverride = Long.parseLong(p.getProperty("botEndSeedOverride", "0"));
            botWoodType = p.getProperty("botWoodType", "ANY");
            botTargetLogs = Math.max(0, Integer.parseInt(p.getProperty("botTargetLogs", "0")));
            botScanRadius = Math.max(16, Math.min(96, Integer.parseInt(p.getProperty("botScanRadius", "48"))));
            botMaxChopHeight = Math.max(3, Math.min(16, Integer.parseInt(p.getProperty("botMaxChopHeight", "6"))));
            botReplantSaplings = Boolean.parseBoolean(p.getProperty("botReplantSaplings", "true"));
            botCollectDrops = Boolean.parseBoolean(p.getProperty("botCollectDrops", "true"));
            botDepositSaplings = Boolean.parseBoolean(p.getProperty("botDepositSaplings", "false"));
            botUseSeedSearch = Boolean.parseBoolean(p.getProperty("botUseSeedSearch", "true"));
            botSeedSearchRadius = Math.max(256, Math.min(20000, Integer.parseInt(p.getProperty("botSeedSearchRadius", "4000"))));
            botBaseExcludeMargin = Math.max(0, Math.min(256, Integer.parseInt(p.getProperty("botBaseExcludeMargin", "32"))));
            botZoneSafetyBuffer = Math.max(0, Math.min(32, Integer.parseInt(p.getProperty("botZoneSafetyBuffer", "3"))));
            botAllowBaritoneBreakOutside = Boolean.parseBoolean(p.getProperty("botAllowBaritoneBreakOutside", "false"));
            botUseElytra = Boolean.parseBoolean(p.getProperty("botUseElytra", "true"));
            botElytraMinDist = Math.max(32, Math.min(2000, Integer.parseInt(p.getProperty("botElytraMinDist", "70"))));
            botElytraMinDurability = Math.max(10, Math.min(400, Integer.parseInt(p.getProperty("botElytraMinDurability", "40"))));
            botMinRockets = Math.max(1, Math.min(64, Integer.parseInt(p.getProperty("botMinRockets", "4"))));
            botFetchGearFromBase = Boolean.parseBoolean(p.getProperty("botFetchGearFromBase", "true"));
            botSwapChestplateOnLand = Boolean.parseBoolean(p.getProperty("botSwapChestplateOnLand", "true"));
            botMinFreeSlots = Math.max(1, Math.min(20, Integer.parseInt(p.getProperty("botMinFreeSlots", "4"))));
            botMinAxeDurability = Math.max(5, Math.min(200, Integer.parseInt(p.getProperty("botMinAxeDurability", "25"))));
            botAutoSwapAxe = Boolean.parseBoolean(p.getProperty("botAutoSwapAxe", "true"));
            botChestClickDelay = Math.max(1, Math.min(10, Integer.parseInt(p.getProperty("botChestClickDelay", "2"))));
            botAutoEat = Boolean.parseBoolean(p.getProperty("botAutoEat", "true"));
            botMinHunger = Math.max(2, Math.min(19, Integer.parseInt(p.getProperty("botMinHunger", "14"))));
            botSleepAtNight = Boolean.parseBoolean(p.getProperty("botSleepAtNight", "true"));
            botSleepIntervalDays = Math.max(1, Math.min(3, Integer.parseInt(p.getProperty("botSleepIntervalDays", "2"))));
            String ea = p.getProperty("botEnemyAction", "PAUSE");
            botEnemyAction = ("OFF".equals(ea) || "DISCONNECT".equals(ea)) ? ea : "PAUSE";
            botEnemyRange = Math.max(8, Math.min(128, Integer.parseInt(p.getProperty("botEnemyRange", "48"))));
            botLowHpDisconnect = Boolean.parseBoolean(p.getProperty("botLowHpDisconnect", "true"));
            botMinHealth = Math.max(1.0, Math.min(19.0, Double.parseDouble(p.getProperty("botMinHealth", "8.0"))));
            botAutoScanBase = Boolean.parseBoolean(p.getProperty("botAutoScanBase", "true"));
            String scm = p.getProperty("botSmartCleanupMode", "AUTO");
            botSmartCleanupMode = ("BASE_CHEST".equals(scm) || "SHULKER".equals(scm) || "OFF".equals(scm)) ? scm : "AUTO";
            botFetchTotems = Boolean.parseBoolean(p.getProperty("botFetchTotems", "true"));
            botTotemTargetCount = Math.max(0, Math.min(6, Integer.parseInt(p.getProperty("botTotemTargetCount", "2"))));
            botAskIfNoTotems = Boolean.parseBoolean(p.getProperty("botAskIfNoTotems", "true"));
            botPauseForCombat = Boolean.parseBoolean(p.getProperty("botPauseForCombat", "true"));
            botCombatPauseRange = Math.max(3.0, Math.min(8.0, Double.parseDouble(p.getProperty("botCombatPauseRange", "4.8"))));
            String bsm = p.getProperty("botBaseStorageMode", "AUTO");
            botBaseStorageMode = ("ASK".equals(bsm) || "OFF".equals(bsm)) ? bsm : "AUTO";
            enabledContainers.clear();
            for (ContainerCategory c : ContainerCategory.values()) {
                if (Boolean.parseBoolean(p.getProperty("container." + c.key(), "true"))) {
                    enabledContainers.add(c);
                }
            }
            enabledHudItems.clear();
            for (MinimapHudItem item : MinimapHudItem.values()) {
                String def = Boolean.toString(item.defaultOn());
                if (Boolean.parseBoolean(p.getProperty("minimapHud." + item.key(), def))) {
                    enabledHudItems.add(item);
                }
            }
        } catch (Exception e) {
            System.err.println("[ChunkVault] Failed to read settings, using defaults: " + e);
        }
    }

    private synchronized void save() {
        Properties p = new Properties();
        p.setProperty("saveEntities", Boolean.toString(saveEntities));
        p.setProperty("pruneDeadEntities", Boolean.toString(pruneDeadEntities));
        p.setProperty("saveContainers", Boolean.toString(saveContainers));
        p.setProperty("savePlayerInventory", Boolean.toString(savePlayerInventory));
        p.setProperty("saveEnderChest", Boolean.toString(saveEnderChest));
        p.setProperty("highlightChunkChanges", Boolean.toString(highlightChunkChanges));
        p.setProperty("highlightChunkChangesThroughWalls", Boolean.toString(highlightChunkChangesThroughWalls));
        p.setProperty("containerNotifyMode", containerNotifyMode.id());
        p.setProperty("preventMobSpawning", Boolean.toString(preventMobSpawning));
        p.setProperty("useSeed", Boolean.toString(useSeed));
        p.setProperty("seed", Long.toString(seed));
        p.setProperty("minimapEnabled", Boolean.toString(minimapEnabled));
        p.setProperty("minimapX", Double.toString(minimapX));
        p.setProperty("minimapY", Double.toString(minimapY));
        p.setProperty("minimapSize", Integer.toString(minimapSize));
        p.setProperty("minimapZoom", Double.toString(minimapZoom));
        p.setProperty("minimapHudEnabled", Boolean.toString(minimapHudEnabled));
        p.setProperty("minimapHudAbove", Boolean.toString(minimapHudAbove));
        p.setProperty("autopilotRouteMode", autopilotRouteMode.id());
        p.setProperty("autopilotOverlap", Integer.toString(autopilotOverlap));
        p.setProperty("autopilotHeightOverworld", Integer.toString(autopilotHeightOverworld));
        p.setProperty("autopilotHeightEnd", Integer.toString(autopilotHeightEnd));
        p.setProperty("autopilotHeightNether", Integer.toString(autopilotHeightNether));
        p.setProperty("autopilotTurnSpeed", Integer.toString(autopilotTurnSpeed));
        p.setProperty("autopilotNoPauseBg", Boolean.toString(autopilotNoPauseBg));
        p.setProperty("autopilotEcoFps", Boolean.toString(autopilotEcoFps));
        p.setProperty("autopilotShowRoute", Boolean.toString(autopilotShowRoute));
        p.setProperty("autopilotAutoMlg", Boolean.toString(autopilotAutoMlg));
        p.setProperty("autopilotMlgPickup", Boolean.toString(autopilotMlgPickup));
        p.setProperty("autopilotAutoSwapSword", Boolean.toString(autopilotAutoSwapSword));
        p.setProperty("autopilotSwordMinDurability", Integer.toString(autopilotSwordMinDurability));
        p.setProperty("autopilotArmorCheck", Boolean.toString(autopilotArmorCheck));
        p.setProperty("autopilotLandOnWear", Boolean.toString(autopilotLandOnWear));
        p.setProperty("autopilotStopLowPlayerHp", Boolean.toString(autopilotStopLowPlayerHp));
        p.setProperty("autopilotStopLowGhastHp", Boolean.toString(autopilotStopLowGhastHp));
        p.setProperty("autopilotStopForeignPlayer", Boolean.toString(autopilotStopForeignPlayer));
        p.setProperty("autopilotAutoEat", Boolean.toString(autopilotAutoEat));
        p.setProperty("autopilotStructureSeed", Long.toString(autopilotStructureSeed));
        p.setProperty("autopilotStructureSeedSet", Boolean.toString(autopilotStructureSeedSet));
        p.setProperty("autopilotStructureType", autopilotStructureType.id());
        p.setProperty("autopilotEndCitySalt", Integer.toString(autopilotEndCitySalt));
        p.setProperty("autopilotShowStructuresOnMap", Boolean.toString(autopilotShowStructuresOnMap));
        p.setProperty("autopilotElytraMode", autopilotElytraMode.id());
        p.setProperty("autopilotLandingMode", autopilotLandingMode.id());
        p.setProperty("autopilotElytraSpeed", Integer.toString(autopilotElytraSpeed));
        p.setProperty("autopilotElytraAutoSwap", Boolean.toString(autopilotElytraAutoSwap));
        p.setProperty("autopilotBaritoneRepair", Boolean.toString(autopilotBaritoneRepair));
        p.setProperty("autopilotElytraRepairPercent", Integer.toString(autopilotElytraRepairPercent));
        p.setProperty("autopilotAutoRestock", Boolean.toString(autopilotAutoRestock));
        p.setProperty("autopilotAutoLog", Boolean.toString(autopilotAutoLog));
        p.setProperty("botAskBeforeActions", Boolean.toString(botAskBeforeActions));
        synchronized (this) {
            p.setProperty("botAutoAllowTypes", String.join(",", botAutoAllowTypes));
        }
        p.setProperty("botSeedOverrideSet", Boolean.toString(botSeedOverrideSet));
        p.setProperty("botSeedOverride", Long.toString(botSeedOverride));
        p.setProperty("botNetherSeedOverrideSet", Boolean.toString(botNetherSeedOverrideSet));
        p.setProperty("botNetherSeedOverride", Long.toString(botNetherSeedOverride));
        p.setProperty("botEndSeedOverrideSet", Boolean.toString(botEndSeedOverrideSet));
        p.setProperty("botEndSeedOverride", Long.toString(botEndSeedOverride));
        p.setProperty("botWoodType", botWoodType);
        p.setProperty("botTargetLogs", Integer.toString(botTargetLogs));
        p.setProperty("botScanRadius", Integer.toString(botScanRadius));
        p.setProperty("botMaxChopHeight", Integer.toString(botMaxChopHeight));
        p.setProperty("botReplantSaplings", Boolean.toString(botReplantSaplings));
        p.setProperty("botCollectDrops", Boolean.toString(botCollectDrops));
        p.setProperty("botDepositSaplings", Boolean.toString(botDepositSaplings));
        p.setProperty("botUseSeedSearch", Boolean.toString(botUseSeedSearch));
        p.setProperty("botSeedSearchRadius", Integer.toString(botSeedSearchRadius));
        p.setProperty("botBaseExcludeMargin", Integer.toString(botBaseExcludeMargin));
        p.setProperty("botZoneSafetyBuffer", Integer.toString(botZoneSafetyBuffer));
        p.setProperty("botAllowBaritoneBreakOutside", Boolean.toString(botAllowBaritoneBreakOutside));
        p.setProperty("botUseElytra", Boolean.toString(botUseElytra));
        p.setProperty("botElytraMinDist", Integer.toString(botElytraMinDist));
        p.setProperty("botElytraMinDurability", Integer.toString(botElytraMinDurability));
        p.setProperty("botMinRockets", Integer.toString(botMinRockets));
        p.setProperty("botFetchGearFromBase", Boolean.toString(botFetchGearFromBase));
        p.setProperty("botSwapChestplateOnLand", Boolean.toString(botSwapChestplateOnLand));
        p.setProperty("botMinFreeSlots", Integer.toString(botMinFreeSlots));
        p.setProperty("botMinAxeDurability", Integer.toString(botMinAxeDurability));
        p.setProperty("botAutoSwapAxe", Boolean.toString(botAutoSwapAxe));
        p.setProperty("botChestClickDelay", Integer.toString(botChestClickDelay));
        p.setProperty("botAutoEat", Boolean.toString(botAutoEat));
        p.setProperty("botMinHunger", Integer.toString(botMinHunger));
        p.setProperty("botSleepAtNight", Boolean.toString(botSleepAtNight));
        p.setProperty("botSleepIntervalDays", Integer.toString(botSleepIntervalDays));
        p.setProperty("botEnemyAction", botEnemyAction);
        p.setProperty("botEnemyRange", Integer.toString(botEnemyRange));
        p.setProperty("botLowHpDisconnect", Boolean.toString(botLowHpDisconnect));
        p.setProperty("botMinHealth", Double.toString(botMinHealth));
        p.setProperty("botAutoScanBase", Boolean.toString(botAutoScanBase));
        p.setProperty("botSmartCleanupMode", botSmartCleanupMode);
        p.setProperty("botFetchTotems", Boolean.toString(botFetchTotems));
        p.setProperty("botTotemTargetCount", Integer.toString(botTotemTargetCount));
        p.setProperty("botAskIfNoTotems", Boolean.toString(botAskIfNoTotems));
        p.setProperty("botPauseForCombat", Boolean.toString(botPauseForCombat));
        p.setProperty("botCombatPauseRange", Double.toString(botCombatPauseRange));
        p.setProperty("botBaseStorageMode", botBaseStorageMode);
        for (ContainerCategory c : ContainerCategory.values()) {
            p.setProperty("container." + c.key(), Boolean.toString(enabledContainers.contains(c)));
        }
        for (MinimapHudItem item : MinimapHudItem.values()) {
            p.setProperty("minimapHud." + item.key(), Boolean.toString(enabledHudItems.contains(item)));
        }
        try {
            Path f = file();
            Files.createDirectories(f.getParent());
            Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
            try (var out = Files.newOutputStream(tmp)) {
                p.store(out, "ChunkVault settings");
            }
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            System.err.println("[ChunkVault] Failed to save settings: " + e);
        }
    }
}
