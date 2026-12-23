package com.su2mc;

import com.google.gson.*;
import net.minecraft.server.MinecraftServer;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.Locale;

/** Segmented payload upload + cancel/remint — extracted from SyncBridge. */
final class PayloadSession {
    private final SyncBridge bridge;

    PayloadSession(SyncBridge bridge) {
        this.bridge = bridge;
    }

    static List<String> splitPayloadText(String text) {
        List<String> parts = new ArrayList<>();
        for (int i = 0; i < text.length(); i += SyncBridge.PAYLOAD_PART_CHARS)
            parts.add(text.substring(i, Math.min(text.length(), i + SyncBridge.PAYLOAD_PART_CHARS)));
        return parts;
    }

    void startPayloadUpload(String kind, String assembledJson, JsonObject commitMeta) {
        if (bridge.payloadOversized || bridge.payloadSendTerminal) {
            bridge.automaticConnect = false;
            bridge.status = bridge.payloadOversized
                    ? ("数据超过 " + (SyncBridge.MAX_PAYLOAD_BYTES / 1024 / 1024) + " MiB 上限，请点“清除”重置历史（不删方块）")
                    : "分段上传已终止，请点“重连”或“清除”后重试";
            return;
        }
        byte[] utf8 = assembledJson.getBytes(StandardCharsets.UTF_8);
        int bytes = utf8.length;
        if (bytes > SyncBridge.MAX_PAYLOAD_BYTES) {
            clearPayloadContext();
            bridge.payloadOversized = true;
            bridge.payloadSendTerminal = true;
            bridge.automaticConnect = false;
            if ("bind".equals(kind)) bridge.payloadTerminalOwnedCount = bridge.ownedCount;
            if ("undo".equals(kind)) {
                // Keep notice on disk for forensics but stop the send loop.
                bridge.payloadUndoNotice = null;
                if (bridge.undo.undoNotice != null) bridge.undo.quarantineUndoNotice("payload exceeds " + (SyncBridge.MAX_PAYLOAD_BYTES / 1024 / 1024) + " MiB");
            }
            bridge.status = "数据超过 " + (SyncBridge.MAX_PAYLOAD_BYTES / 1024 / 1024) + " MiB 上限，请点“清除”重置历史（不删方块）";
            return;
        }
        // D14-01: pin assembled body hash into commit metadata so cleared-staging replay cannot swap content.
        if (commitMeta != null) {
            commitMeta.addProperty("content_sha256", sha256Hex(utf8));
        }
        bridge.payloadOversized = false;
        bridge.payloadKind = kind;
        bridge.payloadRequestId = UUID.randomUUID().toString();
        bridge.payloadParts = splitPayloadText(assembledJson);
        bridge.payloadPartIndex = 0;
        bridge.payloadCommit = commitMeta;
        capturePayloadCancelIdentity();
        bridge.status = kind.equals("bind") ? "正在分段上传所有权…" : "正在分段提交撤销…";
        sendNextPayloadPart();
    }

    static String sha256Hex(byte[] data) {
        try {
            byte[] hash = java.security.MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    void terminatePayloadSend(String detail) {
        boolean wasUndo = "undo".equals(bridge.payloadKind) || bridge.payloadUndoNotice != null;
        if (bridge.payloadUndoNotice != null) {
            bridge.undo.undoNotice = bridge.payloadUndoNotice;
            bridge.payloadUndoNotice = null;
        }
        cancelActivePayload("terminate");
        bridge.payloadSendTerminal = true;
        if (wasUndo) {
            bridge.undo.undoReconcilePending = true;
            bridge.status = "分段上传被永久拒绝，已保留撤销记录: " + detail;
        } else {
            bridge.status = "分段上传被永久拒绝: " + detail;
        }
        bridge.reachable = true;
        bridge.nextPoll = 0;
    }

    void clearPayloadContext() {
        bridge.payloadParts = null;
        bridge.payloadCommit = null;
        bridge.payloadKind = null;
        bridge.payloadRequestId = null;
        bridge.payloadPartIndex = 0;
        bridge.payloadCancelIdentity = null;
        bridge.payloadCancelPhase = SyncBridge.PayloadCancelPhase.IDLE;
        bridge.payloadCancelAttempts = 0;
        bridge.payloadRecoveryCycles = 0;
        bridge.nextPayloadCancelAt = 0;
        bridge.payloadCancelTicket = 0;
    }

    void retryFailedPayloadCancelRecovery() {
        if (bridge.payloadParts == null || bridge.payloadCommit == null || bridge.payloadKind == null) {
            bridge.status = "分段取消失败，缺少上传上下文，无法恢复";
            return;
        }
        if (bridge.payloadCancelIdentity == null) capturePayloadCancelIdentity();
        if (bridge.payloadCancelIdentity == null) {
            bridge.status = "分段取消失败，缺少连接快照，无法恢复";
            return;
        }
        // ED-R06: user-authorized Connect grants a fresh auto remint budget.
        bridge.payloadRecoveryCycles = 0;
        bridge.payloadCancelAttempts = 0;
        bridge.payloadPartIndex = 0;
        bridge.status = "分段取消失败，正在手动恢复取消（已重新开放恢复预算）…";
        bridge.reachable = true;
        schedulePayloadCancelAttempt();
    }

    void capturePayloadCancelIdentity() {
        if (bridge.session == null || bridge.payloadRequestId == null || bridge.payloadKind == null
                || bridge.token == null || bridge.port < 1) {
            bridge.payloadCancelIdentity = null;
            return;
        }
        bridge.payloadCancelIdentity = new SyncBridge.PayloadCancelIdentity(
                bridge.session, bridge.payloadRequestId, bridge.payloadKind, bridge.token, bridge.port, bridge.generation);
    }

    void cancelActivePayload(String reason) {
        SyncBridge.PayloadCancelIdentity snap = captureCancelSnap();
        clearPayloadContext();
        if (snap == null) return;
        SyncBridge.PayloadCancelIdentity cancelSnap = snap;
        // S-1: world-exit may run after CLIENT_STOPPING shutdownNow(cancelIo).
        bridge.runBestEffortOnCancelIo(() -> postCancelHttp(reason, cancelSnap));
    }

    /**
     * L16-01: reconnect path awaits cancel so a reminted part(0) is less likely to race an in-flight
     * cancel and leave Core staging owned by an orphaned identity (PAYLOAD_UPLOAD_BUSY storm).
     */
    void cancelActivePayloadAwait(String reason, long timeoutMs) {
        SyncBridge.PayloadCancelIdentity snap = captureCancelSnap();
        clearPayloadContext();
        if (snap == null) return;
        long waitMs = Math.max(0L, Math.min(timeoutMs, 3000L));
        if (bridge.cancelIo.isShutdown()) {
            // Closing world: skip await; lease expiry cleans Core staging.
            return;
        }
        try {
            CompletableFuture<Void> future = CompletableFuture.runAsync(
                    () -> postCancelHttp(reason, snap), bridge.cancelIo);
            future.get(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // Executor already dead — same as world-exit.
        } catch (Exception e) {
            SU2MC.LOGGER.warn("SU2MC payload cancel await ({}) timed out or failed: {}",
                    reason, SyncBridge.concise(e));
        }
    }

    private SyncBridge.PayloadCancelIdentity captureCancelSnap() {
        SyncBridge.PayloadCancelIdentity snap = bridge.payloadCancelIdentity;
        if (snap == null && bridge.payloadRequestId != null && bridge.payloadKind != null
                && bridge.session != null && bridge.token != null && bridge.port >= 1) {
            snap = new SyncBridge.PayloadCancelIdentity(
                    bridge.session, bridge.payloadRequestId, bridge.payloadKind, bridge.token, bridge.port, bridge.generation);
        }
        return snap;
    }

    void postCancelHttp(String reason, SyncBridge.PayloadCancelIdentity snap) {
        try {
            sendCancelHttp(snap);
        } catch (Exception e) {
            SU2MC.LOGGER.warn("SU2MC payload cancel ({}) failed: {}", reason, SyncBridge.concise(e));
        }
    }

    void beginAsyncStagingCorruptCancel(String detail) {
        if (bridge.payloadParts == null || bridge.payloadCommit == null || bridge.payloadKind == null) {
            bridge.status = "分段暂存损坏，已停止: " + detail;
            bridge.reachable = true;
            clearPayloadContext();
            return;
        }
        if (bridge.payloadCancelIdentity == null) capturePayloadCancelIdentity();
        if (bridge.payloadCancelIdentity == null) {
            bridge.status = "分段暂存损坏，无法取消（缺少连接快照）: " + detail;
            bridge.reachable = true;
            bridge.payloadCancelPhase = SyncBridge.PayloadCancelPhase.CANCEL_FAILED;
            return;
        }
        bridge.payloadCancelAttempts = 0;
        bridge.payloadPartIndex = 0;
        bridge.status = "分段暂存损坏，正在异步取消后重传…";
        bridge.reachable = true;
        schedulePayloadCancelAttempt();
    }

    void schedulePayloadCancelAttempt() {
        SyncBridge.PayloadCancelIdentity snap = bridge.payloadCancelIdentity;
        if (snap == null) {
            bridge.payloadCancelPhase = SyncBridge.PayloadCancelPhase.CANCEL_FAILED;
            bridge.status = "分段暂存损坏，取消失败：缺少连接快照";
            return;
        }
        bridge.payloadCancelPhase = SyncBridge.PayloadCancelPhase.CANCEL_PENDING;
        bridge.payloadCancelAttempts++;
        long ticket = ++bridge.payloadCancelSerial;
        bridge.payloadCancelTicket = ticket;
        int cancelGeneration = bridge.generation;
        MinecraftServer executor = bridge.server;
        SyncBridge.PayloadCancelIdentity cancelSnap = snap;
        CompletableFuture.runAsync(() -> {
            Exception error = null;
            try {
                sendCancelHttp(cancelSnap);
            } catch (Exception e) {
                error = e;
            }
            Exception fail = error;
            if (executor == null) return;
            executor.execute(() -> onPayloadCancelHttpDone(ticket, cancelGeneration, cancelSnap, fail));
        }, bridge.cancelIo);
    }

    void onPayloadCancelHttpDone(
            long ticket, int cancelGeneration, SyncBridge.PayloadCancelIdentity snap, Exception error) {
        if (ticket != bridge.payloadCancelTicket || cancelGeneration != bridge.generation || bridge.server == null)
            return;
        if (bridge.payloadCancelPhase != SyncBridge.PayloadCancelPhase.CANCEL_PENDING
                && bridge.payloadCancelPhase != SyncBridge.PayloadCancelPhase.CANCEL_RETRY_WAIT)
            return;
        if (error == null || isCancelAlreadyGone(error)) {
            remintPayloadAfterCancelOk();
            return;
        }
        if (bridge.payloadCancelAttempts >= 3) {
            bridge.payloadCancelPhase = SyncBridge.PayloadCancelPhase.CANCEL_FAILED;
            bridge.status = "分段暂存损坏，取消失败已暂停（请重连或稍后重试）: " + SyncBridge.concise(error);
            bridge.reachable = true;
            bridge.nextPoll = 0;
            return;
        }
        bridge.payloadCancelPhase = SyncBridge.PayloadCancelPhase.CANCEL_RETRY_WAIT;
        bridge.nextPayloadCancelAt = System.currentTimeMillis() + 500L * bridge.payloadCancelAttempts;
        bridge.status = "分段暂存损坏，取消失败，稍后重试取消（不重传分段）: " + SyncBridge.concise(error);
        bridge.reachable = true;
    }

    static boolean isCancelAlreadyGone(Exception error) {
        String code = null;
        String detail;
        if (error instanceof SyncBridge.CoreHttpException http) {
            code = http.code();
            detail = "HTTP " + http.status() + ": " + http.errorMessage();
        } else {
            detail = SyncBridge.concise(error);
            code = SyncBridge.payloadErrorCode(detail);
        }
        String lower = detail.toLowerCase(Locale.ROOT);
        return "PAYLOAD_EXPIRED".equals(code)
                || (detail.startsWith("HTTP 409") && (lower.contains("no matching")
                || lower.contains("expired")
                || lower.contains("segment zero")));
    }

    void remintPayloadAfterCancelOk() {
        if (bridge.payloadParts == null || bridge.payloadCommit == null || bridge.payloadKind == null) {
            clearPayloadContext();
            return;
        }
        // ED-R05 / P2-01: cancel success must not infinitely remint the same logical upload.
        if (bridge.payloadRecoveryCycles >= SyncBridge.MAX_PAYLOAD_RECOVERY_CYCLES) {
            bridge.payloadCancelPhase = SyncBridge.PayloadCancelPhase.CANCEL_FAILED;
            bridge.status = "分段暂存损坏，恢复次数已用尽（请重连或稍后重试）";
            bridge.reachable = true;
            bridge.nextPoll = 0;
            return;
        }
        bridge.payloadRecoveryCycles++;
        bridge.payloadRequestId = UUID.randomUUID().toString();
        bridge.payloadPartIndex = 0;
        bridge.payloadCancelPhase = SyncBridge.PayloadCancelPhase.IDLE;
        bridge.payloadCancelAttempts = 0;
        bridge.nextPayloadCancelAt = 0;
        bridge.payloadCancelTicket = 0;
        capturePayloadCancelIdentity();
        bridge.status = "分段暂存损坏，已取消并重新上传…";
        bridge.reachable = true;
        bridge.nextPoll = System.currentTimeMillis() + 500;
    }

    void tickPayloadCancelRecovery() {
        if (bridge.payloadCancelPhase == SyncBridge.PayloadCancelPhase.CANCEL_RETRY_WAIT
                && System.currentTimeMillis() >= bridge.nextPayloadCancelAt) {
            schedulePayloadCancelAttempt();
        }
    }

    void sendCancelHttp(SyncBridge.PayloadCancelIdentity snap) throws Exception {
        Consumer<SyncBridge.PayloadCancelIdentity> observer = bridge.testOnCancelHttp;
        if (observer != null) {
            try {
                observer.accept(snap);
            } catch (RuntimeException ignored) {
                // Test observers must not break cancel HTTP.
            }
        }
        if (bridge.testCancelHttpDelayMs > 0L) {
            try {
                Thread.sleep(bridge.testCancelHttpDelayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("cancel delay interrupted", e);
            }
        }
        if (bridge.testCancelHttpForceFail)
            throw new IOException("HTTP 500: {\"error\":\"injected cancel failure\"}");
        JsonObject body = new JsonObject();
        body.addProperty("session_id", snap.session());
        body.addProperty("request_id", snap.requestId());
        body.addProperty("kind", snap.kind());
        bridge.sendHttp(URI.create("http://127.0.0.1:" + snap.port() + "/v1/payload/cancel"),
                snap.token(), body, 10, true);
    }

    void payloadSessionMismatch(String detail) {
        if (bridge.payloadUndoNotice != null) {
            bridge.undo.undoNotice = bridge.payloadUndoNotice;
            bridge.payloadUndoNotice = null;
        }
        cancelActivePayload("session-mismatch");
        bridge.connected = false;
        bridge.automaticConnect = true;
        bridge.nextConnect = 0;
        bridge.status = "服务会话已变化，正在自动重新连接并保留所有权…";
        bridge.reachable = true;
        bridge.nextPoll = 0;
        SU2MC.LOGGER.warn("SU2MC payload session mismatch: {}", detail);
    }

    void recoverPayloadSuperseded(String detail) {
        if (bridge.payloadUndoNotice != null) {
            bridge.undo.undoNotice = bridge.payloadUndoNotice;
            bridge.payloadUndoNotice = null;
        }
        cancelActivePayload("superseded");
        bridge.connected = false;
        bridge.automaticConnect = true;
        bridge.nextConnect = 0;
        bridge.status = "分段上传已被新绑定取代，正在重新连接并重建上传: " + detail;
        bridge.reachable = true;
        SU2MC.LOGGER.warn("SU2MC payload superseded: {}", detail);
    }

    void sendNextPayloadPart() {
        if (bridge.payloadParts == null) return;
        if (bridge.payloadPartIndex >= bridge.payloadParts.size()) {
            JsonObject commit = bridge.payloadCommit.deepCopy();
            commit.addProperty("session_id", bridge.session);
            commit.addProperty("request_id", bridge.payloadRequestId);
            commit.addProperty("parts", bridge.payloadParts.size());
            String path = "bind".equals(bridge.payloadKind) ? "/v1/bind/commit" : "/v1/undo/commit";
            bridge.request(path, commit, reply -> {
                if ("bind".equals(bridge.payloadKind)) bridge.onBindSuccess(reply);
                else bridge.undo.onSegmentedUndoSuccess(reply);
            });
            return;
        }
        JsonObject part = new JsonObject();
        part.addProperty("session_id", bridge.session);
        part.addProperty("request_id", bridge.payloadRequestId);
        part.addProperty("kind", bridge.payloadKind);
        part.addProperty("index", bridge.payloadPartIndex);
        part.addProperty("text", bridge.payloadParts.get(bridge.payloadPartIndex));
        // R9-03: undo parts must carry undo_id so Core can reject foreign staging under recovery.
        if ("undo".equals(bridge.payloadKind)) {
            String undoId = null;
            if (bridge.payloadUndoNotice != null && bridge.payloadUndoNotice.has("undo_id"))
                undoId = bridge.payloadUndoNotice.get("undo_id").getAsString();
            else if (bridge.undo.undoNotice != null && bridge.undo.undoNotice.has("undo_id"))
                undoId = bridge.undo.undoNotice.get("undo_id").getAsString();
            if (undoId != null && !undoId.isEmpty()) part.addProperty("undo_id", undoId);
        }
        int index = bridge.payloadPartIndex;
        bridge.request("/v1/payload/part", part, reply -> {
            if (bridge.payloadPartIndex == index) bridge.payloadPartIndex++;
            sendNextPayloadPart();
        });
    }
}
