package com.chunkvault.autopilot;

import net.fabricmc.loader.api.FabricLoader;

import java.lang.reflect.Method;

public final class BaritoneBridge {

    private static volatile boolean initialized;
    private static volatile boolean available;

    private static Method getProviderMethod;
    private static Method getPrimaryBaritoneMethod;
    private static Method getCommandManagerMethod;
    private static Method executeCommandMethod;
    private static Method getPathingBehaviorMethod;
    private static Method isPathingMethod;
    private static Method getMineProcessMethod;
    private static Method mineIsActiveMethod;
    private static Method getCustomGoalProcessMethod;
    private static Method customGoalIsActiveMethod;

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
                FabricLoader loader = FabricLoader.getInstance();
                boolean modHint = loader.isModLoaded("baritone")
                        || loader.isModLoaded("baritone-meteor")
                        || loader.isModLoaded("baritone-api");
                Class<?> apiClass = Class.forName("baritone.api.BaritoneAPI");
                Method getProvider = apiClass.getMethod("getProvider");
                Object provider = getProvider.invoke(null);
                if (provider == null) {
                    available = false;
                    initialized = true;
                    return;
                }
                Method getPrimary = provider.getClass().getMethod("getPrimaryBaritone");
                Object baritone = getPrimary.invoke(provider);
                if (baritone == null) {
                    available = false;
                    initialized = true;
                    return;
                }
                Method getCmdMgr = baritone.getClass().getMethod("getCommandManager");
                Object cmdMgr = getCmdMgr.invoke(baritone);
                Method execCmd = cmdMgr.getClass().getMethod("execute", String.class);

                Method getPathing = baritone.getClass().getMethod("getPathingBehavior");
                Object pathing = getPathing.invoke(baritone);
                Method isPathing = pathing.getClass().getMethod("isPathing");

                Method getMine = baritone.getClass().getMethod("getMineProcess");
                Object mine = getMine.invoke(baritone);
                Method mineActive = mine.getClass().getMethod("isActive");

                Method getCustomGoal = baritone.getClass().getMethod("getCustomGoalProcess");
                Object customGoal = getCustomGoal.invoke(baritone);
                Method customActive = customGoal.getClass().getMethod("isActive");

                getProviderMethod = getProvider;
                getPrimaryBaritoneMethod = getPrimary;
                getCommandManagerMethod = getCmdMgr;
                executeCommandMethod = execCmd;
                getPathingBehaviorMethod = getPathing;
                isPathingMethod = isPathing;
                getMineProcessMethod = getMine;
                mineIsActiveMethod = mineActive;
                getCustomGoalProcessMethod = getCustomGoal;
                customGoalIsActiveMethod = customActive;
                available = modHint || apiClass != null;
            } catch (Throwable ignored) {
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
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void stop() {
        if (!isAvailable()) {
            return;
        }
        execute("stop");
        execute("cancel");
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
            if (pathing != null && Boolean.TRUE.equals(isPathingMethod.invoke(pathing))) {
                return true;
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
        } catch (Throwable ignored) {
            return false;
        }
    }
}
