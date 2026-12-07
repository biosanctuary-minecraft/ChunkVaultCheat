package com.chunkvault.bot;

import com.chunkvault.state.BaseAreaStore;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;

import java.lang.reflect.Method;

/**
 * Survival helper for ChunkVault bots: auto-eat, enemy detection, low-HP guard, and phantom sleep tracking.
 */
public final class BotSafety {
    public enum SafetyAction {
        NONE,
        PAUSE_ENEMY,
        DISCONNECT_ENEMY,
        DISCONNECT_LOW_HP
    }

    private final Minecraft mc;

    private boolean eating;
    private int eatSavedSlot = -1;
    private int eatTicks;

    private long ticksSinceLastSleep;
    private boolean sleptThisNight;

    private boolean meteorFriendsChecked;
    private Object friendsInstance;
    private Method isFriendMethod;

    public BotSafety(Minecraft mc) {
        this.mc = mc;
    }

    public void reset() {
        stopEating();
        sleptThisNight = false;
    }

    public void tickSleepTracker() {
        if (mc.player == null || mc.level == null) return;
        if (mc.player.isSleeping()) {
            ticksSinceLastSleep = 0;
            sleptThisNight = true;
        } else {
            ticksSinceLastSleep++;
            if (!mc.level.isDarkOutside()) {
                sleptThisNight = false;
            }
        }
    }

    public boolean needsSleep(int intervalDays, BlockPos bedPos) {
        if (bedPos == null || mc.level == null || mc.player == null) return false;
        if (!mc.level.isDarkOutside() || sleptThisNight) return false;
        if (intervalDays <= 1) return true;
        return ticksSinceLastSleep >= (long) (intervalDays - 1) * 24000L;
    }

    public SafetyAction checkThreats(boolean lowHpDisconnect, double minHp, String enemyAction, int enemyRange) {
        if (mc.player == null || mc.level == null) return SafetyAction.NONE;

        double totalHp = mc.player.getHealth() + mc.player.getAbsorptionAmount();
        if (lowHpDisconnect && totalHp <= minHp) {
            return SafetyAction.DISCONNECT_LOW_HP;
        }

        if (!"OFF".equals(enemyAction)) {
            double maxDistSq = (double) enemyRange * enemyRange;
            for (AbstractClientPlayer other : mc.level.players()) {
                if (other == mc.player || other.isRemoved() || !other.isAlive()) continue;
                if (isMeteorFriend(other)) continue;
                if (mc.player.distanceToSqr(other) <= maxDistSq) {
                    return "DISCONNECT".equals(enemyAction)
                            ? SafetyAction.DISCONNECT_ENEMY
                            : SafetyAction.PAUSE_ENEMY;
                }
            }
        }
        return SafetyAction.NONE;
    }

    private boolean isMeteorFriend(AbstractClientPlayer other) {
        if (!meteorFriendsChecked) {
            meteorFriendsChecked = true;
            try {
                Class<?> friendsCls = Class.forName("meteordevelopment.meteorclient.systems.friends.Friends");
                Method getM = friendsCls.getMethod("get");
                friendsInstance = getM.invoke(null);
                if (friendsInstance != null) {
                    isFriendMethod = friendsCls.getMethod("isFriend", net.minecraft.world.entity.player.Player.class);
                }
            } catch (Throwable ignored) {
            }
        }
        if (friendsInstance != null && isFriendMethod != null) {
            try {
                return Boolean.TRUE.equals(isFriendMethod.invoke(friendsInstance, other));
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    public boolean tickAutoEat(boolean enabled, int minHunger) {
        if (mc.player == null) return false;
        if (!enabled) {
            stopEating();
            return false;
        }

        int foodLevel = mc.player.getFoodData().getFoodLevel();
        if (!eating) {
            if (foodLevel > minHunger) return false;
            int foodSlot = BotInventoryHelper.findFoodHotbarSlot(mc);
            if (foodSlot == -1) return false;

            eatSavedSlot = mc.player.getInventory().getSelectedSlot();
            mc.player.getInventory().setSelectedSlot(foodSlot);
            mc.options.keyUse.setDown(true);
            eating = true;
            eatTicks = 0;
            return true;
        }

        eatTicks++;
        ItemStack held = mc.player.getInventory().getSelectedItem();
        if (!BotInventoryHelper.isSafeFood(held) || foodLevel >= 20 || eatTicks > 70) {
            stopEating();
            return false;
        }
        mc.options.keyUse.setDown(true);
        return true;
    }

    public void stopEating() {
        if (!eating) return;
        eating = false;
        eatTicks = 0;
        if (mc.options != null) {
            mc.options.keyUse.setDown(false);
        }
        if (mc.player != null && eatSavedSlot >= 0 && eatSavedSlot < 9) {
            mc.player.getInventory().setSelectedSlot(eatSavedSlot);
        }
        eatSavedSlot = -1;
    }

    public static BlockPos effectiveBedPos() {
        return BaseAreaStore.state().effectiveBedPos();
    }
}
