package com.chunkvault.state;

import com.chunkvault.save.WorldSaveManager;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;

import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

public final class RecordingState {

    private static final RecordingState INSTANCE = new RecordingState();

    private final AtomicBoolean active = new AtomicBoolean(false);
    private volatile WorldSaveManager saveManager;
    private volatile WorldSaveManager finishingManager;
    private volatile String sessionName;

    private RecordingState() {}

    public static RecordingState get() {
        return INSTANCE;
    }

    public boolean isActive() {
        return active.get();
    }

    public String sessionName() {
        return sessionName;
    }

    public WorldSaveManager saveManager() {
        return saveManager;
    }

    public void awaitFinished() {
        WorldSaveManager m = finishingManager;
        if (m != null) {
            m.awaitTermination();
        }
    }

    public synchronized boolean start(Path gameDir, String name) {
        if (active.get()) {
            return false;
        }
        WorldSaveManager prevFinishing = finishingManager;
        Path target = gameDir.resolve("chunkvault").resolve(sanitize(name));
        WorldSaveManager next = new WorldSaveManager(target, gameDir, name);
        if (prevFinishing != null) {
            // Wait for the previous session to close region files on the background I/O thread,
            // never blocking the main client render/tick thread.
            next.waitForPreviousOnIoThread(prevFinishing);
        }
        next.init();
        this.saveManager = next;
        this.sessionName = name;
        active.set(true);
        return true;
    }

    public synchronized Path stop(BlockPos spawnPos, UUID uuid, CompoundTag playerTag) {
        if (!active.get()) {
            awaitFinished();
            return null;
        }
        active.set(false);
        WorldSaveManager mgr = saveManager;
        Path dir = mgr.rootDir();
        saveManager = null;
        sessionName = null;
        finishingManager = mgr;
        try {
            mgr.closeAndFinish(spawnPos, uuid, playerTag);
        } finally {
            if (finishingManager == mgr) {
                finishingManager = null;
            }
        }
        return dir;
    }

    public synchronized Path stopAsync(BlockPos spawnPos, UUID uuid, CompoundTag playerTag, Runnable onDone) {
        if (!active.get()) {
            return null;
        }
        active.set(false);
        WorldSaveManager mgr = saveManager;
        Path dir = mgr.rootDir();
        saveManager = null;
        sessionName = null;
        finishingManager = mgr;
        mgr.closeAndFinishAsync(spawnPos, uuid, playerTag, () -> {
            try {
                if (onDone != null) {
                    onDone.run();
                }
            } finally {
                if (finishingManager == mgr) {
                    finishingManager = null;
                }
            }
        });
        return dir;
    }

    public static String sanitize(String name) {
        String cleaned = name.trim().replaceAll("[^\\p{L}\\p{N}_\\-]", "_");
        return cleaned.isBlank() ? "world" : cleaned;
    }
}
