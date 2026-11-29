package com.chunkvault.state;

import com.chunkvault.autopilot.ElytraFlightMode;
import com.chunkvault.autopilot.RouteMode;
import com.chunkvault.autopilot.SeedStructureLocator;
import com.chunkvault.autopilot.StructureTargetType;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.EnumSet;
import java.util.Properties;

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
    private volatile int autopilotElytraSpeed = 24;
    private volatile boolean autopilotElytraAutoSwap = true;
    private volatile boolean autopilotBaritoneRepair = true;
    private volatile int autopilotElytraRepairPercent = 5;
    private volatile boolean autopilotAutoRestock = true;
    private volatile boolean autopilotAutoLog = true;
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
        return autopilotStructureSeedSet;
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
            int rawElytraSpd = Integer.parseInt(p.getProperty("autopilotElytraSpeed", "24"));
            autopilotElytraSpeed = rawElytraSpd <= 18 ? 18 : (rawElytraSpd >= 29 ? 29 : 24);
            autopilotElytraAutoSwap = Boolean.parseBoolean(p.getProperty("autopilotElytraAutoSwap", "true"));
            autopilotBaritoneRepair = Boolean.parseBoolean(p.getProperty("autopilotBaritoneRepair", "true"));
            autopilotElytraRepairPercent = Math.max(3, Math.min(20, Integer.parseInt(p.getProperty("autopilotElytraRepairPercent", "5"))));
            autopilotAutoRestock = Boolean.parseBoolean(p.getProperty("autopilotAutoRestock", "true"));
            autopilotAutoLog = Boolean.parseBoolean(p.getProperty("autopilotAutoLog", "true"));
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
        p.setProperty("autopilotElytraSpeed", Integer.toString(autopilotElytraSpeed));
        p.setProperty("autopilotElytraAutoSwap", Boolean.toString(autopilotElytraAutoSwap));
        p.setProperty("autopilotBaritoneRepair", Boolean.toString(autopilotBaritoneRepair));
        p.setProperty("autopilotElytraRepairPercent", Integer.toString(autopilotElytraRepairPercent));
        p.setProperty("autopilotAutoRestock", Boolean.toString(autopilotAutoRestock));
        p.setProperty("autopilotAutoLog", Boolean.toString(autopilotAutoLog));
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
