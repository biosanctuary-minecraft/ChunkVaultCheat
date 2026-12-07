package com.chunkvault.autopilot;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collection;

public final class MeteorKillAuraBridge {

    private static volatile boolean initialized;
    private static volatile boolean available;

    private static Method modulesGetMethod;
    private static Method modulesGetByClassMethod;
    private static Class<?> killAuraClass;
    private static Method moduleIsActiveMethod;
    private static Method killAuraGetTargetMethod;
    private static Field killAuraAttackingField;
    private static Field killAuraTargetsField;

    private MeteorKillAuraBridge() {}

    private static void ensureInit() {
        if (initialized) {
            return;
        }
        synchronized (MeteorKillAuraBridge.class) {
            if (initialized) {
                return;
            }
            try {
                Class<?> modulesClass = Class.forName("meteordevelopment.meteorclient.systems.modules.Modules");
                Class<?> moduleClass = Class.forName("meteordevelopment.meteorclient.systems.modules.Module");
                Class<?> kaClass = Class.forName("meteordevelopment.meteorclient.systems.modules.combat.KillAura");

                Method mGet = modulesClass.getMethod("get");
                Method mGetByClass = modulesClass.getMethod("get", Class.class);
                Method mIsActive = moduleClass.getMethod("isActive");

                Method mGetTarget = null;
                try {
                    mGetTarget = kaClass.getMethod("getTarget");
                } catch (Throwable ignored) {
                }

                Field fAttacking = null;
                try {
                    fAttacking = kaClass.getField("attacking");
                } catch (Throwable ignored) {
                    try {
                        fAttacking = kaClass.getDeclaredField("attacking");
                        fAttacking.setAccessible(true);
                    } catch (Throwable ignored2) {
                    }
                }

                Field fTargets = null;
                try {
                    fTargets = kaClass.getDeclaredField("targets");
                    fTargets.setAccessible(true);
                } catch (Throwable ignored) {
                }

                modulesGetMethod = mGet;
                modulesGetByClassMethod = mGetByClass;
                killAuraClass = kaClass;
                moduleIsActiveMethod = mIsActive;
                killAuraGetTargetMethod = mGetTarget;
                killAuraAttackingField = fAttacking;
                killAuraTargetsField = fTargets;
                available = true;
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

    private static Object getKillAuraInstance() {
        if (!isAvailable()) {
            return null;
        }
        try {
            Object modules = modulesGetMethod.invoke(null);
            if (modules == null) {
                return null;
            }
            return modulesGetByClassMethod.invoke(modules, killAuraClass);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean isKillAuraEnabled() {
        Object ka = getKillAuraInstance();
        if (ka == null) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(moduleIsActiveMethod.invoke(ka));
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isKillAuraEngaged() {
        Object ka = getKillAuraInstance();
        if (ka == null) {
            return false;
        }
        try {
            if (!Boolean.TRUE.equals(moduleIsActiveMethod.invoke(ka))) {
                return false;
            }
            if (killAuraAttackingField != null && Boolean.TRUE.equals(killAuraAttackingField.get(ka))) {
                return true;
            }
            if (killAuraGetTargetMethod != null && killAuraGetTargetMethod.invoke(ka) != null) {
                return true;
            }
            if (killAuraTargetsField != null && killAuraTargetsField.get(ka) instanceof Collection<?> col && !col.isEmpty()) {
                return true;
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
