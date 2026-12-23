package com.su2mc;

import com.google.gson.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Pure background heartbeat scheduler & backoff state machine (zero Minecraft runtime dependency).
 * Keeps Core's {@code minecraft_online} lease alive and backs off to silent 30s probes on demote
 * so Core restarts/stalls recover automatically without log spam.
 */
final class HeartbeatLoop {
    private static final Logger LOGGER = LoggerFactory.getLogger("su2mc");
    static final int FAIL_DEMOTE_THRESHOLD = 3;
    static final long DEMOTE_BACKOFF_MS = 30_000L;

    record Snapshot(boolean connected, boolean reachable, String session, String token, int port, int generation) {}

    interface Callbacks {
        Snapshot snapshot();
        void onImmediateDemote();
        void onSuccess(int generation, JsonObject reply);
        void onFailure(int generation, int consecutiveFailures);
    }

    private final CoreHttpClient http;
    private final LongSupplier clock;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "su2mc-heartbeat");
        t.setDaemon(true);
        return t;
    });

    volatile ScheduledFuture<?> task;
    private volatile int consecutiveFailures;
    volatile long nextProbeMs;

    HeartbeatLoop(CoreHttpClient http) {
        this(http, System::currentTimeMillis);
    }

    HeartbeatLoop(CoreHttpClient http, LongSupplier clock) {
        this.http = http;
        this.clock = clock;
    }

    void resetBackoff() {
        consecutiveFailures = 0;
        nextProbeMs = 0;
    }

    void start(Callbacks callbacks, Consumer<Throwable> errorLog) {
        stop();
        resetBackoff();
        // R16-04: never let one tick exception permanently cancel the fixed-rate schedule.
        task = scheduler.scheduleAtFixedRate(() -> {
            try {
                tick(callbacks);
            } catch (Throwable t) {
                if (errorLog != null) errorLog.accept(t);
            }
        }, 2, 5, TimeUnit.SECONDS);
    }

    void stop() {
        ScheduledFuture<?> current = task;
        task = null;
        if (current != null) current.cancel(false);
    }

    void shutdownNow() {
        stop();
        scheduler.shutdownNow();
    }

    void tick(Callbacks callbacks) {
        Snapshot snap = callbacks.snapshot();
        if (snap == null || !snap.connected()) return;
        long now = clock.getAsLong();
        long probeAt = nextProbeMs;
        if (probeAt > 0 && now < probeAt) return;
        if (snap.session() == null || snap.token() == null || snap.port() <= 0) return;
        try {
            JsonObject body = new JsonObject();
            body.addProperty("session_id", snap.session());
            JsonObject reply = http.sendHttp(
                    URI.create("http://127.0.0.1:" + snap.port() + "/v1/heartbeat"),
                    snap.token(), body, 25, true);
            boolean wasDemoted = consecutiveFailures >= FAIL_DEMOTE_THRESHOLD || !snap.reachable();
            consecutiveFailures = 0;
            nextProbeMs = 0;
            if (wasDemoted) {
                LOGGER.info("SU2MC background heartbeat recovered; core reachable again");
            }
            callbacks.onSuccess(snap.generation(), reply);
        } catch (Exception e) {
            int fails = ++consecutiveFailures;
            if (fails <= FAIL_DEMOTE_THRESHOLD) {
                LOGGER.warn("SU2MC background heartbeat failed ({}/{}): {}",
                        fails, FAIL_DEMOTE_THRESHOLD, conciseError(e));
            }
            if (fails >= FAIL_DEMOTE_THRESHOLD) {
                // Demote without cancelling the scheduler; back off to silent 30s probes so Core recovery self-heals.
                nextProbeMs = clock.getAsLong() + DEMOTE_BACKOFF_MS;
                callbacks.onImmediateDemote();
                if (fails == FAIL_DEMOTE_THRESHOLD) {
                    LOGGER.warn("SU2MC background heartbeat demoted; probing silently every {}s until Core recovers",
                            DEMOTE_BACKOFF_MS / 1000L);
                }
            }
            callbacks.onFailure(snap.generation(), fails);
        }
    }

    private static String conciseError(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null) root = root.getCause();
        String msg = root.getMessage();
        return (msg == null || msg.isBlank()) ? root.getClass().getSimpleName() : msg;
    }
}
