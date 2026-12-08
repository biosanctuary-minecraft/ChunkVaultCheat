package com.chunkvault.autopilot;

import com.chunkvault.state.BaseAreaStore;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Block;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

public final class BaritoneBridge {

    private static volatile boolean initialized;
    private static volatile boolean available;

    private static Method getProviderMethod;
    private static Method getPrimaryBaritoneMethod;
    private static Method getCommandManagerMethod;
    private static Method executeCommandMethod;
    private static Method getPathingBehaviorMethod;
    private static Method cancelEverythingMethod;
    private static Method isPathingMethod;
    private static Method hasPathMethod;
    private static Method getGoalMethod;
    private static Method getMineProcessMethod;
    private static Method mineIsActiveMethod;
    private static Method mineBlocksMethod;
    private static Method mineByNameMethod;
    private static Method mineCancelMethod;
    private static Method getCustomGoalProcessMethod;
    private static Method customGoalIsActiveMethod;
    private static Method setGoalMethod;
    private static Method setGoalAndPathMethod;
    private static Constructor<?> goalNearCtor;
    private static Method getSettingsMethod;
    private static Field allowBreakField;
    private static Field allowPlaceField;
    private static Field mineScanDroppedItemsField;
    private static Field settingValueField;

    private static Boolean savedAllowBreak;
    private static Boolean savedAllowPlace;
    private static Boolean savedMineScanDrops;
    private static long lastFallbackCancelMs;

    private BaritoneBridge() {}

    private static void ensureInit() {
        if (initialized) {
            return;
        }
        synchronized (BaritoneBridge.class) {
            if (initialized) {
                return;
            }
            try {
                Class<?> apiClass = Class.forName("baritone.api.BaritoneAPI");
                Class<?> providerClass = Class.forName("baritone.api.IBaritoneProvider");
                Class<?> baritoneClass = Class.forName("baritone.api.IBaritone");
                Class<?> cmdMgrClass = Class.forName("baritone.api.command.manager.ICommandManager");
                Class<?> pathingClass = Class.forName("baritone.api.behavior.IPathingBehavior");
                Class<?> mineClass = Class.forName("baritone.api.process.IMineProcess");
                Class<?> customGoalClass = Class.forName("baritone.api.process.ICustomGoalProcess");
                Class<?> goalClass = Class.forName("baritone.api.pathing.goals.Goal");
                Class<?> goalNearClass = Class.forName("baritone.api.pathing.goals.GoalNear");

                Method getProvider = apiClass.getMethod("getProvider");
                Object provider = getProvider.invoke(null);
                if (provider == null) {
                    available = false;
                    initialized = true;
                    return;
                }

                getProviderMethod = getProvider;
                getPrimaryBaritoneMethod = providerClass.getMethod("getPrimaryBaritone");
                getCommandManagerMethod = baritoneClass.getMethod("getCommandManager");
                executeCommandMethod = cmdMgrClass.getMethod("execute", String.class);
                getPathingBehaviorMethod = baritoneClass.getMethod("getPathingBehavior");
                try {
                    cancelEverythingMethod = pathingClass.getMethod("cancelEverything");
                } catch (Throwable ignored) {
                    cancelEverythingMethod = null;
                }
                isPathingMethod = pathingClass.getMethod("isPathing");
                hasPathMethod = pathingClass.getMethod("hasPath");
                getGoalMethod = pathingClass.getMethod("getGoal");
                getMineProcessMethod = baritoneClass.getMethod("getMineProcess");
                mineIsActiveMethod = mineClass.getMethod("isActive");
                try {
                    mineBlocksMethod = mineClass.getMethod("mine", int.class, Block[].class);
                } catch (Throwable ignored) {
                    mineBlocksMethod = null;
                }
                try {
                    mineByNameMethod = mineClass.getMethod("mineByName", int.class, String[].class);
                } catch (Throwable ignored) {
                    mineByNameMethod = null;
                }
                try {
                    mineCancelMethod = mineClass.getMethod("cancel");
                } catch (Throwable ignored) {
                    mineCancelMethod = null;
                }
                getCustomGoalProcessMethod = baritoneClass.getMethod("getCustomGoalProcess");
                customGoalIsActiveMethod = customGoalClass.getMethod("isActive");
                try {
                    setGoalMethod = customGoalClass.getMethod("setGoal", goalClass);
                } catch (Throwable ignored) {
                    setGoalMethod = null;
                }
                setGoalAndPathMethod = customGoalClass.getMethod("setGoalAndPath", goalClass);
                goalNearCtor = goalNearClass.getConstructor(BlockPos.class, int.class);

                try {
                    getSettingsMethod = apiClass.getMethod("getSettings");
                    Class<?> settingsClass = Class.forName("baritone.api.Settings");
                    Class<?> settingClass = Class.forName("baritone.api.Settings$Setting");
                    allowBreakField = settingsClass.getField("allowBreak");
                    try { allowPlaceField = settingsClass.getField("allowPlace"); } catch (Throwable ignored) {}
                    try { mineScanDroppedItemsField = settingsClass.getField("mineScanDroppedItems"); } catch (Throwable ignored) {}
                    settingValueField = settingClass.getField("value");
                } catch (Throwable ignored) {
                }

                available = true;
            } catch (Throwable t) {
                System.err.println("[ChunkVault] BaritoneBridge error: " + t);
                available = false;
            } finally {
                initialized = true;
            }
        }
    }

    public static boolean isAvailable() {
        ensureInit();
        return available;
    }

    private static Object primaryBaritone() throws Throwable {
        Object provider = getProviderMethod.invoke(null);
        if (provider == null) {
            return null;
        }
        return getPrimaryBaritoneMethod.invoke(provider);
    }

    public static boolean execute(String command) {
        if (command == null || command.isEmpty() || !isAvailable()) {
            return false;
        }
        try {
            Object baritone = primaryBaritone();
            if (baritone == null) {
                return false;
            }
            Object cmdMgr = getCommandManagerMethod.invoke(baritone);
            if (cmdMgr == null) {
                return false;
            }
            Object res = executeCommandMethod.invoke(cmdMgr, command);
            return !(res instanceof Boolean) || (Boolean) res;
        } catch (Throwable t) {
            System.err.println("[ChunkVault] BaritoneBridge error: " + t);
            return false;
        }
    }

    public static boolean gotoXZ(int x, int z) {
        return execute("goto " + x + " " + z);
    }

    public static boolean gotoBlock(BlockPos pos) {
        if (pos == null) return false;
        applyBaseWalkSafetyIfNeeded(pos);
        return execute("goto " + pos.getX() + " " + pos.getY() + " " + pos.getZ());
    }

    public static boolean gotoNear(BlockPos pos, int radius) {
        if (pos == null || !isAvailable()) return false;
        applyBaseWalkSafetyIfNeeded(pos);
        try {
            if (goalNearCtor != null && setGoalAndPathMethod != null) {
                Object baritone = primaryBaritone();
                if (baritone != null) {
                    Object customGoal = getCustomGoalProcessMethod.invoke(baritone);
                    if (customGoal != null) {
                        Object goal = goalNearCtor.newInstance(pos, Math.max(0, radius));
                        setGoalAndPathMethod.invoke(customGoal, goal);
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return gotoBlock(pos);
    }

    /**
     * Prevents Baritone from planning break/place shortcuts through protected Base Zones
     * when walking to chests, crafting tables, furnaces, or smithing tables on the base.
     */
    private static void applyBaseWalkSafetyIfNeeded(BlockPos targetPos) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null || mc.player == null) return;
        String dim = mc.level.dimension().identifier().toString();
        boolean inBase = BaseAreaStore.isProtectedWithMargin(mc.player.blockPosition(), dim, 4)
                || (targetPos != null && BaseAreaStore.isProtectedWithMargin(targetPos, dim, 4));
        if (inBase) {
            saveAndApplyAllowBreak(false);
            saveAndApplyAllowPlace(false);
        }
    }

    public static boolean isMineActive() {
        if (!isAvailable()) return false;
        try {
            Object baritone = primaryBaritone();
            if (baritone == null) return false;
            Object mine = getMineProcessMethod.invoke(baritone);
            return mine != null && Boolean.TRUE.equals(mineIsActiveMethod.invoke(mine));
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean startMineBlocks(int quantity, Block... blocks) {
        if (!isAvailable() || blocks == null || blocks.length == 0) return false;
        int qty = Math.max(0, quantity);
        try {
            Object baritone = primaryBaritone();
            if (baritone == null) return false;
            Object mine = getMineProcessMethod.invoke(baritone);
            if (mine != null) {
                if (mineBlocksMethod != null) {
                    mineBlocksMethod.invoke(mine, qty, blocks);
                    return true;
                }
                if (mineByNameMethod != null) {
                    String[] names = new String[blocks.length];
                    for (int i = 0; i < blocks.length; i++) {
                        names[i] = BuiltInRegistries.BLOCK.getKey(blocks[i]).getPath();
                    }
                    mineByNameMethod.invoke(mine, qty, names);
                    return true;
                }
            }
        } catch (Throwable t) {
            System.err.println("[ChunkVault] BaritoneBridge startMineBlocks error: " + t);
        }
        return false;
    }

    private static Boolean saveAndSetBooleanSetting(Field field, Boolean existingSaved, boolean value) {
        if (!isAvailable() || getSettingsMethod == null || field == null || settingValueField == null) {
            return existingSaved;
        }
        try {
            Object settings = getSettingsMethod.invoke(null);
            if (settings == null) return existingSaved;
            Object settingObj = field.get(settings);
            if (settingObj == null) return existingSaved;
            Boolean outSaved = existingSaved;
            if (outSaved == null) {
                Object cur = settingValueField.get(settingObj);
                if (cur instanceof Boolean b) outSaved = b;
            }
            settingValueField.set(settingObj, value);
            return outSaved;
        } catch (Throwable ignored) {
            return existingSaved;
        }
    }

    private static void restoreBooleanSetting(Field field, Boolean savedValue) {
        if (savedValue == null || !isAvailable() || getSettingsMethod == null || field == null || settingValueField == null) {
            return;
        }
        try {
            Object settings = getSettingsMethod.invoke(null);
            if (settings == null) return;
            Object settingObj = field.get(settings);
            if (settingObj != null) {
                settingValueField.set(settingObj, savedValue);
            }
        } catch (Throwable ignored) {
        }
    }

    public static void saveAndApplyAllowBreak(boolean allow) {
        savedAllowBreak = saveAndSetBooleanSetting(allowBreakField, savedAllowBreak, allow);
    }

    public static void restoreAllowBreak() {
        Boolean toRestore = savedAllowBreak;
        savedAllowBreak = null;
        restoreBooleanSetting(allowBreakField, toRestore);
    }

    public static void saveAndApplyAllowPlace(boolean allow) {
        savedAllowPlace = saveAndSetBooleanSetting(allowPlaceField, savedAllowPlace, allow);
    }

    public static void restoreAllowPlace() {
        Boolean toRestore = savedAllowPlace;
        savedAllowPlace = null;
        restoreBooleanSetting(allowPlaceField, toRestore);
    }

    public static void saveAndApplyMineScanDrops(boolean allow) {
        savedMineScanDrops = saveAndSetBooleanSetting(mineScanDroppedItemsField, savedMineScanDrops, allow);
    }

    public static void restoreMineScanDrops() {
        Boolean toRestore = savedMineScanDrops;
        savedMineScanDrops = null;
        restoreBooleanSetting(mineScanDroppedItemsField, toRestore);
    }

    public static void restoreAllMiningSettings() {
        restoreAllowBreak();
        restoreAllowPlace();
        restoreMineScanDrops();
    }

    public static void stop() {
        restoreAllowBreak();
        restoreAllowPlace();
        if (!isAvailable() || !isBusy()) {
            return;
        }
        try {
            Object baritone = primaryBaritone();
            if (baritone != null) {
                Object mine = getMineProcessMethod.invoke(baritone);
                if (mine != null && mineCancelMethod != null && Boolean.TRUE.equals(mineIsActiveMethod.invoke(mine))) {
                    mineCancelMethod.invoke(mine);
                }
                Object customGoal = getCustomGoalProcessMethod.invoke(baritone);
                if (customGoal != null && setGoalMethod != null) {
                    setGoalMethod.invoke(customGoal, (Object) null);
                }
                Object pathing = getPathingBehaviorMethod.invoke(baritone);
                if (pathing != null && cancelEverythingMethod != null) {
                    cancelEverythingMethod.invoke(pathing);
                    return;
                }
            }
        } catch (Throwable ignored) {
        }
        long now = System.currentTimeMillis();
        if (now - lastFallbackCancelMs >= 300L) {
            lastFallbackCancelMs = now;
            execute("cancel");
        }
    }

    public static boolean isPathing() {
        if (!isAvailable()) {
            return false;
        }
        try {
            Object baritone = primaryBaritone();
            if (baritone == null) return false;
            Object pathing = getPathingBehaviorMethod.invoke(baritone);
            return pathing != null && Boolean.TRUE.equals(isPathingMethod.invoke(pathing));
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean isBusy() {
        if (!isAvailable()) {
            return false;
        }
        try {
            Object baritone = primaryBaritone();
            if (baritone == null) {
                return false;
            }
            Object pathing = getPathingBehaviorMethod.invoke(baritone);
            if (pathing != null) {
                if (Boolean.TRUE.equals(isPathingMethod.invoke(pathing))) {
                    return true;
                }
                if (Boolean.TRUE.equals(hasPathMethod.invoke(pathing))) {
                    return true;
                }
                if (getGoalMethod.invoke(pathing) != null) {
                    return true;
                }
            }
            Object mine = getMineProcessMethod.invoke(baritone);
            if (mine != null && Boolean.TRUE.equals(mineIsActiveMethod.invoke(mine))) {
                return true;
            }
            Object customGoal = getCustomGoalProcessMethod.invoke(baritone);
            if (customGoal != null && Boolean.TRUE.equals(customGoalIsActiveMethod.invoke(customGoal))) {
                return true;
            }
            return false;
        } catch (Throwable t) {
            System.err.println("[ChunkVault] BaritoneBridge error: " + t);
            return false;
        }
    }
}
