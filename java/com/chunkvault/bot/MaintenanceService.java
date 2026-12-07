package com.chunkvault.bot;

import com.chunkvault.autopilot.FireworkCrafter;
import com.chunkvault.state.ChunkVaultSettings;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;

/**
 * Central survival, equipment, and firework-crafting coordinator for bots.
 */
public final class MaintenanceService {
    private static final MaintenanceService INSTANCE = new MaintenanceService();

    private final FireworkCrafter rocketCrafter = new FireworkCrafter();
    private int totemCheckCooldown;

    private MaintenanceService() {}

    public static MaintenanceService get() {
        return INSTANCE;
    }

    public FireworkCrafter rocketCrafter() {
        return rocketCrafter;
    }

    public void reset() {
        rocketCrafter.reset();
        totemCheckCooldown = 0;
    }

    /** Automatically refills offhand with a Totem of Undying if one is in inventory. */
    public void tickOffhandTotem(Minecraft mc, ChunkVaultSettings cfg) {
        if (mc == null || mc.player == null || cfg == null || !cfg.botFetchTotems()) return;
        if (totemCheckCooldown > 0) {
            totemCheckCooldown--;
            return;
        }
        if (!mc.player.getOffhandItem().is(net.minecraft.world.item.Items.TOTEM_OF_UNDYING)) {
            if (!BotInventoryHelper.ensureTotemInOffhand(mc)) {
                totemCheckCooldown = 10;
            } else {
                totemCheckCooldown = 3;
            }
        }
    }

    /** Equips the best chestplate from inventory when grounded work starts. */
    public boolean prepareForGroundWork(Minecraft mc, ChunkVaultSettings cfg) {
        if (mc == null || mc.player == null || cfg == null) return false;
        if (!cfg.botSwapChestplateOnLand()) return false;
        return BotInventoryHelper.swapChestplateBack(mc);
    }

    /** Equips healthy Elytra before initiating {@code /cv} autopilot flight. */
    public boolean prepareForFlight(Minecraft mc, ChunkVaultSettings cfg) {
        if (mc == null || mc.player == null || cfg == null) return false;
        return BotInventoryHelper.ensureElytraEquipped(mc, cfg.botElytraMinDurability());
    }

    public boolean needsChestplateFromBase(LocalPlayer player, ChunkVaultSettings cfg) {
        return player != null
                && cfg != null
                && cfg.botSwapChestplateOnLand()
                && cfg.botFetchGearFromBase()
                && !BotInventoryHelper.hasChestplateInInventory(player);
    }
}
