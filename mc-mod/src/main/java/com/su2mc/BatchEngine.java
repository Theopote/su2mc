package com.su2mc;

import com.google.gson.*;
import net.minecraft.block.Blocks;
import net.minecraft.block.BlockState;
import net.minecraft.registry.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.ChunkSectionPos;

import com.su2mc.persistence.ActivePersistenceTask;
import com.su2mc.persistence.PersistenceContext;
import com.su2mc.persistence.PersistenceResult;
import com.su2mc.persistence.PersistenceTask;
import com.su2mc.persistence.PersistenceWorker;
import com.su2mc.persistence.WalDisk;
import com.su2mc.persistence.WalGroupRange;
import com.su2mc.persistence.WalWriteOutcome;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;

/** Batch accept/apply/persist/ACK — extracted from {@link SyncBridge}. Fields remain on bridge. */
public final class BatchEngine {
    private final SyncBridge bridge;

    BatchEngine(SyncBridge bridge) {
        this.bridge = bridge;
    }

    /** COMMIT WAL stages (T04): append vs force are separate so force failure does not re-append. */
    enum CommitWalPhase { NOT_WRITTEN, APPENDED, DURABLE }

    /** Async Batch hot-path phases (2.3c.2 / wrap-up F01). */
    enum BatchPersistPhase {
        IDLE,
        /** G01: batch_begin append failed — retry BEGIN only, never mutate world. */
        BEGIN_PENDING,
        PREPARE_PENDING,
        WORLD_APPLY_READY,
        RESULT_PENDING,
        COMMIT_PENDING,
        METADATA_PENDING,
        ACK_READY,
        /** Append landed; force failed — block world mutate until force succeeds (F01). */
        FORCE_RETRY_PENDING,
        CHECKPOINT_PENDING
    }

    /** Which force-only path to retry while {@link BatchPersistPhase#FORCE_RETRY_PENDING}. */
    enum ForceRetryKind { NONE, GROUP, COMMIT }

    /** J02: rebuild ordered chunk index + WAITING/PREPARED counts from current bridge.batch. */
    void rebuildBatchChunkIndex() {
        bridge.batchChunkOrder.clear();
        bridge.waitingChunkOps.clear();
        bridge.preparedChunkOps.clear();
        bridge.windowSyncedFocus = null;
        if (bridge.batch == null || !bridge.batch.has("operations") || !bridge.batch.has("op_states")) return;
        JsonArray operations = bridge.batch.getAsJsonArray("operations");
        JsonArray states = bridge.batch.getAsJsonArray("op_states");
        Set<ChunkPos> seen = new LinkedHashSet<>();
        for (int i = 0; i < states.size(); i++) {
            String st = states.get(i).getAsString();
            ChunkPos c = ChunkImportScheduler.chunkOf(SyncBridge.pos(operations.get(i).getAsJsonObject().getAsJsonArray("pos")));
            if (seen.add(c)) bridge.batchChunkOrder.add(c);
            if (SyncBridge.OP_WAITING.equals(st)) bridge.waitingChunkOps.merge(c, 1, Integer::sum);
            else if (SyncBridge.OP_PREPARED.equals(st)) bridge.preparedChunkOps.merge(c, 1, Integer::sum);
        }
    }

    void clearBatchChunkIndex() {
        bridge.batchChunkOrder.clear();
        bridge.waitingChunkOps.clear();
        bridge.preparedChunkOps.clear();
        bridge.windowSyncedFocus = null;
    }

    boolean chunkHasRemainingOps(ChunkPos c) {
        return bridge.waitingChunkOps.getOrDefault(c, 0) > 0 || bridge.preparedChunkOps.getOrDefault(c, 0) > 0;
    }

    /** J02: track op bridge.state transitions for the chunk window index. */
    void setOpState(int index, String newState) {
        if (bridge.batch == null || !bridge.batch.has("op_states")) return;
        JsonArray states = bridge.batch.getAsJsonArray("op_states");
        String old = states.get(index).getAsString();
        if (Objects.equals(old, newState)) return;
        states.set(index, new JsonPrimitive(newState));
        if (!bridge.batch.has("operations")) return;
        ChunkPos c = ChunkImportScheduler.chunkOf(
                SyncBridge.pos(bridge.batch.getAsJsonArray("operations").get(index).getAsJsonObject().getAsJsonArray("pos")));
        boolean oldWaiting = SyncBridge.OP_WAITING.equals(old);
        boolean oldPrepared = SyncBridge.OP_PREPARED.equals(old);
        boolean newWaiting = SyncBridge.OP_WAITING.equals(newState);
        boolean newPrepared = SyncBridge.OP_PREPARED.equals(newState);
        if (oldWaiting) SyncBridge.decChunkCount(bridge.waitingChunkOps, c);
        if (oldPrepared) SyncBridge.decChunkCount(bridge.preparedChunkOps, c);
        if (newWaiting) bridge.waitingChunkOps.merge(c, 1, Integer::sum);
        if (newPrepared) bridge.preparedChunkOps.merge(c, 1, Integer::sum);
        if ((oldWaiting || oldPrepared) && !newWaiting && !newPrepared && !chunkHasRemainingOps(c)) {
            // K03: advance focus after drain — but not mid WORLD_APPLY (G09 fixed PREPARED focus).
            if (bridge.batchPersistPhase == BatchPersistPhase.WORLD_APPLY_READY
                    || bridge.batchPersistPhase == BatchPersistPhase.RESULT_PENDING
                    || bridge.batchPersistPhase == BatchPersistPhase.PREPARE_PENDING) {
                return;
            }
            ChunkPos nextFocus = nextRemainingChunkFocus();
            if (nextFocus == null) {
                bridge.releaseImportChunk();
                clearBatchChunkIndex();
            } else {
                maybeSyncImportWindow(nextFocus, true);
            }
        }
    }

    /** First bridge.batch chunk that still has WAITING/PREPARED ops, or null if none. */
    ChunkPos nextRemainingChunkFocus() {
        for (ChunkPos c : bridge.batchChunkOrder) {
            if (chunkHasRemainingOps(c)) return c;
        }
        return null;
    }

    /**
     * J01/J02: demand window — protect focus + PREPARED + prior WAITING; prefetch limited ahead.
     * Recalculate only on focus change or forced events (drain / fail / resume / rebuild).
     */
    void maybeSyncImportWindow(ChunkPos focusChunk, boolean force) {
        if (!force && focusChunk != null && focusChunk.equals(bridge.windowSyncedFocus)) return;
        syncImportWindow(focusChunk);
    }

    void syncImportWindow(ChunkPos focusChunk) {
        bridge.bindChunkScheduler();
        // U08: undo / recovery drive the same ticket window with bridge.undo.undoChunkOrder + prefetch=2.
        if (bridge.undo.undoWindowActive()) {
            bridge.undo.syncUndoImportWindow(focusChunk);
            return;
        }
        // K03: if caller still passes a drained focus, promote to the next remaining chunk.
        if (focusChunk != null && !chunkHasRemainingOps(focusChunk)) {
            ChunkPos promoted = nextRemainingChunkFocus();
            if (promoted == null) {
                bridge.releaseImportChunk();
                bridge.windowSyncedFocus = null;
                return;
            }
            focusChunk = promoted;
        }
        List<ChunkPos> protectedChunks = new ArrayList<>();
        if (focusChunk != null) protectedChunks.add(focusChunk);
        // Prior chunks that still have work must not be evicted while focus advances.
        for (ChunkPos c : bridge.batchChunkOrder) {
            if (focusChunk != null && c.equals(focusChunk)) break;
            if (chunkHasRemainingOps(c)) protectedChunks.add(c);
        }
        for (ChunkPos c : bridge.preparedChunkOps.keySet()) {
            if (bridge.preparedChunkOps.getOrDefault(c, 0) > 0 && !protectedChunks.contains(c))
                protectedChunks.add(c);
        }
        List<ChunkPos> ahead = new ArrayList<>();
        // If focus has no remaining ops (should be rare after promote), treat as already past.
        boolean pastFocus = focusChunk == null || !chunkHasRemainingOps(focusChunk);
        for (ChunkPos c : bridge.batchChunkOrder) {
            if (!chunkHasRemainingOps(c)) continue;
            if (!pastFocus) {
                if (c.equals(focusChunk)) pastFocus = true;
                continue;
            }
            if (focusChunk != null && c.equals(focusChunk)) continue;
            ahead.add(c);
            if (ahead.size() >= bridge.chunkImports.prefetchLimit()) break;
        }
        bridge.chunkImports.syncWindow(focusChunk, protectedChunks, ahead);
        bridge.windowSyncedFocus = focusChunk;
        bridge.syncImportChunkAlias();
    }

    boolean acceptBatch(JsonObject reply) {
        if (reply.get("type").getAsString().equals("batch")) {
            if (bridge.walRecoveryBlocked) {
                bridge.status = "所有权日志恢复失败，已暂停生成";
                return false;
            }
            if (bridge.ownedCheckpointBlocked) {
                bridge.status = OwnedCheckpoint.CORRUPT_STATUS;
                return false;
            }
            // U14: unfinished undo recovery must reach a safe boundary before new bridge.generation.
            if (bridge.undo.undoExecBusy()) {
                bridge.status = "撤销恢复未完成，暂缓接收新批次";
                return false;
            }
            if (bridge.persistBackpressured || (bridge.persistenceWorker != null && bridge.persistenceWorker.queueFull())) {
                bridge.persistBackpressured = true;
                bridge.status = "持久化队列已满，暂缓接收新批次";
                return false;
            }
            try {
                validateBatch(reply);
                if (reply.has("import_epoch")) {
                    int batchImportEpoch = reply.get("import_epoch").getAsInt();
                    if (batchImportEpoch > 0 && batchImportEpoch != bridge.lastImportEpoch) {
                        bridge.resetOwnedForFreshImport(batchImportEpoch);
                    }
                }
                bridge.perf.recordAckAccepted();
                JsonArray operations = reply.getAsJsonArray("operations");
                JsonArray states = new JsonArray();
                JsonArray beforeBlocks = new JsonArray();
                JsonArray beforeOwned = new JsonArray();
                JsonArray beforeAir = new JsonArray();
                for (int i = 0; i < operations.size(); i++) {
                    states.add(SyncBridge.OP_WAITING);
                    beforeBlocks.add(JsonNull.INSTANCE);
                    beforeOwned.add(false);
                    beforeAir.add(false);
                }
                reply.add("op_states", states);
                reply.add("before_blocks", beforeBlocks);
                reply.add("before_owned", beforeOwned);
                reply.add("before_air", beforeAir);
                reply.addProperty("undo_tracking", true);
                prepareBatch(reply);
                bridge.ack = null;
                // prepareBatch already submitted batch_begin as BEGIN_PENDING (F07/G01).
                // Do not clobber that phase — otherwise !bridge.batchBeginDurable + IDLE skips retry
                // until an async failure callback races back into BEGIN_PENDING.
                bridge.preparedGroup.clear();
                bridge.pendingPrepareRows = null;
                bridge.pendingApplyResultRows = null;
                bridge.batch = reply; bridge.results = emptyResults(operations.size()); bridge.cursor = 0;
                rebuildBatchChunkIndex();
                // J02: index only here — window sync runs on first ensure/apply (tickets must not fail accept).
                bridge.windowSyncedFocus = null;
                int pending = reply.has("pending") ? reply.get("pending").getAsInt() : 0;
                int ops = operations.size();
                bridge.status = "正在生成… 本批 " + ops + " · 待处理 " + pending;
                bridge.notePendingProgress(pending);
                bridge.lastPendingProgressMs = System.currentTimeMillis();
                SU2MC.LOGGER.info("SU2MC batch accepted id={} ops={} pending={}",
                        reply.has("batch_id") ? reply.get("batch_id").getAsString() : "?",
                        ops, pending);
                return true;
            } catch (Exception e) {
                bridge.ack=null; bridge.batch=null; bridge.ackFailures=0;
                bridge.connected = false; bridge.automaticConnect=true;
                bridge.nextConnect=System.currentTimeMillis()+1000;
                bridge.status = "批次拒绝，正在重新绑定: " + SyncBridge.concise(e);
                return false;
            }
        } else {
            // R12-04: idle must not wipe owned/WAL fail-closed reasons into a generic pause line.
            if (bridge.ownedCheckpointBlocked)
                bridge.status = OwnedCheckpoint.CORRUPT_STATUS;
            else if (bridge.walRecoveryBlocked)
                bridge.status = bridge.walRecoveryError != null && !bridge.walRecoveryError.isBlank()
                        ? bridge.walRecoveryError : "所有权日志恢复失败，已暂停生成";
            else {
                int pending = reply.has("pending") ? reply.get("pending").getAsInt() : 0;
                int owned = reply.has("owned_blocks") ? reply.get("owned_blocks").getAsInt() : bridge.ownedCount;
                int target = reply.has("target_blocks") ? reply.get("target_blocks").getAsInt() : 0;
                if (bridge.paused())
                    bridge.status = "生成已暂停 · 已管理 " + owned + " · 待处理 " + pending;
                else if (pending == 0)
                    bridge.status = "已连接 · 等待模型变化 · 已管理 " + owned;
                else if (target > 0)
                    bridge.status = "正在同步… " + owned + "/" + target + " · 待处理 " + pending;
                else
                    bridge.status = "正在同步… 已管理 " + owned + " · 待处理 " + pending;
            }
            bridge.readCounts(reply);
            return true;
        }
    }

    boolean batchPersistPhasePending() {
        return bridge.batchPersistPhase == BatchPersistPhase.BEGIN_PENDING
                || bridge.batchPersistPhase == BatchPersistPhase.PREPARE_PENDING
                || bridge.batchPersistPhase == BatchPersistPhase.RESULT_PENDING
                || bridge.batchPersistPhase == BatchPersistPhase.COMMIT_PENDING
                || bridge.batchPersistPhase == BatchPersistPhase.METADATA_PENDING
                || bridge.batchPersistPhase == BatchPersistPhase.FORCE_RETRY_PENDING
                || bridge.batchPersistPhase == BatchPersistPhase.CHECKPOINT_PENDING;
    }

    /** Enter force-only retry; never drop back to world-mutating IDLE (F01). */
    void enterForceRetry(ForceRetryKind kind, String detail) {
        bridge.forceRetryKind = kind;
        bridge.batchPersistPhase = BatchPersistPhase.FORCE_RETRY_PENDING;
        bridge.blockPersistence(SyncBridge.PersistenceBlockReason.WAL_FORCE, detail);
    }

    /** Tick/unpause: retry outstanding force without allowing PREPARE→apply (F01). */
    void retryPendingForce() {
        if (bridge.batchPersistPhase != BatchPersistPhase.FORCE_RETRY_PENDING || bridge.forceInFlight()) return;
        if (bridge.forceRetryKind == ForceRetryKind.COMMIT || bridge.commitWalPhase == CommitWalPhase.APPENDED) {
            submitCommitForceAsync();
            return;
        }
        if (bridge.forceRetryKind == ForceRetryKind.GROUP && bridge.pendingGroupForceSuccessPhase != null) {
            submitGroupForceAsync(bridge.pendingGroupForceSuccessPhase, bridge.pendingGroupForceOnSuccess);
        }
    }

    /**
     * E30-D3.2/D3.3: durability-only bridge.batch wrap-up — safe under Soft Hold / !bridge.connected.
     * Covers BEGIN/RESULT/FORCE plus world-done COMMIT and Metadata clear retry (D3-R11).
     * Never starts PREPARE or world mutation. Returns true when this tick did drain work.
     */
    boolean drainPendingBatchPersistence() {
        if (bridge.ack != null) return false;
        // D3-R11: FORCE / COMMIT-APPENDED retries may continue with bridge.pendingBatch only.
        if (bridge.batchPersistPhase == BatchPersistPhase.FORCE_RETRY_PENDING) {
            if (!bridge.forceInFlight()) retryPendingForce();
            return true;
        }
        if (bridge.commitWalPhase == CommitWalPhase.APPENDED && !bridge.forceInFlight()
                && (bridge.batch != null || bridge.pendingBatch != null)) {
            submitCommitForceAsync();
            return true;
        }
        if (bridge.persistenceBlockReason == SyncBridge.PersistenceBlockReason.METADATA_CLEAR
                && bridge.batch != null && bridge.results != null && !bridge.forceInFlight()) {
            finishBatchMetadataAndAck();
            return true;
        }
        if (bridge.batch == null || !bridge.batch.has("op_states")) return false;
        if (bridge.batchPersistPhase == BatchPersistPhase.BEGIN_PENDING || !bridge.batchBeginDurable) {
            if (bridge.batchPersistPhase != BatchPersistPhase.BEGIN_PENDING
                    && bridge.pendingBeginBytes != null && bridge.pendingBeginBytes.length > 0) {
                bridge.batchPersistPhase = BatchPersistPhase.BEGIN_PENDING;
            }
            if (bridge.batchPersistPhase == BatchPersistPhase.BEGIN_PENDING && !bridge.forceInFlight())
                retryPendingBegin();
            return true;
        }
        if (bridge.forceInFlight() || bridge.persistBackpressured || batchPersistPhasePending())
            return true;
        if (!bridge.pendingResultWal.isEmpty() && bridge.batchPersistPhase == BatchPersistPhase.IDLE) {
            SyncBridge.SerializedWal pendingBytes = serializeWalRows(new ArrayList<>(bridge.pendingResultWal));
            List<JsonObject> snapshot = new ArrayList<>(bridge.pendingResultWal);
            bridge.pendingResultWal.clear();
            bridge.pendingGroupForceSuccessPhase = BatchPersistPhase.IDLE;
            bridge.pendingGroupForceOnSuccess = null;
            bridge.pendingForceRange = pendingBytes.range();
            submitDurableWalAsync(pendingBytes.bytes(), pendingBytes.range(), true,
                    BatchPersistPhase.RESULT_PENDING, BatchPersistPhase.IDLE,
                    null,
                    outcome -> handleWalGroupFailure(outcome, () -> bridge.pendingResultWal.addAll(0, snapshot)));
            return true;
        }
        // D3-R11: world-applied wrap-up — COMMIT append retry / Metadata → ACK_READY.
        if (bridge.batchPersistPhase == BatchPersistPhase.IDLE && bridge.pendingResultWal.isEmpty()) {
            tryCompleteBatchCommit(System.nanoTime());
            return batchPersistPhasePending() || bridge.ack != null
                    || bridge.commitWalPhase != CommitWalPhase.NOT_WRITTEN
                    || bridge.persistenceBlockReason == SyncBridge.PersistenceBlockReason.METADATA_CLEAR;
        }
        return false;
    }

    /** G01: resubmit retained batch_begin bytes until durable. */
    void retryPendingBegin() {
        if (bridge.batchPersistPhase != BatchPersistPhase.BEGIN_PENDING || bridge.forceInFlight()) return;
        if (bridge.pendingBeginBytes == null || bridge.pendingBeginBytes.length == 0) return;
        if (bridge.persistBackpressured) return;
        byte[] bytes = bridge.pendingBeginBytes;
        WalGroupRange range = bridge.pendingBeginRange;
        bridge.pendingForceRange = range;
        submitDurableWalAsync(bytes, range, false,
                BatchPersistPhase.BEGIN_PENDING, BatchPersistPhase.IDLE,
                () -> {
                    bridge.batchBeginDurable = true;
                    bridge.pendingBeginBytes = null;
                    bridge.pendingBeginRange = WalGroupRange.empty();
                    bridge.clearPersistenceBlock();
                    bridge.status = "batch_begin 已落盘";
                },
                this::onBeginWalFailure);
    }

    void onBeginWalFailure(WalWriteOutcome outcome) {
        bridge.batchBeginDurable = false;
        if (outcome == WalWriteOutcome.APPENDED_NOT_DURABLE) {
            bridge.pendingGroupForceSuccessPhase = BatchPersistPhase.IDLE;
            bridge.pendingGroupForceOnSuccess = () -> {
                bridge.batchBeginDurable = true;
                bridge.pendingBeginBytes = null;
                bridge.pendingBeginRange = WalGroupRange.empty();
            };
            handleWalGroupFailure(outcome, null);
            return;
        }
        if (outcome == WalWriteOutcome.TRUNCATION_FAILED) {
            bridge.pendingBeginBytes = null;
            bridge.pendingBeginRange = WalGroupRange.empty();
            handleWalGroupFailure(outcome, null);
            return;
        }
        // NOT_APPENDED — keep bytes and stay in BEGIN_PENDING for tick retry.
        bridge.batchPersistPhase = BatchPersistPhase.BEGIN_PENDING;
        bridge.blockPersistence(SyncBridge.PersistenceBlockReason.OTHER, "batch_begin 未落盘，等待重试：" + bridge.status);
    }

    void submitDurableWalAsync(
            byte[] bytes,
            boolean resultWal,
            BatchPersistPhase pendingPhase,
            BatchPersistPhase successPhase,
            Runnable onSuccess,
            Consumer<WalWriteOutcome> onFailure
    ) {
        submitDurableWalAsync(bytes, WalGroupRange.empty(), resultWal, pendingPhase, successPhase, onSuccess, onFailure);
    }

    void submitDurableWalAsync(
            byte[] bytes,
            WalGroupRange range,
            boolean resultWal,
            BatchPersistPhase pendingPhase,
            BatchPersistPhase successPhase,
            Runnable onSuccess,
            Consumer<WalWriteOutcome> onFailure
    ) {
        WalGroupRange covered = range == null ? WalGroupRange.empty() : range;
        PersistenceContext ctx = bridge.currentPersistenceContext();
        Path journal = bridge.batchWalFile();
        if (bridge.persistenceWorker == null || bridge.persistenceWorker.isShutdown() || ctx.stateFile() == null) {
            bridge.batchPersistPhase = pendingPhase;
            java.util.concurrent.atomic.AtomicBoolean blocked = new java.util.concurrent.atomic.AtomicBoolean(false);
            try {
                bridge.requireDiskExclusive();
                try {
                    WalDisk.appendBytes(journal, bytes, resultWal ? "result-wal" : "prepare-wal", blocked);
                } catch (IOException appendFail) {
                    bridge.blockPersistence(SyncBridge.PersistenceBlockReason.WAL_APPEND, "同步 WAL 追加失败：" + SyncBridge.concise(appendFail));
                    bridge.batchPersistPhase = BatchPersistPhase.IDLE;
                    WalWriteOutcome outcome = blocked.get()
                            ? WalWriteOutcome.TRUNCATION_FAILED : WalWriteOutcome.NOT_APPENDED;
                    if (onFailure != null) onFailure.accept(outcome);
                    return;
                }
                try {
                    WalDisk.force(journal, "batch-wal-force");
                } catch (IOException forceFail) {
                    bridge.blockPersistence(SyncBridge.PersistenceBlockReason.WAL_FORCE, "同步 WAL 刷盘失败：" + SyncBridge.concise(forceFail));
                    bridge.batchPersistPhase = BatchPersistPhase.IDLE;
                    if (onFailure != null) onFailure.accept(WalWriteOutcome.APPENDED_NOT_DURABLE);
                    return;
                }
                bridge.noteDurableWalSuccess(bytes.length, resultWal, covered);
                bridge.batchPersistPhase = successPhase;
                if (onSuccess != null) onSuccess.run();
            } catch (IOException e) {
                bridge.blockPersistence(SyncBridge.PersistenceBlockReason.WAL_APPEND, "同步 WAL 失败：" + SyncBridge.concise(e));
                bridge.batchPersistPhase = BatchPersistPhase.IDLE;
                if (onFailure != null) onFailure.accept(WalWriteOutcome.NOT_APPENDED);
            }
            return;
        }
        // D3-R05: capture worker for APPEND→FORCE — never re-read the mutable field mid-chain.
        PersistenceWorker worker = bridge.persistenceWorker;
        long taskId = bridge.nextPersistenceTaskId++;
        ActivePersistenceTask handle = new ActivePersistenceTask(taskId, ctx, bridge.walAppendEpoch);
        bridge.activePersistence = handle;
        bridge.batchPersistPhase = pendingPhase;
        PersistenceTask append = PersistenceTask.appendBytes(ctx, journal, bytes, resultWal ? "result-wal" : "prepare-wal");
        PersistenceTask forceTask = PersistenceTask.force(ctx, journal, "batch-wal-force");
        CompletableFuture<PersistenceResult> chain = worker.submit(append)
                .thenCompose(appendResult -> SyncBridge.composeForceAfterAppend(worker, forceTask, appendResult));
        bridge.activePersistenceFuture = chain;
        MinecraftServer target = bridge.server;
        chain.whenCompleteAsync((result, error) -> {
            boolean matched = bridge.activePersistence != null && bridge.activePersistence.matches(handle);
            if (matched) bridge.activePersistence = null;
            if (bridge.activePersistenceFuture == chain) bridge.activePersistenceFuture = null;
            // D3-R10: require matching task identity (same as Undo), not only context.
            if (!matched || target == null || target != bridge.server
                    || !handle.context().matches(bridge.currentPersistenceContext())) {
                return;
            }
            boolean blocked = worker.appendBlocked();
            WalWriteOutcome outcome = WalWriteOutcome.fromChain(error, result, blocked);
            if (outcome != WalWriteOutcome.DURABLE) {
                bridge.blockPersistence(SyncBridge.PersistenceBlockReason.WAL_APPEND, bridge.status);
                bridge.status = "异步 WAL 失败（" + outcome + "）：" + SyncBridge.concise(
                        error instanceof Exception ex ? ex
                                : (result != null && result.error() != null ? result.error() : new IOException("wal failed")));
                bridge.batchPersistPhase = BatchPersistPhase.IDLE;
                if (onFailure != null) onFailure.accept(outcome);
                return;
            }
            bridge.recordPersistenceTiming(result, 0);
            if (result.forceExecuted()) bridge.perf.addBatchWalForceCall(result.diskNanos());
            bridge.noteDurableWalSuccess(bytes.length, resultWal, covered);
            bridge.clearPersistenceBlock();
            bridge.batchPersistPhase = successPhase;
            if (onSuccess != null) onSuccess.run();
        }, command -> bridge.dispatchPersistenceCallback(target, handle, command));
    }

    /** Force-only retry after APPENDED_NOT_DURABLE for PREPARE/RESULT groups (E02/F01). */
    void submitGroupForceAsync(BatchPersistPhase successPhase, Runnable onSuccess) {
        bridge.pendingGroupForceSuccessPhase = successPhase;
        bridge.pendingGroupForceOnSuccess = onSuccess;
        bridge.forceRetryKind = ForceRetryKind.GROUP;
        Path journal = bridge.batchWalFile();
        PersistenceContext ctx = bridge.currentPersistenceContext();
        if (bridge.persistenceWorker == null || bridge.persistenceWorker.isShutdown() || ctx.stateFile() == null) {
            try {
                bridge.requireDiskExclusive();
                WalDisk.force(journal, "group-wal-force");
                bridge.batchWalDirty = false;
                bridge.advanceDurableFromRange(bridge.pendingForceRange);
                bridge.forceRetryKind = ForceRetryKind.NONE;
                bridge.batchPersistPhase = successPhase;
                bridge.clearPersistenceBlock();
                if (onSuccess != null) onSuccess.run();
            } catch (IOException e) {
                enterForceRetry(ForceRetryKind.GROUP, "组 WAL 刷盘失败：" + SyncBridge.concise(e));
            }
            return;
        }
        PersistenceWorker worker = bridge.persistenceWorker;
        long taskId = bridge.nextPersistenceTaskId++;
        ActivePersistenceTask handle = new ActivePersistenceTask(taskId, ctx, bridge.walAppendEpoch);
        bridge.activePersistence = handle;
        bridge.batchPersistPhase = BatchPersistPhase.RESULT_PENDING;
        MinecraftServer target = bridge.server;
        CompletableFuture<PersistenceResult> submitted =
                worker.submit(PersistenceTask.force(ctx, journal, "group-wal-force"));
        bridge.activePersistenceFuture = submitted;
        submitted.whenCompleteAsync((result, error) -> {
            boolean matched = bridge.activePersistence != null && bridge.activePersistence.matches(handle);
            if (matched) bridge.activePersistence = null;
            if (bridge.activePersistenceFuture == submitted) bridge.activePersistenceFuture = null;
            if (!matched || target == null || target != bridge.server
                    || !handle.context().matches(bridge.currentPersistenceContext()))
                return;
            if (error != null || result == null || !result.success()) {
                enterForceRetry(ForceRetryKind.GROUP, "组 WAL 刷盘失败：" + SyncBridge.concise(
                        error instanceof Exception ex ? ex
                                : (result != null && result.error() != null ? result.error() : new IOException("force failed"))));
                return;
            }
            bridge.recordPersistenceTiming(result, 0);
            if (result.forceExecuted()) bridge.perf.addBatchWalForceCall(result.diskNanos());
            bridge.batchWalDirty = false;
            bridge.advanceDurableFromRange(bridge.pendingForceRange);
            bridge.forceRetryKind = ForceRetryKind.NONE;
            bridge.clearPersistenceBlock();
            bridge.batchPersistPhase = successPhase;
            if (onSuccess != null) onSuccess.run();
        }, command -> bridge.dispatchPersistenceCallback(target, handle, command));
    }

    void handleWalGroupFailure(WalWriteOutcome outcome, Runnable notAppendedRollback) {
        if (outcome == WalWriteOutcome.TRUNCATION_FAILED) {
            bridge.blockWalRecovery("WAL 截断失败，已阻断恢复：" + bridge.status);
            return;
        }
        if (outcome == WalWriteOutcome.APPENDED_NOT_DURABLE) {
            // Keep prepared/result evidence; force-only next tick (F01).
            if (bridge.pendingGroupForceSuccessPhase != null) {
                submitGroupForceAsync(bridge.pendingGroupForceSuccessPhase, bridge.pendingGroupForceOnSuccess);
            } else {
                enterForceRetry(ForceRetryKind.GROUP, "WAL 已追加但刷盘未完成");
            }
            return;
        }
        // NOT_APPENDED — rewind caller bridge.state so append can be retried.
        if (notAppendedRollback != null) notAppendedRollback.run();
    }

    SyncBridge.SerializedWal serializeWalRows(List<JsonObject> rows) {
        if (rows == null || rows.isEmpty())
            return new SyncBridge.SerializedWal(new byte[0], WalGroupRange.empty());
        long first = -1;
        long last = -1;
        StringBuilder text = new StringBuilder();
        for (JsonObject row : rows) {
            long lsn;
            if (!row.has("lsn")) {
                lsn = bridge.nextWalLsn++;
                row.addProperty("lsn", lsn);
            } else {
                lsn = row.get("lsn").getAsLong();
                bridge.nextWalLsn = Math.max(bridge.nextWalLsn, lsn + 1);
            }
            if (first < 0) first = lsn;
            last = lsn;
            text.append(row).append('\n');
        }
        return new SyncBridge.SerializedWal(
                text.toString().getBytes(StandardCharsets.UTF_8),
                new WalGroupRange(first, last));
    }

    void applyTick() {
        if (bridge.batch == null || !bridge.batch.has("op_states")) {
            // Legacy eligible-only pending must never enter the modern executor.
            bridge.batch = null; bridge.results = null; bridge.cursor = 0;
            bridge.batchPersistPhase = BatchPersistPhase.IDLE;
            return;
        }
        // ACK already published — wait for /v1/bridge.ack-next; do not re-enter COMMIT append.
        if (bridge.ack != null) return;
        // D3-R07: durability drain first (also bridge.reachable from tickBody under Soft Hold).
        if (drainPendingBatchPersistence()) return;
        long tickStarted = System.nanoTime();
        JsonArray operations = bridge.batch.getAsJsonArray("operations");
        JsonArray states = bridge.batch.getAsJsonArray("op_states");
        JsonArray beforeBlocks = bridge.batch.getAsJsonArray("before_blocks");
        JsonArray beforeOwned = bridge.batch.getAsJsonArray("before_owned");
        JsonArray beforeAir = bridge.batch.getAsJsonArray("before_air");
        if (bridge.results == null || bridge.results.size() != operations.size()) bridge.results = emptyResults(operations.size());
        // E30-D3.2: soft hold / pause blocks new prepare+apply; drain already ran above.
        // Keep Soft Hold field checks (not full bridge.allowsWorldMutation) so direct GameTest
        // applyTick paths without a full admission snapshot still exercise PREPARE.
        if (bridge.userPaused || bridge.persistenceBlocked
                || bridge.lifecycleHold != SyncBridge.LifecycleHoldReason.NONE || bridge.creativeParked) {
            finishApplyTick(tickStarted);
            return;
        }
        // D08: after async PREPARE, re-validate world before mutate.
        if (bridge.batchPersistPhase == BatchPersistPhase.WORLD_APPLY_READY) {
            applyPreparedGroupWithRecheck(tickStarted);
            return;
        }
        if (bridge.batchPersistPhase == BatchPersistPhase.ACK_READY) {
            // Metadata already done — bridge.ack is set in commit success path.
            bridge.batchPersistPhase = BatchPersistPhase.IDLE;
        }
        // One deadline covers prepare + WAL + apply + result WAL for this group (L04 mutate budget).
        long deadline = System.nanoTime() + SyncBridge.worldMutateBudgetNanos;
        List<Integer> prepared = new ArrayList<>();
        List<JsonObject> prepareRows = new ArrayList<>();
        List<JsonObject> earlyResultRows = new ArrayList<>();
        int grouped = 0;
        long scanStarted = System.nanoTime();
        bridge.perf.beginTickLocal();
        // Scan by op_states — never rely on a single bridge.cursor that can skip WAITING after WAL failure.
        for (int i = 0; i < operations.size() && grouped < SyncBridge.walGroupSize && System.nanoTime() < deadline; i++) {
            String stateName = states.get(i).getAsString();
            if (SyncBridge.OP_COMMITTED.equals(stateName) || SyncBridge.OP_APPLIED.equals(stateName) || SyncBridge.OP_SKIPPED.equals(stateName)) {
                if (isBlankResult(i))
                    setResult(i, SyncBridge.OP_APPLIED.equals(stateName) || SyncBridge.OP_COMMITTED.equals(stateName) ? "ok" : "skipped");
                continue;
            }
            JsonObject operation = operations.get(i).getAsJsonObject();
            BlockPos workPos = SyncBridge.pos(operation.getAsJsonArray("pos"));
            if (!bridge.level.isInBuildLimit(workPos) || !bridge.level.getWorldBorder().contains(workPos)) {
                long buildStarted = System.nanoTime();
                setOpState(i, SyncBridge.OP_SKIPPED);
                setResult(i, "conflict");
                earlyResultRows.add(resultRow(i, "conflict"));
                bridge.perf.recordNanos(McPerfStats.PREPARE_ROW_BUILD, System.nanoTime() - buildStarted);
                grouped++;
                continue;
            }
            if (SyncBridge.OP_PREPARED.equals(stateName)) {
                // PREPARED is durable intent, not a permanent chunk-loaded guarantee.
                if (!bridge.hasLoadedChunk(workPos)) {
                    long chunkStarted = System.nanoTime();
                    bridge.ensureImportChunk(workPos);
                    bridge.perf.recordNanos(McPerfStats.PREPARE_CHUNK, System.nanoTime() - chunkStarted);
                    break;
                }
                prepared.add(i);
                grouped++;
                continue;
            }
            // J02: window sync is chunk-change driven inside bridge.ensureImportChunk / bridge.maybeSyncImportWindow.
            long chunkStarted = System.nanoTime();
            boolean loaded = bridge.ensureImportChunk(workPos);
            bridge.perf.recordNanos(McPerfStats.PREPARE_CHUNK, System.nanoTime() - chunkStarted);
            if (!loaded) break;
            long readStarted = System.nanoTime();
            BlockState actual = bridge.level.getBlockState(workPos);
            boolean ownedHere = bridge.owned.containsKey(workPos);
            boolean air = actual.isAir();
            String beforeId = Registries.BLOCK.getId(actual.getBlock()).toString();
            beforeBlocks.set(i, new JsonPrimitive(beforeId));
            beforeOwned.set(i, new JsonPrimitive(ownedHere));
            beforeAir.set(i, new JsonPrimitive(air));
            bridge.perf.recordNanos(McPerfStats.PREPARE_WORLD_READ, System.nanoTime() - readStarted);
            long buildStarted = System.nanoTime();
            setOpState(i, SyncBridge.OP_PREPARED);
            prepareRows.add(prepareRow(i, beforeId, ownedHere, air));
            bridge.perf.recordNanos(McPerfStats.PREPARE_ROW_BUILD, System.nanoTime() - buildStarted);
            prepared.add(i);
            grouped++;
        }
        bridge.perf.recordNanos(McPerfStats.PREPARE_SCAN, System.nanoTime() - scanStarted);
        // D07: durable PREPARE via Worker before world mutate.
        if (!earlyResultRows.isEmpty() || !prepareRows.isEmpty()) {
            List<JsonObject> prewrite = new ArrayList<>(earlyResultRows.size() + prepareRows.size());
            prewrite.addAll(earlyResultRows);
            prewrite.addAll(prepareRows);
            bridge.preparedGroup.clear();
            bridge.preparedGroup.addAll(prepared);
            bridge.pendingPrepareRows = prewrite;
            SyncBridge.SerializedWal bytes = serializeWalRows(prewrite);
            List<JsonObject> earlySnap = new ArrayList<>(earlyResultRows);
            List<JsonObject> prepSnap = new ArrayList<>(prepareRows);
            bridge.pendingGroupForceSuccessPhase = BatchPersistPhase.WORLD_APPLY_READY;
            bridge.pendingGroupForceOnSuccess = null;
            bridge.pendingForceRange = bytes.range();
            submitDurableWalAsync(bytes.bytes(), bytes.range(), false,
                    BatchPersistPhase.PREPARE_PENDING, BatchPersistPhase.WORLD_APPLY_READY,
                    null,
                    outcome -> handleWalGroupFailure(outcome, () -> {
                        for (JsonObject row : earlySnap) {
                            int index = row.get("index").getAsInt();
                            setOpState(index, SyncBridge.OP_WAITING);
                            setResult(index, "");
                        }
                        for (JsonObject row : prepSnap)
                            setOpState(row.get("index").getAsInt(), SyncBridge.OP_WAITING);
                        bridge.preparedGroup.clear();
                        bridge.pendingPrepareRows = null;
                        rebuildBatchChunkIndex();
                        bridge.windowSyncedFocus = null;
                    }));
            finishApplyTick(tickStarted);
            return;
        }
        // Already-PREPARED ops with no new WAL this tick — apply immediately with recheck.
        if (!prepared.isEmpty()) {
            bridge.preparedGroup.clear();
            bridge.preparedGroup.addAll(prepared);
            bridge.batchPersistPhase = BatchPersistPhase.WORLD_APPLY_READY;
            applyPreparedGroupWithRecheck(tickStarted);
            return;
        }
        bridge.ownedCount = bridge.owned.size();
        try { bridge.undo.flushUndoLog(); }
        catch (IOException e) {
            if (bridge.batchWalDirty) scheduleForceBatchWalAsync();
            bridge.blockPersistence(SyncBridge.PersistenceBlockReason.UNDO_LOG, "撤销日志保存失败，已暂停：" + SyncBridge.concise(e));
            finishApplyTick(tickStarted);
            return;
        }
        tryCompleteBatchCommit(tickStarted);
        if (bridge.batch != null && bridge.batchWalDirty && !bridge.forceInFlight() && !batchPersistPhasePending()
                && bridge.batchPersistPhase != BatchPersistPhase.ACK_READY) {
            // Soft durability between groups — Worker + D11 drain, not sync force on hot path.
            scheduleForceBatchWalAsync();
        }
        finishApplyTick(tickStarted);
    }

    /**
     * D08: after durable PREPARE, re-read chunk/block/air/bridge.owned before mutate.
     * Unloaded ops wait; prepare evidence mismatch → skip/conflict (no rewrite of prepare rows).
     */
    void applyPreparedGroupWithRecheck(long tickStarted) {
        if (bridge.batch == null || !bridge.batch.has("op_states")) {
            bridge.batchPersistPhase = BatchPersistPhase.IDLE;
            bridge.preparedGroup.clear();
            return;
        }
        JsonArray operations = bridge.batch.getAsJsonArray("operations");
        JsonArray states = bridge.batch.getAsJsonArray("op_states");
        JsonArray beforeBlocks = bridge.batch.getAsJsonArray("before_blocks");
        JsonArray beforeOwned = bridge.batch.getAsJsonArray("before_owned");
        JsonArray beforeAir = bridge.batch.getAsJsonArray("before_air");
        long deadline = System.nanoTime() + SyncBridge.worldMutateBudgetNanos;
        List<JsonObject> resultRows = new ArrayList<>();
        List<Integer> stillWaiting = new ArrayList<>();
        int appliedThisTick = 0;
        long applyStarted = System.nanoTime();
        bridge.perf.beginTickLocal();
        long mutationsBefore = bridge.perf.worldMutations();
        int chunkRequests = 0;
        BlockPos focusPos = null;
        // G09/G14/I02/I03: demand window — fixed focus + remaining PREPARED chunks.
        ChunkPos firstWaiting = null;
        for (int index : bridge.preparedGroup) {
            if (!SyncBridge.OP_PREPARED.equals(states.get(index).getAsString())) continue;
            BlockPos preview = SyncBridge.pos(operations.get(index).getAsJsonObject().getAsJsonArray("pos"));
            if (focusPos == null) focusPos = preview;
            ChunkPos c = ChunkImportScheduler.chunkOf(preview);
            if (!bridge.hasLoadedChunk(preview) && firstWaiting == null) firstWaiting = c;
        }
        long windowStarted = System.nanoTime();
        if (firstWaiting != null) {
            maybeSyncImportWindow(firstWaiting, true);
            long reqStarted = System.nanoTime();
            bridge.ensureImportChunk(new BlockPos(firstWaiting.getStartX(), 0, firstWaiting.getStartZ()));
            chunkRequests++;
            bridge.perf.recordNanos(McPerfStats.CHUNK_REQUEST, System.nanoTime() - reqStarted);
        } else if (!bridge.preparedGroup.isEmpty()) {
            BlockPos first = SyncBridge.pos(operations.get(bridge.preparedGroup.getFirst()).getAsJsonObject().getAsJsonArray("pos"));
            maybeSyncImportWindow(ChunkImportScheduler.chunkOf(first), true);
        }
        bridge.perf.recordNanos(McPerfStats.CHUNK_WINDOW, System.nanoTime() - windowStarted);
        for (int index : bridge.preparedGroup) {
            if (!SyncBridge.OP_PREPARED.equals(states.get(index).getAsString())) continue;
            JsonObject operation = operations.get(index).getAsJsonObject();
            BlockPos workPos = SyncBridge.pos(operation.getAsJsonArray("pos"));
            if (!bridge.hasLoadedChunk(workPos)) {
                // Focus already pinned above — do not replace tickets per op (G09).
                stillWaiting.add(index);
                continue;
            }
            if (System.nanoTime() >= deadline) {
                stillWaiting.add(index);
                continue;
            }
            long readStarted = System.nanoTime();
            boolean air = beforeAir.get(index).getAsBoolean();
            boolean ownedHere = beforeOwned.get(index).getAsBoolean();
            String beforeId = beforeBlocks.get(index).getAsString();
            BlockState actual = bridge.level.getBlockState(workPos);
            boolean currentlyAir = actual.isAir();
            boolean currentlyOwned = bridge.owned.containsKey(workPos);
            String actualId = Registries.BLOCK.getId(actual.getBlock()).toString();
            boolean release = operation.get("op").getAsString().equals("release");
            bridge.perf.recordNanos(McPerfStats.WORLD_READ, System.nanoTime() - readStarted);
            // Recheck prepare evidence — mismatch is conflict/skip, not a prepare rewrite.
            if (!release && (air != currentlyAir || ownedHere != currentlyOwned
                    || (!air && !beforeId.equals(actualId)))) {
                long buildStarted = System.nanoTime();
                setOpState(index, SyncBridge.OP_SKIPPED);
                String result = currentlyAir ? "conflict" : "skipped";
                setResult(index, result);
                resultRows.add(resultRow(index, result));
                bridge.perf.recordNanos(McPerfStats.RESULT_BUILD, System.nanoTime() - buildStarted);
                continue;
            }
            boolean ok = false;
            try { ok = applyPrepared(operation, air, ownedHere); }
            catch (RuntimeException e) { SU2MC.LOGGER.warn("SU2MC block rejected", e); }
            long buildStarted = System.nanoTime();
            String result;
            String ownedSet = null;
            Boolean ownedRemove = null;
            if (ok) {
                setOpState(index, SyncBridge.OP_APPLIED);
                result = "ok";
                appliedThisTick++;
                if (release) ownedRemove = true;
                else ownedSet = operation.get("block").getAsString();
            } else {
                setOpState(index, SyncBridge.OP_SKIPPED);
                result = bridge.level.getBlockState(workPos).isAir() ? "conflict" : "skipped";
            }
            setResult(index, result);
            resultRows.add(resultRow(index, states.get(index).getAsString(), result, ownedSet, ownedRemove));
            bridge.perf.recordNanos(McPerfStats.RESULT_BUILD, System.nanoTime() - buildStarted);
        }
        bridge.perf.recordNanos(McPerfStats.BLOCK_APPLY, System.nanoTime() - applyStarted);
        long applyMs = (System.nanoTime() - applyStarted) / 1_000_000L;
        if (applyMs >= 10)
            bridge.perf.noteSlowTick("block_apply", applyMs, null,
                    bridge.slowTickContext(String.valueOf(bridge.batchPersistPhase), focusPos,
                            (int) Math.max(0, bridge.perf.worldMutations() - mutationsBefore), chunkRequests));
        bridge.perf.addBlocksApplied(appliedThisTick);
        bridge.preparedGroup.clear();
        bridge.preparedGroup.addAll(stillWaiting);
        bridge.pendingPrepareRows = null;
        if (!resultRows.isEmpty()) {
            bridge.pendingApplyResultRows = resultRows;
            SyncBridge.SerializedWal bytes = serializeWalRows(resultRows);
            List<JsonObject> snap = new ArrayList<>(resultRows);
            BatchPersistPhase next = bridge.preparedGroup.isEmpty()
                    ? BatchPersistPhase.IDLE
                    : BatchPersistPhase.WORLD_APPLY_READY;
            bridge.pendingGroupForceSuccessPhase = next;
            bridge.pendingGroupForceOnSuccess = () -> bridge.pendingApplyResultRows = null;
            bridge.pendingForceRange = bytes.range();
            submitDurableWalAsync(bytes.bytes(), bytes.range(), true, BatchPersistPhase.RESULT_PENDING, next,
                    () -> bridge.pendingApplyResultRows = null,
                    outcome -> handleWalGroupFailure(outcome, () -> {
                        bridge.pendingResultWal.addAll(snap);
                        bridge.pendingApplyResultRows = null;
                    }));
            finishApplyTick(tickStarted);
            return;
        }
        if (!bridge.preparedGroup.isEmpty()) {
            bridge.batchPersistPhase = BatchPersistPhase.WORLD_APPLY_READY;
            finishApplyTick(tickStarted);
            return;
        }
        bridge.batchPersistPhase = BatchPersistPhase.IDLE;
        bridge.ownedCount = bridge.owned.size();
        try { bridge.undo.flushUndoLog(); }
        catch (IOException e) {
            if (bridge.batchWalDirty) scheduleForceBatchWalAsync();
            bridge.blockPersistence(SyncBridge.PersistenceBlockReason.UNDO_LOG, "撤销日志保存失败，已暂停：" + SyncBridge.concise(e));
            finishApplyTick(tickStarted);
            return;
        }
        tryCompleteBatchCommit(tickStarted);
        finishApplyTick(tickStarted);
    }

    /** L01/L29: record apply_tick_ms; build context only when enabled and ≥10 ms. */
    void finishApplyTick(long tickStarted) {
        long elapsed = System.nanoTime() - tickStarted;
        bridge.perf.recordNanos(McPerfStats.APPLY_TICK, elapsed);
        double ms = elapsed / 1_000_000.0;
        if (!bridge.perf.enabled() || ms < 10.0) return;
        BlockPos focus = null;
        if (!bridge.preparedGroup.isEmpty() && bridge.batch != null && bridge.batch.has("operations")) {
            int idx = bridge.preparedGroup.getFirst();
            JsonArray ops = bridge.batch.getAsJsonArray("operations");
            if (idx >= 0 && idx < ops.size())
                focus = SyncBridge.pos(ops.get(idx).getAsJsonObject().getAsJsonArray("pos"));
        }
        bridge.perf.noteSlowTick("apply_tick", ms,
                bridge.batchPersistPhase != null ? String.valueOf(bridge.batchPersistPhase) : null,
                bridge.slowTickContext(bridge.batchPersistPhase != null ? String.valueOf(bridge.batchPersistPhase) : null,
                        focus, -1, -1));
    }

    /** D09/D10: durable COMMIT via Worker; ACK only after {@link BatchPersistPhase#ACK_READY}. */
    void tryCompleteBatchCommit(long tickStarted) {
        if (bridge.batch == null || !bridge.batch.has("op_states") || bridge.ack != null) return;
        if (bridge.forceInFlight() || batchPersistPhasePending()) return;
        JsonArray operations = bridge.batch.getAsJsonArray("operations");
        JsonArray states = bridge.batch.getAsJsonArray("op_states");
        boolean allTerminal = true;
        for (int i = 0; i < states.size(); i++) {
            String stateName = states.get(i).getAsString();
            if (!(SyncBridge.OP_COMMITTED.equals(stateName) || SyncBridge.OP_APPLIED.equals(stateName) || SyncBridge.OP_SKIPPED.equals(stateName))) {
                allTerminal = false; break;
            }
        }
        if (!allTerminal || !bridge.pendingResultWal.isEmpty()) return;
            bridge.releaseImportChunk();
            clearBatchChunkIndex();
            try {
            validateAckResults(operations.size(), states);
            for (int i = 0; i < states.size(); i++) {
                if (SyncBridge.OP_APPLIED.equals(states.get(i).getAsString()))
                    states.set(i, new JsonPrimitive(SyncBridge.OP_COMMITTED));
            }
            if (!bridge.undo.flushPendingUndoOwnedWal()) {
                bridge.blockPersistence(SyncBridge.PersistenceBlockReason.UNDO_LOG, "撤销所有权尚未落盘，已暂停批次提交：" + bridge.status);
                return;
            }
            if (bridge.commitWalPhase == CommitWalPhase.DURABLE) {
                finishBatchMetadataAndAck();
                return;
            }
            if (bridge.commitWalPhase == CommitWalPhase.APPENDED) {
                // Force-only path — commit row already on disk.
                submitCommitForceAsync();
                return;
            }
            // NOT_WRITTEN: append commit + force on Worker (T04: failure must not re-append).
            JsonObject commitRow = batchCommitRow(bridge.batch);
            SyncBridge.SerializedWal bytes = serializeWalRows(List.of(commitRow));
            bridge.pendingForceRange = bytes.range();
            submitDurableWalAsync(bytes.bytes(), bytes.range(), true,
                    BatchPersistPhase.COMMIT_PENDING, BatchPersistPhase.METADATA_PENDING,
                    () -> {
                        bridge.commitWalPhase = CommitWalPhase.DURABLE;
                        if (bridge.pendingBatch != null) {
                            bridge.pendingBatch.addProperty("commit_durable", true);
                            bridge.pendingBatch.remove("commit_appended");
                            try { bridge.writeState(bridge.pendingBatch); }
                            catch (IOException e) {
                                bridge.blockPersistence(SyncBridge.PersistenceBlockReason.OTHER, "COMMIT 元数据标记失败，已暂停：" + SyncBridge.concise(e));
                                bridge.batchPersistPhase = BatchPersistPhase.IDLE;
                                return;
                            }
                        }
                        finishBatchMetadataAndAck();
                    },
                    outcome -> {
                        if (outcome == WalWriteOutcome.TRUNCATION_FAILED) {
                            bridge.commitWalPhase = CommitWalPhase.NOT_WRITTEN;
                            bridge.blockWalRecovery("COMMIT WAL 截断失败，已阻断：" + bridge.status);
                            return;
                        }
                        if (outcome == WalWriteOutcome.APPENDED_NOT_DURABLE) {
                            // Append landed — force-only retry (E01/F01). Never mark APPENDED on append failure.
                            bridge.commitWalPhase = CommitWalPhase.APPENDED;
                            if (bridge.pendingBatch != null) {
                                bridge.pendingBatch.addProperty("commit_appended", true);
                                bridge.pendingBatch.remove("commit_durable");
                                try { bridge.writeState(bridge.pendingBatch); }
                                catch (IOException ignored) { /* bridge.paused below */ }
                            }
                            enterForceRetry(ForceRetryKind.COMMIT, "COMMIT 已追加但刷盘未完成");
                            return;
                        }
                        // NOT_APPENDED — stay NOT_WRITTEN so next tick re-appends (no force-only ACK).
                        bridge.commitWalPhase = CommitWalPhase.NOT_WRITTEN;
                        if (bridge.pendingBatch != null) {
                            bridge.pendingBatch.remove("commit_appended");
                            bridge.pendingBatch.remove("commit_durable");
                            try { bridge.writeState(bridge.pendingBatch); }
                            catch (IOException ignored) { /* bridge.paused */ }
                        }
                        bridge.batchPersistPhase = BatchPersistPhase.IDLE;
                    });
        } catch (IllegalStateException e) {
            bridge.blockPersistence(SyncBridge.PersistenceBlockReason.OTHER, "批次结果不完整，已暂停：" + SyncBridge.concise(e));
        }
    }

    void submitCommitForceAsync() {
        bridge.forceRetryKind = ForceRetryKind.COMMIT;
        Path journal = bridge.batchWalFile();
        PersistenceContext ctx = bridge.currentPersistenceContext();
        if (bridge.persistenceWorker == null || bridge.persistenceWorker.isShutdown() || ctx.stateFile() == null) {
            try {
                forceBatchWalIfNeeded(true);
                bridge.forceRetryKind = ForceRetryKind.NONE;
                bridge.commitWalPhase = CommitWalPhase.DURABLE;
                bridge.clearPersistenceBlock();
                if (bridge.pendingBatch != null) {
                    bridge.pendingBatch.addProperty("commit_durable", true);
                    bridge.pendingBatch.remove("commit_appended");
                    bridge.writeState(bridge.pendingBatch);
                }
                bridge.batchPersistPhase = BatchPersistPhase.METADATA_PENDING;
                finishBatchMetadataAndAck();
            } catch (IOException e) {
                bridge.commitWalPhase = CommitWalPhase.APPENDED;
                enterForceRetry(ForceRetryKind.COMMIT, "COMMIT 刷盘失败，已暂停：" + SyncBridge.concise(e));
            }
            return;
        }
        PersistenceWorker worker = bridge.persistenceWorker;
        long taskId = bridge.nextPersistenceTaskId++;
        ActivePersistenceTask handle = new ActivePersistenceTask(taskId, ctx, bridge.walAppendEpoch);
        bridge.activePersistence = handle;
        bridge.batchPersistPhase = BatchPersistPhase.COMMIT_PENDING;
        MinecraftServer target = bridge.server;
        CompletableFuture<PersistenceResult> submitted =
                worker.submit(PersistenceTask.force(ctx, journal, "batch-wal-force"));
        bridge.activePersistenceFuture = submitted;
        submitted.whenCompleteAsync((result, error) -> {
            boolean matched = bridge.activePersistence != null && bridge.activePersistence.matches(handle);
            if (matched) bridge.activePersistence = null;
            if (bridge.activePersistenceFuture == submitted) bridge.activePersistenceFuture = null;
            if (!matched || target == null || target != bridge.server
                    || !handle.context().matches(bridge.currentPersistenceContext()))
                return;
            if (error != null || result == null || !result.success()) {
                bridge.commitWalPhase = CommitWalPhase.APPENDED;
                enterForceRetry(ForceRetryKind.COMMIT, "COMMIT 刷盘失败，已暂停：" + SyncBridge.concise(
                        error instanceof Exception ex ? ex
                                : (result != null && result.error() != null ? result.error() : new IOException("force failed"))));
                return;
            }
            bridge.recordPersistenceTiming(result, 0);
            if (result.forceExecuted()) bridge.perf.addBatchWalForceCall(result.diskNanos());
            bridge.batchWalDirty = false;
            bridge.advanceDurableFromRange(bridge.pendingForceRange);
            bridge.forceRetryKind = ForceRetryKind.NONE;
            bridge.commitWalPhase = CommitWalPhase.DURABLE;
            bridge.clearPersistenceBlock();
            if (bridge.pendingBatch != null) {
                bridge.pendingBatch.addProperty("commit_durable", true);
                bridge.pendingBatch.remove("commit_appended");
                try { bridge.writeState(bridge.pendingBatch); }
                catch (IOException e) {
                    bridge.blockPersistence(SyncBridge.PersistenceBlockReason.OTHER, "COMMIT 元数据标记失败，已暂停：" + SyncBridge.concise(e));
                    bridge.batchPersistPhase = BatchPersistPhase.IDLE;
                    return;
                }
            }
            bridge.batchPersistPhase = BatchPersistPhase.METADATA_PENDING;
            finishBatchMetadataAndAck();
        }, command -> bridge.dispatchPersistenceCallback(target, handle, command));
    }

    /** Metadata best-effort then ACK_READY — never publish bridge.ack earlier (D10/F06). H02 splits critical clear vs maintenance. */
    void finishBatchMetadataAndAck() {
        if (bridge.batch == null || bridge.results == null) {
            bridge.batchPersistPhase = BatchPersistPhase.IDLE;
            return;
        }
        bridge.batchPersistPhase = BatchPersistPhase.METADATA_PENDING;
        if (!bridge.batchCommitMetaDurable) {
            try {
                clearCommittedBatch();
            } catch (IOException clearFail) {
                // Critical lean-pending clear failed — do not pretend ACK cleared durable pending.
                bridge.blockPersistence(SyncBridge.PersistenceBlockReason.METADATA_CLEAR, "批次已提交，但清除 pending 元数据失败，已暂停：" + SyncBridge.concise(clearFail));
                bridge.batchPersistPhase = BatchPersistPhase.IDLE;
                return;
            }
            // J04: clear only the METADATA_CLEAR block we just resolved (not STRUCTURAL/CHECKPOINT).
            if (bridge.persistenceBlockReason == SyncBridge.PersistenceBlockReason.METADATA_CLEAR)
                bridge.clearPersistenceBlock();
            try {
                bridge.completedBatchesSinceCheckpoint++;
                if (bridge.ownedCheckpointDue()) {
                    String batchId = bridge.batch.get("batch_id").getAsString();
                    String sessionId = bridge.session;
                    PersistenceContext ctx = bridge.currentPersistenceContext();
                    bridge.pendingAckAfterCheckpoint = new SyncBridge.PendingAckContinuation(ctx, sessionId, batchId, () -> {
                        bridge.batchCommitMetaDurable = true;
                        publishBatchAck();
                    });
                    bridge.writeOwnedCheckpoint();
                    return;
                }
                bridge.batchCommitMetaDurable = true;
            } catch (IOException maintenanceFail) {
                // Periodic checkpoint/compact failure — ACK committed bridge.batch; retry maintenance independently.
                bridge.checkpointMaintenancePending = true;
                bridge.checkpointMaintenanceError = SyncBridge.concise(maintenanceFail);
                bridge.checkpointRetryFailures++;
                bridge.nextCheckpointRetryAt = System.currentTimeMillis() + bridge.checkpointRetryBackoffMs();
                bridge.blockPersistence(SyncBridge.PersistenceBlockReason.CHECKPOINT,
                        "批次已提交，检查点维护失败，已暂停：" + bridge.checkpointMaintenanceError);
                bridge.batchPersistPhase = BatchPersistPhase.IDLE;
                bridge.batchCommitMetaDurable = true;
                publishBatchAck();
                return;
            }
        }
        publishBatchAck();
    }

    void publishBatchAck() {
        if (bridge.batch == null || bridge.results == null) {
            bridge.batchPersistPhase = BatchPersistPhase.IDLE;
            return;
        }
        // D3-R23: ACK publication validates durable COMMIT/metadata — never promotes phase to DURABLE.
        if (bridge.commitWalPhase != CommitWalPhase.DURABLE || !bridge.batchCommitMetaDurable
                || bridge.session == null || bridge.session.isEmpty()
                || !bridge.batch.has("batch_id")) {
            bridge.batchPersistPhase = BatchPersistPhase.IDLE;
            bridge.blockPersistence(SyncBridge.PersistenceBlockReason.OTHER,
                    "批次 ACK 被拒绝：COMMIT/元数据尚未可靠落盘（phase=" + bridge.commitWalPhase
                            + ", meta=" + bridge.batchCommitMetaDurable + "）");
            return;
        }
        bridge.batchPersistPhase = BatchPersistPhase.ACK_READY;
        bridge.ack = new JsonObject();
        bridge.ack.addProperty("session_id", bridge.session);
        bridge.ack.addProperty("batch_id", bridge.batch.get("batch_id").getAsString());
        bridge.ack.add("results", bridge.results);
        if (bridge.checkpointMaintenanceError != null)
            bridge.status = "批次已执行 · 等待确认（维护待重试：" + bridge.checkpointMaintenanceError + "）";
        else
            bridge.status = "批次已执行 · 等待确认";
        bridge.nextPoll = 0;
        // D3-R17: keep durable facts; do not reset on ACK publish.
        bridge.batchBeginDurable = true;
        if (bridge.pendingBatch != null) {
            bridge.pendingBatch.addProperty("commit_durable", true);
            bridge.pendingBatch.remove("commit_appended");
            try { bridge.writeState(bridge.pendingBatch); }
            catch (IOException ignored) { /* lean mark best-effort; WAL already durable */ }
        }
        bridge.batchPersistPhase = BatchPersistPhase.IDLE;
        bridge.perf.markAckReady();
    }

    static JsonArray emptyResults(int size) {
        JsonArray values = new JsonArray();
        for (int i = 0; i < size; i++) values.add("");
        return values;
    }

    boolean isBlankResult(int index) {
        return index >= bridge.results.size() || bridge.results.get(index).isJsonNull()
                || (bridge.results.get(index).isJsonPrimitive() && bridge.results.get(index).getAsString().isEmpty());
    }

    void setResult(int index, String value) {
        while (bridge.results.size() <= index) bridge.results.add("");
        bridge.results.set(index, new JsonPrimitive(value));
    }

    void validateAckResults(int opCount, JsonArray states) {
        if (bridge.results == null || bridge.results.size() != opCount)
            throw new IllegalStateException("ACK bridge.results size mismatch");
        for (int i = 0; i < opCount; i++) {
            if (isBlankResult(i)) throw new IllegalStateException("ACK missing result at " + i);
            String stateName = states.get(i).getAsString();
            if (!(SyncBridge.OP_COMMITTED.equals(stateName) || SyncBridge.OP_APPLIED.equals(stateName) || SyncBridge.OP_SKIPPED.equals(stateName)))
                throw new IllegalStateException("ACK non-terminal bridge.state at " + i);
        }
    }

    JsonObject prepareRow(int index, String beforeBlock, boolean beforeOwned, boolean beforeAir) {
        JsonObject row = new JsonObject();
        row.addProperty("type", "prepare");
        row.addProperty("batch_id", bridge.batch.get("batch_id").getAsString());
        row.addProperty("session_id", bridge.batch.get("session_id").getAsString());
        row.addProperty("revision", bridge.batch.get("revision").getAsInt());
        row.addProperty("index", index);
        row.addProperty("state", SyncBridge.OP_PREPARED);
        row.addProperty("before_block", beforeBlock);
        row.addProperty("before_owned", beforeOwned);
        row.addProperty("before_air", beforeAir);
        return row;
    }

    JsonObject resultRow(int index, String result) {
        return resultRow(index, SyncBridge.OP_SKIPPED, result, null, null);
    }

    JsonObject resultRow(int index, String state, String result, String ownedSet, Boolean ownedRemove) {
        JsonObject row = new JsonObject();
        row.addProperty("type", "result");
        row.addProperty("batch_id", bridge.batch.get("batch_id").getAsString());
        row.addProperty("session_id", bridge.batch.get("session_id").getAsString());
        row.addProperty("index", index);
        row.addProperty("state", state);
        row.addProperty("result", result);
        if (ownedSet != null) row.addProperty("owned_set", ownedSet);
        if (ownedRemove != null && ownedRemove) row.addProperty("owned_remove", true);
        JsonObject op = bridge.batch.getAsJsonArray("operations").get(index).getAsJsonObject();
        row.add("pos", op.getAsJsonArray("pos").deepCopy());
        return row;
    }

    /** Synchronous force when dirty — used on routine PREPARE boundaries. */
    void doForceBatchWal() throws IOException {
        if (!bridge.batchWalDirty) return;
        forceBatchWalIfNeeded(false);
    }

    /**
     * F04: force the bridge.batch WAL when dirty <em>or</em> when {@code requireAppended} and
     * COMMIT is {@link CommitWalPhase#APPENDED}. Never no-op a required APPENDED force.
     */
    void forceBatchWalIfNeeded(boolean requireAppended) throws IOException {
        boolean mustForce = bridge.batchWalDirty
                || (requireAppended && bridge.commitWalPhase == CommitWalPhase.APPENDED);
        if (!mustForce) return;
        bridge.requireDiskExclusive();
        Path journal = bridge.batchWalFile();
        if (!Files.isRegularFile(journal)) {
            if (requireAppended && bridge.commitWalPhase == CommitWalPhase.APPENDED)
                throw new IOException("COMMIT APPENDED but batch WAL missing");
            bridge.batchWalDirty = false;
            return;
        }
        long started = System.nanoTime();
        WalDisk.force(journal, "batch-wal-force");
        bridge.batchWalDirty = false;
        bridge.perf.addBatchWalForceCall(System.nanoTime() - started);
    }

    /**
     * Sync force for apply/undo durability boundaries. Async worker bridge is
     * {@link #scheduleForceBatchWalAsync()} from the normal bridge.server .
     */
    void forceBatchWal() throws IOException {
        doForceBatchWal();
    }

    /**
     * Non-hot-path FORCE via {@link PersistenceWorker}. Does not {@code Future.get()};
     *  skips apply until the bridge.server-thread callback runs (D01).
     */
    void scheduleForceBatchWalAsync() {
        // U39: one authoritative disk task per archive — Undo WAL/force owns the gate first.
        if (!bridge.batchWalDirty || bridge.forceInFlight() || bridge.undo.undoDiskBusy()) return;
        Path journal = bridge.batchWalFile();
        if (!Files.isRegularFile(journal)) {
            bridge.batchWalDirty = false;
            return;
        }
        PersistenceContext ctx = bridge.currentPersistenceContext();
        if (ctx.stateFile() == null || bridge.persistenceWorker == null || bridge.persistenceWorker.isShutdown()) {
            try { doForceBatchWal(); } catch (IOException e) {
                bridge.blockPersistence(SyncBridge.PersistenceBlockReason.WAL_FORCE, "刷盘失败：" + SyncBridge.concise(e));
            }
            return;
        }
        long taskId = bridge.nextPersistenceTaskId++;
        ActivePersistenceTask handle = new ActivePersistenceTask(taskId, ctx, bridge.walAppendEpoch);
        PersistenceTask task = PersistenceTask.force(ctx, journal, "batch-wal-force");
        CompletableFuture<PersistenceResult> submitted = bridge.persistenceWorker.submit(task);
        if (submitted.isCompletedExceptionally()) {
            try {
                submitted.join();
            } catch (CompletionException e) {
                // J-07: Worker still owns the path when the queue is full — sync
                // doForceBatchWal would hit bridge.requireDiskExclusive and fail. Back off only.
                bridge.persistBackpressured = true;
                bridge.status = "持久化队列已满，已暂停接收";
                return;
            }
        }
        bridge.activePersistence = handle;
        bridge.activePersistenceFuture = submitted;
        bridge.persistBackpressured = false;
        MinecraftServer target = bridge.server;
        submitted.whenCompleteAsync((result, error) -> {
            // D01: always clear matching handle, even on bridge.generation mismatch.
            if (bridge.activePersistence != null && bridge.activePersistence.matches(handle))
                bridge.activePersistence = null;
            if (bridge.activePersistenceFuture == submitted) bridge.activePersistenceFuture = null;
            if (target == null || target != bridge.server || !handle.context().matches(bridge.currentPersistenceContext())) {
                return;
            }
            if (error != null) {
                bridge.blockPersistence(SyncBridge.PersistenceBlockReason.WAL_FORCE, "异步刷盘失败：" + SyncBridge.concise(error instanceof Exception ex ? ex : new IOException(error)));
                return;
            }
            if (result == null) return;
            bridge.recordPersistenceTiming(result, 0);
            if (result.success()) {
                if (handle.walEpoch() == bridge.walAppendEpoch) bridge.batchWalDirty = false;
                if (result.forceExecuted()) bridge.perf.addBatchWalForceCall(result.diskNanos());
                if (bridge.persistBackpressured) {
                    bridge.persistBackpressured = false;
                }
            } else {
                bridge.blockPersistence(SyncBridge.PersistenceBlockReason.WAL_FORCE, "异步刷盘失败：" + SyncBridge.concise(result.error() != null ? result.error() : new IOException("force failed")));
            }
        }, command -> bridge.dispatchPersistenceCallback(target, handle, command));
    }

    void clearBatchWal() throws IOException {
        Files.deleteIfExists(bridge.batchWalFile());
    }

    /**
     * True when COMMIT is reliably durable — ACK-wait only (C01).
     * APPENDED must not clear pending; force first or recover as unfinished.
     */
    boolean isAckWaitingBatch(JsonObject pending) {
        if (pending == null) return false;
        if (bridge.commitWalPhase == CommitWalPhase.APPENDED) return false;
        if (bridge.commitWalPhase == CommitWalPhase.DURABLE) return true;
        if (pending.has("commit_durable") && pending.get("commit_durable").getAsBoolean()) return true;
        if (pending.has("commit_appended") && pending.get("commit_appended").getAsBoolean()) return false;
        return false;
    }

    /** Close an open recovered bridge.batch without claiming a full successful commit (T03). Idempotent. */
    void sealRecoveredBatch(JsonObject pending) throws IOException {
        if (pending == null || !pending.has("batch_id") || !pending.has("session_id")) return;
        Path journal = bridge.batchWalFile();
        if (Files.isRegularFile(journal)) {
            List<JsonObject> rows = BatchRecovery.parseWalLines(
                    Files.readAllLines(journal, StandardCharsets.UTF_8), bridge.ownedCheckpointLsn);
            BatchRecovery.WalGrouping grouping = BatchRecovery.groupWalTransactions(rows);
            if (grouping.ok()) {
                String terminal = BatchRecovery.terminalTypeForPending(grouping, pending);
                if ("batch_commit".equals(terminal) || "batch_recovered".equals(terminal))
                    return; // already closed — do not append a second terminal
                boolean matchedOpen = grouping.open != null
                        && pending.get("batch_id").getAsString().equals(grouping.open.batchId)
                        && pending.get("session_id").getAsString().equals(grouping.open.sessionId);
                boolean matchedCommitted = terminal != null;
                if (!matchedOpen && !matchedCommitted && !rows.isEmpty())
                    return; // no matching group — do not blind-append
            }
        }
        JsonObject row = new JsonObject();
        row.addProperty("type", "batch_recovered");
        row.addProperty("batch_id", pending.get("batch_id").getAsString());
        row.addProperty("session_id", pending.get("session_id").getAsString());
        if (pending.has("revision")) row.addProperty("revision", pending.get("revision").getAsInt());
        bridge.appendBatchWalGroup(List.of(row), false, true);
    }

    /**
     * Validate multi-bridge.batch WAL, then commit bridge.owned deltas and merge only the pending group's evidence.
     * Never mutates bridge.owned before grouping/identity checks succeed.
     */
    void replayBatchWal(JsonObject pending) throws IOException {
        Path journal = bridge.batchWalFile();
        if (!Files.isRegularFile(journal)) return;
        bridge.walBytesSinceCheckpoint = Files.size(journal);
        List<String> lines = Files.readAllLines(journal, StandardCharsets.UTF_8);
        List<JsonObject> rows;
        try {
            rows = BatchRecovery.parseWalLines(lines, bridge.ownedCheckpointLsn);
        } catch (IllegalArgumentException e) {
            // Mid-file corrupt: keep original WAL, fail closed.
            bridge.blockWalRecovery("批次 WAL 损坏，原文件已保留：" + SyncBridge.concise(e));
            throw new IOException(bridge.status, e);
        }
        if (rows.isEmpty()) return;
        Map<BlockPos, String> deltaSets = new LinkedHashMap<>();
        List<BlockPos> deltaRemoves = new ArrayList<>();
        try {
            bridge.nextWalLsn = Math.max(bridge.nextWalLsn, BatchRecovery.maxLsn(rows) + 1);

            BatchRecovery.WalGrouping grouping = BatchRecovery.groupWalTransactions(rows);
            if (!grouping.ok()) {
                quarantineBatchWal(grouping.error);
                bridge.blockWalRecovery("批次日志结构异常，已隔离：" + grouping.error);
                return;
            }

            for (BatchRecovery.WalGroup group : grouping.committed) {
                String validation = BatchRecovery.validateWalGroup(group);
                if (validation != null) {
                    quarantineBatchWal(validation);
                    bridge.blockWalRecovery("批次日志内容校验失败，已隔离：" + validation);
                    return;
                }
            }
            if (grouping.open != null && pending != null) {
                String pendingId = pending.has("batch_id") ? pending.get("batch_id").getAsString() : null;
                String pendingSession = pending.has("session_id") ? pending.get("session_id").getAsString() : null;
                if (pendingId == null || !pendingId.equals(grouping.open.batchId)
                        || pendingSession == null || !pendingSession.equals(grouping.open.sessionId)) {
                    quarantineBatchWal("open WAL batch does not match pending");
                    bridge.blockWalRecovery("批次日志与快照不一致，已隔离保留日志");
                    return;
                }
            }

            // T01: ownership events follow original WAL order (bridge.batch result interleaved with undo deltas).
            BatchRecovery.collectOwnedDeltasInWalOrder(rows, bridge.ownedCheckpointLsn, SyncBridge.ALLOWED::contains, deltaSets, deltaRemoves);

            if (pending != null) {
                List<JsonObject> pendingRows = BatchRecovery.rowsForPending(grouping, pending);
                if (pendingRows.isEmpty() && grouping.open == null && !rows.isEmpty()
                        && grouping.ownershipDeltas.isEmpty()) {
                    // No rows for this pending identity among multi-bridge.batch history — quarantine.
                    quarantineBatchWal("pending batch absent from WAL groups");
                    bridge.blockWalRecovery("批次日志与快照不一致，已隔离保留日志");
                    return;
                }
                if (!pendingRows.isEmpty()) {
                    BatchRecovery.WalMerge merge = BatchRecovery.mergeWalIntoPending(pending, pendingRows);
                    if (merge.identityMismatch) {
                        quarantineBatchWal(merge.message);
                        bridge.blockWalRecovery("批次日志与快照不一致，已隔离保留日志");
                        return;
                    }
                }
            }
        } catch (RuntimeException e) {
            // D10-02: semantically malformed WAL rows (bad pos shape / wrong field types / short arrays)
            // must quarantine and fail closed instead of crashing prepareWorld() in a loop.
            quarantineBatchWal("malformed WAL row: " + SyncBridge.concise(e));
            bridge.blockWalRecovery("批次日志结构异常，已隔离：" + SyncBridge.concise(e));
            return;
        }

        // Validate-then-commit: apply ownership deltas only after structure + identity checks.
        for (BlockPos p : deltaRemoves) bridge.owned.remove(p);
        bridge.owned.putAll(deltaSets);
    }

    /** Apply ownership SET/REMOVE evidence from result WAL rows (post-checkpoint deltas). */
    void applyOwnedDeltasFromWal(List<JsonObject> rows) {
        Map<BlockPos, String> sets = new LinkedHashMap<>();
        List<BlockPos> removes = new ArrayList<>();
        BatchRecovery.collectOwnedDeltas(rows, bridge.ownedCheckpointLsn, SyncBridge.ALLOWED::contains, sets, removes);
        for (BlockPos p : removes) bridge.owned.remove(p);
        bridge.owned.putAll(sets);
    }

    void quarantineBatchWal(String reason) throws IOException {
        Path journal = bridge.batchWalFile();
        if (!Files.isRegularFile(journal)) return;
        Path isolated = journal.resolveSibling("su2mc-batch.quarantine." + System.currentTimeMillis() + ".jsonl");
        try {
            Files.move(journal, isolated, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(journal, isolated, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        bridge.walQuarantinePath = isolated.toString();
        SU2MC.LOGGER.warn("Quarantined batch WAL ({}): {} -> {}", reason, journal, isolated);
        bridge.status = "批次日志与快照不一致，已隔离保留日志";
    }

    void validateBatch(JsonObject value) throws IOException {
        if (!bridge.session.equals(value.get("session_id").getAsString())) throw new IOException("过期会话");
        JsonArray operations = value.getAsJsonArray("operations");
        if (operations.isEmpty() || operations.size() > 2048) throw new IOException("批次过大");
        Set<BlockPos> seen = new HashSet<>();
        for (JsonElement element : operations) {
            JsonObject op = element.getAsJsonObject(); BlockPos p = SyncBridge.pos(op.getAsJsonArray("pos"));
            if (!seen.add(p))
                throw new IOException("批次包含重复坐标");
            String action = op.get("op").getAsString();
            if (action.equals("set")) {
                if (!op.has("block") || !SyncBridge.ALLOWED.contains(op.get("block").getAsString())) throw new IOException("方块不在许可列表");
            } else if (!action.equals("release")) {
                throw new IOException("未知操作");
            }
        }
    }

    boolean applyPrepared(JsonObject op, boolean wasAir, boolean wasOwned) {
        BlockPos p = SyncBridge.pos(op.getAsJsonArray("pos"));
        boolean release = op.get("op").getAsString().equals("release");
        long readStarted = System.nanoTime();
        String ownedBlock = bridge.owned.get(p);
        boolean currentlyAir = bridge.level.getBlockState(p).isAir();
        if (release) {
            if (!bridge.canModifyOwnedBlock(p, ownedBlock)) {
                bridge.perf.recordNanos(McPerfStats.WORLD_READ, System.nanoTime() - readStarted);
                return false;
            }
        } else {
            // Re-check live world — stale prepare-time wasAir must not authorize overwrites.
            if (!(currentlyAir || bridge.canModifyOwnedBlock(p, ownedBlock))) {
                bridge.perf.recordNanos(McPerfStats.WORLD_READ, System.nanoTime() - readStarted);
                return false;
            }
            // Prepare evidence that no longer matches the world is a conflict, not a rewrite.
            if (wasAir != currentlyAir) {
                bridge.perf.recordNanos(McPerfStats.WORLD_READ, System.nanoTime() - readStarted);
                return false;
            }
            if (wasOwned != bridge.owned.containsKey(p)) {
                bridge.perf.recordNanos(McPerfStats.WORLD_READ, System.nanoTime() - readStarted);
                return false;
            }
        }
        boolean created = !release && currentlyAir;
        BlockState target = release ? Blocks.AIR.getDefaultState() : bridge.state(op.get("block").getAsString());
        if (!release && !target.canPlaceAt(bridge.level, p)) {
            bridge.perf.recordNanos(McPerfStats.WORLD_READ, System.nanoTime() - readStarted);
            return false;
        }
        BlockState before = bridge.level.getBlockState(p);
        boolean needsSet = !before.equals(target);
        bridge.perf.recordNanos(McPerfStats.WORLD_READ, System.nanoTime() - readStarted);
        if (needsSet) {
            long setStarted = System.nanoTime();
            // Flag 2 (NOTIFY_LISTENERS): update client rendering without cascading neighbor updates
            // across 6 adjacent blocks for every static full-cube building block.
            if (!bridge.level.setBlockState(p, target, 2)) return false;
            ChunkPos setChunk = ChunkImportScheduler.chunkOf(p);
            bridge.perf.recordBlockSet(System.nanoTime() - setStarted, setChunk.x, setChunk.z);
            // L18: count only real world mutations (not same-material / ownership-only).
            bridge.perf.addWorldMutation(1);
        }
        if (!bridge.level.getBlockState(p).equals(target)) return false;
        if (release) {
            bridge.owned.remove(p);
            bridge.undo.removeUndo(p);
            bridge.perf.addOwnershipChange(1);
        } else {
            String block = op.get("block").getAsString();
            String prev = bridge.owned.put(p, block);
            if (prev == null || !prev.equals(block)) bridge.perf.addOwnershipChange(1);
            if (created) bridge.undo.recordUndo(p, block, bridge.batch);
            else bridge.undo.updateUndoExpected(p, block);
        }
        return true;
    }

    boolean recover(JsonObject pending) {
        bridge.recoveryProgressed = false;
        if (pending == null || !pending.has("operations")) return true;
        JsonArray ops = pending.getAsJsonArray("operations");
        if (ops == null) return true;
        JsonArray done = ensureRecoveryDone(pending, ops.size());
        boolean complete = true;
        // Keep current focus while it still has unloaded ops; otherwise advance to the first unloaded chunk.
        ChunkPos firstUnloaded = null;
        ChunkPos focusStillUnloaded = null;
        if (pending.has("op_states")) {
            // R13-05: non-array / length mismatch must fail closed before getAsJsonArray throws.
            if (!pending.get("op_states").isJsonArray()) {
                bridge.blockWalRecovery("pending op_states 不是数组");
                return false;
            }
            JsonArray states = pending.getAsJsonArray("op_states");
            JsonArray beforeAir = null;
            if (pending.has("before_air")) {
                if (!pending.get("before_air").isJsonArray()) {
                    bridge.blockWalRecovery("pending before_air 不是数组");
                    return false;
                }
                beforeAir = pending.getAsJsonArray("before_air");
            }
            // D12-03: length mismatch must fail closed — IndexOutOfBounds is not IOException.
            if (states.size() != ops.size()) {
                bridge.blockWalRecovery("pending op_states 长度与 operations 不一致");
                return false;
            }
            if (beforeAir != null && beforeAir.size() != ops.size()) {
                bridge.blockWalRecovery("pending before_air 长度与 operations 不一致");
                return false;
            }
        for (int i = 0; i < ops.size(); i++) {
                if (done.get(i).getAsBoolean()) continue;
                JsonObject op = ops.get(i).getAsJsonObject();
                BlockPos p = SyncBridge.pos(op.getAsJsonArray("pos"));
                ChunkPos chunk = new ChunkPos(ChunkSectionPos.getSectionCoord(p.getX()), ChunkSectionPos.getSectionCoord(p.getZ()));
                String opState = states.get(i).getAsString();
                boolean loaded = bridge.hasLoadedChunk(p);
                if (op.get("op").getAsString().equals("release")) {
                    if (!(SyncBridge.OP_APPLIED.equals(opState) || SyncBridge.OP_COMMITTED.equals(opState))) {
                        markRecoveryDone(done, i);
                        continue;
                    }
                    if (!loaded) {
                        if (firstUnloaded == null) firstUnloaded = chunk;
                        if (bridge.recoveryFocusChunk != null && bridge.recoveryFocusChunk.equals(chunk)) focusStillUnloaded = chunk;
                        complete = false;
                        continue;
                    }
                    if (bridge.level.getBlockState(p).isAir()) {
                        if (bridge.owned.remove(p) != null) bridge.recoveryProgressed = true;
                        bridge.undo.removeUndo(p);
                    } else {
                        reconcileStaleOwned(p); // release applied but world non-air
                    }
                    markRecoveryDone(done, i);
                    continue;
                }
                boolean airBefore = beforeAir != null && i < beforeAir.size() && !beforeAir.get(i).isJsonNull() && beforeAir.get(i).getAsBoolean();
                boolean matches = loaded && bridge.level.getBlockState(p).equals(bridge.state(op.get("block").getAsString()));
                BatchRecovery.ClaimResult claim = BatchRecovery.classifySet(opState, loaded, airBefore, matches);
                if (claim == BatchRecovery.ClaimResult.UNLOADED) {
                    if (firstUnloaded == null) firstUnloaded = chunk;
                    if (bridge.recoveryFocusChunk != null && bridge.recoveryFocusChunk.equals(chunk)) focusStillUnloaded = chunk;
                    complete = false;
                    continue;
                }
                if (claim == BatchRecovery.ClaimResult.EXTERNALLY_MODIFIED) {
                    reconcileStaleOwned(p);
                    markRecoveryDone(done, i);
                    continue;
                }
                if (!BatchRecovery.mayClaim(claim)) {
                    markRecoveryDone(done, i);
                    continue;
                }
                String block = op.get("block").getAsString();
                boolean created = !bridge.owned.containsKey(p);
                if (!block.equals(bridge.owned.get(p))) bridge.recoveryProgressed = true;
                bridge.owned.put(p, block);
                if (created && airBefore && pending.has("undo_tracking")) {
                    String stamp = pending.get("session_id").getAsString() + ":" + pending.get("revision").getAsInt();
                    if (!stamp.equals(bridge.undo.undoStamp) || !block.equals(bridge.undo.undoBlocks.get(p))) bridge.undo.recordUndo(p, block, pending);
                }
                markRecoveryDone(done, i);
            }
            ChunkPos focusNeeded = focusStillUnloaded != null ? focusStillUnloaded : firstUnloaded;
            holdRecoveryFocus(focusNeeded);
            return complete && focusNeeded == null;
        }
        // Legacy eligible[] batches: claim only; never enter applyTick.
        if (!pending.has("eligible")) return true;
        // R13-05: eligible must be an array matching operations length.
        if (!pending.get("eligible").isJsonArray()) {
            bridge.blockWalRecovery("pending eligible 不是数组");
            return false;
        }
        JsonArray checks = pending.getAsJsonArray("eligible");
        if (checks.size() != ops.size()) {
            bridge.blockWalRecovery("pending eligible 长度与 operations 不一致");
            return false;
        }
        for (int i = 0; i < ops.size(); i++) {
            if (done.get(i).getAsBoolean()) continue;
            boolean wasEligible = checks.get(i).getAsBoolean();
            JsonObject op = ops.get(i).getAsJsonObject();
            BlockPos p = SyncBridge.pos(op.getAsJsonArray("pos"));
            ChunkPos chunk = new ChunkPos(ChunkSectionPos.getSectionCoord(p.getX()), ChunkSectionPos.getSectionCoord(p.getZ()));
            if (!bridge.hasLoadedChunk(p)) {
                if (firstUnloaded == null) firstUnloaded = chunk;
                if (bridge.recoveryFocusChunk != null && bridge.recoveryFocusChunk.equals(chunk)) focusStillUnloaded = chunk;
                complete = false;
                continue;
            }
            BlockState current = bridge.level.getBlockState(p);
            if (op.get("op").getAsString().equals("release")) {
                if (!wasEligible) { markRecoveryDone(done, i); continue; }
                if (current.isAir()) {
                    if (bridge.owned.remove(p) != null) bridge.recoveryProgressed = true;
                    bridge.undo.removeUndo(p);
                } else reconcileStaleOwned(p);
                markRecoveryDone(done, i);
            } else if (BatchRecovery.mayClaimLegacyEligible(wasEligible, current.equals(bridge.state(op.get("block").getAsString())))) {
                String block = op.get("block").getAsString();
                boolean created = !bridge.owned.containsKey(p);
                if (!block.equals(bridge.owned.get(p))) bridge.recoveryProgressed = true;
                bridge.owned.put(p, block);
                if (created && pending.has("undo_tracking")) {
                    String stamp = pending.get("session_id").getAsString() + ":" + pending.get("revision").getAsInt();
                    if (!stamp.equals(bridge.undo.undoStamp) || !block.equals(bridge.undo.undoBlocks.get(p))) bridge.undo.recordUndo(p, block, pending);
                }
                markRecoveryDone(done, i);
            } else {
                if (wasEligible) reconcileStaleOwned(p);
                markRecoveryDone(done, i);
            }
        }
        ChunkPos focusNeeded = focusStillUnloaded != null ? focusStillUnloaded : firstUnloaded;
        holdRecoveryFocus(focusNeeded);
        return complete && focusNeeded == null;
    }

    JsonArray ensureRecoveryDone(JsonObject pending, int opCount) {
        if (!pending.has("recovery_done")) {
            JsonArray done = new JsonArray();
            for (int i = 0; i < opCount; i++) done.add(false);
            pending.add("recovery_done", done);
            bridge.recoveryProgressed = true;
            return done;
        }
        JsonArray done = pending.getAsJsonArray("recovery_done");
        while (done.size() < opCount) done.add(false);
        return done;
    }

    void markRecoveryDone(JsonArray done, int index) {
        if (!done.get(index).getAsBoolean()) {
            done.set(index, new JsonPrimitive(true));
            bridge.recoveryProgressed = true;
        }
    }

    void holdRecoveryFocus(ChunkPos focusNeeded) {
        if (focusNeeded == null) {
            if (bridge.recoveryFocusChunk != null) {
                bridge.releaseImportChunk();
                bridge.recoveryFocusChunk = null;
            }
            return;
        }
        bridge.recoveryFocusChunk = focusNeeded;
        BlockPos sample = new BlockPos(focusNeeded.getStartX(), 0, focusNeeded.getStartZ());
        bridge.ensureImportChunk(sample);
    }

    /** Drop owned/undo when the live world no longer matches the managed expectation. */
    void reconcileStaleOwned(BlockPos p) {
        String expected = bridge.owned.get(p);
        if (expected == null) return;
        if (bridge.level.getBlockState(p).equals(bridge.state(expected))) return; // save rollback — keep
        bridge.owned.remove(p);
        bridge.undo.removeUndo(p);
        bridge.recoveryProgressed = true;
    }

    void abandonUnexecutedOps(JsonObject pending) {
        if (pending == null || !pending.has("op_states")) return;
        JsonArray states = pending.getAsJsonArray("op_states");
        for (int i = 0; i < states.size(); i++) {
            String stateName = states.get(i).getAsString();
            if (SyncBridge.OP_WAITING.equals(stateName) || SyncBridge.OP_PREPARED.equals(stateName))
                states.set(i, new JsonPrimitive(SyncBridge.OP_SKIPPED));
        }
    }

    static boolean hasModernJournal(JsonObject pending) {
        return pending != null && pending.has("op_states");
    }

    void prepareBatch(JsonObject pending) throws IOException {
        if (bridge.walRecoveryBlocked)
            throw new IOException("所有权日志恢复失败，禁止接受新批次");
        if (bridge.needsOwnershipRecovery())
            throw new IOException("所有权恢复未完成，拒绝覆盖未恢复批次");
        // Fail closed: batch_begin must hit disk before any world apply.
        if (!bridge.undo.flushPendingUndoOwnedWal())
            throw new IOException("撤销所有权尚未落盘，拒绝新批次");
        bridge.pendingBatch = pending;
        bridge.pendingRecovered = false;
        bridge.commitWalPhase = CommitWalPhase.NOT_WRITTEN;
        bridge.batchCommitMetaDurable = false;
        bridge.batchBeginDurable = false;
        // Lean pending metadata sync so recovery/tests see the open bridge.batch immediately.
        bridge.writeState(pending);
        // F07/G01: BEGIN append+force via Worker — retain bytes on NOT_APPENDED for tick retry.
        SyncBridge.SerializedWal begin = serializeWalRows(List.of(batchBeginRow(pending)));
        bridge.pendingBeginBytes = begin.bytes();
        bridge.pendingBeginRange = begin.range();
        bridge.pendingForceRange = begin.range();
        submitDurableWalAsync(begin.bytes(), begin.range(), false,
                BatchPersistPhase.BEGIN_PENDING, BatchPersistPhase.IDLE,
                () -> {
                    bridge.batchBeginDurable = true;
                    bridge.pendingBeginBytes = null;
                    bridge.pendingBeginRange = WalGroupRange.empty();
                },
                this::onBeginWalFailure);
    }

    void checkpointBatch(JsonObject pending) throws IOException {
        bridge.pendingBatch = pending;
        bridge.writeState(pending);
    }

    void clearCommittedBatch() throws IOException {
        // Persist lean metadata first so a failed write cannot drop in-memory recovery bridge.state.
        // Never rewrite the in-memory ACK bridge.batch as durable pending.
        bridge.writeState(null);
        bridge.pendingBatch = null;
        bridge.pendingRecovered = false;
    }

    JsonObject batchBeginRow(JsonObject pending) {
        JsonObject row = new JsonObject();
        row.addProperty("type", "batch_begin");
        row.addProperty("batch_id", pending.get("batch_id").getAsString());
        row.addProperty("session_id", pending.get("session_id").getAsString());
        row.addProperty("revision", pending.get("revision").getAsInt());
        row.add("operations", pending.getAsJsonArray("operations").deepCopy());
        return row;
    }

    JsonObject batchCommitRow(JsonObject pending) {
        JsonObject row = new JsonObject();
        row.addProperty("type", "batch_commit");
        row.addProperty("batch_id", pending.get("batch_id").getAsString());
        row.addProperty("session_id", pending.get("session_id").getAsString());
        row.addProperty("revision", pending.get("revision").getAsInt());
        return row;
    }

}
