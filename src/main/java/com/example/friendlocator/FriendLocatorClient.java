package com.example.friendlocator;

import com.example.friendlocator.config.FriendConfig;
import com.example.friendlocator.gui.FriendListScreen;
import com.example.friendlocator.net.Relay;
import com.example.friendlocator.render.FriendHud;
import com.example.friendlocator.sync.FriendStates;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.minecraft.client.Minecraft;
import net.minecraft.client.KeyMapping;
import net.minecraft.resources.Identifier;
import org.lwjgl.glfw.GLFW;

public class FriendLocatorClient implements ClientModInitializer {

    public static final String MOD_ID = "friendlocator";
    public static FriendConfig config;
    public static final FriendStates states = new FriendStates();

    private static final KeyMapping.Category CATEGORY =
            KeyMapping.Category.register(Identifier.fromNamespaceAndPath(MOD_ID, "category"));

    private static KeyMapping openKey;
    private static KeyMapping hudKey;

    @Override
    public void onInitializeClient() {
        config = FriendConfig.load();

        openKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.friendlocator.open", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_K, CATEGORY));
        hudKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.friendlocator.hud", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_J, CATEGORY));

        // на сервере — подключаемся к комнате, при выходе — сбрасываем всё временное
        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> Relay.restart());
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            Relay.stop();
            states.clear();
        });

        ClientTickEvents.END_CLIENT_TICK.register(this::onTick);
        HudElementRegistry.attachElementBefore(VanillaHudElements.CHAT,
                Identifier.fromNamespaceAndPath(MOD_ID, "hud"), FriendHud::render);
    }

    private void onTick(Minecraft client) {
        while (openKey.consumeClick()) {
            if (client.gui.screen() == null && client.player != null) {
                client.gui.setScreen(new FriendListScreen());
            }
        }
        while (hudKey.consumeClick()) {
            config.showHud = !config.showHud;
            config.save();
        }
        Relay.tick(client);
    }
}
