package com.example.friendlocator.net;

import com.example.friendlocator.FriendLocatorClient;
import com.example.friendlocator.config.FriendConfig;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Прямое TCP-соединение между игроками, без посредников и лимитов.
 * Один игрок — «хост» (у него открыт порт, он слушает), остальные подключаются к нему.
 * Хост пересылает пакеты между подключёнными (звезда), так что работает и на 3+ человек.
 * Все пакеты зашифрованы ключом из кода комнаты; неверный код = соединение сразу закрывается.
 */
public final class Direct {

    private static final int MAX_FRAME = 4096;
    private static final int MAX_CLIENTS = 8;
    public static final int DEFAULT_PORT = 7777;

    /** Отправка в отдельном потоке — игра никогда не ждёт сеть. */
    private static final ExecutorService SENDER = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(64),
            r -> {
                Thread t = new Thread(r, "friendlocator-direct-send");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.DiscardOldestPolicy());

    private static volatile int generation = 0;
    private static volatile boolean hosting = false;
    private static volatile boolean clientMode = false;
    private static volatile boolean clientUp = false;
    private static volatile ServerSocket server;
    private static volatile Conn clientConn;
    private static volatile String status = "выкл";
    private static final List<Conn> conns = new CopyOnWriteArrayList<>();

    private Direct() {}

    public static boolean enabled() {
        return hosting || clientMode;
    }

    /** Есть ли живое прямое соединение, по которому можно слать. */
    public static boolean isUp() {
        if (hosting) return authedCount() > 0;
        return clientMode && clientUp;
    }

    private static int authedCount() {
        int n = 0;
        for (Conn c : conns) if (c.authed) n++;
        return n;
    }

    public static String status() {
        if (hosting && server != null && authedCount() > 0) {
            return "подключено: " + authedCount();
        }
        return status;
    }

    /** Разбор «host:port» или «host» (порт по умолчанию 7777). null — некорректно. */
    public static String[] parseAddress(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return null;
        String host = s;
        int port = DEFAULT_PORT;
        int i = s.lastIndexOf(':');
        if (i > 0) {
            host = s.substring(0, i).trim();
            try {
                port = Integer.parseInt(s.substring(i + 1).trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        if (host.isEmpty() || port < 1 || port > 65535) return null;
        return new String[]{host, Integer.toString(port)};
    }

    // ------------------------------------------------------------------ запуск / остановка

    static synchronized void restart(int relayGen, byte[] key) {
        stop();
        FriendConfig cfg = FriendLocatorClient.config;
        final int gen = ++generation;

        if (cfg.directHostMode) {
            hosting = true;
            status = "запуск...";
            final int port = cfg.directPort;
            start(() -> hostLoop(gen, relayGen, key, port), "friendlocator-direct-host");
            return;
        }
        String[] addr = parseAddress(cfg.directAddress);
        if (addr != null) {
            clientMode = true;
            status = "подключаюсь...";
            final String host = addr[0];
            final int port = Integer.parseInt(addr[1]);
            start(() -> clientLoop(gen, relayGen, key, host, port), "friendlocator-direct-client");
            return;
        }
        status = "выкл";
    }

    static synchronized void stop() {
        generation++;
        hosting = false;
        clientMode = false;
        clientUp = false;
        ServerSocket ss = server;
        server = null;
        if (ss != null) {
            try { ss.close(); } catch (IOException ignored) { }
        }
        Conn cc = clientConn;
        clientConn = null;
        if (cc != null) cc.close();
        for (Conn c : conns) c.close();
        conns.clear();
        status = "выкл";
    }

    private static void start(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
    }

    // ------------------------------------------------------------------ отправка

    /** Отправить зашифрованный пакет всем, с кем есть прямое соединение. */
    static void broadcast(byte[] payload) {
        SENDER.execute(() -> {
            if (hosting) {
                for (Conn c : conns) c.send(payload);
            } else {
                Conn c = clientConn;
                if (c != null) c.send(payload);
            }
        });
    }

    // ------------------------------------------------------------------ хост

    private static void hostLoop(int gen, int relayGen, byte[] key, int port) {
        ServerSocket ss;
        try {
            ss = new ServerSocket(port);
        } catch (IOException e) {
            if (gen == generation) status = "порт " + port + " занят или недоступен";
            return;
        }
        if (gen != generation) {
            try { ss.close(); } catch (IOException ignored) { }
            return;
        }
        server = ss;
        status = "жду подключений на порту " + port;

        while (gen == generation) {
            try {
                Socket s = ss.accept();
                if (gen != generation || conns.size() >= MAX_CLIENTS) {
                    s.close();
                    continue;
                }
                s.setTcpNoDelay(true);
                s.setSoTimeout(10_000); // 10 с на то, чтобы прислать правильный пакет
                Conn c = new Conn(s);
                conns.add(c);
                start(() -> readLoop(gen, relayGen, key, c, true), "friendlocator-direct-conn");
            } catch (IOException e) {
                if (gen != generation) return;
                status = "ошибка приёма подключений";
                return;
            }
        }
    }

    // ------------------------------------------------------------------ клиент

    private static void clientLoop(int gen, int relayGen, byte[] key, String host, int port) {
        while (gen == generation) {
            Socket s = new Socket();
            try {
                status = "подключаюсь к " + host + ":" + port + "...";
                s.connect(new InetSocketAddress(host, port), 5000);
                if (gen != generation) {
                    s.close();
                    return;
                }
                s.setTcpNoDelay(true);
                s.setSoTimeout(30_000);
                Conn c = new Conn(s);
                clientConn = c;
                clientUp = true;
                status = "подключено к " + host + ":" + port;
                readLoop(gen, relayGen, key, c, false); // работает, пока соединение живо
            } catch (Exception ignored) {
            } finally {
                clientUp = false;
                clientConn = null;
                try { s.close(); } catch (IOException ignored) { }
            }
            if (gen != generation) return;
            status = "нет связи с " + host + ":" + port + ", повтор...";
            try {
                Thread.sleep(3000);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    // ------------------------------------------------------------------ приём

    private static void readLoop(int gen, int relayGen, byte[] key, Conn c, boolean isHost) {
        try {
            DataInputStream in = new DataInputStream(new BufferedInputStream(c.socket.getInputStream()));
            boolean authed = false;
            while (gen == generation) {
                int len = in.readInt();
                if (len <= 0 || len > MAX_FRAME) break;
                byte[] buf = new byte[len];
                in.readFully(buf);
                String b64 = new String(buf, StandardCharsets.UTF_8);
                // не расшифровалось — чужой/неверный код или мусор: закрываем
                if (!Relay.handleEncrypted(relayGen, b64, key, true)) break;
                if (!authed) {
                    authed = true;
                    c.authed = true;
                    c.socket.setSoTimeout(30_000);
                }
                if (isHost) {
                    for (Conn other : conns) {
                        if (other != c) other.send(buf); // хост пересылает остальным
                    }
                }
            }
        } catch (Exception ignored) {
        } finally {
            c.close();
            conns.remove(c);
        }
    }

    // ------------------------------------------------------------------ соединение

    private static final class Conn {
        final Socket socket;
        volatile boolean authed = false; // прислал хотя бы один правильный (расшифровавшийся) пакет
        private final Object lock = new Object();

        Conn(Socket socket) {
            this.socket = socket;
        }

        void send(byte[] payload) {
            ByteBuffer bb = ByteBuffer.allocate(4 + payload.length);
            bb.putInt(payload.length).put(payload);
            synchronized (lock) {
                try {
                    socket.getOutputStream().write(bb.array());
                    socket.getOutputStream().flush();
                } catch (IOException e) {
                    close();
                }
            }
        }

        void close() {
            try { socket.close(); } catch (IOException ignored) { }
        }
    }
}
