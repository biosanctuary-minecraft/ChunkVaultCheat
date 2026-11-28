package com.example.friendlocator.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public class FriendConfig {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    /** "horizontal" — всё в одну строку; "vertical" — с переносами; "separate" — HP отдельным модулем. */
    public static final String LAYOUT_HORIZONTAL = "horizontal";
    public static final String LAYOUT_VERTICAL = "vertical";
    public static final String LAYOUT_SEPARATE = "separate";

    public final List<String> friends = new ArrayList<>();
    public boolean showHud = true;
    public boolean showWorldMarkers = true;
    public boolean showSecondDim = true;   // показывать координаты и во втором измерении
    public String layout = LAYOUT_HORIZONTAL; // horizontal | vertical | separate
    public float hudScale = 1.0f;          // масштаб текста панели
    public float markerScale = 1.0f;       // масштаб меток над друзьями
    public boolean directHostMode = false; // я — хост прямого соединения (у меня открыт порт)
    public int directPort = 7777;          // порт, который слушает хост
    public String directAddress = "";      // адрес хоста «IP:порт» (заполняет тот, кто подключается)
    public int hudX = 4;
    public int hudY = 4;
    public String roomCode = "";
    public String relayUrl = "https://ntfy.sh";
    /** Минимальная пауза между отправками координат при движении (мс). */
    public int minSendIntervalMs = 1000;

    // --- HP ---
    public static final String HP_MODE_NUMBER = "number";
    public static final String HP_MODE_HEARTS = "hearts";
    public static final String HP_MODE_PERCENT = "percent";

    public boolean showHp = true;
    public boolean hpBeforeCoords = false;       // false — сначала координаты, потом HP
    public boolean netherBeforeOverworld = false; // false — сначала измерение друга, потом пересчитанное
    public String hpMode = HP_MODE_NUMBER;        // number | hearts | percent
    public int hpX = 4;
    public int hpY = 90; // позиция отдельного модуля HP (только для layout = separate)

    private final Path file;

    private FriendConfig(Path file) {
        this.file = file;
    }

    public static FriendConfig load() {
        Path dir = FabricLoader.getInstance().getConfigDir().resolve("friendlocator");
        Path file = dir.resolve("friends.json");
        FriendConfig cfg = new FriendConfig(file);
        try {
            if (Files.exists(file)) {
                JsonObject root = GSON.fromJson(Files.readString(file), JsonObject.class);
                if (root != null) {
                    if (root.has("friends")) {
                        for (JsonElement e : root.getAsJsonArray("friends")) {
                            String name = e.getAsString();
                            if (!cfg.friends.contains(name)) cfg.friends.add(name);
                        }
                    }
                    cfg.showHud = !root.has("showHud") || root.get("showHud").getAsBoolean();
                    cfg.showWorldMarkers = !root.has("showWorldMarkers") || root.get("showWorldMarkers").getAsBoolean();
                    if (root.has("showSecondDim")) cfg.showSecondDim = root.get("showSecondDim").getAsBoolean();
                    if (root.has("layout")) {
                        cfg.layout = root.get("layout").getAsString();
                    } else if (root.has("verticalLayout")) {
                        // миграция со старой версии конфига
                        cfg.layout = root.get("verticalLayout").getAsBoolean() ? LAYOUT_VERTICAL : LAYOUT_HORIZONTAL;
                    }
                    if (root.has("hudScale")) cfg.hudScale = Math.max(0.5f, Math.min(3.0f, root.get("hudScale").getAsFloat()));
                    if (root.has("markerScale")) cfg.markerScale = Math.max(0.5f, Math.min(3.0f, root.get("markerScale").getAsFloat()));
                    if (root.has("directHostMode")) cfg.directHostMode = root.get("directHostMode").getAsBoolean();
                    if (root.has("directPort")) cfg.directPort = Math.max(1, Math.min(65535, root.get("directPort").getAsInt()));
                    if (root.has("directAddress")) cfg.directAddress = root.get("directAddress").getAsString();
                    if (root.has("hudX")) cfg.hudX = root.get("hudX").getAsInt();
                    if (root.has("hudY")) cfg.hudY = root.get("hudY").getAsInt();
                    if (root.has("roomCode")) cfg.roomCode = root.get("roomCode").getAsString();
                    if (root.has("relayUrl")) cfg.relayUrl = root.get("relayUrl").getAsString();
                    if (root.has("minSendIntervalMs")) {
                        cfg.minSendIntervalMs = Math.max(100, Math.min(60000, root.get("minSendIntervalMs").getAsInt()));
                    }
                    if (root.has("showHp")) cfg.showHp = root.get("showHp").getAsBoolean();
                    if (root.has("hpBeforeCoords")) cfg.hpBeforeCoords = root.get("hpBeforeCoords").getAsBoolean();
                    if (root.has("netherBeforeOverworld")) {
                        cfg.netherBeforeOverworld = root.get("netherBeforeOverworld").getAsBoolean();
                    }
                    if (root.has("hpMode")) cfg.hpMode = root.get("hpMode").getAsString();
                    if (root.has("hpX")) cfg.hpX = root.get("hpX").getAsInt();
                    if (root.has("hpY")) cfg.hpY = root.get("hpY").getAsInt();
                }
            } else {
                Files.createDirectories(dir);
                cfg.save();
            }
        } catch (Exception ignored) {
        }
        return cfg;
    }

    public void save() {
        try {
            JsonObject root = new JsonObject();
            JsonArray arr = new JsonArray();
            for (String f : friends) arr.add(f);
            root.add("friends", arr);
            root.addProperty("showHud", showHud);
            root.addProperty("showWorldMarkers", showWorldMarkers);
            root.addProperty("showSecondDim", showSecondDim);
            root.addProperty("layout", layout);
            root.addProperty("hudScale", hudScale);
            root.addProperty("markerScale", markerScale);
            root.addProperty("directHostMode", directHostMode);
            root.addProperty("directPort", directPort);
            root.addProperty("directAddress", directAddress);
            root.addProperty("hudX", hudX);
            root.addProperty("hudY", hudY);
            root.addProperty("roomCode", roomCode);
            root.addProperty("relayUrl", relayUrl);
            root.addProperty("minSendIntervalMs", minSendIntervalMs);
            root.addProperty("showHp", showHp);
            root.addProperty("hpBeforeCoords", hpBeforeCoords);
            root.addProperty("netherBeforeOverworld", netherBeforeOverworld);
            root.addProperty("hpMode", hpMode);
            root.addProperty("hpX", hpX);
            root.addProperty("hpY", hpY);
            Files.createDirectories(file.getParent());
            Files.writeString(file, GSON.toJson(root));
        } catch (IOException ignored) {
        }
    }

    public boolean addFriend(String name) {
        String n = name.trim();
        if (n.isEmpty() || friends.contains(n)) return false;
        friends.add(n);
        save();
        return true;
    }

    public void removeFriend(String name) {
        if (friends.remove(name)) save();
    }

    public boolean isFriend(String name) {
        return friends.contains(name);
    }
}
