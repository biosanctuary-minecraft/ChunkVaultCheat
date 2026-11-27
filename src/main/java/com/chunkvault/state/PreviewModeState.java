package com.chunkvault.state;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.world.level.storage.LevelResource;

import java.nio.file.Files;
import java.nio.file.Path;

public final class PreviewModeState {

    public static final String MARKER_FILE = ".chunkvault_preview";

    private static volatile ServerData lastServer;

    private PreviewModeState() {}

    public static boolean isInPreviewWorld() {
        Minecraft mc = Minecraft.getInstance();
        if (!mc.isLocalServer()) {
            return false;
        }
        var server = mc.getSingleplayerServer();
        if (server == null) {
            return false;
        }
        try {
            Path root = server.getWorldPath(LevelResource.ROOT);
            return Files.exists(root.resolve(MARKER_FILE));
        } catch (Exception e) {
            return false;
        }
    }

    public static void rememberCurrentServer() {
        Minecraft mc = Minecraft.getInstance();
        if (!mc.isLocalServer()) {
            ServerData current = mc.getCurrentServer();
            if (current != null && current.ip != null && !current.ip.isBlank()) {
                lastServer = current;
            }
        }
    }

    public static ServerData lastServer() {
        return lastServer;
    }

    public static boolean canReturnToServer() {
        ServerData data = lastServer;
        return data != null && data.ip != null && !data.ip.isBlank();
    }

    public static void returnToServer() {
        ServerData data = lastServer;
        if (data == null || data.ip == null || data.ip.isBlank()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            if (mc.level != null) {
                mc.disconnectWithProgressScreen(true);
            }
            ServerAddress addr = ServerAddress.parseString(data.ip);
            ConnectScreen.startConnecting(new TitleScreen(), mc, addr, data, false, null);
        });
    }
}
