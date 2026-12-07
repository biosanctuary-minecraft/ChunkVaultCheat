package com.chunkvault.bot;

import com.chunkvault.state.ChunkVaultSettings;
import net.minecraft.client.Minecraft;

/**
 * Shared execution context passed into {@link BotTask}s and {@link GatherStrategy}s.
 */
public record BotContext(
        Minecraft mc,
        ChunkVaultSettings settings,
        TravelService travel,
        StorageService storage,
        MaintenanceService maintenance,
        WorldMemory worldMemory
) {
    public static BotContext current() {
        return new BotContext(
                Minecraft.getInstance(),
                ChunkVaultSettings.get(),
                TravelService.get(),
                StorageService.get(),
                MaintenanceService.get(),
                WorldMemory.get()
        );
    }
}
