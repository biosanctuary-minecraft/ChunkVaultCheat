package com.example.friendlocator.net;

import com.example.friendlocator.FriendLocatorClient;
import com.example.friendlocator.config.FriendConfig;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * Передача координат вне игрового чата: через pub/sub-сервис (по умолчанию ntfy.sh).
 * Все, кто ввёл одинаковый код комнаты, видят друг друга. Данные шифруются AES-GCM
 * ключом, выведенным из кода комнаты, — сам сервис читает только шифротекст.
 */
public final class Relay {

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10)).build();
    private static final SecureRandom RNG = new SecureRandom();

    private static volatile int generation = 0;
    private static volatile Stream<String> stream;
    private static volatile String status = "не подключено";

    private static volatile String base = "";
    private static volatile String topic = "";
    private static volatile byte[] key;

    // --- состояние отправки через relay ---
    private static long lastSent = 0;
    private static Vec3 sentPos = Vec3.ZERO;
    private static String sentDim = "";
    private static float sentHp = -1f;
    private static float sentMaxHp = 20f;

    /** Отслеживание остановки игрока для досылки финальной точки в relay-режиме. */
    private static Vec3 stillAnchorPos = null;
    private static long stillSinceMs = 0;

    // --- состояние отправки через прямой TCP-канал ---
    private static final long DIRECT_MOVE_INTERVAL_MS = 60;
    private static final long DIRECT_IDLE_INTERVAL_MS = 1000;
    private static long lastDirect = 0;
    private static Vec3 lastDirectPos = null;
    private static String lastDirectDim = "";
    private static float lastDirectHp = -1f;
    private static float lastDirectMaxHp = 20f;

    // --- защита от лимита 429 (у публичного ntfy.sh: запас 60 запросов, +1 каждые 5 с) ---
    /** Отправка, если реальное смещение от последней отправленной точки превысило порог (блоков). */
    private static final double ERROR_BLOCKS = 2.0;
    /** Длительность покоя (смещение < 0.05 блока), после которой досылаем точную финальную точку. */
    private static final long STOP_SETTLE_MS = 280;
    /** Минимальное расхождение с последней отправленной точкой для досылки остановки (блоков). */
    private static final double STOP_SETTLE_DIST = 0.15;
    /** Порог микродвижения, в пределах которого игрок считается стоящим на месте (блоков). */
    private static final double STILL_EPS_SQR = 0.05 * 0.05;
    /** Раз в столько мс шлём «я тут», даже если стоим на месте. */
    private static final long HEARTBEAT_MS = 8000;
    /** Запас токенов, который не тратим на обычные обновления — остаётся для «я тут». */
    private static final double EVENT_RESERVE = 6.0;
    private static final double BUCKET_MAX = 60.0;
    private static final double REFILL_MS = 5000.0;

    private static double tokens = 30.0;
    private static long tokenAt = 0;
    private static boolean limited = true;
    private static volatile long blockedUntil = 0;

    /** Последняя метка времени от каждого игрока — отсекает повторы. */
    private static final Map<String, Long> lastSeen = new ConcurrentHashMap<>();
    /** Друзья, удалённые вручную в этой сессии, — не добавлять обратно. */
    private static final Set<String> forgotten = ConcurrentHashMap.newKeySet();

    private Relay() {}

    /** Что мод сделал с последним полученным пакетом (для диагностики в меню). */
    private static volatile String rxNote = "пока ничего не получено";

    public static String rxNote() {
        return rxNote;
    }

    /** Статус только relay-канала (без приписки прямого соединения). */
    public static String relayStatus() {
        return System.currentTimeMillis() < blockedUntil ? status + " (лимит, пауза)" : status;
    }

    public static String status() {
        String s = relayStatus();
        if (Direct.enabled()) s += " | прямое: " + Direct.status();
        return s;
    }

    // ------------------------------------------------------------------ учёт лимита

    private static synchronized void refill(long now) {
        if (tokenAt == 0) tokenAt = now;
        tokens = Math.min(BUCKET_MAX, tokens + (now - tokenAt) / REFILL_MS);
        tokenAt = now;
    }

    /** Берёт токен, если после этого останется не меньше reserve. */
    private static synchronized boolean takeToken(long now, double reserve) {
        if (!limited) return true;
        refill(now);
        if (tokens - 1.0 < reserve) return false;
        tokens -= 1.0;
        return true;
    }

    /** Подключение к потоку приёма — тоже запрос. */
    private static synchronized void spendOne(long now) {
        if (!limited) return;
        refill(now);
        tokens = Math.max(0.0, tokens - 1.0);
    }

    /** Сервер ответил 429 — считаем запас пустым. */
    private static synchronized void penalize(long now) {
        tokens = 0.0;
        tokenAt = now;
    }

    public static void forget(String name) {
        forgotten.add(name.toLowerCase(Locale.ROOT));
    }

    private static void resetSendState() {
        lastSent = 0;
        sentPos = Vec3.ZERO;
        sentDim = "";
        sentHp = -1f;
        sentMaxHp = 20f;
        stillAnchorPos = null;
        stillSinceMs = 0;

        lastDirect = 0;
        lastDirectPos = null;
        lastDirectDim = "";
        lastDirectHp = -1f;
        lastDirectMaxHp = 20f;
    }

    /** (Пере)запуск по текущему конфигу. */
    public static synchronized void restart() {
        stop();
        forgotten.clear();
        FriendConfig cfg = FriendLocatorClient.config;
        String room = cfg.roomCode == null ? "" : cfg.roomCode.trim();
        if (room.isEmpty()) {
            status = "не подключено";
            return;
        }
        String url = cfg.relayUrl == null ? "https://ntfy.sh" : cfg.relayUrl.trim();
        while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        base = url;
        topic = "mtsync-" + hex(sha256("mtsync-topic:" + room)).substring(0, 32);
        key = sha256("mtsync-key:" + room);
        resetSendState();
        limited = base.contains("ntfy.sh");   // на своём сервере лимиты обычно свои
        synchronized (Relay.class) {
            tokens = 30.0;
            tokenAt = 0;
        }
        blockedUntil = 0;
        status = "подключение...";

        final int gen = ++generation;
        final String b = base, t = topic;
        final byte[] k = key;
        Thread th = new Thread(() -> listenLoop(gen, b, t, k), "friendlocator-relay");
        th.setDaemon(true);
        th.start();
        Direct.restart(gen, k);
    }

    public static synchronized void stop() {
        Direct.stop();
        generation++;
        Stream<String> s = stream;
        stream = null;
        if (s != null) {
            try { s.close(); } catch (Exception ignored) { }
        }
        lastSeen.clear();
        resetSendState();
        key = null;
        status = "не подключено";
    }

    // ------------------------------------------------------------------ приём

    private static void listenLoop(int gen, String baseUrl, String topicName, byte[] k) {
        int failures = 0;
        while (gen == generation) {
            try {
                spendOne(System.currentTimeMillis());
                HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/" + topicName + "/json"))
                        .GET().build();
                HttpResponse<Stream<String>> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofLines());
                if (resp.statusCode() != 200) {
                    if (resp.statusCode() == 429) penalize(System.currentTimeMillis());
                    resp.body().close();
                    throw new IllegalStateException("HTTP " + resp.statusCode());
                }
                Stream<String> body = resp.body();
                if (gen != generation) {
                    body.close();
                    return;
                }
                stream = body;
                status = "подключено";
                failures = 0;
                body.forEach(line -> onLine(gen, line, k));
            } catch (Exception e) {
                if (gen != generation) return;
                status = "нет связи, повтор...";
            }
            if (gen != generation) return;
            failures++;
            try {
                Thread.sleep(Math.min(30000L, 2000L * failures));
            } catch (InterruptedException ie) {
                return;
            }
        }
    }

    private static void onLine(int gen, String line, byte[] k) {
        if (gen != generation) return;
        try {
            JsonObject o = JsonParser.parseString(line).getAsJsonObject();
            if (!"message".equals(opt(o, "event"))) return;
            handleEncrypted(gen, opt(o, "message"), k, false);
        } catch (Exception ignored) {
        }
    }

    /**
     * Расшифровывает пакет позиции (из ntfy или прямого соединения) и применяет его.
     * viaDirect — пришёл ли пакет по прямому соединению (для выбора интерполяции).
     * false — пакет не расшифровался (чужой код / мусор).
     */
    static boolean handleEncrypted(int gen, String b64, byte[] k, boolean viaDirect) {
        String plain = decrypt(b64, k);
        if (plain == null) return false;
        try {
            JsonObject p = JsonParser.parseString(plain).getAsJsonObject();

            final String name = opt(p, "n");
            final String dim = opt(p, "d");
            final String server = opt(p, "s");
            final double x = p.get("x").getAsDouble();
            final double y = p.get("y").getAsDouble();
            final double z = p.get("z").getAsDouble();
            final long ts = p.has("t") ? p.get("t").getAsLong() : 0L;
            // -1 — старая версия друга ещё не шлёт HP
            final float hp = p.has("hp") && !p.get("hp").isJsonNull() ? p.get("hp").getAsFloat() : -1f;
            final float maxHp = p.has("mhp") && !p.get("mhp").isJsonNull() ? p.get("mhp").getAsFloat() : 20f;

            // все изменения состояния — в главном потоке клиента
            Minecraft.getInstance().execute(() -> apply(gen, name, x, y, z, hp, maxHp, dim, server, ts, viaDirect));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static void apply(int gen, String name, double x, double y, double z, float hp, float maxHp,
                              String dim, String server, long ts, boolean viaDirect) {
        if (gen != generation) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return;
        if (!name.matches("[A-Za-z0-9_]{1,16}")) {
            rxNote = "отклонён пакет: странный ник";
            return;
        }
        // своё же эхо игнорируем
        if (name.equalsIgnoreCase(mc.player.getGameProfile().name())) return;
        // тот же сервер: либо адреса совпали, либо друг есть в списке игроков (Tab) — адреса могут
        // быть записаны по-разному у двух игроков
        String mine = currentServer(mc);
        if (!server.equalsIgnoreCase(mine) && !PositionSync.isOnline(mc, name)) {
            rxNote = "отклонён пакет " + name + ": его нет в списке игроков, адрес сервера " + server + " ≠ " + mine;
            return;
        }

        String lower = name.toLowerCase(Locale.ROOT);
        if (forgotten.contains(lower)) return;
        Long prev = lastSeen.get(lower);
        if (prev != null && ts <= prev) return;
        lastSeen.put(lower, ts);

        FriendLocatorClient.config.addFriend(name);
        FriendLocatorClient.states.update(name, new Vec3(x, y, z), dim, hp, maxHp, viaDirect);
        rxNote = "получено от " + name + (viaDirect ? " (прямое)" : " (relay)");
    }

    // ------------------------------------------------------------------ отправка

    /** Вызывать каждый клиентский тик. */
    public static void tick(Minecraft mc) {
        byte[] k = key;
        if (k == null || mc.player == null || mc.getConnection() == null) return;
        long now = System.currentTimeMillis();
        Vec3 pos = mc.player.position();
        String dim = mc.player.level().dimension().identifier().toString();
        float hp = mc.player.getHealth();
        float maxHp = mc.player.getMaxHealth();

        // есть прямое соединение — шлём по нему часто и не трогаем ntfy
        if (Direct.isUp()) {
            tickDirect(mc, k, now, pos, dim, hp, maxHp);
            return;
        }

        if (now < blockedUntil) return; // сервер сказал «слишком часто» — ждём

        // отслеживаем, стоит ли игрок на месте для досылки финальной точки остановки
        if (stillAnchorPos == null || stillAnchorPos.distanceToSqr(pos) >= STILL_EPS_SQR) {
            stillAnchorPos = pos;
            stillSinceMs = now;
        }

        boolean first = lastSent == 0;
        boolean dimChanged = !dim.equals(sentDim);
        boolean hpChanged = !first && (Math.abs(hp - sentHp) >= 0.05f || Math.abs(maxHp - sentMaxHp) >= 0.05f);
        long since = now - lastSent;
        long minInterval = FriendLocatorClient.config.minSendIntervalMs;

        // реальное смещение от последней отправленной точки (без предугадывания скорости)
        double movedDist = (first || dimChanged) ? 0.0 : sentPos.distanceTo(pos);

        // досылка финальной точки остановки: постояли ~280 мс и текущая точка отличается от отправленной > 0.15 блока
        boolean settledStop = !first && !dimChanged
                && (now - stillSinceMs >= STOP_SETTLE_MS)
                && movedDist > STOP_SETTLE_DIST
                && since >= minInterval;

        boolean event = first || dimChanged || hpChanged
                || (movedDist > ERROR_BLOCKS && since >= minInterval)
                || settledStop;
        boolean heartbeat = since >= HEARTBEAT_MS;
        if (!event && !heartbeat) return;

        boolean ok = event && takeToken(now, EVENT_RESERVE);
        if (!ok && heartbeat) ok = takeToken(now, 0.0);
        if (!ok) return;

        lastSent = now;
        sentPos = pos;
        sentDim = dim;
        sentHp = hp;
        sentMaxHp = maxHp;

        try {
            String body = encrypt(buildPayload(mc, pos, dim, hp, maxHp, now), k);
            HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/" + topic))
                    .header("Cache", "no")     // не хранить сообщения на сервере
                    .header("Firebase", "no")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HTTP.sendAsync(req, HttpResponse.BodyHandlers.discarding())
                    .thenAccept(resp -> {
                        if (resp.statusCode() == 429) {
                            long wait = 10;
                            try {
                                wait = Long.parseLong(resp.headers().firstValue("Retry-After").orElse("10").trim());
                            } catch (NumberFormatException ignored) {
                            }
                            long t = System.currentTimeMillis();
                            blockedUntil = t + Math.max(2, Math.min(60, wait)) * 1000L;
                            penalize(t);
                        }
                    })
                    .exceptionally(e -> null);
        } catch (Exception ignored) {
        }
    }

    /** Прямой канал: ~16 Гц (60 мс) при движении, раз в секунду на месте, мгновенно при смене измерения/HP. */
    private static void tickDirect(Minecraft mc, byte[] k, long now, Vec3 pos, String dim, float hp, float maxHp) {
        boolean first = lastDirect == 0 || lastDirectPos == null;
        boolean dimChanged = !dim.equals(lastDirectDim);
        boolean hpChanged = !first && (Math.abs(hp - lastDirectHp) >= 0.05f || Math.abs(maxHp - lastDirectMaxHp) >= 0.05f);
        boolean moved = lastDirectPos == null || lastDirectPos.distanceToSqr(pos) > 0.0004;

        if (!first && !dimChanged && !hpChanged) {
            long interval = moved ? DIRECT_MOVE_INTERVAL_MS : DIRECT_IDLE_INTERVAL_MS;
            if (now - lastDirect < interval) return;
        }

        lastDirect = now;
        lastDirectPos = pos;
        lastDirectDim = dim;
        lastDirectHp = hp;
        lastDirectMaxHp = maxHp;
        try {
            String body = encrypt(buildPayload(mc, pos, dim, hp, maxHp, now), k);
            Direct.broadcast(body.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    private static String buildPayload(Minecraft mc, Vec3 pos, String dim, float hp, float maxHp, long now) {
        JsonObject o = new JsonObject();
        o.addProperty("n", mc.player.getGameProfile().name());
        o.addProperty("x", Math.round(pos.x * 100.0) / 100.0);
        o.addProperty("y", Math.round(pos.y * 100.0) / 100.0);
        o.addProperty("z", Math.round(pos.z * 100.0) / 100.0);
        // обратная совместимость формата со старыми версиями мода (экстраполяция отключена)
        o.addProperty("vx", 0.0);
        o.addProperty("vy", 0.0);
        o.addProperty("vz", 0.0);
        o.addProperty("hp", Math.round(hp * 10.0) / 10.0);
        o.addProperty("mhp", Math.round(maxHp * 10.0) / 10.0);
        o.addProperty("d", dim);
        o.addProperty("s", currentServer(mc));
        o.addProperty("t", now);
        return o.toString();
    }

    private static String currentServer(Minecraft mc) {
        return mc.getCurrentServer() != null ? mc.getCurrentServer().ip : "local";
    }

    // ------------------------------------------------------------------ крипто

    private static String encrypt(String plain, byte[] k) throws Exception {
        byte[] iv = new byte[12];
        RNG.nextBytes(iv);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(k, "AES"), new GCMParameterSpec(128, iv));
        byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
        byte[] out = new byte[iv.length + ct.length];
        System.arraycopy(iv, 0, out, 0, iv.length);
        System.arraycopy(ct, 0, out, iv.length, ct.length);
        return Base64.getEncoder().encodeToString(out);
    }

    private static String decrypt(String b64, byte[] k) {
        try {
            byte[] in = Base64.getDecoder().decode(b64.trim());
            if (in.length < 13) return null;
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(k, "AES"), new GCMParameterSpec(128, in, 0, 12));
            return new String(c.doFinal(in, 12, in.length - 12), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null; // чужое или битое сообщение
        }
    }

    private static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    private static String opt(JsonObject o, String k) {
        return o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsString() : "";
    }
}
