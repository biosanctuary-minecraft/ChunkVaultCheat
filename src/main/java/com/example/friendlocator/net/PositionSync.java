package com.example.friendlocator.net;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.PlayerInfo;

/** Вспомогательные проверки по игровому серверу. */
public class PositionSync {

    /** Есть ли игрок в списке игроков сервера (tab-лист). */
    public static boolean isOnline(Minecraft client, String name) {
        ClientPacketListener h = client.getConnection();
        if (h == null) return false;
        for (PlayerInfo e : h.getOnlinePlayers()) {
            if (e.getProfile().name().equalsIgnoreCase(name)) return true;
        }
        return false;
    }
}
