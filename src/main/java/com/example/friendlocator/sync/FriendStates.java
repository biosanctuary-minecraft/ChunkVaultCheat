package com.example.friendlocator.sync;

import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;

/**
 * Состояния друзей и интерполяция их позиций без экстраполяции (предугадывания).
 * Отображаемая позиция никогда не выходит за пределы реально полученных координат.
 */
public class FriendStates {

    /** Буферная задержка рендера для прямого TCP-соединения (140 мс при отправке ~60 мс). */
    private static final long DIRECT_RENDER_DELAY_NANOS = 140_000_000L;
    /** Если пауза между соседними direct-пакетами больше 300 мс (выход из простоя), сжимаем окно интерполяции. */
    private static final long DIRECT_IDLE_THRESHOLD_NANOS = 300_000_000L;
    /** Максимальная длительность шага при выходе из простоя в direct-режиме (140 мс). */
    private static final long DIRECT_MAX_IDLE_SPAN_NANOS = 140_000_000L;
    /** Максимум хранимых снапшотов в очереди direct-режима. */
    private static final int DIRECT_MAX_SNAPSHOTS = 16;

    /** Ограничения длительности плавного перехода в relay-режиме (200 мс .. 1500 мс). */
    private static final long RELAY_MIN_DUR_NANOS = 200_000_000L;
    private static final long RELAY_MAX_DUR_NANOS = 1_500_000_000L;

    /** Скачок больше 56 блоков за один пакет считается телепортом — мгновенный перенос без перелёта. */
    private static final double TELEPORT_DIST_SQR = 56.0 * 56.0;

    private static final int[] PALETTE = {
            0xE5484D, 0xF5A524, 0xF5D90A, 0x9BE564, 0x46A758,
            0x00B4D8, 0x5BC0BE, 0x9B5DE5, 0xF15BB5, 0xFF8A5B
    };

    private final Map<String, FriendState> map = new HashMap<>();

    private record Snapshot(Vec3 pos, long recvNanos) {}

    public static class FriendState {
        public Vec3 target;
        public String dim = "";
        /** Время последнего обновления (System.currentTimeMillis), 0 — данных ещё не было. */
        public long lastUpdate;
        private long lastUpdateNanos;
        /** Пришёл ли последний пакет по прямому соединению (иначе — через relay/ntfy). */
        private boolean direct;

        /** Кольцевой буфер снапшотов для прямого соединения (от старых к новым). */
        private final ArrayDeque<Snapshot> snapshots = new ArrayDeque<>(DIRECT_MAX_SNAPSHOTS + 1);

        /** Параметры плавного перехода для relay-режима (строго к реальной точке). */
        private Vec3 relayFromPos;
        private Vec3 relayToPos;
        private long relayStartNanos;
        private long relayDurationNanos;

        /** HP друга (0..maxHp обычно); -1 — неизвестно (например, старая версия мода у друга). */
        public float hp = -1f;
        /** Максимум HP друга (обычно 20, но меняется от Health Boost/Absorption и т.п.). */
        public float maxHp = 20f;

        /** Есть ли хотя бы одна полученная позиция друга. */
        public boolean hasData() {
            return lastUpdate > 0 && target != null;
        }

        /** Сколько миллисекунд прошло с последнего пакета. */
        public long ageMs(long nowMs) {
            return lastUpdate == 0 ? Long.MAX_VALUE : Math.max(0L, nowMs - lastUpdate);
        }

        /** Последняя реально полученная позиция (для копирования координат и точных проверок). */
        public Vec3 getLatestPos() {
            return target != null ? target : Vec3.ZERO;
        }

        /**
         * Чистая (без побочных эффектов) интерполяция позиции строго по времени nowNanos (System.nanoTime()).
         * Не мутирует состояние, поэтому безопасно вызывается любое число раз за кадр.
         */
        public Vec3 getInterpolatedPos(long nowNanos) {
            if (target == null) return Vec3.ZERO;

            if (direct) {
                return sampleDirect(nowNanos);
            }
            return sampleRelay(nowNanos);
        }

        private Vec3 sampleDirect(long nowNanos) {
            int size = snapshots.size();
            if (size == 0) return target;
            Snapshot oldest = snapshots.peekFirst();
            if (size == 1) return oldest.pos();

            Snapshot newest = snapshots.peekLast();
            long renderTime = nowNanos - DIRECT_RENDER_DELAY_NANOS;

            if (renderTime <= oldest.recvNanos()) {
                return oldest.pos();
            }
            if (renderTime >= newest.recvNanos()) {
                // Новых пакетов пока нет — фиксируемся на последней реальной точке без экстраполяции
                return newest.pos();
            }

            Iterator<Snapshot> it = snapshots.iterator();
            Snapshot s0 = it.next();
            while (it.hasNext()) {
                Snapshot s1 = it.next();
                if (renderTime <= s1.recvNanos()) {
                    long span = s1.recvNanos() - s0.recvNanos();
                    if (span <= 0L) return s1.pos();

                    // При выходе из простоя (> 300 мс) сжимаем окно, чтобы шаг не растягивался на секунду
                    long effectiveStart = span > DIRECT_IDLE_THRESHOLD_NANOS
                            ? Math.max(s0.recvNanos(), s1.recvNanos() - DIRECT_MAX_IDLE_SPAN_NANOS)
                            : s0.recvNanos();
                    if (renderTime <= effectiveStart) {
                        return s0.pos();
                    }
                    long effectiveSpan = s1.recvNanos() - effectiveStart;
                    if (effectiveSpan <= 0L) return s1.pos();

                    double t = (double) (renderTime - effectiveStart) / (double) effectiveSpan;
                    if (t < 0.0) t = 0.0;
                    else if (t > 1.0) t = 1.0;
                    return s0.pos().lerp(s1.pos(), t);
                }
                s0 = s1;
            }
            return newest.pos();
        }

        private Vec3 sampleRelay(long nowNanos) {
            if (relayToPos == null) return target;
            if (relayFromPos == null || relayDurationNanos <= 0L) return relayToPos;
            if (nowNanos <= relayStartNanos) return relayFromPos;
            long elapsed = nowNanos - relayStartNanos;
            if (elapsed >= relayDurationNanos) {
                return relayToPos;
            }
            double rawT = (double) elapsed / (double) relayDurationNanos;
            if (rawT < 0.0) rawT = 0.0;
            else if (rawT > 1.0) rawT = 1.0;
            // Мягкий ease-out без перелёта (монотонно в [0, 1])
            double t = rawT * (1.2 - 0.2 * rawT);
            return relayFromPos.lerp(relayToPos, t);
        }
    }

    public FriendState get(String name) {
        return map.computeIfAbsent(name, n -> new FriendState());
    }

    public void update(String name, Vec3 pos, String dim) {
        update(name, pos, dim, -1f, 20f, false);
    }

    public void update(String name, Vec3 pos, String dim, float hp, float maxHp, boolean direct) {
        FriendState s = get(name);
        long nowMs = System.currentTimeMillis();
        long nowNanos = System.nanoTime();

        boolean hadData = s.hasData();
        boolean dimChanged = !s.dim.equals(dim);
        boolean transportChanged = hadData && (s.direct != direct);
        boolean teleported = hadData && !dimChanged && s.target.distanceToSqr(pos) > TELEPORT_DIST_SQR;
        boolean reset = !hadData || dimChanged || transportChanged || teleported;

        if (reset) {
            s.snapshots.clear();
            if (direct) {
                s.snapshots.addLast(new Snapshot(pos, nowNanos));
            }
            s.relayFromPos = pos;
            s.relayToPos = pos;
            s.relayStartNanos = nowNanos;
            s.relayDurationNanos = 0L;
        } else if (direct) {
            long snapNanos = nowNanos;
            Snapshot last = s.snapshots.peekLast();
            if (last != null && snapNanos <= last.recvNanos()) {
                snapNanos = last.recvNanos() + 1L;
            }
            s.snapshots.addLast(new Snapshot(pos, snapNanos));
            while (s.snapshots.size() > DIRECT_MAX_SNAPSHOTS) {
                s.snapshots.removeFirst();
            }
        } else {
            // Relay: плавно переходим от текущей визуальной позиции строго к новой полученной точке
            Vec3 currentVis = s.getInterpolatedPos(nowNanos);
            long dtNanos = nowNanos - s.lastUpdateNanos;
            long dur = Math.max(RELAY_MIN_DUR_NANOS, Math.min(RELAY_MAX_DUR_NANOS, dtNanos));
            s.relayFromPos = currentVis;
            s.relayToPos = pos;
            s.relayStartNanos = nowNanos;
            s.relayDurationNanos = dur;
        }

        s.target = pos;
        s.dim = dim;
        s.hp = hp;
        s.maxHp = maxHp > 0 ? maxHp : 20f;
        s.direct = direct;
        s.lastUpdate = nowMs;
        s.lastUpdateNanos = nowNanos;
    }

    public void remove(String name) {
        map.remove(name);
    }

    public void clear() {
        map.clear();
    }

    public static int colorFor(String name) {
        return PALETTE[Math.floorMod(name.toLowerCase(Locale.ROOT).hashCode(), PALETTE.length)];
    }
}
