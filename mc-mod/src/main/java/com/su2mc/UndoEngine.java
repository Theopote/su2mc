package com.su2mc;

import com.google.gson.*;
import net.minecraft.block.Blocks;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;

import com.su2mc.persistence.ActivePersistenceTask;
import com.su2mc.persistence.ArchiveDiskGate;
import com.su2mc.persistence.PersistenceContext;
import com.su2mc.persistence.PersistenceResult;
import com.su2mc.persistence.PersistenceTask;
import com.su2mc.persistence.PersistenceWorker;
import com.su2mc.persistence.WalDisk;
import com.su2mc.persistence.WalGroupRange;
import com.su2mc.persistence.WalWriteOutcome;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.*;
import java.util.concurrent.CompletableFuture;

/**
 * Undo FSM / WAL / notice / recovery — extracted from {@link SyncBridge}.
 * World mutate stays on the server thread; disk gate shared with Batch via bridge.
 */
/** Package collaborator for undo; public type so GameTest smoke can reflect fields. */
public final class UndoEngine {
    private final SyncBridge bridge;

    UndoEngine(SyncBridge bridge) {
        this.bridge = bridge;
    }

    final Map<BlockPos,String> undoBlocks = new LinkedHashMap<>();
    String undoStamp;
    final List<JsonObject> undoLogPending = new ArrayList<>();
    boolean resetUndoLog;
    volatile int undoCount;
    volatile boolean undoRunning, undoRequested;
    JsonObject undoNotice;
    /** Survives quarantineUndoNotice(nulling undoNotice); cleared only on Core confirm or explicit discard. */
    boolean undoReconcilePending;
    int undoNoticePersistedCount;
    Iterator<Map.Entry<BlockPos,String>> undoIterator;
    Map.Entry<BlockPos,String> undoCurrent;
    int undoRemoved, undoPreserved;
    volatile String undoStatus="";

    public String undoStatus() { return undoStatus; }

    /** U19: UI + production entry — allow bridge.userPaused; refuse structural / incomplete recovery. */
    public boolean canStartUndo() {
        if (!bridge.worldLoaded || undoCount <= 0 || undoRunning || undoRequested) return false;
        if (undoNotice != null) return false;
        if (bridge.walRecoveryBlocked || bridge.ownedCheckpointBlocked || bridge.archiveWriteBlocked) return false;
        if (undoRecoveryActive || !undoRecoveryQueue.isEmpty() || undoForceOnlyPending) return false;
        if (undoExecPhase != UndoExecPhase.IDLE && undoExecPhase != UndoExecPhase.ACKED) return false;
        if (bridge.batch != null || bridge.ack != null || bridge.pendingCount > 0 || bridge.reverseScanning || bridge.reverseUpload != null) return false;
        if (bridge.forceInFlight()) return false;
        return true;
    }

    public boolean canUndo() { return canStartUndo(); }

    public void undoImport(MinecraftServer target, UUID playerId) {
        if(target!=bridge.server || !bridge.worldLoaded) { undoStatus=bridge.status="请先连接当前世界"; return; }
        var player=target.getPlayerManager().getPlayer(playerId);
        if(player==null || player.isSpectator() || !bridge.playerInBoundDimension(player)) {
            undoStatus=bridge.status="请回到绑定维度并以创造模式操作";
            return;
        }
        if (!player.isInCreativeMode()) {
            undoStatus=bridge.status="SU2MC 撤销仅支持创造模式";
            return;
        }
        // D3-R21: allow in-flight Undo to finish; block starting a new Undo under Core fault / pairing switch.
        if (bridge.coreRecoveryFaulted || bridge.pairingSwitchPending) {
            undoStatus = bridge.status = "Core/配对切换处理中，暂不可开始新撤销（进行中的撤销可继续收尾）";
            return;
        }
        if (!canStartUndo()) {
            if (bridge.walRecoveryBlocked || bridge.ownedCheckpointBlocked)
                undoStatus = bridge.status = "存档恢复未完成，暂不可撤销";
            else if (undoRecoveryActive || !undoRecoveryQueue.isEmpty())
                undoStatus = bridge.status = "请等待撤销恢复完成";
            else if (undoNotice != null)
                undoStatus = bridge.status = "请等待上一份撤销确认后再继续";
            else if (bridge.batch != null || bridge.ack != null || bridge.pendingCount > 0 || bridge.reverseScanning || bridge.reverseUpload != null)
                undoStatus = bridge.status = "请等待当前生成或导出完成后撤销";
            else if (undoBlocks.isEmpty())
                undoStatus = bridge.status = "没有可撤销的导入";
            return;
        }
        bridge.userPaused=true;
        try { bridge.saveWorldMetadata(); }
        catch(IOException e) { undoStatus=bridge.status="暂停状态保存失败："+SyncBridge.concise(e); return; }
        bridge.releaseImportChunk();
        undoRequested=true; undoStatus=bridge.status="正在准备撤销，生成已暂停";
    }

    /** U01–U03: undo work queue (group PREPARE-before-AIR). */
    final ArrayDeque<Map.Entry<BlockPos, String>> undoWorkQueue = new ArrayDeque<>();
    /** U14: open undo_prepare rows waiting for chunk load / world apply. */
    final ArrayDeque<JsonObject> undoRecoveryQueue = new ArrayDeque<>();
    boolean undoRecoveryActive;
    /** U16/U17/U23: RESULT/PREPARE bytes appended but force pending. */
    boolean undoForceOnlyPending;
    /** U23: after force-only succeeds, advance undo exec to this phase. */
    UndoExecPhase undoForceSuccessPhase = UndoExecPhase.IDLE;
    /** U25: COMMIT append vs force (never re-append after APPENDED). */
    enum UndoCommitPhase { NOT_WRITTEN, APPENDED, DURABLE }
    UndoCommitPhase undoCommitPhase = UndoCommitPhase.NOT_WRITTEN;
    /** U23: explicit undo execution phases (mirror Batch, not a new framework). */
    enum UndoExecPhase {
        IDLE,
        BEGIN_PENDING,
        PREPARE_PENDING,
        WORLD_REMOVE_READY,
        RESULT_PENDING,
        COMMIT_PENDING,
        READY_TO_SEND,
        ACKED
    }
    UndoExecPhase undoExecPhase = UndoExecPhase.IDLE;
    /** Active PREPARE group held across force retry (U23). */
    List<Map.Entry<BlockPos, String>> undoActiveGroup = new ArrayList<>();
    /** U28: transaction-bridge.level RESULT rows awaiting durable WAL. */
    List<JsonObject> pendingUndoResultRows = new ArrayList<>();
    /** NOT_APPENDED retry bytes for current undo WAL stage. */
    byte[] pendingUndoWalBytes;
    boolean pendingUndoWalResultKind;
    String undoGroupId;
    /** U41/U32: count of Undo WAL Worker/sync submits (test + duplicate-submit detection). */
    long undoWalSubmitCount;
    /** U48: open PREPARE keys ({@code undoId|x,y,z}) — rebuilt on seed; hot path avoids full WAL scan. */
    final LinkedHashSet<String> openUndoPrepareKeys = new LinkedHashSet<>();
    LinkedHashSet<String> pendingOpenPrepareKeys;
    LinkedHashSet<String> pendingOpenResultKeys;
    /** U45: Notice file cleanup bound to undo_id (null when idle). */
    String undoNoticeCleanupUndoId;

    boolean undoExecBusy() {
        return undoRunning || undoRequested || undoRecoveryActive || !undoRecoveryQueue.isEmpty()
                || undoForceOnlyPending || !pendingUndoResultRows.isEmpty()
                || (undoExecPhase != UndoExecPhase.IDLE && undoExecPhase != UndoExecPhase.ACKED
                && undoExecPhase != UndoExecPhase.READY_TO_SEND);
    }

    /** U32/U39: Undo owns pending append bytes or force-only — Batch must not steal the disk gate. */
    boolean undoDiskBusy() {
        return pendingUndoWalBytes != null || undoForceOnlyPending;
    }

    /** U42: structural / archive blocks freeze all Undo disk work. */
    boolean undoDiskStructurallyBlocked() {
        return bridge.walRecoveryBlocked || bridge.ownedCheckpointBlocked || bridge.archiveWriteBlocked;
    }

    /** U41 test hook. */
    public long undoWalSubmitCountForTest() {
        return undoWalSubmitCount;
    }

    /**
     * Consume undoRequested when the only outcome is a status refusal (no world writes / no new WAL).
     * Must run before soft-hold and disk-busy early returns so bindCleanupPending ticks cannot starve
     * the flag (CI GameTest: pending cleanup blocked undo tick).
     *
     * @return true if the request was refused and cleared
     */
    private boolean acceptRefuseOnlyUndoRequest() {
        if (!undoRequested || bridge.busy) return false;
        if (undoNotice != null && undoExecPhase != UndoExecPhase.IDLE) {
            undoRequested = false;
            undoStatus = bridge.status = "请等待上一份撤销确认后再继续";
            return true;
        }
        if (bridge.batch != null || bridge.ack != null || bridge.pendingCount > 0) {
            undoRequested = false;
            undoStatus = bridge.status = "有新的生成任务，请完成后再撤销";
            return true;
        }
        return false;
    }

    void undoTick() {
        long undoTickStarted = System.nanoTime();
        // Refuse-only first: pendingCount / unacked notice must clear even under Soft Hold or disk busy.
        acceptRefuseOnlyUndoRequest();
        // E30-D3.2 / D3-R08: disk drain is independent of world-mutation admission.
        // bridge.userPaused alone must not block — undoImport sets it while Undo is in progress.
        if (!bridge.allowsPersistenceDrain() && !bridge.allowsUndoWorldMutation()) {
            finishUndoTick(undoTickStarted);
            return;
        }
        // U42: structural fault freezes Undo execution/retries.
        if (undoDiskStructurallyBlocked()) {
            finishUndoTick(undoTickStarted);
            return;
        }
        // U32: never retry/submit while a disk task is already in flight.
        if (bridge.forceInFlight()) {
            finishUndoTick(undoTickStarted);
            return;
        }
        // --- Disk drain (allowed under Soft Hold) ---
        // U23: force-only retry restores business phase — never dead-end on !undoRunning.
        if (undoForceOnlyPending) {
            try {
                retryUndoForceOnly();
            } catch (IOException e) {
                bridge.blockPersistence(SyncBridge.PersistenceBlockReason.WAL_FORCE, "撤销 force 重试失败：" + SyncBridge.concise(e));
                undoStatus = bridge.status = "撤销 force 重试失败：" + SyncBridge.concise(e);
                finishUndoTick(undoTickStarted);
                return;
            }
        }
        // NOT_APPENDED retry for retained bytes at same phase.
        if (pendingUndoWalBytes != null && !undoForceOnlyPending) {
            try {
                retryUndoWalAppend();
            } catch (UndoWalException e) {
                handleUndoWalFailure(e, undoExecPhase.name());
                finishUndoTick(undoTickStarted);
                return;
            } catch (IOException e) {
                bridge.blockPersistence(SyncBridge.PersistenceBlockReason.UNDO_LOG, "撤销 WAL 重试失败：" + SyncBridge.concise(e));
                finishUndoTick(undoTickStarted);
                return;
            }
        }
        if (undoForceOnlyPending || bridge.forceInFlight() || pendingUndoWalBytes != null) {
            finishUndoTick(undoTickStarted);
            return;
        }
        if (!pendingUndoResultRows.isEmpty()
                && (undoExecPhase == UndoExecPhase.RESULT_PENDING || undoExecPhase == UndoExecPhase.PREPARE_PENDING
                || undoExecPhase == UndoExecPhase.WORLD_REMOVE_READY || undoExecPhase == UndoExecPhase.IDLE)) {
            undoExecPhase = UndoExecPhase.RESULT_PENDING;
            try {
                durableUndoWalAppend(pendingUndoResultRows, true, UndoExecPhase.PREPARE_PENDING);
                // U33: business cleanup only in onUndoWalDurable — never treat submit return as durable.
            } catch (UndoWalException e) {
                handleUndoWalFailure(e, "RESULT");
                finishUndoTick(undoTickStarted);
                return;
            } catch (IOException e) {
                bridge.blockPersistence(SyncBridge.PersistenceBlockReason.UNDO_LOG, "撤销 RESULT 重试失败：" + SyncBridge.concise(e));
                finishUndoTick(undoTickStarted);
                return;
            }
            if (undoDiskBusy() || bridge.forceInFlight()) {
                finishUndoTick(undoTickStarted);
                return;
            }
        }
        // BEGIN / COMMIT are persistence wrap-up — keep retrying under Soft Hold.
        if (undoExecPhase == UndoExecPhase.BEGIN_PENDING) {
            if (undoNotice == null || !undoNotice.has("undo_id")) {
                undoExecPhase = UndoExecPhase.IDLE;
                finishUndoTick(undoTickStarted);
                return;
            }
            try {
                JsonObject begin = new JsonObject();
                begin.addProperty("type", "undo_begin");
                begin.addProperty("undo_id", undoNotice.get("undo_id").getAsString());
                begin.addProperty("group_id", undoGroupId);
                begin.addProperty("session_id", bridge.session != null ? bridge.session : "");
                durableUndoWalAppend(List.of(begin), false, UndoExecPhase.PREPARE_PENDING);
            } catch (UndoWalException e) {
                handleUndoWalFailure(e, "BEGIN");
                finishUndoTick(undoTickStarted);
                return;
            } catch (IOException e) {
                undoExecPhase = UndoExecPhase.BEGIN_PENDING;
                bridge.blockPersistence(SyncBridge.PersistenceBlockReason.UNDO_LOG, "撤销 BEGIN 落盘失败：" + SyncBridge.concise(e));
                undoStatus = bridge.status = "撤销 BEGIN 落盘失败：" + SyncBridge.concise(e);
                finishUndoTick(undoTickStarted);
                return;
            }
            if (undoDiskBusy() || bridge.forceInFlight() || undoExecPhase == UndoExecPhase.BEGIN_PENDING) {
                finishUndoTick(undoTickStarted);
                return;
            }
        }
        if (undoExecPhase == UndoExecPhase.RESULT_PENDING && !pendingUndoResultRows.isEmpty()
                && !undoForceOnlyPending && pendingUndoWalBytes == null) {
            try {
                durableUndoWalAppend(pendingUndoResultRows, true, UndoExecPhase.PREPARE_PENDING);
            } catch (UndoWalException e) {
                handleUndoWalFailure(e, "RESULT");
                finishUndoTick(undoTickStarted);
                return;
            } catch (IOException e) {
                bridge.blockPersistence(SyncBridge.PersistenceBlockReason.UNDO_LOG, "撤销 RESULT 落盘失败：" + SyncBridge.concise(e));
                finishUndoTick(undoTickStarted);
                return;
            }
            if (undoDiskBusy() || bridge.forceInFlight()) {
                finishUndoTick(undoTickStarted);
                return;
            }
        }
        maybeAdvanceUndoPersistAfterWork();
        // --- World mutation requires undo admission ---
        if (!bridge.allowsUndoWorldMutation()) {
            finishUndoTick(undoTickStarted);
            return;
        }
        if (undoRecoveryActive || !undoRecoveryQueue.isEmpty()) {
            undoRecoveryTick();
            finishUndoTick(undoTickStarted);
            return;
        }
        if (undoRequested) {
            if (bridge.busy) {
                finishUndoTick(undoTickStarted);
                return;
            }
            undoRequested = false;
            if (undoNotice != null && undoExecPhase != UndoExecPhase.IDLE) {
                undoStatus = bridge.status = "请等待上一份撤销确认后再继续";
                finishUndoTick(undoTickStarted);
                return;
            }
            if (bridge.batch != null || bridge.ack != null || bridge.pendingCount > 0) {
                undoStatus = bridge.status = "有新的生成任务，请完成后再撤销";
                finishUndoTick(undoTickStarted);
                return;
            }
            undoWorkQueue.clear();
            // U08: chunk-ordered queue (spatial chunks, top-down Y within chunk).
            long enqueueStarted = System.nanoTime();
            enqueueUndoWorkChunkOrdered(undoBlocks);
            bridge.perf.recordNanos(McPerfStats.UNDO_ENQUEUE, System.nanoTime() - enqueueStarted);
            undoIterator = null; undoCurrent = null; undoRunning = true; undoRemoved = undoPreserved = 0;
            undoGroupId = UUID.randomUUID().toString();
            undoCommitPhase = UndoCommitPhase.NOT_WRITTEN;
            openUndoPrepareKeys.clear();
            pendingOpenPrepareKeys = null;
            pendingOpenResultKeys = null;
            undoActiveGroup.clear();
            pendingUndoResultRows = new ArrayList<>();
            pendingUndoWalBytes = null;
                ensureUndoNoticeTransaction();
            undoExecPhase = UndoExecPhase.BEGIN_PENDING;
            // BEGIN append runs on disk-drain path next; same tick if already past soft-hold gate below.
        }
        // Same-tick BEGIN when admission allows starting Undo (disk drain already ran above).
        if (undoExecPhase == UndoExecPhase.BEGIN_PENDING) {
            if (undoNotice == null || !undoNotice.has("undo_id")) {
                undoExecPhase = UndoExecPhase.IDLE;
                finishUndoTick(undoTickStarted);
                return;
            }
            try {
                JsonObject begin = new JsonObject();
                begin.addProperty("type", "undo_begin");
                begin.addProperty("undo_id", undoNotice.get("undo_id").getAsString());
                begin.addProperty("group_id", undoGroupId);
                begin.addProperty("session_id", bridge.session != null ? bridge.session : "");
                durableUndoWalAppend(List.of(begin), false, UndoExecPhase.PREPARE_PENDING);
            } catch (UndoWalException e) {
                handleUndoWalFailure(e, "BEGIN");
                finishUndoTick(undoTickStarted);
                return;
            } catch (IOException e) {
                undoExecPhase = UndoExecPhase.BEGIN_PENDING;
                bridge.blockPersistence(SyncBridge.PersistenceBlockReason.UNDO_LOG, "撤销 BEGIN 落盘失败：" + SyncBridge.concise(e));
                undoStatus = bridge.status = "撤销 BEGIN 落盘失败：" + SyncBridge.concise(e);
                finishUndoTick(undoTickStarted);
                return;
            }
            if (undoDiskBusy() || bridge.forceInFlight() || undoExecPhase == UndoExecPhase.BEGIN_PENDING) {
                finishUndoTick(undoTickStarted);
                return;
            }
        }
        // U36: resume remaining targets in the active group after a partial RESULT flush.
        if (undoExecPhase == UndoExecPhase.PREPARE_PENDING && !undoActiveGroup.isEmpty()
                && pendingUndoResultRows.isEmpty() && !undoDiskBusy())
            undoExecPhase = UndoExecPhase.WORLD_REMOVE_READY;
        if (undoExecPhase == UndoExecPhase.WORLD_REMOVE_READY)
            applyUndoActiveGroupWorld();
        if (undoDiskBusy() || bridge.forceInFlight()) {
            finishUndoTick(undoTickStarted);
            return;
        }
        if (undoExecPhase == UndoExecPhase.PREPARE_PENDING && undoRunning) {
            long deadline = System.nanoTime() + bridge.worldMutateBudgetNanos;
            int processed = 0;
            while (!undoWorkQueue.isEmpty() && processed < 256 && System.nanoTime() < deadline
                    && undoExecPhase == UndoExecPhase.PREPARE_PENDING) {
                if (!undoActiveGroup.isEmpty()) break;
                List<Map.Entry<BlockPos, String>> group = new ArrayList<>();
                while (!undoWorkQueue.isEmpty() && group.size() < bridge.walGroupSize && System.nanoTime() < deadline) {
                    Map.Entry<BlockPos, String> entry = undoWorkQueue.peek();
                    BlockPos p = entry.getKey();
                    if (!bridge.ensureImportChunk(p)) {
                        if (bridge.chunkLoadFailed) {
                            // U38: keep undoRunning + phase; re-request tickets next tick.
                            undoExecPhase = UndoExecPhase.PREPARE_PENDING;
                            undoStatus = bridge.status = "撤销区块加载失败，可重试";
                        }
                    break;
                }
                    group.add(undoWorkQueue.poll());
                }
                if (group.isEmpty()) break;
                processed += group.size();
                undoActiveGroup = new ArrayList<>(group);
                try {
                    persistUndoPrepareGroup(group);
                    // PREPARE-before-AIR: only mutate after DURABLE (sync sets WORLD_REMOVE_READY).
                    if (undoExecPhase == UndoExecPhase.WORLD_REMOVE_READY)
                        applyUndoActiveGroupWorld();
                    else
                        break; // async Worker in flight
                } catch (UndoWalException e) {
                    // Keep undoActiveGroup for retry; do not clear undoRunning permanently.
                    undoRunning = true;
                    handleUndoWalFailure(e, "PREPARE");
                    break;
                } catch (IOException e) {
                    undoRunning = true;
                    bridge.blockPersistence(SyncBridge.PersistenceBlockReason.UNDO_LOG, "撤销 PREPARE 落盘失败：" + SyncBridge.concise(e));
                    undoStatus = bridge.status = "撤销 PREPARE 落盘失败：" + SyncBridge.concise(e);
                    break;
                }
            }
            undoCount = undoBlocks.size(); bridge.ownedCount = bridge.owned.size();
            if (undoRunning && undoWorkQueue.isEmpty() && undoActiveGroup.isEmpty()
                    && pendingUndoResultRows.isEmpty() && !undoForceOnlyPending
                    && undoExecPhase == UndoExecPhase.PREPARE_PENDING) {
                enterUndoDrainAfterResults();
            }
            if (undoDiskBusy() || bridge.forceInFlight()) {
                finishUndoTick(undoTickStarted);
                return;
            }
        }
        maybeAdvanceUndoPersistAfterWork();
        if (!undoRunning && !undoRecoveryActive && undoExecPhase != UndoExecPhase.COMMIT_PENDING
                && undoExecPhase != UndoExecPhase.READY_TO_SEND && undoExecPhase != UndoExecPhase.ACKED)
            bridge.releaseImportChunk();
        if (undoRunning || undoExecPhase == UndoExecPhase.PREPARE_PENDING
                || undoExecPhase == UndoExecPhase.WORLD_REMOVE_READY
                || undoExecPhase == UndoExecPhase.RESULT_PENDING) {
            try {
                if (!flushPendingUndoOwnedWal())
                    throw new IOException(bridge.status != null ? bridge.status : "undo owned_delta flush failed");
                // U09: do not rewrite full Notice every group — final persist at drain / READY_TO_SEND.
            } catch (IOException e) {
                undoOwnedWalBlocked = !pendingUndoOwnedWal.isEmpty();
                undoPersistPhase = UndoPersistPhase.OWNED_WAL_PENDING;
                bridge.blockPersistence(SyncBridge.PersistenceBlockReason.UNDO_LOG, bridge.status);
                undoStatus = bridge.status = "撤销所有权尚未落盘，已暂停：" + SyncBridge.concise(e);
            }
        }
        finishUndoTick(undoTickStarted);
    }

    /** L01/L29: record undo_tick_ms; build context only when enabled and ≥10 ms. */
    void finishUndoTick(long undoTickStarted) {
        long elapsed = System.nanoTime() - undoTickStarted;
        bridge.perf.recordNanos(McPerfStats.UNDO_TICK, elapsed);
        double ms = elapsed / 1_000_000.0;
        if (!bridge.perf.enabled() || ms < 10.0) return;
        BlockPos focus = undoActiveGroup.isEmpty() ? null : undoActiveGroup.get(0).getKey();
        if (focus == null && !undoWorkQueue.isEmpty()) focus = undoWorkQueue.peek().getKey();
        bridge.perf.noteSlowTick("undo_tick", ms, String.valueOf(undoExecPhase),
                bridge.slowTickContext(String.valueOf(undoExecPhase), focus, -1, -1));
    }

    /**
     * U08: fill {@link #undoWorkQueue} by chunk (x,z), then top-down Y within each chunk.
     * U50: rebuild {@link #undoRemainingByChunk} once at enqueue.
     */
    void enqueueUndoWorkChunkOrdered(Map<BlockPos, String> blocks) {
        undoChunkOrder.clear();
        undoRemainingByChunk.clear();
        if (blocks == null || blocks.isEmpty()) return;
        Map<ChunkPos, List<Map.Entry<BlockPos, String>>> byChunk = new TreeMap<>(
                Comparator.comparingInt((ChunkPos c) -> c.x).thenComparingInt(c -> c.z));
        for (Map.Entry<BlockPos, String> e : blocks.entrySet()) {
            ChunkPos c = ChunkImportScheduler.chunkOf(e.getKey());
            byChunk.computeIfAbsent(c, k -> new ArrayList<>()).add(e);
        }
        for (Map.Entry<ChunkPos, List<Map.Entry<BlockPos, String>>> chunkEntry : byChunk.entrySet()) {
            List<Map.Entry<BlockPos, String>> group = chunkEntry.getValue();
            group.sort(Comparator
                    .comparingInt((Map.Entry<BlockPos, String> e) -> e.getKey().getY()).reversed()
                    .thenComparingInt(e -> e.getKey().getX())
                    .thenComparingInt(e -> e.getKey().getZ()));
            ChunkPos chunk = chunkEntry.getKey();
            undoChunkOrder.add(chunk);
            undoRemainingByChunk.put(chunk, group.size());
            undoWorkQueue.addAll(group);
        }
    }

    /** U08/U50: rebuild chunk order + remaining counts from open recovery PREPARE rows. */
    void rebuildUndoChunkOrderFromRecovery() {
        undoChunkOrder.clear();
        undoRemainingByChunk.clear();
        Set<ChunkPos> seen = new LinkedHashSet<>();
        for (JsonObject prep : undoRecoveryQueue) {
            // R14-04: skip typed-invalid rows here; undoRecoveryTick fail-closes them.
            if (!isWellFormedUndoPrep(prep)) continue;
            ChunkPos c = ChunkImportScheduler.chunkOf(SyncBridge.pos(prep.getAsJsonArray("pos")));
            if (seen.add(c)) undoChunkOrder.add(c);
            undoRemainingByChunk.merge(c, 1, Integer::sum);
        }
    }

    void enterUndoDrainAfterResults() {
        long drainStarted = System.nanoTime();
        undoRunning = false;
        undoActiveGroup.clear();
        undoExecPhase = UndoExecPhase.COMMIT_PENDING;
        // U43: world work done — release import tickets immediately (not after Core ACK).
        bridge.releaseImportChunk();
        undoStatus = bridge.status = "撤销完成：移除 " + undoRemoved + "，保留已变更 " + undoPreserved + "；生成保持暂停";
        if (undoPersistPhase == UndoPersistPhase.IDLE)
            undoPersistPhase = UndoPersistPhase.OWNED_WAL_PENDING;
        try {
            long ownedStarted = System.nanoTime();
            if (!flushPendingUndoOwnedWal())
                throw new IOException(bridge.status != null ? bridge.status : "undo owned_delta flush failed");
            bridge.perf.recordNanos(McPerfStats.UNDO_OWNED_FLUSH, System.nanoTime() - ownedStarted);
            flushUndoLog();
            // U09: single Notice persist at drain from in-memory positions (RESULT-backed).
            if (undoNotice != null && undoNotice.has("positions")
                    && !undoNotice.getAsJsonArray("positions").isEmpty()
                    && (undoNoticeDirty > 0 || undoNoticePersistedCount != undoNotice.getAsJsonArray("positions").size()))
                persistUndoNoticeDelta();
            if (undoPersistPhase == UndoPersistPhase.OWNED_WAL_PENDING
                    || undoPersistPhase == UndoPersistPhase.HISTORY_PENDING)
                undoPersistPhase = UndoPersistPhase.NOTICE_PENDING;
        } catch (IOException e) {
            bridge.blockPersistence(SyncBridge.PersistenceBlockReason.UNDO_LOG, "撤销 Drain 落盘失败：" + SyncBridge.concise(e));
            undoStatus = bridge.status = "撤销 Drain 落盘失败：" + SyncBridge.concise(e);
            bridge.perf.recordNanos(McPerfStats.UNDO_DRAIN_META, System.nanoTime() - drainStarted);
            return;
        }
        // Complete NOTICE(+COMMIT) / checkpoint in the same tick when possible.
        advanceUndoPersist();
        bridge.perf.recordNanos(McPerfStats.UNDO_DRAIN_META, System.nanoTime() - drainStarted);
    }

    void applyUndoActiveGroupWorld() {
        // D3-R08: write-site admission — sync disk success must not mutate under Soft Hold.
        if (!bridge.allowsUndoWorldMutation()) return;
        if (undoActiveGroup.isEmpty()) {
            undoExecPhase = UndoExecPhase.PREPARE_PENDING;
            return;
        }
        // L20: budget starts at function entry (covers chunk checks + mutate).
        long removeStarted = System.nanoTime();
        long deadline = System.nanoTime() + bridge.worldMutateBudgetNanos;
        bridge.perf.beginTickLocal();
        // L20: one load-check per distinct chunk per tick (not per block).
        LinkedHashSet<ChunkPos> checkedChunks = new LinkedHashSet<>();
        int chunkRequests = 0;
        BlockPos focusPos = null;
        for (Map.Entry<BlockPos, String> entry : undoActiveGroup) {
            BlockPos p = entry.getKey();
            if (focusPos == null) focusPos = p;
            ChunkPos chunk = ChunkImportScheduler.chunkOf(p);
            if (!checkedChunks.add(chunk)) continue;
            long reqStarted = System.nanoTime();
            if (!bridge.hasLoadedChunk(p)) {
                bridge.ensureImportChunk(p);
                chunkRequests++;
                bridge.perf.recordNanos(McPerfStats.CHUNK_REQUEST, System.nanoTime() - reqStarted);
                undoExecPhase = UndoExecPhase.WORLD_REMOVE_READY;
                bridge.perf.recordNanos(McPerfStats.UNDO_WORLD_REMOVE, System.nanoTime() - removeStarted);
                return;
            }
            bridge.perf.recordNanos(McPerfStats.CHUNK_REQUEST, System.nanoTime() - reqStarted);
        }
        boolean budgetExhausted = false;
        int mutationsThisTick = 0;
        // U36: execution cursor — remove each successful target; keep remainder on mid-group failure.
        java.util.Iterator<Map.Entry<BlockPos, String>> it = undoActiveGroup.iterator();
        while (it.hasNext()) {
            if (System.nanoTime() >= deadline) {
                budgetExhausted = true;
                break;
            }
            Map.Entry<BlockPos, String> entry = it.next();
            BlockPos p = entry.getKey();
            String expected = entry.getValue();
            boolean removedOwned;
            try {
                long beforeMut = bridge.perf.worldMutations();
                removedOwned = applyUndoPreparedTarget(p, expected);
                mutationsThisTick += (int) Math.max(0, bridge.perf.worldMutations() - beforeMut);
            } catch (IllegalStateException e) {
                undoStatus = bridge.status = e.getMessage();
                bridge.blockPersistence(SyncBridge.PersistenceBlockReason.OTHER, e.getMessage());
                if (!pendingUndoResultRows.isEmpty()) {
                    undoExecPhase = UndoExecPhase.RESULT_PENDING;
                    try {
                        durableUndoWalAppend(pendingUndoResultRows, true, UndoExecPhase.PREPARE_PENDING);
                    } catch (UndoWalException we) {
                        handleUndoWalFailure(we, "RESULT");
                    } catch (IOException ioe) {
                        bridge.blockPersistence(SyncBridge.PersistenceBlockReason.UNDO_LOG, "撤销 RESULT 落盘失败：" + SyncBridge.concise(ioe));
                    }
                }
                bridge.perf.recordNanos(McPerfStats.UNDO_WORLD_REMOVE, System.nanoTime() - removeStarted);
                return;
            }
            // U28: retain each RESULT on the transaction queue immediately.
            long buildStarted = System.nanoTime();
            pendingUndoResultRows.add(buildUndoResultRow(p, expected, removedOwned));
            bridge.perf.recordNanos(McPerfStats.RESULT_BUILD, System.nanoTime() - buildStarted);
            it.remove();
            // U50: target completed — drop remaining count for its chunk.
            bridge.decChunkCount(undoRemainingByChunk, ChunkImportScheduler.chunkOf(p));
        }
        bridge.perf.recordNanos(McPerfStats.UNDO_WORLD_REMOVE, System.nanoTime() - removeStarted);
        long removeMs = (System.nanoTime() - removeStarted) / 1_000_000L;
        if (removeMs >= 10)
            bridge.perf.noteSlowTick("undo_world_remove", removeMs, String.valueOf(undoExecPhase),
                    bridge.slowTickContext(String.valueOf(undoExecPhase), focusPos, mutationsThisTick, chunkRequests));
        if (budgetExhausted && !undoActiveGroup.isEmpty()) {
            // Keep WORLD_REMOVE_READY; flush any completed RESULT rows this tick.
            if (!pendingUndoResultRows.isEmpty()) {
                undoExecPhase = UndoExecPhase.RESULT_PENDING;
                try {
                    durableUndoWalAppend(pendingUndoResultRows, true, UndoExecPhase.WORLD_REMOVE_READY);
                } catch (UndoWalException e) {
                    handleUndoWalFailure(e, "RESULT");
                } catch (IOException e) {
                    bridge.blockPersistence(SyncBridge.PersistenceBlockReason.UNDO_LOG, "撤销 RESULT 落盘失败：" + SyncBridge.concise(e));
                    undoStatus = bridge.status = "撤销 RESULT 落盘失败：" + SyncBridge.concise(e);
                }
            } else {
                undoExecPhase = UndoExecPhase.WORLD_REMOVE_READY;
            }
            return;
        }
        if (pendingUndoResultRows.isEmpty()) {
            undoExecPhase = UndoExecPhase.PREPARE_PENDING;
            return;
        }
        undoExecPhase = UndoExecPhase.RESULT_PENDING;
        try {
            durableUndoWalAppend(pendingUndoResultRows, true, UndoExecPhase.PREPARE_PENDING);
            // U33: rows/group cleanup only in onUndoWalDurable.
        } catch (UndoWalException e) {
            handleUndoWalFailure(e, "RESULT");
        } catch (IOException e) {
            bridge.blockPersistence(SyncBridge.PersistenceBlockReason.UNDO_LOG, "撤销 RESULT 落盘失败：" + SyncBridge.concise(e));
            undoStatus = bridge.status = "撤销 RESULT 落盘失败：" + SyncBridge.concise(e);
        }
    }

    /** U24: strict COMMIT preconditions. */
    boolean canWriteUndoCommit() {
        if (undoExecPhase != UndoExecPhase.COMMIT_PENDING) return false;
        if (!undoWorkQueue.isEmpty() || !undoActiveGroup.isEmpty()) return false;
        if (undoRecoveryActive || !undoRecoveryQueue.isEmpty()) return false;
        if (!pendingUndoResultRows.isEmpty() || undoForceOnlyPending || pendingUndoWalBytes != null) return false;
        if (undoRunning) return false;
        // U48: open PREPARE index must be empty before COMMIT.
        if (!openUndoPrepareKeys.isEmpty()) return false;
        if (undoCommitPhase != UndoCommitPhase.NOT_WRITTEN && undoCommitPhase != UndoCommitPhase.APPENDED)
            return undoCommitPhase == UndoCommitPhase.DURABLE; // allow meta after DURABLE
        return true;
    }

    void maybeAdvanceUndoPersistAfterWork() {
        if (!canWriteUndoCommit() && undoExecPhase != UndoExecPhase.COMMIT_PENDING
                && undoExecPhase != UndoExecPhase.READY_TO_SEND)
            return;
        if (undoExecPhase == UndoExecPhase.COMMIT_PENDING
                || undoPersistPhase == UndoPersistPhase.OWNED_WAL_PENDING
                || undoPersistPhase == UndoPersistPhase.HISTORY_PENDING
                || undoPersistPhase == UndoPersistPhase.NOTICE_PENDING) {
            if (undoPersistPhase == UndoPersistPhase.IDLE
                    && (undoNotice != null || !pendingUndoOwnedWal.isEmpty() || !undoLogPending.isEmpty() || undoNoticeDirty > 0))
                undoPersistPhase = UndoPersistPhase.OWNED_WAL_PENDING;
            if (undoPersistPhase != UndoPersistPhase.IDLE && undoPersistPhase != UndoPersistPhase.READY_TO_SEND)
                advanceUndoPersist();
        }
    }

    /** U02: durable PREPARE for a group before any AIR mutate. */
    void persistUndoPrepareGroup(List<Map.Entry<BlockPos, String>> group) throws IOException {
        if (group == null || group.isEmpty()) return;
        ensureUndoNoticeTransaction();
        List<JsonObject> rows = new ArrayList<>(group.size());
        for (Map.Entry<BlockPos, String> entry : group) {
            JsonObject row = new JsonObject();
            row.addProperty("type", "undo_prepare");
            row.addProperty("undo_id", undoNotice.get("undo_id").getAsString());
            row.addProperty("group_id", undoGroupId != null ? undoGroupId : "");
            row.add("pos", SyncBridge.xyz(entry.getKey()));
            row.addProperty("expected", entry.getValue());
            rows.add(row);
        }
        // Force-only success advances to WORLD_REMOVE_READY (U23); never mutate before DURABLE.
        durableUndoWalAppend(rows, false, UndoExecPhase.WORLD_REMOVE_READY);
    }

    JsonObject buildUndoResultRow(BlockPos p, String expected, boolean removedOwned) {
        JsonObject result = new JsonObject();
        result.addProperty("type", "undo_result");
        result.addProperty("undo_id", undoNotice.get("undo_id").getAsString());
        if (undoGroupId != null) result.addProperty("group_id", undoGroupId);
        result.add("pos", SyncBridge.xyz(p));
        if (expected != null) result.addProperty("expected", expected);
        result.addProperty("state", removedOwned ? "REMOVED" : "SKIPPED");
        if (removedOwned) result.addProperty("owned_remove", true);
        return result;
    }

    /**
     * U03/U06: apply one prepared undo target after durable PREPARE.
     * Rechecks ownership/block; crash-after-AIR (bridge.owned + air) completes as REMOVED without blind delete.
     * @return true when ownership was removed
     */
    boolean applyUndoPreparedTarget(BlockPos p, String expected) {
        boolean removedOwned = false;
        long readStarted = System.nanoTime();
        boolean canModify = bridge.canModifyOwnedBlock(p, expected);
        boolean alreadyAir = !canModify && expected != null && expected.equals(bridge.owned.get(p))
                && bridge.level.getBlockState(p).isAir();
        bridge.perf.recordNanos(McPerfStats.WORLD_READ, System.nanoTime() - readStarted);
        if (canModify) {
            long setStarted = System.nanoTime();
            if (!bridge.level.setBlockState(p, Blocks.AIR.getDefaultState(), 3))
                throw new IllegalStateException("方块移除失败，请重试撤销");
            ChunkPos setChunk = ChunkImportScheduler.chunkOf(p);
            bridge.perf.recordBlockSet(System.nanoTime() - setStarted, setChunk.x, setChunk.z);
            bridge.owned.remove(p);
            undoRemoved++;
            bridge.perf.addBlocksApplied(1);
            bridge.perf.addWorldMutation(1);
            bridge.perf.addOwnershipChange(1);
            removedOwned = true;
        } else if (alreadyAir) {
            bridge.owned.remove(p);
            undoRemoved++;
            bridge.perf.addRecoveredAir(1);
            bridge.perf.addOwnershipChange(1);
            removedOwned = true;
        } else {
            undoPreserved++;
        }
        if (removedOwned && undoNotice != null) {
            undoNotice.getAsJsonArray("positions").add(SyncBridge.xyz(p));
            undoNoticeDirty++;
            // L06: durable undo_result.owned_remove is the ownership evidence — no owned_delta enqueue.
        }
        long buildStarted = System.nanoTime();
        JsonObject removed = new JsonObject();
        removed.add("remove", SyncBridge.xyz(p));
        if (removedOwned) removed.addProperty("owned_removed", true);
        undoLogPending.add(removed);
        undoBlocks.remove(p);
        bridge.perf.recordNanos(McPerfStats.RESULT_BUILD, System.nanoTime() - buildStarted);
        return removedOwned;
    }

    /** U16: classify append vs force for undo WAL (sync wait for PREPARE-before-mutate). */
    static final class UndoWalException extends IOException {
        final WalWriteOutcome outcome;
        UndoWalException(WalWriteOutcome outcome, Throwable cause) {
            super(cause == null ? String.valueOf(outcome) : cause.getMessage(), cause);
            this.outcome = outcome == null ? WalWriteOutcome.NOT_APPENDED : outcome;
        }
    }

    WalGroupRange pendingUndoForceRange = WalGroupRange.empty();

    void durableUndoWalAppend(List<JsonObject> rows, boolean resultWal) throws IOException {
        durableUndoWalAppend(rows, resultWal, undoForceSuccessPhase != UndoExecPhase.IDLE
                ? undoForceSuccessPhase : undoExecPhase);
    }

    /**
     * U04/U23: durable undo WAL via Worker when available; sync fallback otherwise.
     * {@code successPhase} is restored after force-only success (PREPARE→WORLD_REMOVE_READY, etc.).
     */
    void durableUndoWalAppend(List<JsonObject> rows, boolean resultWal, UndoExecPhase successPhase)
            throws IOException {
        if (rows == null || rows.isEmpty()) return;
        // U42/U46: admit disk before replacing pending task state.
        if (undoDiskStructurallyBlocked())
            throw new IOException("所有权日志恢复失败，禁止写入批次 WAL");
        if (bridge.forceInFlight())
            throw new IOException("persistence task in flight");
        LinkedHashSet<String> prepareKeys = null;
        LinkedHashSet<String> resultKeys = null;
        for (JsonObject row : rows) {
            if (!row.has("type") || !row.has("undo_id") || !row.has("pos")) continue;
            String type = row.get("type").getAsString();
            String key = undoPrepareKey(row);
            if (key == null) continue;
            if ("undo_prepare".equals(type)) {
                if (prepareKeys == null) prepareKeys = new LinkedHashSet<>();
                prepareKeys.add(key);
            } else if ("undo_result".equals(type)) {
                if (resultKeys == null) resultKeys = new LinkedHashSet<>();
                resultKeys.add(key);
            }
        }
        SyncBridge.SerializedWal serialized = bridge.serializeWalRows(rows);
        pendingUndoWalBytes = serialized.bytes();
        pendingUndoWalResultKind = resultWal;
        pendingUndoForceRange = serialized.range();
        undoForceSuccessPhase = successPhase;
        pendingOpenPrepareKeys = prepareKeys;
        pendingOpenResultKeys = resultKeys;
        submitUndoDurableWal(serialized.bytes(), serialized.range(), resultWal, successPhase, true);
    }

    static String undoPrepareKey(JsonObject row) {
        if (row == null || !row.has("undo_id") || !row.has("pos") || !row.get("pos").isJsonArray()) return null;
        JsonArray pos = row.getAsJsonArray("pos");
        if (pos.size() < 3) return null;
        return row.get("undo_id").getAsString() + "|"
                + pos.get(0).getAsInt() + "," + pos.get(1).getAsInt() + "," + pos.get(2).getAsInt();
    }

    /** U04: append+force through PersistenceWorker (same stack as Batch). */
    void submitUndoDurableWal(
            byte[] bytes,
            WalGroupRange range,
            boolean resultWal,
            UndoExecPhase successPhase,
            boolean throwOnFailure
    ) throws IOException {
        // U32/U42: never replace an in-flight disk task; structural blocks freeze retries.
        if (undoDiskStructurallyBlocked() || bridge.forceInFlight()) return;
        Path journal = bridge.batchWalFile();
        PersistenceContext ctx = bridge.currentPersistenceContext();
        long started = System.nanoTime();
        undoWalSubmitCount++;
        if (bridge.persistenceWorker == null || bridge.persistenceWorker.isShutdown() || ctx.stateFile() == null) {
            bridge.requireDiskExclusive();
            java.util.concurrent.atomic.AtomicBoolean blocked = new java.util.concurrent.atomic.AtomicBoolean(false);
            boolean appended = false;
            try {
                WalDisk.appendBytes(journal, bytes, resultWal ? "undo-result-wal" : "undo-prepare-wal", blocked);
                appended = true;
                WalDisk.force(journal, resultWal ? "undo-result-wal-force" : "undo-prepare-wal-force");
                onUndoWalDurable(bytes.length, resultWal, range, successPhase, started);
            } catch (IOException e) {
                WalWriteOutcome outcome;
                if (blocked.get()) {
                    undoForceOnlyPending = false;
                    pendingUndoWalBytes = null;
                    pendingOpenPrepareKeys = null;
                    pendingOpenResultKeys = null;
                    try { bridge.quarantineBatchWal("partial undo WAL append"); }
                    catch (IOException ignored) { /* already failing */ }
                    outcome = WalWriteOutcome.TRUNCATION_FAILED;
                } else if (appended) {
                    bridge.batchWalDirty = true;
                    undoForceOnlyPending = true;
                    if (undoExecPhase == UndoExecPhase.COMMIT_PENDING)
                        undoCommitPhase = UndoCommitPhase.APPENDED;
                    outcome = WalWriteOutcome.APPENDED_NOT_DURABLE;
                } else {
                    outcome = WalWriteOutcome.NOT_APPENDED;
                }
                if (throwOnFailure) throw new UndoWalException(outcome, e);
                handleUndoWalOutcome(outcome, resultWal ? "RESULT" : "WAL", e);
            }
            return;
        }
        // U46: async path also requires exclusive archive admission before submit.
        if (bridge.archiveWriteBlocked || (bridge.stateFile != null && ArchiveDiskGate.blockedByOther(bridge.stateFile, bridge.persistenceWorker)))
            throw new IOException("archive disk gate held by previous worker");
        // Async Worker path — keep current exec phase until callback.
        // D3-R05: capture worker/context/journal for the whole APPEND→FORCE transaction.
        PersistenceWorker worker = bridge.persistenceWorker;
        UndoExecPhase stay = undoExecPhase;
        long taskId = bridge.nextPersistenceTaskId++;
        ActivePersistenceTask handle = new ActivePersistenceTask(taskId, ctx, bridge.walAppendEpoch);
        bridge.activePersistence = handle;
        PersistenceTask forceTask = PersistenceTask.force(ctx, journal, "undo-wal-force");
        CompletableFuture<PersistenceResult> chain = worker
                .submit(PersistenceTask.appendBytes(ctx, journal, bytes, resultWal ? "undo-result-wal" : "undo-prepare-wal"))
                .thenCompose(appendResult -> bridge.composeForceAfterAppend(worker, forceTask, appendResult));
        bridge.activePersistenceFuture = chain;
        MinecraftServer target = bridge.server;
        chain.whenCompleteAsync((result, error) -> {
            boolean matched = bridge.activePersistence != null && bridge.activePersistence.matches(handle);
            if (matched) bridge.activePersistence = null;
            if (bridge.activePersistenceFuture == chain) bridge.activePersistenceFuture = null;
            // U46: require matching task identity, not only context.
            if (!matched || target == null || target != bridge.server
                    || !handle.context().matches(bridge.currentPersistenceContext()))
                return;
            boolean blockedFlag = worker.appendBlocked();
            WalWriteOutcome outcome = WalWriteOutcome.fromChain(error, result, blockedFlag);
            if (outcome != WalWriteOutcome.DURABLE) {
                if (outcome == WalWriteOutcome.APPENDED_NOT_DURABLE) {
                    bridge.batchWalDirty = true;
                    undoForceOnlyPending = true;
                    if (undoExecPhase == UndoExecPhase.COMMIT_PENDING)
                        undoCommitPhase = UndoCommitPhase.APPENDED;
                }
                undoExecPhase = stay;
                handleUndoWalOutcome(outcome, resultWal ? "RESULT" : "WAL",
                        error instanceof Exception ex ? ex
                                : (result != null && result.error() != null ? result.error()
                                : new IOException("undo wal failed")));
                return;
            }
            bridge.recordPersistenceTiming(result, 0);
            if (result.forceExecuted()) bridge.perf.addBatchWalForceCall(result.diskNanos());
            onUndoWalDurable(bytes.length, resultWal, range, successPhase, started);
        }, command -> bridge.dispatchPersistenceCallback(target, handle, command));
    }

    void onUndoWalDurable(
            int byteCount, boolean resultWal, WalGroupRange range, UndoExecPhase successPhase, long startedNanos) {
        bridge.batchWalDirty = false;
        undoForceOnlyPending = false;
        pendingUndoWalBytes = null;
        bridge.advanceDurableFromRange(range);
        bridge.noteDurableWalSuccess(byteCount, resultWal, range);
        // U48/U49: apply open-PREPARE index deltas only after durable success.
        applyDurableUndoIndexDelta();
        // U31: only the success callback may mark COMMIT DURABLE.
        if (undoExecPhase == UndoExecPhase.COMMIT_PENDING || undoCommitPhase == UndoCommitPhase.APPENDED
                || (successPhase == UndoExecPhase.COMMIT_PENDING
                && undoCommitPhase != UndoCommitPhase.DURABLE))
            undoCommitPhase = UndoCommitPhase.DURABLE;
        if (successPhase != null && successPhase != UndoExecPhase.IDLE)
            undoExecPhase = successPhase;
        undoForceSuccessPhase = UndoExecPhase.IDLE;
        // U33: RESULT durable completes the business stage (rows + resume/drain).
        if (resultWal) {
            pendingUndoWalResultKind = true;
            completeUndoResultBusinessAfterDurable(successPhase);
        }
        bridge.clearUndoTempPersistenceBlock();
        long walElapsed = System.nanoTime() - startedNanos;
        if (resultWal) {
            bridge.perf.recordNanos(McPerfStats.RESULT_WAL, walElapsed);
            bridge.perf.recordNanos(McPerfStats.UNDO_RESULT_WAL, walElapsed);
        } else {
            bridge.perf.recordNanos(McPerfStats.PREPARE_WAL, walElapsed);
        }
    }

    void retryUndoWalAppend() throws IOException {
        if (pendingUndoWalBytes == null || undoForceOnlyPending || bridge.forceInFlight()
                || undoDiskStructurallyBlocked()) return;
        UndoExecPhase success = undoForceSuccessPhase != UndoExecPhase.IDLE
                ? undoForceSuccessPhase : undoExecPhase;
        submitUndoDurableWal(pendingUndoWalBytes, pendingUndoForceRange, pendingUndoWalResultKind, success, true);
    }

    /** U49: shared open-PREPARE index update for append+force and force-only success. */
    void applyDurableUndoIndexDelta() {
        if (pendingOpenPrepareKeys != null) {
            openUndoPrepareKeys.addAll(pendingOpenPrepareKeys);
            pendingOpenPrepareKeys = null;
        }
        if (pendingOpenResultKeys != null) {
            openUndoPrepareKeys.removeAll(pendingOpenResultKeys);
            pendingOpenResultKeys = null;
        }
    }

    void retryUndoForceOnly() throws IOException {
        if (!undoForceOnlyPending || bridge.forceInFlight() || undoDiskStructurallyBlocked()) return;
        Path journal = bridge.batchWalFile();
        PersistenceContext ctx = bridge.currentPersistenceContext();
        UndoExecPhase success = undoForceSuccessPhase != UndoExecPhase.IDLE
                ? undoForceSuccessPhase : undoExecPhase;
        undoWalSubmitCount++;
        if (bridge.persistenceWorker == null || bridge.persistenceWorker.isShutdown() || ctx.stateFile() == null) {
            bridge.requireDiskExclusive();
            WalDisk.force(journal, "undo-force-only");
            bridge.batchWalDirty = false;
            undoForceOnlyPending = false;
            bridge.advanceDurableFromRange(pendingUndoForceRange);
            applyDurableUndoIndexDelta();
            if (undoCommitPhase == UndoCommitPhase.APPENDED)
                undoCommitPhase = UndoCommitPhase.DURABLE;
            if (success != UndoExecPhase.IDLE)
                undoExecPhase = success;
            undoForceSuccessPhase = UndoExecPhase.IDLE;
            pendingUndoWalBytes = null;
            completeUndoResultBusinessAfterDurable(success);
            bridge.clearUndoTempPersistenceBlock();
            return;
        }
        // U51: same archive disk gate as normal Undo WAL submit.
        if (bridge.archiveWriteBlocked || (bridge.stateFile != null && ArchiveDiskGate.blockedByOther(bridge.stateFile, bridge.persistenceWorker)))
            throw new IOException("archive disk gate held by previous worker");
        PersistenceWorker worker = bridge.persistenceWorker;
        long taskId = bridge.nextPersistenceTaskId++;
        ActivePersistenceTask handle = new ActivePersistenceTask(taskId, ctx, bridge.walAppendEpoch);
        bridge.activePersistence = handle;
        MinecraftServer target = bridge.server;
        CompletableFuture<PersistenceResult> submitted =
                worker.submit(PersistenceTask.force(ctx, journal, "undo-force-only"));
        bridge.activePersistenceFuture = submitted;
        submitted.whenCompleteAsync((result, error) -> {
            // U51: require matching task identity before mutating undo phase (align append+force).
            boolean matched = bridge.activePersistence != null && bridge.activePersistence.matches(handle);
            if (matched) bridge.activePersistence = null;
            if (bridge.activePersistenceFuture == submitted) bridge.activePersistenceFuture = null;
            if (!matched || target == null || target != bridge.server
                    || !handle.context().matches(bridge.currentPersistenceContext()))
                return;
            if (error != null || result == null || !result.success()) {
                bridge.blockPersistence(SyncBridge.PersistenceBlockReason.WAL_FORCE, "撤销 force 重试失败：" + SyncBridge.concise(
                        error instanceof Exception ex ? ex
                                : (result != null && result.error() != null ? result.error()
                                : new IOException("force failed"))));
                return;
            }
            bridge.recordPersistenceTiming(result, 0);
            if (result.forceExecuted()) bridge.perf.addBatchWalForceCall(result.diskNanos());
            bridge.batchWalDirty = false;
            undoForceOnlyPending = false;
            bridge.advanceDurableFromRange(pendingUndoForceRange);
            applyDurableUndoIndexDelta();
            if (undoCommitPhase == UndoCommitPhase.APPENDED)
                undoCommitPhase = UndoCommitPhase.DURABLE;
            if (success != UndoExecPhase.IDLE)
                undoExecPhase = success;
            undoForceSuccessPhase = UndoExecPhase.IDLE;
            pendingUndoWalBytes = null;
            completeUndoResultBusinessAfterDurable(success);
            bridge.clearUndoTempPersistenceBlock();
        }, command -> bridge.dispatchPersistenceCallback(target, handle, command));
    }

    /** U33: shared RESULT durable business cleanup (sync force-only + async callback). */
    void completeUndoResultBusinessAfterDurable(UndoExecPhase successPhase) {
        if (!pendingUndoWalResultKind) return;
        pendingUndoResultRows = new ArrayList<>();
        if (successPhase == UndoExecPhase.PREPARE_PENDING) {
            if (!undoActiveGroup.isEmpty())
                undoExecPhase = UndoExecPhase.WORLD_REMOVE_READY;
            else if (undoWorkQueue.isEmpty() && !undoRecoveryActive)
                enterUndoDrainAfterResults();
        }
    }

    void handleUndoWalFailure(UndoWalException e, String stage) {
        handleUndoWalOutcome(e.outcome, stage, e);
    }

    void handleUndoWalOutcome(WalWriteOutcome outcome, String stage, Throwable cause) {
        if (outcome == WalWriteOutcome.TRUNCATION_FAILED) {
            // U42: freeze pending bytes / force-only so retries cannot bypass structural block.
            pendingUndoWalBytes = null;
            pendingOpenPrepareKeys = null;
            pendingOpenResultKeys = null;
            undoForceOnlyPending = false;
            undoForceSuccessPhase = UndoExecPhase.IDLE;
            bridge.blockWalRecovery("撤销 " + stage + " WAL 截断失败，已阻断");
            undoStatus = bridge.status = "撤销 " + stage + " 结构失败：" + SyncBridge.concise(cause);
            return;
        }
        if (outcome == WalWriteOutcome.APPENDED_NOT_DURABLE) {
            // U23: keep group/task + success phase; force-only restores business stage.
            undoForceOnlyPending = true;
            if (undoForceSuccessPhase == UndoExecPhase.IDLE) {
                undoForceSuccessPhase = switch (undoExecPhase) {
                    case BEGIN_PENDING -> UndoExecPhase.PREPARE_PENDING;
                    case PREPARE_PENDING -> UndoExecPhase.WORLD_REMOVE_READY;
                    case RESULT_PENDING -> UndoExecPhase.PREPARE_PENDING;
                    case COMMIT_PENDING -> UndoExecPhase.COMMIT_PENDING;
                    default -> undoExecPhase;
                };
            }
            if (undoExecPhase == UndoExecPhase.COMMIT_PENDING)
                undoCommitPhase = UndoCommitPhase.APPENDED;
            bridge.blockPersistence(SyncBridge.PersistenceBlockReason.WAL_FORCE, "撤销 " + stage + " force 失败，可仅重试 force");
            undoStatus = bridge.status = "撤销 " + stage + " force 失败：" + SyncBridge.concise(cause);
            return;
        }
        // NOT_APPENDED: keep pendingUndoWalBytes / pendingUndoResultRows for same-phase retry.
        bridge.blockPersistence(SyncBridge.PersistenceBlockReason.UNDO_LOG, "撤销 " + stage + " 追加失败：" + SyncBridge.concise(cause));
        undoStatus = bridge.status = "撤销 " + stage + " 追加失败：" + SyncBridge.concise(cause);
    }

    /**
     * U13/U26: rebuild Notice + history from durable undo_result.
     * Ownership is applied only by {@link BatchRecovery#collectOwnedDeltasInWalOrder} — never {@code bridge.owned.remove} here.
     */
    void rebuildUndoFromDurableResults(List<JsonObject> rows) {
        List<JsonObject> results = BatchRecovery.durableUndoResultsForRebuild(rows, bridge.ownedCheckpointLsn);
        if (results.isEmpty()) return;
        LinkedHashSet<String> undoIds = new LinkedHashSet<>();
        for (JsonObject row : results) {
            if (row.has("undo_id")) undoIds.add(row.get("undo_id").getAsString());
        }
        if (undoIds.size() > 1) {
            bridge.blockWalRecovery("多个未完成撤销事务，已阻断：" + undoIds);
            return;
        }
        String undoId = undoIds.isEmpty() ? null : undoIds.getFirst();
        if (undoId != null) {
            if (undoNotice == null) {
                ensureUndoNoticeTransaction();
                undoNotice.addProperty("undo_id", undoId);
            } else if (!undoId.equals(undoNotice.get("undo_id").getAsString())) {
                bridge.blockWalRecovery("撤销 Notice undo_id 与 WAL 不一致，已阻断");
                return;
            }
        } else {
            ensureUndoNoticeTransaction();
        }
        if (undoNotice != null && !undoIdentityMatchesWal(undoNotice)) {
            bridge.blockWalRecovery("撤销 Notice 身份与世界不一致，已阻断");
            return;
        }
        JsonArray positions = undoNotice.getAsJsonArray("positions");
        java.util.HashSet<String> seen = new java.util.HashSet<>();
        for (int i = 0; i < positions.size(); i++) {
            JsonArray p = positions.get(i).getAsJsonArray();
            seen.add(p.get(0).getAsInt() + "," + p.get(1).getAsInt() + "," + p.get(2).getAsInt());
        }
        for (JsonObject row : results) {
            if (!row.has("pos")) continue;
            BlockPos p = SyncBridge.pos(row.getAsJsonArray("pos"));
            String key = p.getX() + "," + p.getY() + "," + p.getZ();
            boolean removed = "REMOVED".equals(row.has("state") ? row.get("state").getAsString() : "")
                    || (row.has("owned_remove") && row.get("owned_remove").getAsBoolean());
            if (removed) {
                undoBlocks.remove(p);
                JsonObject hist = new JsonObject();
                hist.add("remove", SyncBridge.xyz(p));
                hist.addProperty("owned_removed", true);
                undoLogPending.add(hist);
                if (seen.add(key)) positions.add(SyncBridge.xyz(p));
            }
        }
        undoNoticeDirty = Math.max(undoNoticeDirty, positions.size() - undoNoticePersistedCount);
        undoCount = undoBlocks.size();
        bridge.ownedCount = bridge.owned.size();
        undoReconcilePending = true;
        if (undoPersistPhase == UndoPersistPhase.IDLE)
            undoPersistPhase = UndoPersistPhase.OWNED_WAL_PENDING;
        // U29: durable REMOVED but unsaved chunk still shows expected — finish AIR conservatively.
        finishChunkLagRemovals(results);
    }

    boolean undoIdentityMatchesWal(JsonObject notice) {
        if (notice == null) return true;
        if (notice.has("world_id") && bridge.worldId != null
                && !bridge.worldId.equals(notice.get("world_id").getAsString()))
            return false;
        if (notice.has("dimension") && bridge.level != null
                && !bridge.dimension().equals(notice.get("dimension").getAsString()))
            return false;
        return true;
    }

    /** U29: after durable REMOVED, finish AIR when world still shows expected (chunk save lag). */
    void finishChunkLagRemovals(List<JsonObject> results) {
        if (bridge.level == null || results == null) return;
        for (JsonObject row : results) {
            if (!row.has("pos") || !row.has("expected")) continue;
            boolean removed = "REMOVED".equals(row.has("state") ? row.get("state").getAsString() : "")
                    || (row.has("owned_remove") && row.get("owned_remove").getAsBoolean());
            if (!removed) continue;
            BlockPos p = SyncBridge.pos(row.getAsJsonArray("pos"));
            String expected = row.get("expected").getAsString();
            if (bridge.level.getBlockState(p).isAir()) continue;
            if (bridge.canModifyOwnedBlock(p, expected)) {
                if (!bridge.level.setBlockState(p, Blocks.AIR.getDefaultState(), 3)) continue;
                bridge.owned.remove(p);
                undoRemoved++;
            }
            // else: player/other change or unmanaged residual — never blind-delete / invent ownership
        }
    }

    /**
     * U14: seed cross-tick recovery from open PREPARE rows. Does not COMMIT.
     * Notice rebuild is separate from ownership reducer (U26/U27).
     */
    void seedUndoRecoveryFromWal() throws IOException {
        Path journal = bridge.batchWalFile();
        if (!Files.isRegularFile(journal)) return;
        List<String> lines = Files.readAllLines(journal, StandardCharsets.UTF_8);
        List<JsonObject> rows;
        try {
            rows = BatchRecovery.parseWalLines(lines, 0L);
        } catch (IllegalArgumentException e) {
            bridge.blockWalRecovery("批次 WAL 损坏，原文件已保留：" + SyncBridge.concise(e));
            throw new IOException(bridge.status, e);
        }
        try {
            BatchRecovery.UndoOpenScan scan = BatchRecovery.scanOpenUndo(rows);
            if (scan.incompleteCommitError != null) {
                bridge.blockWalRecovery("撤销事务不完整，已阻断：" + scan.incompleteCommitError);
                return;
            }
            // U48: rebuild open-PREPARE index from WAL only on seed/recovery.
            rebuildOpenUndoPrepareKeys(scan.openPrepares);
            LinkedHashSet<String> openIds = new LinkedHashSet<>();
            for (JsonObject prep : scan.openPrepares) {
                if (prep.has("undo_id")) openIds.add(prep.get("undo_id").getAsString());
            }
            List<JsonObject> rebuildRows = BatchRecovery.durableUndoResultsForRebuild(rows, bridge.ownedCheckpointLsn);
            for (JsonObject row : rebuildRows) {
                if (row.has("undo_id")) openIds.add(row.get("undo_id").getAsString());
            }
            if (openIds.size() > 1) {
                bridge.blockWalRecovery("多个未完成撤销事务，已阻断：" + openIds);
                return;
            }
            rebuildUndoFromDurableResults(rows);
            if (bridge.walRecoveryBlocked) return;
            undoRecoveryQueue.clear();
            undoRecoveryQueue.addAll(scan.openPrepares);
            // U08: recovery shares chunk-ordered windowing with live undo.
            rebuildUndoChunkOrderFromRecovery();
            undoRecoveryActive = !undoRecoveryQueue.isEmpty();
            if (undoRecoveryActive) {
                undoExecPhase = UndoExecPhase.WORLD_REMOVE_READY;
                String resumeUndoId = undoRecoveryQueue.peek().has("undo_id")
                        ? undoRecoveryQueue.peek().get("undo_id").getAsString() : null;
                if (resumeUndoId != null) {
                    if (undoNotice == null) {
                        ensureUndoNoticeTransaction();
                        undoNotice.addProperty("undo_id", resumeUndoId);
                    } else if (!resumeUndoId.equals(undoNotice.get("undo_id").getAsString())) {
                        bridge.blockWalRecovery("撤销恢复 undo_id 与 Notice 不一致，已阻断");
                        clearUndoRecoveryState();
                        return;
                    }
                    if (undoRecoveryQueue.peek().has("group_id"))
                        undoGroupId = undoRecoveryQueue.peek().get("group_id").getAsString();
                    // U40: if WAL already has COMMIT for this id, never re-append.
                    if (walHasUndoCommit(rows, resumeUndoId))
                        undoCommitPhase = UndoCommitPhase.DURABLE;
                }
                undoStatus = bridge.status = "撤销恢复进行中：待处理 " + undoRecoveryQueue.size();
            } else if (undoNotice != null && undoReconcilePending) {
                undoExecPhase = UndoExecPhase.COMMIT_PENDING;
                if (undoNotice.has("undo_id") && walHasUndoCommit(rows, undoNotice.get("undo_id").getAsString()))
                    undoCommitPhase = UndoCommitPhase.DURABLE;
                if (undoPersistPhase == UndoPersistPhase.IDLE)
                    undoPersistPhase = UndoPersistPhase.OWNED_WAL_PENDING;
            } else if (undoNotice != null && undoNotice.has("undo_id")
                    && walHasUndoCommit(rows, undoNotice.get("undo_id").getAsString())) {
                // U40: notice pending with durable COMMIT — skip re-append.
                undoCommitPhase = UndoCommitPhase.DURABLE;
            }
        } catch (RuntimeException e) {
            // D12-02: JSON-legal but semantically malformed undo rows must quarantine like D10-02,
            // not crash prepareWorld on every world entry.
            failClosedMalformedUndo("malformed undo WAL row", e);
        }
    }

    private void clearUndoRecoveryState() {
        undoRecoveryQueue.clear();
        undoRemainingByChunk.clear();
        undoChunkOrder.clear();
        undoRecoveryActive = false;
    }

    /**
     * D12-02 / R14-04 / R13-01: fail-closed for malformed undo WAL or recovery rows.
     * Freezes notice send, clears open PREPARE keys / send-capable exec, then quarantines.
     */
    private void failClosedMalformedUndo(String quarantinePrefix, Throwable cause) {
        clearUndoRecoveryState();
        freezeUndoNoticeSend();
        // R13-01: demote any leftover exec/commit so COMMIT/send gates cannot fire.
        undoExecPhase = UndoExecPhase.IDLE;
        undoCommitPhase = UndoCommitPhase.NOT_WRITTEN;
        String detail = cause != null ? SyncBridge.concise(cause) : String.valueOf(quarantinePrefix);
        // R13-04: block first — quarantine IOException must not skip fail-closed.
        bridge.blockWalRecovery("撤销日志结构异常，已隔离：" + detail);
        try {
            bridge.quarantineBatchWal(quarantinePrefix + ": " + detail);
        } catch (IOException quarantineError) {
            SU2MC.LOGGER.warn("Undo WAL quarantine failed after block: {}",
                    SyncBridge.concise(quarantineError));
        }
    }

    /**
     * R14-04: PREPARE/recovery rows need a 3-number pos and string expected before SyncBridge.pos.
     */
    static boolean isWellFormedUndoPrep(JsonObject prep) {
        if (prep == null || !prep.has("pos") || !prep.has("expected")) return false;
        if (!prep.get("pos").isJsonArray()) return false;
        JsonArray pos = prep.getAsJsonArray("pos");
        if (pos.size() != 3) return false;
        for (int i = 0; i < 3; i++) {
            if (!pos.get(i).isJsonPrimitive() || !pos.get(i).getAsJsonPrimitive().isNumber())
                return false;
        }
        return prep.get("expected").isJsonPrimitive()
                && prep.get("expected").getAsJsonPrimitive().isString();
    }

    /** R13-01: keep notice for forensics but never promote/send while WAL is fail-closed. */
    void freezeUndoNoticeSend() {
        if (undoPersistPhase == UndoPersistPhase.READY_TO_SEND)
            undoPersistPhase = UndoPersistPhase.IDLE;
        // R13-01 leftovers: open PREPARE keys / send-capable exec must not survive fail-closed.
        openUndoPrepareKeys.clear();
        pendingOpenPrepareKeys = null;
        pendingOpenResultKeys = null;
        if (undoExecPhase == UndoExecPhase.READY_TO_SEND
                || undoExecPhase == UndoExecPhase.COMMIT_PENDING
                || undoExecPhase == UndoExecPhase.ACKED)
            undoExecPhase = UndoExecPhase.IDLE;
    }

    /** U40: durable undo_commit present for undo_id. */
    static boolean walHasUndoCommit(List<JsonObject> rows, String undoId) {
        if (rows == null || undoId == null || undoId.isEmpty()) return false;
        for (JsonObject row : rows) {
            if (!row.has("type") || !"undo_commit".equals(row.get("type").getAsString())) continue;
            if (row.has("undo_id") && undoId.equals(row.get("undo_id").getAsString()))
                return true;
        }
        return false;
    }

    /** Reflective GameTest alias — seeds recovery queue (U14). */
    @Deprecated
    void resumeIncompleteUndoFromWal() throws IOException {
        seedUndoRecoveryFromWal();
        // One opportunistic tick for already-loaded chunks (tests); cold chunks wait for tick().
        if (undoRecoveryActive) undoRecoveryTick();
    }

    /** U14/U28: process recovery queue; retain RESULT rows on the transaction list. */
    void undoRecoveryTick() {
        if (!undoRecoveryActive && undoRecoveryQueue.isEmpty()) return;
        // E30-D3.1: recovery that writes blocks requires undo admission (not bridge.userPaused).
        if (!bridge.allowsUndoWorldMutation()) return;
        // U34: at most one RESULT persistence task while recovering.
        if (bridge.forceInFlight() || undoDiskBusy()) return;
        undoRecoveryActive = true;
        long deadline = System.nanoTime() + bridge.worldMutateBudgetNanos;
        int processed = 0;
        while (!undoRecoveryQueue.isEmpty() && processed < 256 && System.nanoTime() < deadline) {
            JsonObject prep = undoRecoveryQueue.peek();
            // R14-04: type-check before SyncBridge.pos / getAsString — fail-closed, do not tick-crash.
            if (!isWellFormedUndoPrep(prep)) {
                failClosedMalformedUndo("malformed undo recovery row",
                        new IllegalArgumentException("undo recovery prep missing typed pos/expected"));
                return;
            }
            BlockPos p;
            try {
                p = SyncBridge.pos(prep.getAsJsonArray("pos"));
            } catch (RuntimeException e) {
                failClosedMalformedUndo("malformed undo recovery row", e);
                return;
            }
            if (!bridge.ensureImportChunk(p)) {
                if (bridge.chunkLoadFailed) {
                    bridge.blockPersistence(SyncBridge.PersistenceBlockReason.CHUNK_LOAD, "撤销恢复区块加载失败，可重试");
                    return;
                }
                break;
            }
            undoRecoveryQueue.poll();
            processed++;
            String expected = prep.get("expected").getAsString();
            boolean removedOwned;
            try {
                removedOwned = applyUndoPreparedTarget(p, expected);
            } catch (IllegalStateException e) {
                undoRecoveryQueue.addFirst(prep);
                bridge.blockPersistence(SyncBridge.PersistenceBlockReason.OTHER, e.getMessage());
                undoStatus = bridge.status = e.getMessage();
                return;
            }
            // U50: recovery target completed.
            bridge.decChunkCount(undoRemainingByChunk, ChunkImportScheduler.chunkOf(p));
            // U28: transaction-bridge.level retention — not a local list lost on early return.
            pendingUndoResultRows.add(buildUndoResultRow(p, expected, removedOwned));
            if (pendingUndoResultRows.size() >= bridge.walGroupSize) {
                if (!flushRecoveryResults()) return;
            }
        }
        if (!pendingUndoResultRows.isEmpty() && !flushRecoveryResults()) return;
        undoCount = undoBlocks.size();
        bridge.ownedCount = bridge.owned.size();
        if (undoRecoveryQueue.isEmpty() && pendingUndoResultRows.isEmpty() && !undoForceOnlyPending
                && pendingUndoWalBytes == null) {
            undoRecoveryActive = false;
            bridge.releaseImportChunk();
            undoExecPhase = UndoExecPhase.COMMIT_PENDING;
            undoStatus = bridge.status = "撤销恢复完成：移除 " + undoRemoved + "，保留已变更 " + undoPreserved;
            if (undoPersistPhase == UndoPersistPhase.IDLE)
                undoPersistPhase = UndoPersistPhase.OWNED_WAL_PENDING;
            maybeAdvanceUndoPersistAfterWork();
        } else {
            undoStatus = bridge.status = "撤销恢复进行中：待处理 " + undoRecoveryQueue.size();
        }
    }

    boolean flushRecoveryResults() {
        if (pendingUndoResultRows.isEmpty()) return true;
        if (bridge.forceInFlight() || undoDiskBusy()) return false;
        List<JsonObject> snapshot = new ArrayList<>(pendingUndoResultRows);
        try {
            durableUndoWalAppend(snapshot, true, UndoExecPhase.WORLD_REMOVE_READY);
            // U34: do not clear rows or continue recovery until durable callback.
            return pendingUndoWalBytes == null && !undoForceOnlyPending && !bridge.forceInFlight();
        } catch (UndoWalException e) {
            // rows already on pendingUndoResultRows (U28)
            handleUndoWalFailure(e, "RESULT");
            return false;
        } catch (IOException e) {
            bridge.blockPersistence(SyncBridge.PersistenceBlockReason.UNDO_LOG, "撤销恢复 RESULT 落盘失败：" + SyncBridge.concise(e));
            return false;
        }
    }

    /**
     * Advance undo persistence: OWNED_WAL → HISTORY → NOTICE(+COMMIT tri-state) → READY_TO_SEND.
     * U24/U25: COMMIT only via {@link #canWriteUndoCommit}; never re-append after APPENDED.
     */
    boolean advanceUndoPersist() {
        // U51: structural disk damage must freeze all Undo persist advances (not only undoTick).
        if (undoDiskStructurallyBlocked()) return false;
        if (undoExecPhase != UndoExecPhase.COMMIT_PENDING && undoExecPhase != UndoExecPhase.READY_TO_SEND
                && undoPersistPhase != UndoPersistPhase.OWNED_WAL_PENDING
                && undoPersistPhase != UndoPersistPhase.HISTORY_PENDING
                && undoPersistPhase != UndoPersistPhase.NOTICE_PENDING) {
            return false;
        }
        if (undoRecoveryActive || !undoRecoveryQueue.isEmpty() || undoRunning
                || !pendingUndoResultRows.isEmpty() || undoForceOnlyPending
                || pendingUndoWalBytes != null || !undoActiveGroup.isEmpty()) {
            return false;
        }
        try {
            while (undoPersistPhase != UndoPersistPhase.IDLE
                    && undoPersistPhase != UndoPersistPhase.READY_TO_SEND) {
                switch (undoPersistPhase) {
                    case OWNED_WAL_PENDING -> {
                        if (!flushPendingUndoOwnedWal())
                            throw new IOException(bridge.status != null ? bridge.status : "undo owned_delta flush failed");
                        undoPersistPhase = UndoPersistPhase.HISTORY_PENDING;
                    }
                    case HISTORY_PENDING -> {
            flushUndoLog();
                        undoPersistPhase = UndoPersistPhase.NOTICE_PENDING;
                    }
                    case NOTICE_PENDING -> {
                        if (undoNoticeDirty > 0 || (undoNotice != null && undoNotice.has("positions")
                                && !undoNotice.getAsJsonArray("positions").isEmpty()
                                && undoNoticePersistedCount != undoNotice.getAsJsonArray("positions").size()))
                            persistUndoNoticeDelta();
                        if (!writeUndoCommitIfNeeded())
                            return false;
                        try {
                            bridge.writeOwnedCheckpoint();
                        } catch (IOException cpErr) {
                            bridge.checkpointMaintenancePending = true;
                            bridge.checkpointMaintenanceError = SyncBridge.concise(cpErr);
                            bridge.checkpointRetryFailures++;
                            bridge.nextCheckpointRetryAt = System.currentTimeMillis() + bridge.checkpointRetryBackoffMs();
                            bridge.blockPersistence(SyncBridge.PersistenceBlockReason.CHECKPOINT, "撤销后检查点提交失败：" + SyncBridge.concise(cpErr));
                        }
                        bridge.writeState(bridge.pendingBatch);
                        undoPersistPhase = UndoPersistPhase.READY_TO_SEND;
                        undoExecPhase = UndoExecPhase.READY_TO_SEND;
                        undoOwnedWalBlocked = false;
                    }
                    default -> {
                        return undoPersistPhase == UndoPersistPhase.READY_TO_SEND;
                    }
                }
            }
            return undoPersistPhase == UndoPersistPhase.READY_TO_SEND;
        } catch (UndoWalException e) {
            handleUndoWalFailure(e, "COMMIT");
            return false;
        } catch (IOException e) {
            undoOwnedWalBlocked = !pendingUndoOwnedWal.isEmpty()
                    || undoPersistPhase == UndoPersistPhase.OWNED_WAL_PENDING;
            bridge.blockPersistence(SyncBridge.PersistenceBlockReason.UNDO_LOG, bridge.status);
            if (bridge.batchWalDirty) {
                try { bridge.forceBatchWal(); } catch (IOException ignored) { /* keep pause below */ }
            }
            undoStatus = bridge.status = "撤销持久化停在 " + undoPersistPhase + "：" + SyncBridge.concise(e);
            return false;
        }
    }

    /** U24/U25/U31: write COMMIT once; only success callback sets DURABLE. */
    boolean writeUndoCommitIfNeeded() throws IOException {
        if (undoNotice == null || !undoNotice.has("undo_id")) return true;
        if (undoCommitPhase == UndoCommitPhase.DURABLE) return true;
        if (undoCommitPhase == UndoCommitPhase.APPENDED) {
            undoForceOnlyPending = true;
            undoForceSuccessPhase = UndoExecPhase.COMMIT_PENDING;
            retryUndoForceOnly();
            return undoCommitPhase == UndoCommitPhase.DURABLE;
        }
        if (!canWriteUndoCommit()) return false;
        if (bridge.forceInFlight() || undoDiskBusy() || undoDiskStructurallyBlocked()) return false;
        // U48: in-memory open-PREPARE index (no hot-path full WAL scan).
        if (!openUndoPrepareKeys.isEmpty())
            return false;
        JsonObject commit = new JsonObject();
        commit.addProperty("type", "undo_commit");
        commit.addProperty("undo_id", undoNotice.get("undo_id").getAsString());
        if (undoGroupId != null) commit.addProperty("group_id", undoGroupId);
        durableUndoWalAppend(List.of(commit), false, UndoExecPhase.COMMIT_PENDING);
        // U31: never treat async submit return as DURABLE — only onUndoWalDurable may set it.
        return undoCommitPhase == UndoCommitPhase.DURABLE;
    }

    /** U48: rebuild open PREPARE keys from durable open rows (seed/recovery only). */
    void rebuildOpenUndoPrepareKeys(List<JsonObject> openPrepares) {
        openUndoPrepareKeys.clear();
        pendingOpenPrepareKeys = null;
        pendingOpenResultKeys = null;
        if (openPrepares == null) return;
        for (JsonObject prep : openPrepares) {
            String key = undoPrepareKey(prep);
            if (key != null) openUndoPrepareKeys.add(key);
        }
    }

    void recordUndo(BlockPos p,String id,JsonObject source) {
        String stamp=source==null?"manual":source.get("session_id").getAsString()+":"+source.get("revision").getAsInt();
        if(!stamp.equals(undoStamp)) {
            undoBlocks.clear(); undoStamp=stamp; undoLogPending.clear(); resetUndoLog=true;
            JsonObject header=new JsonObject(); header.addProperty("stamp",stamp); undoLogPending.add(header);
        }
        undoBlocks.put(p.toImmutable(),id); undoCount=undoBlocks.size();
        JsonObject row=new JsonObject(); row.add("pos",SyncBridge.xyz(p)); row.addProperty("block",id); undoLogPending.add(row);
    }

    void updateUndoExpected(BlockPos p, String id) {
        if(!undoBlocks.containsKey(p)) return;
        undoBlocks.put(p.toImmutable(), id);
        JsonObject row=new JsonObject(); row.add("pos",SyncBridge.xyz(p)); row.addProperty("block",id); undoLogPending.add(row);
    }

    void removeUndo(BlockPos p) {
        if(undoBlocks.remove(p)==null) return;
        undoCount=undoBlocks.size();
        JsonObject removed=new JsonObject(); removed.add("remove",SyncBridge.xyz(p)); undoLogPending.add(removed);
    }

    /** U08: stable spatial chunk order for undo / recovery prefetch window. */
    final List<ChunkPos> undoChunkOrder = new ArrayList<>();
    /** U50: remaining undo targets per chunk (work + active + recovery). */
    final Map<ChunkPos, Integer> undoRemainingByChunk = new LinkedHashMap<>();

    /** Undo ownership deltas waiting for Batch WAL append. */
    final List<JsonObject> pendingUndoOwnedWal = new ArrayList<>();
    /** True while pendingUndoOwnedWal could not be flushed — blocks notice/bind/checkpoint. */
    boolean undoOwnedWalBlocked;
    /** C02: undo persistence stages before Core /v1/undo is allowed. */
    enum UndoPersistPhase {
        IDLE,
        OWNED_WAL_PENDING,
        HISTORY_PENDING,
        NOTICE_PENDING,
        READY_TO_SEND
    }
    UndoPersistPhase undoPersistPhase = UndoPersistPhase.IDLE;

    int undoNoticeDirty; // positions added since last notice persist
    boolean undoNoticeFileCleanupPending;
    boolean undoEpochResync; // clamp notice epoch after Core rebuild / ahead-epoch 400
    String lastConfirmedUndoId; // durable ACK identity; journal with same id is orphan

    boolean undoWindowActive() {
        return undoRunning || undoRecoveryActive || !undoRecoveryQueue.isEmpty()
                || !undoWorkQueue.isEmpty() || !undoActiveGroup.isEmpty()
                || undoExecPhase == UndoExecPhase.PREPARE_PENDING
                || undoExecPhase == UndoExecPhase.WORLD_REMOVE_READY
                || undoExecPhase == UndoExecPhase.RESULT_PENDING;
    }

    /** U50: O(1) remaining-work probe via per-chunk index (no full queue scans). */
    boolean undoChunkHasRemainingWork(ChunkPos c) {
        if (c == null) return false;
        return undoRemainingByChunk.getOrDefault(c, 0) > 0;
    }

    ChunkPos nextUndoChunkFocus() {
        for (ChunkPos c : undoChunkOrder) {
            if (undoChunkHasRemainingWork(c)) return c;
        }
        return null;
    }

    void syncUndoImportWindow(ChunkPos focusChunk) {
        if (focusChunk != null && !undoChunkHasRemainingWork(focusChunk)) {
            ChunkPos promoted = nextUndoChunkFocus();
            if (promoted == null) {
                // Keep tickets until enterUndoDrainAfterResults / finish explicitly releases.
                bridge.windowSyncedFocus = null;
                bridge.syncImportChunkAlias();
                return;
            }
            focusChunk = promoted;
        }
        List<ChunkPos> protectedChunks = new ArrayList<>();
        if (focusChunk != null) protectedChunks.add(focusChunk);
        for (ChunkPos c : undoChunkOrder) {
            if (focusChunk != null && c.equals(focusChunk)) break;
            if (undoChunkHasRemainingWork(c)) protectedChunks.add(c);
        }
        List<ChunkPos> ahead = new ArrayList<>();
        boolean pastFocus = focusChunk == null || !undoChunkHasRemainingWork(focusChunk);
        for (ChunkPos c : undoChunkOrder) {
            if (!undoChunkHasRemainingWork(c)) continue;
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

    void onSegmentedUndoSuccess(JsonObject reply) {
        confirmUndoFromCore(reply, bridge.payloadUndoNotice);
        bridge.payloadUndoNotice = null;
        bridge.clearPayloadContext();
    }

    /** Shared success path for direct /v1/undo and segmented /v1/undo/commit. */
    void confirmUndoFromCore(JsonObject reply, JsonObject notice) {
        bridge.readCounts(reply);
        if (notice != null && notice.has("undo_id"))
            lastConfirmedUndoId = notice.get("undo_id").getAsString();
        JsonObject keep = notice;
        undoNotice = null;
        undoNoticePersistedCount = 0;
        undoNoticeDirty = 0;
        undoEpochResync = false;
        // Clear before save so a crash/restart cannot revive a confirmed undo as pending.
        undoReconcilePending = false;
        try { bridge.saveWorldMetadata(); }
        catch (IOException e) {
            undoNotice = keep;
            if (keep != null && keep.has("positions"))
                undoNoticePersistedCount = keep.getAsJsonArray("positions").size();
            undoReconcilePending = true;
            bridge.status = "撤销已确认但状态保存失败：" + SyncBridge.concise(e);
            return;
        }
        try {
            Files.deleteIfExists(undoNoticeFile());
            undoNoticeFileCleanupPending = false;
            undoNoticeCleanupUndoId = null;
        } catch (IOException e) {
            // U45: bind cleanup to the confirmed undo_id.
            undoNoticeFileCleanupPending = true;
            undoNoticeCleanupUndoId = lastConfirmedUndoId;
            bridge.status = "撤销已确认，通知文件待清理：" + SyncBridge.concise(e);
        }
        // U37: enter ACKED so canStartUndo() accepts the next undo.
        finishUndoTransaction(UndoExecPhase.ACKED);
    }

    /**
     * U37: clear transaction fields and enter terminal phase after Core ACK (or empty-notice clear).
     */
    void finishUndoTransaction(UndoExecPhase terminal) {
        undoRunning = false;
        undoRequested = false;
        undoForceOnlyPending = false;
        pendingUndoWalBytes = null;
        pendingOpenPrepareKeys = null;
        pendingOpenResultKeys = null;
        openUndoPrepareKeys.clear();
        undoActiveGroup = new ArrayList<>();
        pendingUndoResultRows = new ArrayList<>();
        undoForceSuccessPhase = UndoExecPhase.IDLE;
        undoCommitPhase = UndoCommitPhase.NOT_WRITTEN;
        undoPersistPhase = UndoPersistPhase.IDLE;
        undoExecPhase = terminal == null ? UndoExecPhase.IDLE : terminal;
        undoChunkOrder.clear();
        undoRemainingByChunk.clear();
        // U43: idempotent ticket release after world work / ACK.
        bridge.releaseImportChunk();
    }

    void handleUndoFailure(String detail) {
        String lower = detail.toLowerCase(Locale.ROOT);
        if (lower.contains("non-empty") || lower.contains("must be a non-empty")) {
            clearUndoNotice();
            bridge.clearPayloadContext();
            bridge.payloadUndoNotice = null;
            bridge.status = "撤销通知为空，已丢弃";
        } else if (lower.contains("epoch is ahead")) {
            // Keep deletions; rebind then clamp epoch — do not erase evidence.
            undoEpochResync = true;
            bridge.clearPayloadContext();
            // Restore notice into send queue if segmented path held it aside.
            if (bridge.payloadUndoNotice != null) {
                undoNotice = bridge.payloadUndoNotice;
                bridge.payloadUndoNotice = null;
            }
            bridge.connected = false;
            bridge.automaticConnect = true;
            bridge.nextConnect = 0;
            bridge.status = "撤销 epoch 超前，保留通知并重新绑定…";
        } else {
            if (bridge.payloadUndoNotice != null) {
                undoNotice = bridge.payloadUndoNotice;
                bridge.payloadUndoNotice = null;
            }
            bridge.clearPayloadContext();
            quarantineUndoNotice(detail);
            bridge.status = "撤销通知被拒绝，已隔离保留：" + detail;
        }
        bridge.reachable = true;
        bridge.nextPoll = 0;
    }

    /** U44: undo_ids whose committed WAL span must survive compact until Core ACK. */
    List<String> currentProtectUndoIds() {
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        if (undoNotice != null && undoNotice.has("undo_id")
                && (undoReconcilePending
                || undoExecPhase == UndoExecPhase.READY_TO_SEND
                || undoExecPhase == UndoExecPhase.COMMIT_PENDING
                || undoExecPhase == UndoExecPhase.ACKED
                || undoPersistPhase == UndoPersistPhase.READY_TO_SEND
                || undoPersistPhase == UndoPersistPhase.NOTICE_PENDING)) {
            ids.add(undoNotice.get("undo_id").getAsString());
        }
        return ids.isEmpty() ? null : List.copyOf(ids);
    }

    /**
     * Flush pending undo owned_delta rows; leave queue intact on failure (T05).
     * L06: hot-path no longer enqueues deltas (RESULT-backed); empty queue is the common case.
     */
    boolean flushPendingUndoOwnedWal() {
        if (pendingUndoOwnedWal.isEmpty()) {
            undoOwnedWalBlocked = false;
            return true;
        }
        try {
            bridge.appendBatchWalGroup(new ArrayList<>(pendingUndoOwnedWal), true, true);
            pendingUndoOwnedWal.clear();
            undoOwnedWalBlocked = false;
            return true;
        } catch (IOException e) {
            undoOwnedWalBlocked = true;
            bridge.blockPersistence(SyncBridge.PersistenceBlockReason.UNDO_LOG, "撤销所有权尚未落盘：" + SyncBridge.concise(e));
            return false;
        }
    }

    void flushUndoLog() throws IOException {
        Path log=bridge.stateFile.resolveSibling("su2mc-undo.jsonl");
        if(undoStamp!=null && !resetUndoLog && Files.notExists(log)) {
            SU2MC.LOGGER.warn("Missing undo journal {}; rebuilding from in-memory history",log);
            List<JsonObject> rebuilt=new ArrayList<>();
            JsonObject header=new JsonObject(); header.addProperty("stamp",undoStamp); rebuilt.add(header);
            for(var entry:undoBlocks.entrySet()) {
                JsonObject row=new JsonObject(); row.add("pos",SyncBridge.xyz(entry.getKey())); row.addProperty("block",entry.getValue()); rebuilt.add(row);
            }
            rebuilt.addAll(undoLogPending);
            undoLogPending.clear(); undoLogPending.addAll(rebuilt); resetUndoLog=true;
        }
        if(undoLogPending.isEmpty()) return;
        long started = System.nanoTime();
        StringBuilder text=new StringBuilder(); for(var row:undoLogPending) text.append(row.toString()).append('\n');
        if(resetUndoLog) Files.writeString(log,text,StandardCharsets.UTF_8,StandardOpenOption.CREATE,StandardOpenOption.TRUNCATE_EXISTING);
        else Files.writeString(log,text,StandardCharsets.UTF_8,StandardOpenOption.CREATE,StandardOpenOption.APPEND);
        try(var channel=FileChannel.open(log,StandardOpenOption.WRITE)) { channel.force(true); }
        bridge.perf.addUndoLogBytes(text.length());
        undoLogPending.clear(); resetUndoLog=false;
        bridge.perf.addUndoForceCall();
        long elapsed = System.nanoTime() - started;
        bridge.perf.recordNanos(McPerfStats.UNDO_LOG, elapsed);
        bridge.perf.recordNanos(McPerfStats.UNDO_HISTORY, elapsed);
    }

    Path undoNoticeFile() {
        return bridge.stateFile.resolveSibling("su2mc-undo-notice.jsonl");
    }

    void reconcileUndoOwnership(Path journal, long checkpoint) throws IOException {
        if(checkpoint<0 || checkpoint>Files.size(journal)) {
            SU2MC.LOGGER.warn("Undo journal checkpoint no longer matches {}; preserving ownership",journal);
            return;
        }
        bridge.readJournal(journal,checkpoint,row->{
            if(row.has("remove") && row.has("owned_removed") && row.get("owned_removed").getAsBoolean())
                bridge.owned.remove(SyncBridge.pos(row.getAsJsonArray("remove")));
        });
    }

    void ensureUndoNoticeTransaction() {
        if (undoNotice != null) return;
        // U45: attempt cleanup before allocating a new undo_id (disk write still gated in persist).
        if (undoNoticeFileCleanupPending && undoNoticeCleanupUndoId != null)
            tryRetryUndoNoticeFileCleanup();
        bridge.payloadOversized = false;
        bridge.payloadSendTerminal = false;
        undoReconcilePending = true;
        undoNotice = new JsonObject();
        undoNotice.addProperty("undo_id", UUID.randomUUID().toString());
        undoNotice.addProperty("epoch", bridge.revokeEpoch);
        if (bridge.worldId != null) undoNotice.addProperty("world_id", bridge.worldId);
        if (bridge.level != null) undoNotice.addProperty("dimension", bridge.dimension());
        undoNotice.add("positions", new JsonArray());
    }

    void clearUndoNotice() {
        String cleanupId = undoNotice != null && undoNotice.has("undo_id")
                ? undoNotice.get("undo_id").getAsString() : undoNoticeCleanupUndoId;
        undoNotice = null;
        undoNoticePersistedCount = 0;
        undoNoticeDirty = 0;
        undoEpochResync = false;
        undoReconcilePending = false;
        finishUndoTransaction(UndoExecPhase.IDLE);
        try {
            if (bridge.stateFile != null) Files.deleteIfExists(undoNoticeFile());
            undoNoticeFileCleanupPending = false;
            undoNoticeCleanupUndoId = null;
        } catch (IOException ignored) {
            undoNoticeFileCleanupPending = bridge.stateFile != null;
            undoNoticeCleanupUndoId = cleanupId;
        }
    }

    void tryRetryUndoNoticeFileCleanup() {
        if (!undoNoticeFileCleanupPending || bridge.stateFile == null) return;
        Path journal = undoNoticeFile();
        try {
            if (!Files.isRegularFile(journal)) {
            undoNoticeFileCleanupPending = false;
                undoNoticeCleanupUndoId = null;
                return;
            }
            // U45: only delete when file identity matches pending cleanup undo_id (or absent).
            if (undoNoticeCleanupUndoId != null) {
                String text = Files.readString(journal, StandardCharsets.UTF_8).trim();
                if (!text.isEmpty()) {
                    JsonObject row = JsonParser.parseString(text.lines().findFirst().orElse(text)).getAsJsonObject();
                    if (row.has("undo_id")
                            && !undoNoticeCleanupUndoId.equals(row.get("undo_id").getAsString())) {
                        // Different notice owns the file — drop stale cleanup flag.
                        undoNoticeFileCleanupPending = false;
                        undoNoticeCleanupUndoId = null;
                        return;
                    }
                }
            }
            Files.deleteIfExists(journal);
            undoNoticeFileCleanupPending = false;
            undoNoticeCleanupUndoId = null;
        } catch (IOException | RuntimeException ignored) { /* retry next tick */ }
    }

    /** Isolate a non-empty rejected notice for forensics; clear the send queue. */
    void quarantineUndoNotice(String reason) {
        Path journal = bridge.stateFile == null ? null : undoNoticeFile();
        JsonObject keep = undoNotice;
        undoNotice = null;
        undoNoticePersistedCount = 0;
        undoNoticeDirty = 0;
        undoEpochResync = false;
        // Keep generation blocked until Core confirms a later successful undo.
        undoReconcilePending = true;
        // Reset execution/persist phases so a later undo can actually start to reconcile with Core.
        undoExecPhase = UndoExecPhase.IDLE;
        undoCommitPhase = UndoCommitPhase.NOT_WRITTEN;
        undoPersistPhase = UndoPersistPhase.IDLE;
        if (journal != null && Files.isRegularFile(journal)) {
            try {
                Path isolated = journal.resolveSibling("su2mc-undo-notice.quarantine." + System.currentTimeMillis() + ".jsonl");
                try {
                    Files.move(journal, isolated, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(journal, isolated, StandardCopyOption.REPLACE_EXISTING);
                }
                SU2MC.LOGGER.warn("Quarantined undo notice ({}): {} -> {}", reason, journal, isolated);
            } catch (IOException e) {
                SU2MC.LOGGER.warn("Could not quarantine undo notice: {}", SyncBridge.concise(e));
            }
        } else if (keep != null && bridge.stateFile != null) {
            try {
                Path isolated = bridge.stateFile.resolveSibling("su2mc-undo-notice.quarantine." + System.currentTimeMillis() + ".jsonl");
                Files.writeString(isolated, keep.toString() + '\n', StandardCharsets.UTF_8);
            } catch (IOException ignored) { /* memory already cleared from send queue */ }
        }
        undoNoticeFileCleanupPending = false;
        undoNoticeCleanupUndoId = null;
        if (bridge.stateFile != null) {
            try { bridge.saveWorldMetadata(); }
            catch (IOException e) { SU2MC.LOGGER.warn("Could not persist undo reconcile pending: {}", SyncBridge.concise(e)); }
        }
    }

    void loadUndoNotice(boolean stateHasUndoNotice) throws IOException {
        Path journal = undoNoticeFile();
        JsonObject fromState = undoNotice;
        JsonObject fromJournal = null;
        JsonArray legacyPositions = new JsonArray();
        Set<BlockPos> seen = new HashSet<>();
        if (Files.isRegularFile(journal)) {
            final JsonObject[] latest = {null};
            bridge.readJournal(journal, row -> {
                if (row.has("positions") && row.has("epoch")) {
                    latest[0] = row;
                } else if (row.has("pos")) {
                    JsonArray entry = row.getAsJsonArray("pos");
                    if (seen.add(SyncBridge.pos(entry))) legacyPositions.add(entry);
                } else {
                    throw new IllegalArgumentException("Invalid undo notice row");
                }
            });
            fromJournal = latest[0];
            // Only drop a journal when Core already confirmed this exact undo_id.
            if (!stateHasUndoNotice && fromState == null && fromJournal != null
                    && fromJournal.has("undo_id")
                    && fromJournal.get("undo_id").getAsString().equals(lastConfirmedUndoId)) {
                try { Files.deleteIfExists(journal); }
                catch (IOException e) { undoNoticeFileCleanupPending = true; }
                undoNotice = null;
                undoNoticePersistedCount = 0;
                return;
            }
            // Snapshot missing undo_notice but journal has an unconfirmed notice — restore (crash window).
            if (!stateHasUndoNotice && fromState == null && fromJournal != null) {
                JsonArray loaded = fromJournal.has("positions") ? fromJournal.getAsJsonArray("positions") : null;
                if (loaded != null && !loaded.isEmpty()) {
                    undoNotice = fromJournal.deepCopy();
                    if (!undoNotice.has("undo_id")) undoNotice.addProperty("undo_id", UUID.randomUUID().toString());
                    undoNoticePersistedCount = loaded.size();
                    undoReconcilePending = true;
                    return;
                }
            }
        }
        if (fromJournal != null) {
            JsonArray loaded = fromJournal.has("positions") ? fromJournal.getAsJsonArray("positions") : null;
            if (loaded == null || loaded.isEmpty()) {
                clearUndoNotice();
                return;
            }
            undoNotice = fromJournal.deepCopy();
            if (!undoNotice.has("undo_id")) undoNotice.addProperty("undo_id", UUID.randomUUID().toString());
            undoNoticePersistedCount = loaded.size();
            undoNoticeDirty = 0;
            undoReconcilePending = true;
            return;
        }
        JsonArray positions = new JsonArray();
        seen.clear();
        // Journal order first, then unpersisted state entries (legacy merge contract).
        for (JsonElement element : legacyPositions) {
            JsonArray entry = element.getAsJsonArray();
            if (seen.add(SyncBridge.pos(entry))) positions.add(entry);
        }
        if (fromState != null && fromState.has("positions")) {
            for (JsonElement element : fromState.getAsJsonArray("positions")) {
                JsonArray entry = element.getAsJsonArray();
                if (seen.add(SyncBridge.pos(entry))) positions.add(entry);
            }
        }
        if (positions.isEmpty()) { clearUndoNotice(); return; }
        undoNotice = new JsonObject();
        if (fromState != null && fromState.has("undo_id"))
            undoNotice.addProperty("undo_id", fromState.get("undo_id").getAsString());
        else undoNotice.addProperty("undo_id", UUID.randomUUID().toString());
        if (fromState != null && fromState.has("epoch"))
            undoNotice.addProperty("epoch", fromState.get("epoch").getAsInt());
        else undoNotice.addProperty("epoch", bridge.revokeEpoch);
        if (fromState != null && fromState.has("world_id"))
            undoNotice.addProperty("world_id", fromState.get("world_id").getAsString());
        else if (bridge.worldId != null) undoNotice.addProperty("world_id", bridge.worldId);
        if (fromState != null && fromState.has("dimension"))
            undoNotice.addProperty("dimension", fromState.get("dimension").getAsString());
        undoNotice.add("positions", positions);
        undoNoticePersistedCount = positions.size();
        undoReconcilePending = true;
    }

    void persistUndoNoticeDelta() throws IOException {
        if (undoNotice == null) return;
        long started = System.nanoTime();
        // U45: refuse writing a new notice while unsafe cleanup for a different id is pending.
        if (undoNoticeFileCleanupPending && undoNoticeCleanupUndoId != null
                && undoNotice.has("undo_id")
                && !undoNoticeCleanupUndoId.equals(undoNotice.get("undo_id").getAsString())) {
            tryRetryUndoNoticeFileCleanup();
            if (undoNoticeFileCleanupPending
                    && undoNoticeCleanupUndoId != null
                    && !undoNoticeCleanupUndoId.equals(undoNotice.get("undo_id").getAsString()))
                throw new IOException("撤销通知清理未完成，禁止写入新通知");
        }
        if (!flushPendingUndoOwnedWal())
            throw new IOException("撤销所有权尚未落盘，禁止写入撤销通知");
        ensureUndoNoticeTransaction();
        if (!undoNotice.has("epoch")) undoNotice.addProperty("epoch", bridge.revokeEpoch);
        if (!undoNotice.has("undo_id")) undoNotice.addProperty("undo_id", UUID.randomUUID().toString());
        if (bridge.worldId != null && !undoNotice.has("world_id")) undoNotice.addProperty("world_id", bridge.worldId);
        if (bridge.level != null && !undoNotice.has("dimension")) undoNotice.addProperty("dimension", bridge.dimension());
        JsonArray positions = undoNotice.getAsJsonArray("positions");
        // Never persist an empty notice — Core rejects it and empty send would block sync.
        if (positions.isEmpty()) return;
        // Temp + force + atomic replace so a crash cannot truncate away the prior notice.
        Path journal = undoNoticeFile();
        Path temp = journal.resolveSibling(journal.getFileName().toString() + ".tmp");
        Files.writeString(temp, undoNotice.toString() + '\n', StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        try (var channel = FileChannel.open(temp, StandardOpenOption.WRITE)) { channel.force(true); }
        try { Files.move(temp, journal, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
        catch (AtomicMoveNotSupportedException e) { Files.move(temp, journal, StandardCopyOption.REPLACE_EXISTING); }
        try { bridge.perf.addUndoNoticeBytes(Files.size(journal)); }
        catch (IOException ignored) { bridge.perf.addUndoNoticeBytes(undoNotice.toString().length()); }
        undoNoticePersistedCount = positions.size();
        undoNoticeDirty = 0;
        bridge.perf.recordNanos(McPerfStats.UNDO_NOTICE, System.nanoTime() - started);
    }

}
