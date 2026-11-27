package com.chunkvault.autopilot;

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
    private static Method hasPathMethod;
    private static Method getGoalMethod;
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
                Class<?> apiClass = Class.forName("baritone.api.BaritoneAPI");
                Class<?> providerClass = Class.forName("baritone.api.IBaritoneProvider");
                Class<?> baritoneClass = Class.forName("baritone.api.IBaritone");
                Class<?> cmdMgrClass = Class.forName("baritone.api.command.manager.ICommandManager");
                Class<?> pathingClass = Class.forName("baritone.api.behavior.IPathingBehavior");
                Class<?> mineClass = Class.forName("baritone.api.process.IMineProcess");
                Class<?> customGoalClass = Class.forName("baritone.api.process.ICustomGoalProcess");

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
                isPathingMethod = pathingClass.getMethod("isPathing");
                hasPathMethod = pathingClass.getMethod("hasPath");
                getGoalMethod = pathingClass.getMethod("getGoal");
                getMineProcessMethod = baritoneClass.getMethod("getMineProcess");
                mineIsActiveMethod = mineClass.getMethod("isActive");
                getCustomGoalProcessMethod = baritoneClass.getMethod("getCustomGoalProcess");
                customGoalIsActiveMethod = customGoalClass.getMethod("isActive");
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
