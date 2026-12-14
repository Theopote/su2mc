package com.su2mc;

import com.google.gson.*;
import net.minecraft.block.Blocks;
import net.minecraft.block.BlockState;
import net.minecraft.network.packet.s2c.play.OverlayMessageS2CPacket;
import net.minecraft.registry.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.ChunkSectionPos;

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
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.*;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
/** World access is confined to the integrated server thread. HTTP never touches a world. */
public final class SyncBridge {
    private static final Gson JSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Set<String> ALLOWED = new HashSet<>();
    static {
        Set<String> expected = new HashSet<>();
        try (InputStream input = SyncBridge.class.getResourceAsStream("/su2mc-safe-blocks.txt")) {
            if (input == null) throw new ExceptionInInitializerError("Missing safe block allowlist");
            new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8)).lines()
                    .map(String::trim).filter(line -> !line.isEmpty()).forEach(expected::add);
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
        for (String id : expected) {
            var block = Registries.BLOCK.get(Identifier.of(id));
            if (block == null || block.getDefaultState().isAir())
                throw new ExceptionInInitializerError("Invalid allowlisted block: " + id);
            ALLOWED.add(id);
        }
        if (!ALLOWED.equals(expected)) throw new ExceptionInInitializerError("Unsafe or missing block allowlist entry");
    }
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3))
            .build();
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "su2mc-http"); t.setDaemon(true); return t;
    });
    private final Map<BlockPos,String> undoBlocks = new LinkedHashMap<>();
    private String undoStamp;
    private final List<JsonObject> undoLogPending = new ArrayList<>();
    private boolean resetUndoLog;
    private volatile int undoCount;
    private volatile boolean undoRunning, undoRequested;
    private JsonObject undoNotice;
    /** Survives quarantineUndoNotice(nulling undoNotice); cleared only on Core confirm or explicit discard. */
    private boolean undoReconcilePending;
    private int undoNoticePersistedCount;
    private Iterator<Map.Entry<BlockPos,String>> undoIterator;
    private Map.Entry<BlockPos,String> undoCurrent;
    private int undoRemoved, undoPreserved;
    private volatile String undoStatus="";
    public String undoStatus() { return undoStatus; }
    /** U19: UI + production entry — allow userPaused; refuse structural / incomplete recovery. */
    public boolean canStartUndo() {
        if (!worldLoaded || undoCount <= 0 || undoRunning || undoRequested) return false;
        if (undoNotice != null) return false;
        if (walRecoveryBlocked || ownedCheckpointBlocked || archiveWriteBlocked) return false;
        if (undoRecoveryActive || !undoRecoveryQueue.isEmpty() || undoForceOnlyPending) return false;
        if (undoExecPhase != UndoExecPhase.IDLE && undoExecPhase != UndoExecPhase.ACKED) return false;
        if (batch != null || ack != null || pendingCount > 0 || reverseScanning || reverseUpload != null) return false;
        if (forceInFlight()) return false;
        return true;
    }
    public boolean canUndo() { return canStartUndo(); }
    /** Phase 2.3a: enable tick/persistence timing collection. */
    public void enablePerfStats() { perf.enable(); }
    public void resetPerfStats() { perf.reset(); }
    public JsonObject perfSnapshot() { return perf.snapshot(); }
    public McPerfStats perfStats() { return perf; }

    /**
     * L13: GameTest / McPerfBaseline probe — END_SERVER_TICK also records MSPT onto this bridge
     * without driving production {@link SU2MC#BRIDGE} world state.
     */
    private static volatile SyncBridge perfProbe;

    public static void setPerfProbe(SyncBridge bridge) {
        perfProbe = bridge;
    }

    public static void clearPerfProbe() {
        perfProbe = null;
    }

    public static SyncBridge perfProbe() {
        return perfProbe;
    }

    JsonObject slowTickContext(String phase, BlockPos focus, int mutationsDelta, int chunkRequests) {
        JsonObject ctx = new JsonObject();
        ctx.addProperty("wal_group", walGroupSize);
        if (phase != null && !phase.isEmpty()) ctx.addProperty("phase", phase);
        if (batch != null && batch.has("batch_id"))
            ctx.addProperty("batch_id", batch.get("batch_id").getAsString());
        else if (undoNotice != null && undoNotice.has("undo_id"))
            ctx.addProperty("batch_id", undoNotice.get("undo_id").getAsString());
        if (focus != null) {
            JsonArray chunk = new JsonArray();
            chunk.add(focus.getX() >> 4);
            chunk.add(focus.getZ() >> 4);
            ctx.add("chunk", chunk);
        }
        if (mutationsDelta >= 0) ctx.addProperty("world_mutations", mutationsDelta);
        if (chunkRequests >= 0) ctx.addProperty("chunk_requests", chunkRequests);
        return ctx;
    }

    public void undoImport(MinecraftServer target, UUID playerId) {
        if(target!=server || !worldLoaded) { undoStatus=status="请先连接当前世界"; return; }
        var player=target.getPlayerManager().getPlayer(playerId);
        if(player==null || player.isSpectator() || !playerInBoundDimension(player)) {
            undoStatus=status="请回到绑定维度并以创造模式操作";
            return;
        }
        if (!player.isInCreativeMode()) {
            undoStatus=status="SU2MC 撤销仅支持创造模式";
            return;
        }
        // D3-R21: allow in-flight Undo to finish; block starting a new Undo under Core fault / pairing switch.
        if (coreRecoveryFaulted || pairingSwitchPending) {
            undoStatus = status = "Core/配对切换处理中，暂不可开始新撤销（进行中的撤销可继续收尾）";
            return;
        }
        if (!canStartUndo()) {
            if (walRecoveryBlocked || ownedCheckpointBlocked)
                undoStatus = status = "存档恢复未完成，暂不可撤销";
            else if (undoRecoveryActive || !undoRecoveryQueue.isEmpty())
                undoStatus = status = "请等待撤销恢复完成";
            else if (undoNotice != null)
                undoStatus = status = "请等待上一份撤销确认后再继续";
            else if (batch != null || ack != null || pendingCount > 0 || reverseScanning || reverseUpload != null)
                undoStatus = status = "请等待当前生成或导出完成后撤销";
            else if (undoBlocks.isEmpty())
                undoStatus = status = "没有可撤销的导入";
            return;
        }
        userPaused=true;
        try { saveWorldMetadata(); }
        catch(IOException e) { undoStatus=status="暂停状态保存失败："+concise(e); return; }
        releaseImportChunk();
        undoRequested=true; undoStatus=status="正在准备撤销，生成已暂停";
    }

    /** U01–U03: undo work queue (group PREPARE-before-AIR). */
    private final ArrayDeque<Map.Entry<BlockPos, String>> undoWorkQueue = new ArrayDeque<>();
    /** U14: open undo_prepare rows waiting for chunk load / world apply. */
    private final ArrayDeque<JsonObject> undoRecoveryQueue = new ArrayDeque<>();
    private boolean undoRecoveryActive;
    /** U16/U17/U23: RESULT/PREPARE bytes appended but force pending. */
    private boolean undoForceOnlyPending;
    /** U23: after force-only succeeds, advance undo exec to this phase. */
    private UndoExecPhase undoForceSuccessPhase = UndoExecPhase.IDLE;
    /** U25: COMMIT append vs force (never re-append after APPENDED). */
    private enum UndoCommitPhase { NOT_WRITTEN, APPENDED, DURABLE }
    private UndoCommitPhase undoCommitPhase = UndoCommitPhase.NOT_WRITTEN;
    /** U23: explicit undo execution phases (mirror Batch, not a new framework). */
    private enum UndoExecPhase {
        IDLE,
        BEGIN_PENDING,
        PREPARE_PENDING,
        WORLD_REMOVE_READY,
        RESULT_PENDING,
        COMMIT_PENDING,
        READY_TO_SEND,
        ACKED
    }
    private UndoExecPhase undoExecPhase = UndoExecPhase.IDLE;
    /** Active PREPARE group held across force retry (U23). */
    private List<Map.Entry<BlockPos, String>> undoActiveGroup = new ArrayList<>();
    /** U28: transaction-level RESULT rows awaiting durable WAL. */
    private List<JsonObject> pendingUndoResultRows = new ArrayList<>();
    /** NOT_APPENDED retry bytes for current undo WAL stage. */
    private byte[] pendingUndoWalBytes;
    private boolean pendingUndoWalResultKind;
    private String undoGroupId;
    /** U41/U32: count of Undo WAL Worker/sync submits (test + duplicate-submit detection). */
    private long undoWalSubmitCount;
    /** U48: open PREPARE keys ({@code undoId|x,y,z}) — rebuilt on seed; hot path avoids full WAL scan. */
    private final LinkedHashSet<String> openUndoPrepareKeys = new LinkedHashSet<>();
    private LinkedHashSet<String> pendingOpenPrepareKeys;
    private LinkedHashSet<String> pendingOpenResultKeys;
    /** U45: Notice file cleanup bound to undo_id (null when idle). */
    private String undoNoticeCleanupUndoId;

    private boolean undoExecBusy() {
        return undoRunning || undoRequested || undoRecoveryActive || !undoRecoveryQueue.isEmpty()
                || undoForceOnlyPending || !pendingUndoResultRows.isEmpty()
                || (undoExecPhase != UndoExecPhase.IDLE && undoExecPhase != UndoExecPhase.ACKED
                && undoExecPhase != UndoExecPhase.READY_TO_SEND);
    }

    /** U32/U39: Undo owns pending append bytes or force-only — Batch must not steal the disk gate. */
    private boolean undoDiskBusy() {
        return pendingUndoWalBytes != null || undoForceOnlyPending;
    }

    /** U42: structural / archive blocks freeze all Undo disk work. */
    private boolean undoDiskStructurallyBlocked() {
        return walRecoveryBlocked || ownedCheckpointBlocked || archiveWriteBlocked;
    }

    /** U41 test hook. */
    public long undoWalSubmitCountForTest() {
        return undoWalSubmitCount;
    }

    private void undoTick() {
        long undoTickStarted = System.nanoTime();
        // E30-D3.2 / D3-R08: disk drain is independent of world-mutation admission.
        // userPaused alone must not block — undoImport sets it while Undo is in progress.
        if (!allowsPersistenceDrain() && !allowsUndoWorldMutation()) {
            finishUndoTick(undoTickStarted);
            return;
        }
        // U42: structural fault freezes Undo execution/retries.
        if (undoDiskStructurallyBlocked()) {
            finishUndoTick(undoTickStarted);
            return;
        }
        // U32: never retry/submit while a disk task is already in flight.
        if (forceInFlight()) {
            finishUndoTick(undoTickStarted);
            return;
        }
        // --- Disk drain (allowed under Soft Hold) ---
        // U23: force-only retry restores business phase — never dead-end on !undoRunning.
        if (undoForceOnlyPending) {
            try {
                retryUndoForceOnly();
            } catch (IOException e) {
                blockPersistence(PersistenceBlockReason.WAL_FORCE, "撤销 force 重试失败：" + concise(e));
                undoStatus = status = "撤销 force 重试失败：" + concise(e);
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
                blockPersistence(PersistenceBlockReason.UNDO_LOG, "撤销 WAL 重试失败：" + concise(e));
                finishUndoTick(undoTickStarted);
                return;
            }
        }
        if (undoForceOnlyPending || forceInFlight() || pendingUndoWalBytes != null) {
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
                blockPersistence(PersistenceBlockReason.UNDO_LOG, "撤销 RESULT 重试失败：" + concise(e));
                finishUndoTick(undoTickStarted);
                return;
            }
            if (undoDiskBusy() || forceInFlight()) {
                finishUndoTick(undoTickStarted);
                return;
            }
        }
        // BEGIN / COMMIT are persistence wrap-up — keep retrying under Soft Hold.
        if (undoExecPhase == UndoExecPhase.BEGIN_PENDING) {
            try {
                JsonObject begin = new JsonObject();
                begin.addProperty("type", "undo_begin");
                begin.addProperty("undo_id", undoNotice.get("undo_id").getAsString());
                begin.addProperty("group_id", undoGroupId);
                begin.addProperty("session_id", session != null ? session : "");
                durableUndoWalAppend(List.of(begin), false, UndoExecPhase.PREPARE_PENDING);
            } catch (UndoWalException e) {
                handleUndoWalFailure(e, "BEGIN");
                finishUndoTick(undoTickStarted);
                return;
            } catch (IOException e) {
                undoExecPhase = UndoExecPhase.BEGIN_PENDING;
                blockPersistence(PersistenceBlockReason.UNDO_LOG, "撤销 BEGIN 落盘失败：" + concise(e));
                undoStatus = status = "撤销 BEGIN 落盘失败：" + concise(e);
                finishUndoTick(undoTickStarted);
                return;
            }
            if (undoDiskBusy() || forceInFlight() || undoExecPhase == UndoExecPhase.BEGIN_PENDING) {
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
                blockPersistence(PersistenceBlockReason.UNDO_LOG, "撤销 RESULT 落盘失败：" + concise(e));
                finishUndoTick(undoTickStarted);
                return;
            }
            if (undoDiskBusy() || forceInFlight()) {
                finishUndoTick(undoTickStarted);
                return;
            }
        }
        if (undoExecPhase == UndoExecPhase.COMMIT_PENDING)
            maybeAdvanceUndoPersistAfterWork();
        maybeAdvanceUndoPersistAfterWork();
        // --- World mutation requires undo admission ---
        if (!allowsUndoWorldMutation()) {
            finishUndoTick(undoTickStarted);
            return;
        }
        if (undoRecoveryActive || !undoRecoveryQueue.isEmpty()) {
            undoRecoveryTick();
            finishUndoTick(undoTickStarted);
            return;
        }
        if (undoRequested) {
            if (busy) {
                finishUndoTick(undoTickStarted);
                return;
            }
            undoRequested = false;
            if (undoNotice != null && undoExecPhase != UndoExecPhase.IDLE) {
                undoStatus = status = "请等待上一份撤销确认后再继续";
                finishUndoTick(undoTickStarted);
                return;
            }
            if (batch != null || ack != null || pendingCount > 0) {
                undoStatus = status = "有新的生成任务，请完成后再撤销";
                finishUndoTick(undoTickStarted);
                return;
            }
            undoWorkQueue.clear();
            // U08: chunk-ordered queue (spatial chunks, top-down Y within chunk).
            long enqueueStarted = System.nanoTime();
            enqueueUndoWorkChunkOrdered(undoBlocks);
            perf.recordNanos(McPerfStats.UNDO_ENQUEUE, System.nanoTime() - enqueueStarted);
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
            try {
                JsonObject begin = new JsonObject();
                begin.addProperty("type", "undo_begin");
                begin.addProperty("undo_id", undoNotice.get("undo_id").getAsString());
                begin.addProperty("group_id", undoGroupId);
                begin.addProperty("session_id", session != null ? session : "");
                durableUndoWalAppend(List.of(begin), false, UndoExecPhase.PREPARE_PENDING);
            } catch (UndoWalException e) {
                handleUndoWalFailure(e, "BEGIN");
                finishUndoTick(undoTickStarted);
                return;
            } catch (IOException e) {
                undoExecPhase = UndoExecPhase.BEGIN_PENDING;
                blockPersistence(PersistenceBlockReason.UNDO_LOG, "撤销 BEGIN 落盘失败：" + concise(e));
                undoStatus = status = "撤销 BEGIN 落盘失败：" + concise(e);
                finishUndoTick(undoTickStarted);
                return;
            }
            if (undoDiskBusy() || forceInFlight() || undoExecPhase == UndoExecPhase.BEGIN_PENDING) {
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
        if (undoDiskBusy() || forceInFlight()) {
            finishUndoTick(undoTickStarted);
            return;
        }
        if (undoExecPhase == UndoExecPhase.PREPARE_PENDING && undoRunning) {
            long deadline = System.nanoTime() + worldMutateBudgetNanos;
            int processed = 0;
            while (!undoWorkQueue.isEmpty() && processed < 256 && System.nanoTime() < deadline
                    && undoExecPhase == UndoExecPhase.PREPARE_PENDING) {
                if (!undoActiveGroup.isEmpty()) break;
                List<Map.Entry<BlockPos, String>> group = new ArrayList<>();
                while (!undoWorkQueue.isEmpty() && group.size() < walGroupSize && System.nanoTime() < deadline) {
                    Map.Entry<BlockPos, String> entry = undoWorkQueue.peek();
                    BlockPos p = entry.getKey();
                    if (!ensureImportChunk(p)) {
                        if (chunkLoadFailed) {
                            // U38: keep undoRunning + phase; re-request tickets next tick.
                            undoExecPhase = UndoExecPhase.PREPARE_PENDING;
                            undoStatus = status = "撤销区块加载失败，可重试";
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
                    blockPersistence(PersistenceBlockReason.UNDO_LOG, "撤销 PREPARE 落盘失败：" + concise(e));
                    undoStatus = status = "撤销 PREPARE 落盘失败：" + concise(e);
                    break;
                }
            }
            undoCount = undoBlocks.size(); ownedCount = owned.size();
            if (undoRunning && undoWorkQueue.isEmpty() && undoActiveGroup.isEmpty()
                    && pendingUndoResultRows.isEmpty() && !undoForceOnlyPending
                    && undoExecPhase == UndoExecPhase.PREPARE_PENDING) {
                enterUndoDrainAfterResults();
            }
            if (undoDiskBusy() || forceInFlight()) {
                finishUndoTick(undoTickStarted);
                return;
            }
        }
        if (undoExecPhase == UndoExecPhase.COMMIT_PENDING)
            maybeAdvanceUndoPersistAfterWork();
        if (!undoRunning && !undoRecoveryActive && undoExecPhase != UndoExecPhase.COMMIT_PENDING
                && undoExecPhase != UndoExecPhase.READY_TO_SEND && undoExecPhase != UndoExecPhase.ACKED)
            releaseImportChunk();
        maybeAdvanceUndoPersistAfterWork();
        if (undoRunning || undoExecPhase == UndoExecPhase.PREPARE_PENDING
                || undoExecPhase == UndoExecPhase.WORLD_REMOVE_READY
                || undoExecPhase == UndoExecPhase.RESULT_PENDING) {
            try {
                if (!flushPendingUndoOwnedWal())
                    throw new IOException(status != null ? status : "undo owned_delta flush failed");
                // U09: do not rewrite full Notice every group — final persist at drain / READY_TO_SEND.
            } catch (IOException e) {
                undoOwnedWalBlocked = !pendingUndoOwnedWal.isEmpty();
                undoPersistPhase = UndoPersistPhase.OWNED_WAL_PENDING;
                blockPersistence(PersistenceBlockReason.UNDO_LOG, status);
                undoStatus = status = "撤销所有权尚未落盘，已暂停：" + concise(e);
            }
        }
        finishUndoTick(undoTickStarted);
    }

    /** L01/L29: record undo_tick_ms; build context only when enabled and ≥10 ms. */
    private void finishUndoTick(long undoTickStarted) {
        long elapsed = System.nanoTime() - undoTickStarted;
        perf.recordNanos(McPerfStats.UNDO_TICK, elapsed);
        double ms = elapsed / 1_000_000.0;
        if (!perf.enabled() || ms < 10.0) return;
        BlockPos focus = undoActiveGroup.isEmpty() ? null : undoActiveGroup.get(0).getKey();
        if (focus == null && !undoWorkQueue.isEmpty()) focus = undoWorkQueue.peek().getKey();
        perf.noteSlowTick("undo_tick", ms, String.valueOf(undoExecPhase),
                slowTickContext(String.valueOf(undoExecPhase), focus, -1, -1));
    }

    /**
     * U08: fill {@link #undoWorkQueue} by chunk (x,z), then top-down Y within each chunk.
     * U50: rebuild {@link #undoRemainingByChunk} once at enqueue.
     */
    private void enqueueUndoWorkChunkOrdered(Map<BlockPos, String> blocks) {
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
    private void rebuildUndoChunkOrderFromRecovery() {
        undoChunkOrder.clear();
        undoRemainingByChunk.clear();
        Set<ChunkPos> seen = new LinkedHashSet<>();
        for (JsonObject prep : undoRecoveryQueue) {
            if (prep == null || !prep.has("pos") || !prep.get("pos").isJsonArray()) continue;
            ChunkPos c = ChunkImportScheduler.chunkOf(pos(prep.getAsJsonArray("pos")));
            if (seen.add(c)) undoChunkOrder.add(c);
            undoRemainingByChunk.merge(c, 1, Integer::sum);
        }
    }

    private void enterUndoDrainAfterResults() {
        long drainStarted = System.nanoTime();
        undoRunning = false;
        undoActiveGroup.clear();
        undoExecPhase = UndoExecPhase.COMMIT_PENDING;
        // U43: world work done — release import tickets immediately (not after Core ACK).
        releaseImportChunk();
        undoStatus = status = "撤销完成：移除 " + undoRemoved + "，保留已变更 " + undoPreserved + "；生成保持暂停";
        if (undoPersistPhase == UndoPersistPhase.IDLE)
            undoPersistPhase = UndoPersistPhase.OWNED_WAL_PENDING;
        try {
            long ownedStarted = System.nanoTime();
            if (!flushPendingUndoOwnedWal())
                throw new IOException(status != null ? status : "undo owned_delta flush failed");
            perf.recordNanos(McPerfStats.UNDO_OWNED_FLUSH, System.nanoTime() - ownedStarted);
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
            blockPersistence(PersistenceBlockReason.UNDO_LOG, "撤销 Drain 落盘失败：" + concise(e));
            undoStatus = status = "撤销 Drain 落盘失败：" + concise(e);
            perf.recordNanos(McPerfStats.UNDO_DRAIN_META, System.nanoTime() - drainStarted);
            return;
        }
        // Complete NOTICE(+COMMIT) / checkpoint in the same tick when possible.
        advanceUndoPersist();
        perf.recordNanos(McPerfStats.UNDO_DRAIN_META, System.nanoTime() - drainStarted);
    }

    private void applyUndoActiveGroupWorld() {
        // D3-R08: write-site admission — sync disk success must not mutate under Soft Hold.
        if (!allowsUndoWorldMutation()) return;
        if (undoActiveGroup.isEmpty()) {
            undoExecPhase = UndoExecPhase.PREPARE_PENDING;
            return;
        }
        // L20: budget starts at function entry (covers chunk checks + mutate).
        long removeStarted = System.nanoTime();
        long deadline = System.nanoTime() + worldMutateBudgetNanos;
        perf.beginTickLocal();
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
            if (!hasLoadedChunk(p)) {
                ensureImportChunk(p);
                chunkRequests++;
                perf.recordNanos(McPerfStats.CHUNK_REQUEST, System.nanoTime() - reqStarted);
                undoExecPhase = UndoExecPhase.WORLD_REMOVE_READY;
                perf.recordNanos(McPerfStats.UNDO_WORLD_REMOVE, System.nanoTime() - removeStarted);
                return;
            }
            perf.recordNanos(McPerfStats.CHUNK_REQUEST, System.nanoTime() - reqStarted);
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
                long beforeMut = perf.worldMutations();
                removedOwned = applyUndoPreparedTarget(p, expected);
                mutationsThisTick += (int) Math.max(0, perf.worldMutations() - beforeMut);
            } catch (IllegalStateException e) {
                undoStatus = status = e.getMessage();
                blockPersistence(PersistenceBlockReason.OTHER, e.getMessage());
                if (!pendingUndoResultRows.isEmpty()) {
                    undoExecPhase = UndoExecPhase.RESULT_PENDING;
                    try {
                        durableUndoWalAppend(pendingUndoResultRows, true, UndoExecPhase.PREPARE_PENDING);
                    } catch (UndoWalException we) {
                        handleUndoWalFailure(we, "RESULT");
                    } catch (IOException ioe) {
                        blockPersistence(PersistenceBlockReason.UNDO_LOG, "撤销 RESULT 落盘失败：" + concise(ioe));
                    }
                }
                perf.recordNanos(McPerfStats.UNDO_WORLD_REMOVE, System.nanoTime() - removeStarted);
                return;
            }
            // U28: retain each RESULT on the transaction queue immediately.
            long buildStarted = System.nanoTime();
            pendingUndoResultRows.add(buildUndoResultRow(p, expected, removedOwned));
            perf.recordNanos(McPerfStats.RESULT_BUILD, System.nanoTime() - buildStarted);
            it.remove();
            // U50: target completed — drop remaining count for its chunk.
            decChunkCount(undoRemainingByChunk, ChunkImportScheduler.chunkOf(p));
        }
        perf.recordNanos(McPerfStats.UNDO_WORLD_REMOVE, System.nanoTime() - removeStarted);
        long removeMs = (System.nanoTime() - removeStarted) / 1_000_000L;
        if (removeMs >= 10)
            perf.noteSlowTick("undo_world_remove", removeMs, String.valueOf(undoExecPhase),
                    slowTickContext(String.valueOf(undoExecPhase), focusPos, mutationsThisTick, chunkRequests));
        if (budgetExhausted && !undoActiveGroup.isEmpty()) {
            // Keep WORLD_REMOVE_READY; flush any completed RESULT rows this tick.
            if (!pendingUndoResultRows.isEmpty()) {
                undoExecPhase = UndoExecPhase.RESULT_PENDING;
                try {
                    durableUndoWalAppend(pendingUndoResultRows, true, UndoExecPhase.WORLD_REMOVE_READY);
                } catch (UndoWalException e) {
                    handleUndoWalFailure(e, "RESULT");
                } catch (IOException e) {
                    blockPersistence(PersistenceBlockReason.UNDO_LOG, "撤销 RESULT 落盘失败：" + concise(e));
                    undoStatus = status = "撤销 RESULT 落盘失败：" + concise(e);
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
            blockPersistence(PersistenceBlockReason.UNDO_LOG, "撤销 RESULT 落盘失败：" + concise(e));
            undoStatus = status = "撤销 RESULT 落盘失败：" + concise(e);
        }
    }

    /** U24: strict COMMIT preconditions. */
    private boolean canWriteUndoCommit() {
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

    private void maybeAdvanceUndoPersistAfterWork() {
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
    private void persistUndoPrepareGroup(List<Map.Entry<BlockPos, String>> group) throws IOException {
        if (group == null || group.isEmpty()) return;
        ensureUndoNoticeTransaction();
        List<JsonObject> rows = new ArrayList<>(group.size());
        for (Map.Entry<BlockPos, String> entry : group) {
            JsonObject row = new JsonObject();
            row.addProperty("type", "undo_prepare");
            row.addProperty("undo_id", undoNotice.get("undo_id").getAsString());
            row.addProperty("group_id", undoGroupId != null ? undoGroupId : "");
            row.add("pos", xyz(entry.getKey()));
            row.addProperty("expected", entry.getValue());
            rows.add(row);
        }
        // Force-only success advances to WORLD_REMOVE_READY (U23); never mutate before DURABLE.
        durableUndoWalAppend(rows, false, UndoExecPhase.WORLD_REMOVE_READY);
    }

    private JsonObject buildUndoResultRow(BlockPos p, String expected, boolean removedOwned) {
        JsonObject result = new JsonObject();
        result.addProperty("type", "undo_result");
        result.addProperty("undo_id", undoNotice.get("undo_id").getAsString());
        if (undoGroupId != null) result.addProperty("group_id", undoGroupId);
        result.add("pos", xyz(p));
        if (expected != null) result.addProperty("expected", expected);
        result.addProperty("state", removedOwned ? "REMOVED" : "SKIPPED");
        if (removedOwned) result.addProperty("owned_remove", true);
        return result;
    }

    /**
     * U03/U06: apply one prepared undo target after durable PREPARE.
     * Rechecks ownership/block; crash-after-AIR (owned + air) completes as REMOVED without blind delete.
     * @return true when ownership was removed
     */
    private boolean applyUndoPreparedTarget(BlockPos p, String expected) {
        boolean removedOwned = false;
        long readStarted = System.nanoTime();
        boolean canModify = canModifyOwnedBlock(p, expected);
        boolean alreadyAir = !canModify && expected != null && expected.equals(owned.get(p))
                && level.getBlockState(p).isAir();
        perf.recordNanos(McPerfStats.WORLD_READ, System.nanoTime() - readStarted);
        if (canModify) {
            long setStarted = System.nanoTime();
            if (!level.setBlockState(p, Blocks.AIR.getDefaultState(), 3))
                throw new IllegalStateException("方块移除失败，请重试撤销");
            ChunkPos setChunk = ChunkImportScheduler.chunkOf(p);
            perf.recordBlockSet(System.nanoTime() - setStarted, setChunk.x, setChunk.z);
            owned.remove(p);
            undoRemoved++;
            perf.addBlocksApplied(1);
            perf.addWorldMutation(1);
            perf.addOwnershipChange(1);
            removedOwned = true;
        } else if (alreadyAir) {
            owned.remove(p);
            undoRemoved++;
            perf.addRecoveredAir(1);
            perf.addOwnershipChange(1);
            removedOwned = true;
        } else {
            undoPreserved++;
        }
        if (removedOwned && undoNotice != null) {
            undoNotice.getAsJsonArray("positions").add(xyz(p));
            undoNoticeDirty++;
            // L06: durable undo_result.owned_remove is the ownership evidence — no owned_delta enqueue.
        }
        long buildStarted = System.nanoTime();
        JsonObject removed = new JsonObject();
        removed.add("remove", xyz(p));
        if (removedOwned) removed.addProperty("owned_removed", true);
        undoLogPending.add(removed);
        undoBlocks.remove(p);
        perf.recordNanos(McPerfStats.RESULT_BUILD, System.nanoTime() - buildStarted);
        return removedOwned;
    }

    /** U16: classify append vs force for undo WAL (sync wait for PREPARE-before-mutate). */
    private static final class UndoWalException extends IOException {
        final WalWriteOutcome outcome;
        UndoWalException(WalWriteOutcome outcome, Throwable cause) {
            super(cause == null ? String.valueOf(outcome) : cause.getMessage(), cause);
            this.outcome = outcome == null ? WalWriteOutcome.NOT_APPENDED : outcome;
        }
    }

    private WalGroupRange pendingUndoForceRange = WalGroupRange.empty();

    private void durableUndoWalAppend(List<JsonObject> rows, boolean resultWal) throws IOException {
        durableUndoWalAppend(rows, resultWal, undoForceSuccessPhase != UndoExecPhase.IDLE
                ? undoForceSuccessPhase : undoExecPhase);
    }

    /**
     * U04/U23: durable undo WAL via Worker when available; sync fallback otherwise.
     * {@code successPhase} is restored after force-only success (PREPARE→WORLD_REMOVE_READY, etc.).
     */
    private void durableUndoWalAppend(List<JsonObject> rows, boolean resultWal, UndoExecPhase successPhase)
            throws IOException {
        if (rows == null || rows.isEmpty()) return;
        // U42/U46: admit disk before replacing pending task state.
        if (undoDiskStructurallyBlocked())
            throw new IOException("所有权日志恢复失败，禁止写入批次 WAL");
        if (forceInFlight())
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
        SerializedWal serialized = serializeWalRows(rows);
        pendingUndoWalBytes = serialized.bytes();
        pendingUndoWalResultKind = resultWal;
        pendingUndoForceRange = serialized.range();
        undoForceSuccessPhase = successPhase;
        pendingOpenPrepareKeys = prepareKeys;
        pendingOpenResultKeys = resultKeys;
        submitUndoDurableWal(serialized.bytes(), serialized.range(), resultWal, successPhase, true);
    }

    private static String undoPrepareKey(JsonObject row) {
        if (row == null || !row.has("undo_id") || !row.has("pos") || !row.get("pos").isJsonArray()) return null;
        JsonArray pos = row.getAsJsonArray("pos");
        if (pos.size() < 3) return null;
        return row.get("undo_id").getAsString() + "|"
                + pos.get(0).getAsInt() + "," + pos.get(1).getAsInt() + "," + pos.get(2).getAsInt();
    }

    /** U04: append+force through PersistenceWorker (same stack as Batch). */
    private void submitUndoDurableWal(
            byte[] bytes,
            WalGroupRange range,
            boolean resultWal,
            UndoExecPhase successPhase,
            boolean throwOnFailure
    ) throws IOException {
        // U32/U42: never replace an in-flight disk task; structural blocks freeze retries.
        if (undoDiskStructurallyBlocked() || forceInFlight()) return;
        Path journal = batchWalFile();
        PersistenceContext ctx = currentPersistenceContext();
        long started = System.nanoTime();
        undoWalSubmitCount++;
        if (persistenceWorker == null || persistenceWorker.isShutdown() || ctx.stateFile() == null) {
            requireDiskExclusive();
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
                    try { quarantineBatchWal("partial undo WAL append"); }
                    catch (IOException ignored) { /* already failing */ }
                    outcome = WalWriteOutcome.TRUNCATION_FAILED;
                } else if (appended) {
                    batchWalDirty = true;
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
        if (archiveWriteBlocked || (stateFile != null && ArchiveDiskGate.blockedByOther(stateFile, persistenceWorker)))
            throw new IOException("archive disk gate held by previous worker");
        // Async Worker path — keep current exec phase until callback.
        // D3-R05: capture worker/context/journal for the whole APPEND→FORCE transaction.
        PersistenceWorker worker = persistenceWorker;
        UndoExecPhase stay = undoExecPhase;
        long taskId = nextPersistenceTaskId++;
        ActivePersistenceTask handle = new ActivePersistenceTask(taskId, ctx, walAppendEpoch);
        activePersistence = handle;
        PersistenceTask forceTask = PersistenceTask.force(ctx, journal, "undo-wal-force");
        CompletableFuture<PersistenceResult> chain = worker
                .submit(PersistenceTask.appendBytes(ctx, journal, bytes, resultWal ? "undo-result-wal" : "undo-prepare-wal"))
                .thenCompose(appendResult -> composeForceAfterAppend(worker, forceTask, appendResult));
        activePersistenceFuture = chain;
        MinecraftServer target = server;
        chain.whenCompleteAsync((result, error) -> {
            boolean matched = activePersistence != null && activePersistence.matches(handle);
            if (matched) activePersistence = null;
            if (activePersistenceFuture == chain) activePersistenceFuture = null;
            // U46: require matching task identity, not only context.
            if (!matched || target == null || target != server
                    || !handle.context().matches(currentPersistenceContext()))
                return;
            boolean blockedFlag = worker.appendBlocked();
            WalWriteOutcome outcome = WalWriteOutcome.fromChain(error, result, blockedFlag);
            if (outcome != WalWriteOutcome.DURABLE) {
                if (outcome == WalWriteOutcome.APPENDED_NOT_DURABLE) {
                    batchWalDirty = true;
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
            recordPersistenceTiming(result, 0);
            if (result.forceExecuted()) perf.addBatchWalForceCall(result.diskNanos());
            onUndoWalDurable(bytes.length, resultWal, range, successPhase, started);
        }, command -> dispatchPersistenceCallback(target, handle, command));
    }

    private void onUndoWalDurable(
            int byteCount, boolean resultWal, WalGroupRange range, UndoExecPhase successPhase, long startedNanos) {
        batchWalDirty = false;
        undoForceOnlyPending = false;
        pendingUndoWalBytes = null;
        advanceDurableFromRange(range);
        noteDurableWalSuccess(byteCount, resultWal, range);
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
        clearUndoTempPersistenceBlock();
        long walElapsed = System.nanoTime() - startedNanos;
        if (resultWal) {
            perf.recordNanos(McPerfStats.RESULT_WAL, walElapsed);
            perf.recordNanos(McPerfStats.UNDO_RESULT_WAL, walElapsed);
        } else {
            perf.recordNanos(McPerfStats.PREPARE_WAL, walElapsed);
        }
    }

    private void retryUndoWalAppend() throws IOException {
        if (pendingUndoWalBytes == null || undoForceOnlyPending || forceInFlight()
                || undoDiskStructurallyBlocked()) return;
        UndoExecPhase success = undoForceSuccessPhase != UndoExecPhase.IDLE
                ? undoForceSuccessPhase : undoExecPhase;
        submitUndoDurableWal(pendingUndoWalBytes, pendingUndoForceRange, pendingUndoWalResultKind, success, true);
    }

    /** U49: shared open-PREPARE index update for append+force and force-only success. */
    private void applyDurableUndoIndexDelta() {
        if (pendingOpenPrepareKeys != null) {
            openUndoPrepareKeys.addAll(pendingOpenPrepareKeys);
            pendingOpenPrepareKeys = null;
        }
        if (pendingOpenResultKeys != null) {
            openUndoPrepareKeys.removeAll(pendingOpenResultKeys);
            pendingOpenResultKeys = null;
        }
    }

    private void retryUndoForceOnly() throws IOException {
        if (!undoForceOnlyPending || forceInFlight() || undoDiskStructurallyBlocked()) return;
        Path journal = batchWalFile();
        PersistenceContext ctx = currentPersistenceContext();
        UndoExecPhase success = undoForceSuccessPhase != UndoExecPhase.IDLE
                ? undoForceSuccessPhase : undoExecPhase;
        undoWalSubmitCount++;
        if (persistenceWorker == null || persistenceWorker.isShutdown() || ctx.stateFile() == null) {
            requireDiskExclusive();
            WalDisk.force(journal, "undo-force-only");
            batchWalDirty = false;
            undoForceOnlyPending = false;
            advanceDurableFromRange(pendingUndoForceRange);
            applyDurableUndoIndexDelta();
            if (undoCommitPhase == UndoCommitPhase.APPENDED)
                undoCommitPhase = UndoCommitPhase.DURABLE;
            if (success != UndoExecPhase.IDLE)
                undoExecPhase = success;
            undoForceSuccessPhase = UndoExecPhase.IDLE;
            pendingUndoWalBytes = null;
            completeUndoResultBusinessAfterDurable(success);
            clearUndoTempPersistenceBlock();
            return;
        }
        // U51: same archive disk gate as normal Undo WAL submit.
        if (archiveWriteBlocked || (stateFile != null && ArchiveDiskGate.blockedByOther(stateFile, persistenceWorker)))
            throw new IOException("archive disk gate held by previous worker");
        PersistenceWorker worker = persistenceWorker;
        long taskId = nextPersistenceTaskId++;
        ActivePersistenceTask handle = new ActivePersistenceTask(taskId, ctx, walAppendEpoch);
        activePersistence = handle;
        MinecraftServer target = server;
        CompletableFuture<PersistenceResult> submitted =
                worker.submit(PersistenceTask.force(ctx, journal, "undo-force-only"));
        activePersistenceFuture = submitted;
        submitted.whenCompleteAsync((result, error) -> {
            // U51: require matching task identity before mutating undo phase (align append+force).
            boolean matched = activePersistence != null && activePersistence.matches(handle);
            if (matched) activePersistence = null;
            if (activePersistenceFuture == submitted) activePersistenceFuture = null;
            if (!matched || target == null || target != server
                    || !handle.context().matches(currentPersistenceContext()))
                return;
            if (error != null || result == null || !result.success()) {
                blockPersistence(PersistenceBlockReason.WAL_FORCE, "撤销 force 重试失败：" + concise(
                        error instanceof Exception ex ? ex
                                : (result != null && result.error() != null ? result.error()
                                : new IOException("force failed"))));
                return;
            }
            recordPersistenceTiming(result, 0);
            if (result.forceExecuted()) perf.addBatchWalForceCall(result.diskNanos());
            batchWalDirty = false;
            undoForceOnlyPending = false;
            advanceDurableFromRange(pendingUndoForceRange);
            applyDurableUndoIndexDelta();
            if (undoCommitPhase == UndoCommitPhase.APPENDED)
                undoCommitPhase = UndoCommitPhase.DURABLE;
            if (success != UndoExecPhase.IDLE)
                undoExecPhase = success;
            undoForceSuccessPhase = UndoExecPhase.IDLE;
            pendingUndoWalBytes = null;
            completeUndoResultBusinessAfterDurable(success);
            clearUndoTempPersistenceBlock();
        }, command -> dispatchPersistenceCallback(target, handle, command));
    }

    /** U33: shared RESULT durable business cleanup (sync force-only + async callback). */
    private void completeUndoResultBusinessAfterDurable(UndoExecPhase successPhase) {
        if (!pendingUndoWalResultKind) return;
        pendingUndoResultRows = new ArrayList<>();
        if (successPhase == UndoExecPhase.PREPARE_PENDING) {
            if (!undoActiveGroup.isEmpty())
                undoExecPhase = UndoExecPhase.WORLD_REMOVE_READY;
            else if (undoWorkQueue.isEmpty() && !undoRecoveryActive)
                enterUndoDrainAfterResults();
        }
    }

    private void handleUndoWalFailure(UndoWalException e, String stage) {
        handleUndoWalOutcome(e.outcome, stage, e);
    }

    private void handleUndoWalOutcome(WalWriteOutcome outcome, String stage, Throwable cause) {
        if (outcome == WalWriteOutcome.TRUNCATION_FAILED) {
            // U42: freeze pending bytes / force-only so retries cannot bypass structural block.
            pendingUndoWalBytes = null;
            pendingOpenPrepareKeys = null;
            pendingOpenResultKeys = null;
            undoForceOnlyPending = false;
            undoForceSuccessPhase = UndoExecPhase.IDLE;
            blockWalRecovery("撤销 " + stage + " WAL 截断失败，已阻断");
            undoStatus = status = "撤销 " + stage + " 结构失败：" + concise(cause);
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
            blockPersistence(PersistenceBlockReason.WAL_FORCE, "撤销 " + stage + " force 失败，可仅重试 force");
            undoStatus = status = "撤销 " + stage + " force 失败：" + concise(cause);
            return;
        }
        // NOT_APPENDED: keep pendingUndoWalBytes / pendingUndoResultRows for same-phase retry.
        blockPersistence(PersistenceBlockReason.UNDO_LOG, "撤销 " + stage + " 追加失败：" + concise(cause));
        undoStatus = status = "撤销 " + stage + " 追加失败：" + concise(cause);
    }

    /**
     * U13/U26: rebuild Notice + history from durable undo_result.
     * Ownership is applied only by {@link BatchRecovery#collectOwnedDeltasInWalOrder} — never {@code owned.remove} here.
     */
    private void rebuildUndoFromDurableResults(List<JsonObject> rows) {
        List<JsonObject> results = BatchRecovery.durableUndoResultsForRebuild(rows, ownedCheckpointLsn);
        if (results.isEmpty()) return;
        LinkedHashSet<String> undoIds = new LinkedHashSet<>();
        for (JsonObject row : results) {
            if (row.has("undo_id")) undoIds.add(row.get("undo_id").getAsString());
        }
        if (undoIds.size() > 1) {
            blockWalRecovery("多个未完成撤销事务，已阻断：" + undoIds);
            return;
        }
        String undoId = undoIds.isEmpty() ? null : undoIds.getFirst();
        if (undoId != null) {
            if (undoNotice == null) {
                ensureUndoNoticeTransaction();
                undoNotice.addProperty("undo_id", undoId);
            } else if (!undoId.equals(undoNotice.get("undo_id").getAsString())) {
                blockWalRecovery("撤销 Notice undo_id 与 WAL 不一致，已阻断");
                return;
            }
        } else {
            ensureUndoNoticeTransaction();
        }
        if (undoNotice != null && !undoIdentityMatchesWal(undoNotice)) {
            blockWalRecovery("撤销 Notice 身份与世界不一致，已阻断");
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
            BlockPos p = pos(row.getAsJsonArray("pos"));
            String key = p.getX() + "," + p.getY() + "," + p.getZ();
            boolean removed = "REMOVED".equals(row.has("state") ? row.get("state").getAsString() : "")
                    || (row.has("owned_remove") && row.get("owned_remove").getAsBoolean());
            if (removed) {
                undoBlocks.remove(p);
                JsonObject hist = new JsonObject();
                hist.add("remove", xyz(p));
                hist.addProperty("owned_removed", true);
                undoLogPending.add(hist);
                if (seen.add(key)) positions.add(xyz(p));
            }
        }
        undoNoticeDirty = Math.max(undoNoticeDirty, positions.size() - undoNoticePersistedCount);
        undoCount = undoBlocks.size();
        ownedCount = owned.size();
        undoReconcilePending = true;
        if (undoPersistPhase == UndoPersistPhase.IDLE)
            undoPersistPhase = UndoPersistPhase.OWNED_WAL_PENDING;
        // U29: durable REMOVED but unsaved chunk still shows expected — finish AIR conservatively.
        finishChunkLagRemovals(results);
    }

    private boolean undoIdentityMatchesWal(JsonObject notice) {
        if (notice == null) return true;
        if (notice.has("world_id") && worldId != null
                && !worldId.equals(notice.get("world_id").getAsString()))
            return false;
        if (notice.has("dimension") && level != null
                && !dimension().equals(notice.get("dimension").getAsString()))
            return false;
        return true;
    }

    /** U29: after durable REMOVED, finish AIR when world still shows expected (chunk save lag). */
    private void finishChunkLagRemovals(List<JsonObject> results) {
        if (level == null || results == null) return;
        for (JsonObject row : results) {
            if (!row.has("pos") || !row.has("expected")) continue;
            boolean removed = "REMOVED".equals(row.has("state") ? row.get("state").getAsString() : "")
                    || (row.has("owned_remove") && row.get("owned_remove").getAsBoolean());
            if (!removed) continue;
            BlockPos p = pos(row.getAsJsonArray("pos"));
            String expected = row.get("expected").getAsString();
            if (level.getBlockState(p).isAir()) continue;
            if (canModifyOwnedBlock(p, expected)) {
                if (!level.setBlockState(p, Blocks.AIR.getDefaultState(), 3)) continue;
                owned.remove(p);
                undoRemoved++;
            }
            // else: player/other change or unmanaged residual — never blind-delete / invent ownership
        }
    }

    /**
     * U14: seed cross-tick recovery from open PREPARE rows. Does not COMMIT.
     * Notice rebuild is separate from ownership reducer (U26/U27).
     */
    private void seedUndoRecoveryFromWal() throws IOException {
        Path journal = batchWalFile();
        if (!Files.isRegularFile(journal)) return;
        List<String> lines = Files.readAllLines(journal, StandardCharsets.UTF_8);
        List<JsonObject> rows;
        try {
            rows = BatchRecovery.parseWalLines(lines, 0L);
        } catch (IllegalArgumentException e) {
            blockWalRecovery("批次 WAL 损坏，原文件已保留：" + concise(e));
            throw new IOException(status, e);
        }
        BatchRecovery.UndoOpenScan scan = BatchRecovery.scanOpenUndo(rows);
        if (scan.incompleteCommitError != null) {
            blockWalRecovery("撤销事务不完整，已阻断：" + scan.incompleteCommitError);
            return;
        }
        // U48: rebuild open-PREPARE index from WAL only on seed/recovery.
        rebuildOpenUndoPrepareKeys(scan.openPrepares);
        LinkedHashSet<String> openIds = new LinkedHashSet<>();
        for (JsonObject prep : scan.openPrepares) {
            if (prep.has("undo_id")) openIds.add(prep.get("undo_id").getAsString());
        }
        List<JsonObject> rebuildRows = BatchRecovery.durableUndoResultsForRebuild(rows, ownedCheckpointLsn);
        for (JsonObject row : rebuildRows) {
            if (row.has("undo_id")) openIds.add(row.get("undo_id").getAsString());
        }
        if (openIds.size() > 1) {
            blockWalRecovery("多个未完成撤销事务，已阻断：" + openIds);
            return;
        }
        rebuildUndoFromDurableResults(rows);
        if (walRecoveryBlocked) return;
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
                    blockWalRecovery("撤销恢复 undo_id 与 Notice 不一致，已阻断");
                    undoRecoveryQueue.clear();
                    undoRemainingByChunk.clear();
                    undoChunkOrder.clear();
                    undoRecoveryActive = false;
                    return;
                }
                if (undoRecoveryQueue.peek().has("group_id"))
                    undoGroupId = undoRecoveryQueue.peek().get("group_id").getAsString();
                // U40: if WAL already has COMMIT for this id, never re-append.
                if (walHasUndoCommit(rows, resumeUndoId))
                    undoCommitPhase = UndoCommitPhase.DURABLE;
            }
            undoStatus = status = "撤销恢复进行中：待处理 " + undoRecoveryQueue.size();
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
    }

    /** U40: durable undo_commit present for undo_id. */
    private static boolean walHasUndoCommit(List<JsonObject> rows, String undoId) {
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
    private void resumeIncompleteUndoFromWal() throws IOException {
        seedUndoRecoveryFromWal();
        // One opportunistic tick for already-loaded chunks (tests); cold chunks wait for tick().
        if (undoRecoveryActive) undoRecoveryTick();
    }

    /** U14/U28: process recovery queue; retain RESULT rows on the transaction list. */
    private void undoRecoveryTick() {
        if (!undoRecoveryActive && undoRecoveryQueue.isEmpty()) return;
        // E30-D3.1: recovery that writes blocks requires undo admission (not userPaused).
        if (!allowsUndoWorldMutation()) return;
        // U34: at most one RESULT persistence task while recovering.
        if (forceInFlight() || undoDiskBusy()) return;
        undoRecoveryActive = true;
        long deadline = System.nanoTime() + worldMutateBudgetNanos;
        int processed = 0;
        while (!undoRecoveryQueue.isEmpty() && processed < 256 && System.nanoTime() < deadline) {
            JsonObject prep = undoRecoveryQueue.peek();
            if (prep != null && (!prep.has("pos") || !prep.has("expected"))) {
                undoRecoveryQueue.poll();
                continue;
            }
            BlockPos p = pos(prep.getAsJsonArray("pos"));
            if (!ensureImportChunk(p)) {
                if (chunkLoadFailed) {
                    blockPersistence(PersistenceBlockReason.CHUNK_LOAD, "撤销恢复区块加载失败，可重试");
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
                blockPersistence(PersistenceBlockReason.OTHER, e.getMessage());
                undoStatus = status = e.getMessage();
                return;
            }
            // U50: recovery target completed.
            decChunkCount(undoRemainingByChunk, ChunkImportScheduler.chunkOf(p));
            // U28: transaction-level retention — not a local list lost on early return.
            pendingUndoResultRows.add(buildUndoResultRow(p, expected, removedOwned));
            if (pendingUndoResultRows.size() >= walGroupSize) {
                if (!flushRecoveryResults()) return;
            }
        }
        if (!pendingUndoResultRows.isEmpty() && !flushRecoveryResults()) return;
        undoCount = undoBlocks.size();
        ownedCount = owned.size();
        if (undoRecoveryQueue.isEmpty() && pendingUndoResultRows.isEmpty() && !undoForceOnlyPending
                && pendingUndoWalBytes == null) {
            undoRecoveryActive = false;
            releaseImportChunk();
            undoExecPhase = UndoExecPhase.COMMIT_PENDING;
            undoStatus = status = "撤销恢复完成：移除 " + undoRemoved + "，保留已变更 " + undoPreserved;
            if (undoPersistPhase == UndoPersistPhase.IDLE)
                undoPersistPhase = UndoPersistPhase.OWNED_WAL_PENDING;
            maybeAdvanceUndoPersistAfterWork();
        } else {
            undoStatus = status = "撤销恢复进行中：待处理 " + undoRecoveryQueue.size();
        }
    }

    private boolean flushRecoveryResults() {
        if (pendingUndoResultRows.isEmpty()) return true;
        if (forceInFlight() || undoDiskBusy()) return false;
        List<JsonObject> snapshot = new ArrayList<>(pendingUndoResultRows);
        try {
            durableUndoWalAppend(snapshot, true, UndoExecPhase.WORLD_REMOVE_READY);
            // U34: do not clear rows or continue recovery until durable callback.
            return pendingUndoWalBytes == null && !undoForceOnlyPending && !forceInFlight();
        } catch (UndoWalException e) {
            // rows already on pendingUndoResultRows (U28)
            handleUndoWalFailure(e, "RESULT");
            return false;
        } catch (IOException e) {
            blockPersistence(PersistenceBlockReason.UNDO_LOG, "撤销恢复 RESULT 落盘失败：" + concise(e));
            return false;
        }
    }

    /**
     * Advance undo persistence: OWNED_WAL → HISTORY → NOTICE(+COMMIT tri-state) → READY_TO_SEND.
     * U24/U25: COMMIT only via {@link #canWriteUndoCommit}; never re-append after APPENDED.
     */
    private boolean advanceUndoPersist() {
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
                            throw new IOException(status != null ? status : "undo owned_delta flush failed");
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
                            writeOwnedCheckpoint();
                        } catch (IOException cpErr) {
                            checkpointMaintenancePending = true;
                            checkpointMaintenanceError = concise(cpErr);
                            checkpointRetryFailures++;
                            nextCheckpointRetryAt = System.currentTimeMillis() + checkpointRetryBackoffMs();
                            blockPersistence(PersistenceBlockReason.CHECKPOINT, "撤销后检查点提交失败：" + concise(cpErr));
                        }
                        writeState(pendingBatch);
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
            blockPersistence(PersistenceBlockReason.UNDO_LOG, status);
            if (batchWalDirty) {
                try { forceBatchWal(); } catch (IOException ignored) { /* keep pause below */ }
            }
            undoStatus = status = "撤销持久化停在 " + undoPersistPhase + "：" + concise(e);
            return false;
        }
    }

    /** U24/U25/U31: write COMMIT once; only success callback sets DURABLE. */
    private boolean writeUndoCommitIfNeeded() throws IOException {
        if (undoNotice == null || !undoNotice.has("undo_id")) return true;
        if (undoCommitPhase == UndoCommitPhase.DURABLE) return true;
        if (undoCommitPhase == UndoCommitPhase.APPENDED) {
            undoForceOnlyPending = true;
            undoForceSuccessPhase = UndoExecPhase.COMMIT_PENDING;
            retryUndoForceOnly();
            return undoCommitPhase == UndoCommitPhase.DURABLE;
        }
        if (!canWriteUndoCommit()) return false;
        if (forceInFlight() || undoDiskBusy() || undoDiskStructurallyBlocked()) return false;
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
    private void rebuildOpenUndoPrepareKeys(List<JsonObject> openPrepares) {
        openUndoPrepareKeys.clear();
        pendingOpenPrepareKeys = null;
        pendingOpenResultKeys = null;
        if (openPrepares == null) return;
        for (JsonObject prep : openPrepares) {
            String key = undoPrepareKey(prep);
            if (key != null) openUndoPrepareKeys.add(key);
        }
    }

    private void recordUndo(BlockPos p,String id,JsonObject source) {
        String stamp=source==null?"manual":source.get("session_id").getAsString()+":"+source.get("revision").getAsInt();
        if(!stamp.equals(undoStamp)) {
            undoBlocks.clear(); undoStamp=stamp; undoLogPending.clear(); resetUndoLog=true;
            JsonObject header=new JsonObject(); header.addProperty("stamp",stamp); undoLogPending.add(header);
        }
        undoBlocks.put(p.toImmutable(),id); undoCount=undoBlocks.size();
        JsonObject row=new JsonObject(); row.add("pos",xyz(p)); row.addProperty("block",id); undoLogPending.add(row);
    }

    private void updateUndoExpected(BlockPos p, String id) {
        if(!undoBlocks.containsKey(p)) return;
        undoBlocks.put(p.toImmutable(), id);
        JsonObject row=new JsonObject(); row.add("pos",xyz(p)); row.addProperty("block",id); undoLogPending.add(row);
    }

    private void removeUndo(BlockPos p) {
        if(undoBlocks.remove(p)==null) return;
        undoCount=undoBlocks.size();
        JsonObject removed=new JsonObject(); removed.add("remove",xyz(p)); undoLogPending.add(removed);
    }

    private final Map<BlockPos, String> owned = new HashMap<>();
    private volatile String status = "未连接";
    private volatile boolean connected, reachable;
    /** User-initiated pause — highest priority; never cleared by disk callbacks (H03). */
    private volatile boolean userPaused;
    /** Persistence/disk failure pause — cleared when the blocking condition recovers (H03). */
    private volatile boolean persistenceBlocked;
    /** Independent of batch FSM: periodic owned-checkpoint / compact maintenance (H02). */
    private boolean checkpointMaintenancePending;
    private String checkpointMaintenanceError;
    private ChunkImportScheduler chunkImports = new ChunkImportScheduler();
    /** J02: ordered unique chunks in current batch (accept/rebuild). */
    private final List<ChunkPos> batchChunkOrder = new ArrayList<>();
    /** U08: stable spatial chunk order for undo / recovery prefetch window. */
    private final List<ChunkPos> undoChunkOrder = new ArrayList<>();
    /** U50: remaining undo targets per chunk (work + active + recovery). */
    private final Map<ChunkPos, Integer> undoRemainingByChunk = new LinkedHashMap<>();
    /** J02: remaining WAITING ops per chunk. */
    private final Map<ChunkPos, Integer> waitingChunkOps = new LinkedHashMap<>();
    /** J02: remaining PREPARED ops per chunk (must retain tickets). */
    private final Map<ChunkPos, Integer> preparedChunkOps = new LinkedHashMap<>();
    /** Last focus used for chunk-change-driven window sync. */
    private ChunkPos windowSyncedFocus;
    /** J07: monotonic stamp incremented once per SyncBridge.tick(). */
    private long bridgeTickSeq;
    /** J03: backoff for async checkpoint maintenance retries. */
    private long nextCheckpointRetryAt;
    private int checkpointRetryFailures;
    /** GameTest / McPerf Experiment A — replace scheduler window size (I09). */
    public void replaceChunkImportsForTest(ChunkImportScheduler scheduler) {
        if (scheduler == null) throw new IllegalArgumentException("scheduler");
        chunkImports.releaseAll();
        chunkImports = scheduler;
        if (level != null) bindChunkScheduler();
    }
    private volatile int ownedCount, conflictCount, pendingCount, skippedCount;
    private MinecraftServer server;
    private ServerWorld level;
    private volatile BlockPos anchor;
    private Path stateFile;
    private OwnedCheckpoint ownedCheckpoint;
    /** Covered WAL LSN from the loaded checkpoint file (replay filter floor). */
    private long ownedCheckpointLsn;
    /** Next LSN to assign on WAL append (monotonic; independent of replay floor). */
    private long nextWalLsn = 1;
    /**
     * Highest LSN that has completed append+force and is safe for checkpoint coverage (E05).
     * Never advance past in-flight assigned LSNs that are still queued or not durable.
     */
    private long durableAppliedLsn;
    /** True when a previous Worker still holds this archive — block new writes (E04). */
    private boolean archiveWriteBlocked;
    /** F03: tick-driven reconnect disk handoff (no sync sleep on warm reconnect). */
    private enum ReconnectPhase {
        IDLE,
        RECONNECT_REQUESTED,
        WAIT_OLD_DISK_TASK,
        RECOVER_OWNERSHIP,
        REQUEST_BIND
    }
    private ReconnectPhase reconnectPhase = ReconnectPhase.IDLE;
    private UUID reconnectPlayerId;
    private long completedBatchesSinceCheckpoint;
    private long walBytesSinceCheckpoint;
    /** True when WAL/checkpoint recovery failed closed — blocks further generation. */
    private boolean walRecoveryBlocked;
    /** J-03: both owned checkpoint files quarantined — pause until operator rebuilds ownership. */
    private boolean ownedCheckpointBlocked;
    private String walRecoveryError;
    private String walQuarantinePath;
    /** COMMIT WAL stages (T04): append vs force are separate so force failure does not re-append. */
    private enum CommitWalPhase { NOT_WRITTEN, APPENDED, DURABLE }
    private CommitWalPhase commitWalPhase = CommitWalPhase.NOT_WRITTEN;
    private boolean batchCommitMetaDurable;
    /** Undo ownership deltas waiting for Batch WAL append. */
    private final List<JsonObject> pendingUndoOwnedWal = new ArrayList<>();
    /** True while pendingUndoOwnedWal could not be flushed — blocks notice/bind/checkpoint. */
    private boolean undoOwnedWalBlocked;
    /** C02: undo persistence stages before Core /v1/undo is allowed. */
    private enum UndoPersistPhase {
        IDLE,
        OWNED_WAL_PENDING,
        HISTORY_PENDING,
        NOTICE_PENDING,
        READY_TO_SEND
    }
    private UndoPersistPhase undoPersistPhase = UndoPersistPhase.IDLE;
    /** Async Batch hot-path phases (2.3c.2 / wrap-up F01). */
    private enum BatchPersistPhase {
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
    private BatchPersistPhase batchPersistPhase = BatchPersistPhase.IDLE;
    /** Ops prepared in the current async prepare group (indices into batch). */
    private final List<Integer> preparedGroup = new ArrayList<>();
    private List<JsonObject> pendingPrepareRows;
    private List<JsonObject> pendingApplyResultRows;
    /** After APPENDED_NOT_DURABLE on PREPARE/RESULT — force-only then advance to this phase. */
    private BatchPersistPhase pendingGroupForceSuccessPhase;
    private Runnable pendingGroupForceOnSuccess;
    /** Which force-only path to retry while {@link BatchPersistPhase#FORCE_RETRY_PENDING}. */
    private enum ForceRetryKind { NONE, GROUP, COMMIT }
    private ForceRetryKind forceRetryKind = ForceRetryKind.NONE;
    /** LSN span awaiting force after APPENDED_NOT_DURABLE (F05). */
    private WalGroupRange pendingForceRange = WalGroupRange.empty();
    /** F07: batch_begin durable before applyTick may mutate the world. */
    private boolean batchBeginDurable = true;
    /** G01: serialized batch_begin retained for NOT_APPENDED retry. */
    private byte[] pendingBeginBytes;
    private WalGroupRange pendingBeginRange = WalGroupRange.empty();
    /**
     * D3-R19: deferred ACK after async checkpoint — bound to PersistenceContext + batch identity.
     * Must not publish ACK for a different archive/session/batch.
     */
    private record PendingAckContinuation(
            PersistenceContext context,
            String sessionId,
            String batchId,
            Runnable action
    ) {}
    private PendingAckContinuation pendingAckAfterCheckpoint;
    /** Async persistence worker; FORCE/append may leave the server thread. */
    private PersistenceWorker persistenceWorker = new PersistenceWorker();
    /** In-flight async persistence handle — never leave stuck after generation change (D01). */
    private ActivePersistenceTask activePersistence;
    /** Latest Worker future — GameTest drain joins this before pumping server tasks (D11). */
    private volatile CompletableFuture<?> activePersistenceFuture;
    /**
     * D3-R04/R10: bounded server-bound hop queue — never a single shared Runnable slot.
     * Each hop captures server + PersistenceContext + taskId; overflow drops only stale hops.
     */
    /** D3-R06: monotonic compact wait budget (production 5s; GameTest may shorten). */
    private long compactWaitBudgetNanos = TimeUnit.MILLISECONDS.toNanos(5_000L);
    private static final int MAX_PERSISTENCE_HOPS = 64;
    private final ConcurrentLinkedQueue<PersistenceHop> pendingPersistenceHops = new ConcurrentLinkedQueue<>();
    private record PersistenceHop(
            MinecraftServer target,
            PersistenceContext context,
            long taskId,
            Runnable command
    ) {}
    private long nextPersistenceTaskId = 1;
    /** Bumped on every WAL append; async FORCE callback only clears dirty if unchanged. */
    private long walAppendEpoch;
    /** Backpressure when the persistence queue rejects submit. */
    private boolean persistBackpressured;
    private Path pairingFile;
    private String worldId, session, token;
    private int port, generation, cursor;
    private boolean busy;
    private long nextPoll, nextHeartbeat, nextBindCleanup;
    private long requestSerial, requestTicket;
    private int ackFailures;
    private JsonObject batch, ack, pendingBatch;
    private JsonArray results;
    private boolean worldLoaded;
    private boolean automaticConnect;
    private boolean bindCleanupPending, pendingRecovered, bindAfterRecovery, recoveryWalReplayed;
    private ChunkPos recoveryFocusChunk;
    private boolean recoveryProgressed;
    private final List<JsonObject> pendingResultWal = new ArrayList<>();
    private final McPerfStats perf = new McPerfStats();
    private int revokeEpoch;
    private int undoNoticeDirty; // positions added since last notice persist
    private boolean undoNoticeFileCleanupPending;
    private boolean undoEpochResync; // clamp notice epoch after Core rebuild / ahead-epoch 400
    private String lastConfirmedUndoId; // durable ACK identity; journal with same id is orphan
    /** Soft limit before switching bind/undo to segmented /v1/payload uploads. */
    private static final int PAYLOAD_SOFT_LIMIT = 6 * 1024 * 1024;
    /** Hard assemble cap — must match Core MAX_PAYLOAD_BYTES. */
    private static final int MAX_PAYLOAD_BYTES = 64 * 1024 * 1024;
    private static final int PAYLOAD_PART_CHARS = 4 * 1024 * 1024;
    private List<String> payloadParts;
    private int payloadPartIndex;
    private String payloadRequestId, payloadKind;
    private JsonObject payloadCommit;
    private JsonObject payloadUndoNotice; // original notice while segmented undo is in flight
    /**
     * ED-00C: immutable connection identity for cancel — captured when upload starts,
     * never uses post-reconnect token/port.
     */
    private PayloadCancelIdentity payloadCancelIdentity;

    /** Snapshot of cancel identity; public so GameTest observers can inspect without static token copies. */
    public record PayloadCancelIdentity(
            String session, String requestId, String kind, String token, int port, int generation) {}

    /** ED-R01/R02: async StagingCorrupt cancel — never block the server thread. */
    private enum PayloadCancelPhase { IDLE, CANCEL_PENDING, CANCEL_RETRY_WAIT, CANCEL_FAILED }

    private static final int MAX_PAYLOAD_RECOVERY_CYCLES = 3;

    private PayloadCancelPhase payloadCancelPhase = PayloadCancelPhase.IDLE;
    private int payloadCancelAttempts;
    /** Full cancel→remint cycles for one logical upload (ED-R05 / P2-01). */
    private int payloadRecoveryCycles;
    private long nextPayloadCancelAt;
    private long payloadCancelSerial;
    private long payloadCancelTicket;
    /** Test-only: delay cancel HTTP on the io thread (ED-R01). */
    public static volatile long testCancelHttpDelayMs;
    /** Test-only: force cancel HTTP failure (ED-R02). */
    public static volatile boolean testCancelHttpForceFail;
    /**
     * Test-only observer invoked from sendCancelHttp (ED-R03/R05).
     * Production never retains a static token copy — tests capture in their own fields.
     */
    public static volatile Consumer<PayloadCancelIdentity> testOnCancelHttp;

    /** Terminal: oversized undo/bind must not reserialize every tick. */
    private boolean payloadOversized;
    /** Terminal: permanent protocol/HTTP reject — keep notice, stop auto-send. */
    private boolean payloadSendTerminal;
    /** Owned size when bind oversized terminal was set; unchanged size skips reserialize. */
    private int payloadTerminalOwnedCount = -1;
    private long nextConnect;
    private long nextPairingCheck;
    /** Soft-park when the reference player leaves creative — keep world/owned/anchor. */
    private boolean creativeParked;
    private boolean parkedWantedConnect;
    /** D3-R15: explicit user/auto connect intent — not inferred from generic busy. */
    private boolean userConnectWanted;
    /** D3-R12: pairing confirmed; wait for persistence boundary before publishing port/token. */
    private boolean pairingSwitchPending;
    private int confirmedPairingPort;
    private String confirmedPairingToken;
    /** D3-R16: Core RECOVERY_REQUIRED — pause auto-reconnect; keep local txn for drain. */
    private boolean coreRecoveryFaulted;
    /**
     * E30-D3.1: why world mutation is held. Soft holds must not invalidate persistence.
     * {@link #creativeParked} remains true whenever this is not {@code NONE} (GameTest compat).
     */
    public enum LifecycleHoldReason {
        NONE, USER_PAUSED, NON_CREATIVE, OFF_DIMENSION, PLAYER_ABSENT
    }
    private LifecycleHoldReason lifecycleHold = LifecycleHoldReason.NONE;
    /** Debounce pairing file port/token flips before abandoning the live session. */
    private int pairingChangeVotes;
    private int pendingPairingPort;
    private String pendingPairingToken;
    private UUID referencePlayer;
    private volatile String anchorDimension;
    private volatile boolean referenceAbove, anchorLocked;
    private volatile String anchorDescription = "模型参考点：尚未设置";
    private JsonObject reverseUpload;
    private JsonArray reverseBlocks, reversePalette;
    private final Map<String,Integer> reversePaletteIds = new HashMap<>();
    private JsonArray reverseRun;
    private int reverseLastIndex;
    private int reverseRadius, reverseCursor;
    private volatile String reverseStatus = "";
    private volatile boolean reverseScanning;
    private String reverseSentId;
    public String reverseStatus() { return reverseStatus; }

    public void exportArea(MinecraftServer target, UUID playerId, int radius) {
        if (target != server || !connected() || anchor == null) { reverseStatus="请先设置参考点并连接服务"; return; }
        var player=target.getPlayerManager().getPlayer(playerId);
        if (player==null || player.getEntityWorld()!=level) { reverseStatus="请回到已绑定维度"; return; }
        if (undoRunning || undoRequested || reverseScanning || reverseUpload!=null || busy || batch!=null || ack!=null || pendingCount>0) { reverseStatus="正在处理，请等待生成或上次导出完成"; return; }
        if (radius<1 || radius>64) { reverseStatus="导出半径必须为 1–64 格"; return; }
        reverseRadius=radius; reverseCursor=0; reverseBlocks=new JsonArray(); reversePalette=new JsonArray(); reversePaletteIds.clear(); reverseRun=null; reverseScanning=true;
        reverseStatus="正在分帧扫描方块…";
    }

    // Wave B: multi-ticket sliding window via ChunkImportScheduler (G07–G15).
    private boolean chunkLoadFailed;
    /** Reflection/GameTest alias for current focus ticket (kept in sync with scheduler). */
    private ChunkPos importChunk;
    private CompletableFuture<?> importChunkFuture;
    private void bindChunkScheduler() {
        chunkImports.bindLevel(level);
        chunkImports.setWaitListener(() -> perf.addChunkWaitTick(bridgeTickSeq));
        chunkImports.setWaitCheckListener(perf::addChunkWaitCheck);
        chunkImports.setTicketRequestListener(perf::addChunkTicketRequest);
        chunkImports.setTicketReleaseListener(perf::addChunkTicketRelease);
        chunkImports.setReloadListener(perf::addChunkReload);
        chunkImports.setPrefetchHitListener(perf::addChunkPrefetchHit);
        chunkImports.setLoadLatencyListener(perf::addChunkLoadLatencyMs);
        chunkImports.setHoldLatencyListener(perf::addChunkTicketHoldMs);
        chunkImports.setActiveTicketsListener(perf::noteActiveTickets);
        perf.noteActiveTickets(chunkImports.heldCount());
    }
    private void syncImportChunkAlias() {
        importChunk = chunkImports.importChunk();
        importChunkFuture = chunkImports.importChunkFuture();
    }
    private void releaseImportChunk() {
        chunkImports.releaseAll();
        syncImportChunkAlias();
        windowSyncedFocus = null;
    }

    /** J02: rebuild ordered chunk index + WAITING/PREPARED counts from current batch. */
    private void rebuildBatchChunkIndex() {
        batchChunkOrder.clear();
        waitingChunkOps.clear();
        preparedChunkOps.clear();
        windowSyncedFocus = null;
        if (batch == null || !batch.has("operations") || !batch.has("op_states")) return;
        JsonArray operations = batch.getAsJsonArray("operations");
        JsonArray states = batch.getAsJsonArray("op_states");
        Set<ChunkPos> seen = new LinkedHashSet<>();
        for (int i = 0; i < states.size(); i++) {
            String st = states.get(i).getAsString();
            ChunkPos c = ChunkImportScheduler.chunkOf(pos(operations.get(i).getAsJsonObject().getAsJsonArray("pos")));
            if (seen.add(c)) batchChunkOrder.add(c);
            if (OP_WAITING.equals(st)) waitingChunkOps.merge(c, 1, Integer::sum);
            else if (OP_PREPARED.equals(st)) preparedChunkOps.merge(c, 1, Integer::sum);
        }
    }

    private void clearBatchChunkIndex() {
        batchChunkOrder.clear();
        waitingChunkOps.clear();
        preparedChunkOps.clear();
        windowSyncedFocus = null;
    }

    private boolean chunkHasRemainingOps(ChunkPos c) {
        return waitingChunkOps.getOrDefault(c, 0) > 0 || preparedChunkOps.getOrDefault(c, 0) > 0;
    }

    /** J02: track op state transitions for the chunk window index. */
    private void setOpState(int index, String newState) {
        if (batch == null || !batch.has("op_states")) return;
        JsonArray states = batch.getAsJsonArray("op_states");
        String old = states.get(index).getAsString();
        if (Objects.equals(old, newState)) return;
        states.set(index, new JsonPrimitive(newState));
        if (!batch.has("operations")) return;
        ChunkPos c = ChunkImportScheduler.chunkOf(
                pos(batch.getAsJsonArray("operations").get(index).getAsJsonObject().getAsJsonArray("pos")));
        boolean oldWaiting = OP_WAITING.equals(old);
        boolean oldPrepared = OP_PREPARED.equals(old);
        boolean newWaiting = OP_WAITING.equals(newState);
        boolean newPrepared = OP_PREPARED.equals(newState);
        if (oldWaiting) decChunkCount(waitingChunkOps, c);
        if (oldPrepared) decChunkCount(preparedChunkOps, c);
        if (newWaiting) waitingChunkOps.merge(c, 1, Integer::sum);
        if (newPrepared) preparedChunkOps.merge(c, 1, Integer::sum);
        if ((oldWaiting || oldPrepared) && !newWaiting && !newPrepared && !chunkHasRemainingOps(c)) {
            // K03: advance focus after drain — but not mid WORLD_APPLY (G09 fixed PREPARED focus).
            if (batchPersistPhase == BatchPersistPhase.WORLD_APPLY_READY
                    || batchPersistPhase == BatchPersistPhase.RESULT_PENDING
                    || batchPersistPhase == BatchPersistPhase.PREPARE_PENDING) {
                return;
            }
            ChunkPos nextFocus = nextRemainingChunkFocus();
            if (nextFocus == null) {
                releaseImportChunk();
                clearBatchChunkIndex();
            } else {
                maybeSyncImportWindow(nextFocus, true);
            }
        }
    }

    /** First batch chunk that still has WAITING/PREPARED ops, or null if none. */
    private ChunkPos nextRemainingChunkFocus() {
        for (ChunkPos c : batchChunkOrder) {
            if (chunkHasRemainingOps(c)) return c;
        }
        return null;
    }

    private static void decChunkCount(Map<ChunkPos, Integer> map, ChunkPos c) {
        Integer n = map.get(c);
        if (n == null) return;
        if (n <= 1) map.remove(c);
        else map.put(c, n - 1);
    }

    /**
     * J01/J02: demand window — protect focus + PREPARED + prior WAITING; prefetch limited ahead.
     * Recalculate only on focus change or forced events (drain / fail / resume / rebuild).
     */
    private void maybeSyncImportWindow(ChunkPos focusChunk, boolean force) {
        if (!force && focusChunk != null && focusChunk.equals(windowSyncedFocus)) return;
        syncImportWindow(focusChunk);
    }

    private void syncImportWindow(ChunkPos focusChunk) {
        bindChunkScheduler();
        // U08: undo / recovery drive the same ticket window with undoChunkOrder + prefetch=2.
        if (undoWindowActive()) {
            syncUndoImportWindow(focusChunk);
            return;
        }
        // K03: if caller still passes a drained focus, promote to the next remaining chunk.
        if (focusChunk != null && !chunkHasRemainingOps(focusChunk)) {
            ChunkPos promoted = nextRemainingChunkFocus();
            if (promoted == null) {
                releaseImportChunk();
                windowSyncedFocus = null;
                return;
            }
            focusChunk = promoted;
        }
        List<ChunkPos> protectedChunks = new ArrayList<>();
        if (focusChunk != null) protectedChunks.add(focusChunk);
        // Prior chunks that still have work must not be evicted while focus advances.
        for (ChunkPos c : batchChunkOrder) {
            if (focusChunk != null && c.equals(focusChunk)) break;
            if (chunkHasRemainingOps(c)) protectedChunks.add(c);
        }
        for (ChunkPos c : preparedChunkOps.keySet()) {
            if (preparedChunkOps.getOrDefault(c, 0) > 0 && !protectedChunks.contains(c))
                protectedChunks.add(c);
        }
        List<ChunkPos> ahead = new ArrayList<>();
        // If focus has no remaining ops (should be rare after promote), treat as already past.
        boolean pastFocus = focusChunk == null || !chunkHasRemainingOps(focusChunk);
        for (ChunkPos c : batchChunkOrder) {
            if (!chunkHasRemainingOps(c)) continue;
            if (!pastFocus) {
                if (c.equals(focusChunk)) pastFocus = true;
                continue;
            }
            if (focusChunk != null && c.equals(focusChunk)) continue;
            ahead.add(c);
            if (ahead.size() >= chunkImports.prefetchLimit()) break;
        }
        chunkImports.syncWindow(focusChunk, protectedChunks, ahead);
        windowSyncedFocus = focusChunk;
        syncImportChunkAlias();
    }

    private boolean undoWindowActive() {
        return undoRunning || undoRecoveryActive || !undoRecoveryQueue.isEmpty()
                || !undoWorkQueue.isEmpty() || !undoActiveGroup.isEmpty()
                || undoExecPhase == UndoExecPhase.PREPARE_PENDING
                || undoExecPhase == UndoExecPhase.WORLD_REMOVE_READY
                || undoExecPhase == UndoExecPhase.RESULT_PENDING;
    }

    /** U50: O(1) remaining-work probe via per-chunk index (no full queue scans). */
    private boolean undoChunkHasRemainingWork(ChunkPos c) {
        if (c == null) return false;
        return undoRemainingByChunk.getOrDefault(c, 0) > 0;
    }

    private ChunkPos nextUndoChunkFocus() {
        for (ChunkPos c : undoChunkOrder) {
            if (undoChunkHasRemainingWork(c)) return c;
        }
        return null;
    }

    private void syncUndoImportWindow(ChunkPos focusChunk) {
        if (focusChunk != null && !undoChunkHasRemainingWork(focusChunk)) {
            ChunkPos promoted = nextUndoChunkFocus();
            if (promoted == null) {
                // Keep tickets until enterUndoDrainAfterResults / finish explicitly releases.
                windowSyncedFocus = null;
                syncImportChunkAlias();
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
            if (ahead.size() >= chunkImports.prefetchLimit()) break;
        }
        chunkImports.syncWindow(focusChunk, protectedChunks, ahead);
        windowSyncedFocus = focusChunk;
        syncImportChunkAlias();
    }

    private boolean ensureImportChunk(BlockPos p) {
        bindChunkScheduler();
        ChunkPos chunk = ChunkImportScheduler.chunkOf(p);
        maybeSyncImportWindow(chunk, false);
        if (chunkImports.ensure(p)) {
            chunkLoadFailed = false;
            syncImportChunkAlias();
            return true;
        }
        syncImportChunkAlias();
        if (chunkImports.isFailed()) {
            chunkLoadFailed = true;
            blockPersistence(PersistenceBlockReason.CHUNK_LOAD, "区块加载失败，已暂停；可继续重试");
            chunkImports.releaseAll();
            windowSyncedFocus = null;
            syncImportChunkAlias();
            return false;
        }
        status = "正在加载模型区块 " + chunk.x + ", " + chunk.z + "…";
        return false;
    }

    /** Query the server chunk cache without requesting chunk loading/generation. */
    private boolean hasLoadedChunk(BlockPos pos) {
        if (level == null) return false;
        return level.getChunkManager().isChunkLoaded(
            ChunkSectionPos.getSectionCoord(pos.getX()),
            ChunkSectionPos.getSectionCoord(pos.getZ()));
    }

    private void scanReverseTick() {
        int side=2*reverseRadius+1, total=side*side*side;
        long deadline=System.nanoTime()+2_000_000;
        int processed=0;
        while(reverseCursor<total && processed++<1024 && System.nanoTime()<deadline) {
            int index=reverseCursor++;
            int x=index%side-reverseRadius, y=(index/side)%side-reverseRadius, z=index/(side*side)-reverseRadius;
            BlockPos p=anchor.add(x,y,z);
            if (!level.isInBuildLimit(p)) continue;
            if (!hasLoadedChunk(p)) { reverseScanning=false; reverseBlocks=null; reverseStatus="范围包含未加载区块，请缩小范围或靠近参考点"; return; }
            BlockState state=level.getBlockState(p);
            if (state.isAir()) continue;
            String block=Registries.BLOCK.getId(state.getBlock()).toString();
            boolean opaque=state.isOpaque() && state.isFullCube(level,p);
            String key=block+":"+opaque;
            Integer paletteId=reversePaletteIds.get(key);
            if(paletteId==null) {
                paletteId=reversePalette.size(); reversePaletteIds.put(key,paletteId);
                JsonObject entry=new JsonObject(); entry.addProperty("block",block); entry.addProperty("opaque",opaque); reversePalette.add(entry);
            }
            if(reverseRun!=null && index==reverseLastIndex+1 && reverseRun.get(2).getAsInt()==paletteId) {
                reverseRun.set(1,new com.google.gson.JsonPrimitive(reverseRun.get(1).getAsInt()+1));
            } else {
                reverseRun=new JsonArray(); reverseRun.add(index); reverseRun.add(1); reverseRun.add(paletteId); reverseBlocks.add(reverseRun);
                // Bound worst-case fragmented data, independently of radius.
                if(reverseBlocks.size()>100000) { reverseScanning=false; reverseBlocks=null; reverseStatus="模型过于碎片化，请缩小导出半径"; return; }
            }
            reverseLastIndex=index;
        }
        reverseStatus="扫描方块 "+reverseCursor+" / "+total;
        if (reverseCursor==total) {
            reverseScanning=false; reverseUpload=new JsonObject();
            reverseUpload.addProperty("session_id",session); reverseUpload.addProperty("job_id",UUID.randomUUID().toString());
            reverseUpload.addProperty("radius",reverseRadius); reverseUpload.add("runs",reverseBlocks); reverseUpload.add("palette",reversePalette); reverseBlocks=null;
            reverseStatus="正在合并表面并发送到 SketchUp…";
        }
    }

    public String status() { return status; }
    static boolean supportsBlock(String id) { return ALLOWED.contains(id); }
    public boolean connected() { return connected && reachable; }
    public boolean paused() { return userPaused || persistenceBlocked || lifecycleHold != LifecycleHoldReason.NONE; }
    public boolean userPaused() { return userPaused; }
    public boolean persistenceBlocked() { return persistenceBlocked; }
    public LifecycleHoldReason lifecycleHoldReason() { return lifecycleHold; }
    /** E30-D3.1: SET / new batch world mutation. Soft holds and userPaused block this. */
    public boolean allowsWorldMutation() {
        if (!worldLoaded || level == null || server == null) return false;
        if (userPaused || persistenceBlocked) return false;
        // D3-R12/R16: confirmed pairing switch or Core recovery fault — no new world work.
        if (pairingSwitchPending || coreRecoveryFaulted) return false;
        if (lifecycleHold != LifecycleHoldReason.NONE || creativeParked) return false;
        if (referencePlayer != null) {
            ServerPlayerEntity player = server.getPlayerManager().getPlayer(referencePlayer);
            if (player == null || player.isSpectator() || !player.isInCreativeMode()) return false;
            if (!playerInBoundDimension(player)) return false;
        }
        return true;
    }
    /**
     * Undo world writes: soft lifecycle holds still block; {@link #userPaused} does not —
     * {@link #undoImport} intentionally pauses generation while Undo runs.
     */
    public boolean allowsUndoWorldMutation() {
        if (!worldLoaded || level == null || server == null) return false;
        if (persistenceBlocked) return false;
        if (lifecycleHold == LifecycleHoldReason.OFF_DIMENSION
                || lifecycleHold == LifecycleHoldReason.PLAYER_ABSENT
                || lifecycleHold == LifecycleHoldReason.NON_CREATIVE)
            return false;
        if (creativeParked && lifecycleHold != LifecycleHoldReason.NONE
                && lifecycleHold != LifecycleHoldReason.USER_PAUSED)
            return false;
        if (referencePlayer != null) {
            ServerPlayerEntity player = server.getPlayerManager().getPlayer(referencePlayer);
            if (player == null || player.isSpectator() || !player.isInCreativeMode()) return false;
            if (!playerInBoundDimension(player)) return false;
        }
        return true;
    }
    /** E30-D3.1: persistence wrap-up allowed while soft-held (not after hard world stop). */
    public boolean allowsPersistenceDrain() {
        return worldLoaded && level != null && server != null && !archiveWriteBlocked;
    }
    /** Production mutation gate for new SET batches — includes player/dimension/creative soft holds. */
    public boolean canGenerate() { return allowsWorldMutation(); }
    public PersistenceBlockReason persistenceBlockReason() { return persistenceBlockReason; }
    /** Typed persistence / disk failure reasons for resume (I01). */
    public enum PersistenceBlockReason {
        NONE, CHUNK_LOAD, WAL_APPEND, WAL_FORCE, CHECKPOINT, METADATA_CLEAR, ARCHIVE_GATE, STRUCTURAL, UNDO_LOG, OTHER
    }
    private PersistenceBlockReason persistenceBlockReason = PersistenceBlockReason.NONE;
    private void blockPersistence(String message) {
        blockPersistence(PersistenceBlockReason.OTHER, message);
    }
    private void blockPersistence(PersistenceBlockReason reason, String message) {
        PersistenceBlockReason next = reason == null ? PersistenceBlockReason.OTHER : reason;
        // K02: STRUCTURAL / dual-corrupt owned must not be downgraded by temporary CHECKPOINT/WAL/OTHER.
        if (persistenceBlockReason == PersistenceBlockReason.STRUCTURAL
                || walRecoveryBlocked
                || ownedCheckpointBlocked) {
            if (next != PersistenceBlockReason.STRUCTURAL) {
                if (message != null) status = message;
                return;
            }
        }
        persistenceBlocked = true;
        persistenceBlockReason = next;
        if (message != null) status = message;
    }
    private void clearPersistenceBlock() {
        persistenceBlocked = false;
        persistenceBlockReason = PersistenceBlockReason.NONE;
    }

    /** U39: Undo success only clears temporary Undo/WAL-force blocks — never STRUCTURAL/CHECKPOINT/etc. */
    private void clearUndoTempPersistenceBlock() {
        if (persistenceBlockReason == PersistenceBlockReason.WAL_FORCE
                || persistenceBlockReason == PersistenceBlockReason.UNDO_LOG
                || persistenceBlockReason == PersistenceBlockReason.WAL_APPEND
                || persistenceBlockReason == PersistenceBlockReason.OTHER
                || persistenceBlockReason == PersistenceBlockReason.CHUNK_LOAD
                || persistenceBlockReason == PersistenceBlockReason.NONE) {
            clearPersistenceBlock();
        }
    }
    public String counts() { return "已管理 " + ownedCount + "  待处理 " + pendingCount + "  跳过 " + skippedCount + "  失败 " + conflictCount; }
    public String anchorDescription() { return anchorDescription; }
    public BlockPos referenceAnchor() { return anchor; }
    public String referenceDimension() { return anchorDimension; }
    public boolean referenceLocked() { return anchorLocked; }
    public boolean referenceAbove() { return referenceAbove; }
    public void toggleReferenceAbove() { referenceAbove = !referenceAbove; }

    public void connect(MinecraftServer target, UUID playerId) {
        // ED-R05: CANCEL_FAILED recovery must work while still connected / with undo notice.
        if (payloadCancelPhase == PayloadCancelPhase.CANCEL_FAILED) {
            retryFailedPayloadCancelRecovery();
            return;
        }
        if (connected && !reachable && !busy) { nextPoll=0; nextHeartbeat=0; status="正在重试连接，保留当前批次…"; return; }
        if (undoRunning || undoRequested) { status="请等待撤销完成"; return; }
        if (connected || busy) { status = "已有连接，请使用暂停/继续"; return; }
        if (target.isDedicated()) { status = "预览版只支持本机单人世界"; return; }
        try {
            // D3-R15: explicit connect intent survives Soft Hold mid-bind.
            userConnectWanted = true;
            coreRecoveryFaulted = false;
            reconnectPhase = ReconnectPhase.RECONNECT_REQUESTED;
            reconnectPlayerId = playerId;
            prepareWorld(target, playerId);
            referencePlayer=playerId;
            // F03: warm prepareWorld may skip await — never bind until prior disk work is idle.
            if (!diskIdleForReconnect()) {
                reconnectPhase = ReconnectPhase.WAIT_OLD_DISK_TASK;
                status = "等待上一存档磁盘任务结束后再连接…";
                return;
            }
            continueConnectAfterDiskIdle(target, playerId);
        } catch (Exception e) {
            reconnectPhase = ReconnectPhase.IDLE;
            status = "连接失败：" + concise(e);
        }
    }

    /**
     * D3-R13: Worker Future done ≠ business callback consumed.
     * Reconnect / pairing switch requires handle cleared, hops drained, and durable wrap-up safe.
     */
    private boolean diskIdleForReconnect() {
        if (activePersistence != null)
            return false;
        if (hasPendingPersistenceHopsForServer(server))
            return false;
        if (persistenceWorker != null && !persistenceWorker.isShutdown() && !persistenceWorker.isIdle())
            return false;
        if (!pendingResultWal.isEmpty())
            return false;
        if (commitWalPhase == CommitWalPhase.APPENDED)
            return false;
        if (batchPersistPhase == BatchPersistPhase.BEGIN_PENDING
                || batchPersistPhase == BatchPersistPhase.RESULT_PENDING
                || batchPersistPhase == BatchPersistPhase.COMMIT_PENDING
                || batchPersistPhase == BatchPersistPhase.METADATA_PENDING
                || batchPersistPhase == BatchPersistPhase.FORCE_RETRY_PENDING)
            return false;
        if (undoDiskBusy())
            return false;
        if (undoExecPhase != UndoExecPhase.IDLE && undoExecPhase != UndoExecPhase.ACKED
                && undoExecPhase != UndoExecPhase.READY_TO_SEND)
            return false;
        return tryRefreshArchiveGate();
    }

    private boolean hasPendingPersistenceHopsForServer(MinecraftServer expected) {
        if (pendingPersistenceHops.isEmpty()) return false;
        for (PersistenceHop hop : pendingPersistenceHops) {
            if (hop == null) continue;
            if (isStalePersistenceHop(hop)) continue;
            if (expected != null && hop.target() != null && hop.target() != expected) continue;
            return true;
        }
        return false;
    }

    private boolean isStalePersistenceHop(PersistenceHop hop) {
        if (hop == null) return true;
        if (hop.target() != null && server != null && hop.target() != server) return true;
        if (hop.context() == null) return true;
        return !hop.context().matches(currentPersistenceContext());
    }

    private void continueConnectAfterDiskIdle(MinecraftServer target, UUID playerId) throws Exception {
            reconnectPhase = ReconnectPhase.RECOVER_OWNERSHIP;
            if (anchor == null) {
                reconnectPhase = ReconnectPhase.IDLE;
                status = "请先用同步工具右键方块设置模型参考点";
                return;
            }
            pairingFile=findPairingFile();
            if (pairingFile==null) throw new IOException("未找到配对文件，请在 SketchUp 点击启动并连接；预期路径："+pairingPathHint());
            JsonObject pairing = JsonParser.parseString(Files.readString(pairingFile)).getAsJsonObject();
            String newToken = pairing.get("token").getAsString();
            int newPort = pairing.get("port").getAsInt();
            if (newPort < 1 || newPort > 65535 || newToken.length() < 16) throw new IOException("配对配置无效");
            // ED-00C: cancel with OLD connection snapshot before publishing new pairing.
            cancelActivePayload("reconnect");
            token = newToken;
            port = newPort;
            SU2MC.LOGGER.info("Connecting SU2MC core using {} on 127.0.0.1:{}",pairingFile,port);
            session = UUID.randomUUID().toString();
            generation++;
            invalidateActivePersistence();
            coreRecoveryFaulted = false;
            clearPayloadContext();
            reverseScanning=false; reverseBlocks=null; reverseUpload=null; reverseSentId=null;
            JsonObject unfinished=batch!=null?batch:pendingBatch;
            if(batch!=null) pendingRecovered=false;
            // C01/D05/F04: APPENDED is not ACK-ready — force journal even if dirty cleared.
            if (unfinished != null && commitWalPhase == CommitWalPhase.APPENDED) {
                try {
                    forceBatchWalIfNeeded(true);
                    commitWalPhase = CommitWalPhase.DURABLE;
                    unfinished.addProperty("commit_durable", true);
                    unfinished.remove("commit_appended");
                    writeState(unfinished);
                } catch (IOException forceFail) {
                    blockPersistence(PersistenceBlockReason.WAL_FORCE, status);
                    commitWalPhase = CommitWalPhase.APPENDED;
                    forceRetryKind = ForceRetryKind.COMMIT;
                    batchPersistPhase = BatchPersistPhase.FORCE_RETRY_PENDING;
                    reconnectPhase = ReconnectPhase.IDLE;
                    status = "COMMIT 已追加但刷盘未完成，保留未完成批次：" + concise(forceFail);
                    pendingBatch = unfinished.deepCopy();
                    // D05: do not continue replay/recover/bind until disk recovers.
                    return;
                }
            }
            if (unfinished != null && isAckWaitingBatch(unfinished)) {
                unfinished = null;
                pendingBatch = null;
                pendingRecovered = false;
                commitWalPhase = CommitWalPhase.NOT_WRITTEN;
            }
            pendingBatch=unfinished==null?null:unfinished.deepCopy();
            // New session must never continue or ACK an old batch under the new UUID.
            batch = null; ack = null; cursor = 0; results = null;
            ownedCount = owned.size(); conflictCount = 0; pendingCount = 0;
            ackFailures=0;
            bindAfterRecovery = false;
            recoveryWalReplayed = false;
            recoveryFocusChunk = null;
            pendingResultWal.clear();
            if (!flushPendingUndoOwnedWal()) {
                status = "撤销所有权尚未落盘，暂缓连接：" + status;
                return;
            }
            if (pendingBatch != null) {
                // Snapshot + WAL → finish ownership recovery before formal bind.
                replayBatchWal(pendingBatch);
                recoveryWalReplayed = true;
                if (walRecoveryBlocked) return;
                abandonUnexecutedOps(pendingBatch);
                pendingRecovered = recover(pendingBatch);
                if (recoveryProgressed) checkpointBatch(pendingBatch);
                if (pendingRecovered) {
                    maybeOwnedCheckpoint(true);
                    recoveryFocusChunk = null;
                } else {
                    bindAfterRecovery = true;
                    automaticConnect = false;
                    status = paused() ? "正在认领未完成所有权（已暂停）" : "正在认领未完成所有权，稍后再绑定";
                    return;
                }
            } else saveWorldMetadata();
            reconnectPhase = ReconnectPhase.REQUEST_BIND;
            requestBind();
            reconnectPhase = ReconnectPhase.IDLE;
    }

    private void requestBind() {
        if (!flushPendingUndoOwnedWal()) {
            status = "撤销所有权尚未落盘，暂缓绑定：" + status;
            return;
        }
        // Oversized terminal: skip full owned serialization until owned size changes or bind succeeds.
        if (payloadOversized && payloadTerminalOwnedCount >= 0 && ownedCount == payloadTerminalOwnedCount) {
            status = "模型数据超过 " + (MAX_PAYLOAD_BYTES / 1024 / 1024) + " MiB 上限，已停止自动重试";
            return;
        }
        JsonArray ownedPayload = ownedJson();
        String ownedText = ownedPayload.toString();
        status = "正在连接本机服务…";
        if (ownedText.length() <= PAYLOAD_SOFT_LIMIT) {
            JsonObject hello = new JsonObject();
            hello.addProperty("world_id", worldId); hello.addProperty("dimension", dimension());
            hello.addProperty("session_id", session); hello.add("anchor", xyz(anchor)); hello.add("owned", ownedPayload);
            putBuildHeight(hello);
            request("/v1/bind", hello, this::onBindSuccess);
            return;
        }
        startPayloadUpload("bind", ownedText, bindCommitBody());
    }

    private JsonObject bindCommitBody() {
        JsonObject commit = new JsonObject();
        commit.addProperty("world_id", worldId);
        commit.addProperty("dimension", dimension());
        commit.addProperty("session_id", session);
        commit.add("anchor", xyz(anchor));
        putBuildHeight(commit);
        return commit;
    }

    /** Dimension build limits for Core clip + SketchUp height warnings. */
    private void putBuildHeight(JsonObject target) {
        if (level == null) return;
        target.addProperty("build_min_y", level.getBottomY());
        target.addProperty("build_max_y", level.getTopYInclusive());
    }

    private void onBindSuccess(JsonObject reply) {
        // D3-R09: Soft Hold must not be reactivated by a late bind callback.
        if (lifecycleHold != LifecycleHoldReason.NONE || creativeParked) {
            parkedWantedConnect = true;
            automaticConnect = false;
            bindAfterRecovery = false;
            return;
        }
        connected = true;
        automaticConnect = false;
        bindAfterRecovery = false;
        clearPayloadContext();
        payloadOversized = false;
        payloadSendTerminal = false;
        payloadTerminalOwnedCount = -1;
        if (reply.has("revoke_epoch")) revokeEpoch = reply.get("revoke_epoch").getAsInt();
        if (undoEpochResync && undoNotice != null) {
            undoNotice.addProperty("epoch", revokeEpoch);
            undoEpochResync = false;
        }
        bindCleanupPending = true;
                finishBindCleanup();
    }

    private static List<String> splitPayloadText(String text) {
        List<String> parts = new ArrayList<>();
        for (int i = 0; i < text.length(); i += PAYLOAD_PART_CHARS)
            parts.add(text.substring(i, Math.min(text.length(), i + PAYLOAD_PART_CHARS)));
        return parts;
    }

    private void startPayloadUpload(String kind, String assembledJson, JsonObject commitMeta) {
        if (payloadOversized || payloadSendTerminal) {
            status = payloadOversized
                    ? ("模型数据超过 " + (MAX_PAYLOAD_BYTES / 1024 / 1024) + " MiB 上限，已停止自动重试")
                    : "分段上传已终止，保留记录等待处理";
            return;
        }
        int bytes = assembledJson.getBytes(StandardCharsets.UTF_8).length;
        if (bytes > MAX_PAYLOAD_BYTES) {
            clearPayloadContext();
            payloadOversized = true;
            payloadSendTerminal = true;
            if ("bind".equals(kind)) payloadTerminalOwnedCount = ownedCount;
            if ("undo".equals(kind)) {
                // Keep notice on disk for forensics but stop the send loop.
                payloadUndoNotice = null;
                if (undoNotice != null) quarantineUndoNotice("payload exceeds " + (MAX_PAYLOAD_BYTES / 1024 / 1024) + " MiB");
            }
            status = "模型数据超过 " + (MAX_PAYLOAD_BYTES / 1024 / 1024) + " MiB 上限，已停止自动重试";
            return;
        }
        payloadOversized = false;
        payloadKind = kind;
        payloadRequestId = UUID.randomUUID().toString();
        payloadParts = splitPayloadText(assembledJson);
        payloadPartIndex = 0;
        payloadCommit = commitMeta;
        capturePayloadCancelIdentity();
        status = kind.equals("bind") ? "正在分段上传所有权…" : "正在分段提交撤销…";
        sendNextPayloadPart();
    }

    /** Permanent reject: stop auto-send, keep unconfirmed undo notice for the user. */
    private void terminatePayloadSend(String detail) {
        if (payloadUndoNotice != null) {
            undoNotice = payloadUndoNotice;
            payloadUndoNotice = null;
        }
        cancelActivePayload("terminate");
        payloadSendTerminal = true;
        undoReconcilePending = true;
        status = "分段上传被永久拒绝，已保留撤销记录: " + detail;
        reachable = true;
        nextPoll = 0;
    }

    private void clearPayloadContext() {
        payloadParts = null;
        payloadCommit = null;
        payloadKind = null;
        payloadRequestId = null;
        payloadPartIndex = 0;
        payloadCancelIdentity = null;
        payloadCancelPhase = PayloadCancelPhase.IDLE;
        payloadCancelAttempts = 0;
        payloadRecoveryCycles = 0;
        nextPayloadCancelAt = 0;
        payloadCancelTicket = 0;
    }

    /**
     * ED-R05/R06: user Connect while CANCEL_FAILED — retry cancel without dropping undo notice
     * or running a full reconnect. Manual Connect resets {@link #payloadRecoveryCycles} so the
     * auto remint budget can open again (auto remint itself still caps at
     * {@link #MAX_PAYLOAD_RECOVERY_CYCLES}).
     */
    private void retryFailedPayloadCancelRecovery() {
        if (payloadParts == null || payloadCommit == null || payloadKind == null) {
            status = "分段取消失败，缺少上传上下文，无法恢复";
            return;
        }
        if (payloadCancelIdentity == null) capturePayloadCancelIdentity();
        if (payloadCancelIdentity == null) {
            status = "分段取消失败，缺少连接快照，无法恢复";
            return;
        }
        // ED-R06: user-authorized Connect grants a fresh auto remint budget.
        payloadRecoveryCycles = 0;
        payloadCancelAttempts = 0;
        payloadPartIndex = 0;
        status = "分段取消失败，正在手动恢复取消（已重新开放恢复预算）…";
        reachable = true;
        schedulePayloadCancelAttempt();
    }

    private void capturePayloadCancelIdentity() {
        if (session == null || payloadRequestId == null || payloadKind == null
                || token == null || port < 1) {
            payloadCancelIdentity = null;
            return;
        }
        payloadCancelIdentity = new PayloadCancelIdentity(
                session, payloadRequestId, payloadKind, token, port, generation);
    }

    /**
     * EC-R10 / ED-00C: abandon in-flight segmented upload using the immutable
     * connection snapshot. Success-path clears must call {@link #clearPayloadContext}
     * only (no cancel). Late cancel HTTP callbacks must not mutate bridge state.
     */
    private void cancelActivePayload(String reason) {
        PayloadCancelIdentity snap = payloadCancelIdentity;
        if (snap == null && payloadRequestId != null && payloadKind != null
                && session != null && token != null && port >= 1) {
            snap = new PayloadCancelIdentity(
                    session, payloadRequestId, payloadKind, token, port, generation);
        }
        clearPayloadContext();
        if (snap == null) return;
        PayloadCancelIdentity cancelSnap = snap;
        CompletableFuture.runAsync(() -> postCancelHttp(reason, cancelSnap), io);
    }

    private void postCancelHttp(String reason, PayloadCancelIdentity snap) {
        try {
            sendCancelHttp(snap);
        } catch (Exception e) {
            SU2MC.LOGGER.warn("SU2MC payload cancel ({}) failed: {}", reason, concise(e));
        }
    }

    /**
     * ED-R01: begin async StagingCorrupt cancel — server thread must not wait on HTTP.
     * Keeps upload context; tick gate blocks part sends until success or CANCEL_FAILED.
     */
    private void beginAsyncStagingCorruptCancel(String detail) {
        if (payloadParts == null || payloadCommit == null || payloadKind == null) {
            status = "分段暂存损坏，已停止: " + detail;
            reachable = true;
            clearPayloadContext();
            return;
        }
        if (payloadCancelIdentity == null) capturePayloadCancelIdentity();
        if (payloadCancelIdentity == null) {
            status = "分段暂存损坏，无法取消（缺少连接快照）: " + detail;
            reachable = true;
            payloadCancelPhase = PayloadCancelPhase.CANCEL_FAILED;
            return;
        }
        payloadCancelAttempts = 0;
        payloadPartIndex = 0;
        status = "分段暂存损坏，正在异步取消后重传…";
        reachable = true;
        schedulePayloadCancelAttempt();
    }

    private void schedulePayloadCancelAttempt() {
        PayloadCancelIdentity snap = payloadCancelIdentity;
        if (snap == null) {
            payloadCancelPhase = PayloadCancelPhase.CANCEL_FAILED;
            status = "分段暂存损坏，取消失败：缺少连接快照";
            return;
        }
        payloadCancelPhase = PayloadCancelPhase.CANCEL_PENDING;
        payloadCancelAttempts++;
        long ticket = ++payloadCancelSerial;
        payloadCancelTicket = ticket;
        int cancelGeneration = generation;
        MinecraftServer executor = server;
        PayloadCancelIdentity cancelSnap = snap;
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
        }, io);
    }

    private void onPayloadCancelHttpDone(
            long ticket, int cancelGeneration, PayloadCancelIdentity snap, Exception error) {
        if (ticket != payloadCancelTicket || cancelGeneration != generation || server == null)
            return;
        if (payloadCancelPhase != PayloadCancelPhase.CANCEL_PENDING
                && payloadCancelPhase != PayloadCancelPhase.CANCEL_RETRY_WAIT)
            return;
        if (error == null || isCancelAlreadyGone(error)) {
            remintPayloadAfterCancelOk();
            return;
        }
        if (payloadCancelAttempts >= 3) {
            payloadCancelPhase = PayloadCancelPhase.CANCEL_FAILED;
            status = "分段暂存损坏，取消失败已暂停（请重连或稍后重试）: " + concise(error);
            reachable = true;
            nextPoll = 0;
            return;
        }
        payloadCancelPhase = PayloadCancelPhase.CANCEL_RETRY_WAIT;
        nextPayloadCancelAt = System.currentTimeMillis() + 500L * payloadCancelAttempts;
        status = "分段暂存损坏，取消失败，稍后重试取消（不重传分段）: " + concise(error);
        reachable = true;
    }

    private static boolean isCancelAlreadyGone(Exception error) {
        String code = null;
        String detail;
        if (error instanceof CoreHttpException http) {
            code = http.code();
            detail = "HTTP " + http.status() + ": " + http.errorMessage();
        } else {
            detail = concise(error);
            code = payloadErrorCode(detail);
        }
        String lower = detail.toLowerCase(Locale.ROOT);
        return "PAYLOAD_EXPIRED".equals(code)
                || (detail.startsWith("HTTP 409") && (lower.contains("no matching")
                || lower.contains("expired")
                || lower.contains("segment zero")));
    }

    private void remintPayloadAfterCancelOk() {
        if (payloadParts == null || payloadCommit == null || payloadKind == null) {
            clearPayloadContext();
            return;
        }
        // ED-R05 / P2-01: cancel success must not infinitely remint the same logical upload.
        if (payloadRecoveryCycles >= MAX_PAYLOAD_RECOVERY_CYCLES) {
            payloadCancelPhase = PayloadCancelPhase.CANCEL_FAILED;
            status = "分段暂存损坏，恢复次数已用尽（请重连或稍后重试）";
            reachable = true;
            nextPoll = 0;
            return;
        }
        payloadRecoveryCycles++;
        payloadRequestId = UUID.randomUUID().toString();
        payloadPartIndex = 0;
        payloadCancelPhase = PayloadCancelPhase.IDLE;
        payloadCancelAttempts = 0;
        nextPayloadCancelAt = 0;
        payloadCancelTicket = 0;
        capturePayloadCancelIdentity();
        status = "分段暂存损坏，已取消并重新上传…";
        reachable = true;
        nextPoll = System.currentTimeMillis() + 500;
    }

    private void tickPayloadCancelRecovery() {
        if (payloadCancelPhase == PayloadCancelPhase.CANCEL_RETRY_WAIT
                && System.currentTimeMillis() >= nextPayloadCancelAt) {
            schedulePayloadCancelAttempt();
        }
    }

    private void sendCancelHttp(PayloadCancelIdentity snap) throws Exception {
        Consumer<PayloadCancelIdentity> observer = testOnCancelHttp;
        if (observer != null) {
            try {
                observer.accept(snap);
            } catch (RuntimeException ignored) {
                // Test observers must not break cancel HTTP.
            }
        }
        if (testCancelHttpDelayMs > 0L) {
            try {
                Thread.sleep(testCancelHttpDelayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("cancel delay interrupted", e);
            }
        }
        if (testCancelHttpForceFail)
            throw new IOException("HTTP 500: {\"error\":\"injected cancel failure\"}");
        JsonObject body = new JsonObject();
        body.addProperty("session_id", snap.session());
        body.addProperty("request_id", snap.requestId());
        body.addProperty("kind", snap.kind());
        sendHttp(URI.create("http://127.0.0.1:" + snap.port() + "/v1/payload/cancel"),
                snap.token(), body, 10, true);
    }

    /** Parse optional Conflict {@code code} from {@code HTTP NNN: {...}} detail bodies. */
    static String payloadErrorCode(String detail) {
        if (detail == null) return null;
        int brace = detail.indexOf('{');
        if (brace < 0) return null;
        try {
            JsonObject body = JsonParser.parseString(detail.substring(brace)).getAsJsonObject();
            if (body.has("code") && body.get("code").isJsonPrimitive())
                return body.get("code").getAsString();
        } catch (Exception ignored) {
            /* legacy message-only bodies */
        }
        return null;
    }

    /** Machine-readable or legacy message match for Core recovery_error 409s. */
    public static boolean isCoreRecoveryFailure(String detail) {
        if (detail == null) return false;
        return detail.contains("RECOVERY_REQUIRED") || detail.contains("Core recovery failed");
    }

    private boolean handleCoreRecoveryFailure(String detail) {
        if (!isCoreRecoveryFailure(detail)) return false;
        // D3-R16/R21: Core fault ≠ local txn fault — keep world/Owned/pending; allow drain; no auto-reconnect.
        connected = false;
        automaticConnect = false;
        userConnectWanted = false;
        bindAfterRecovery = false;
        coreRecoveryFaulted = true;
        requestTicket = ++requestSerial;
        // Do not auto-bind; WAIT only if disk work still needs a safe boundary (drain still runs earlier in tick).
        if (reconnectPhase == ReconnectPhase.REQUEST_BIND || reconnectPhase == ReconnectPhase.RECOVER_OWNERSHIP)
            reconnectPhase = ReconnectPhase.IDLE;
        ack = null; // forbid publish to a broken/wrong session; durable COMMIT facts remain
        if (batch != null) {
            pendingBatch = batch.deepCopy();
            // Keep live batch for Soft-Hold-safe COMMIT/Metadata drain.
        }
        ackFailures = 0;
        cancelActivePayload("core-recovery");
        if (payloadUndoNotice != null) {
            undoNotice = payloadUndoNotice;
            payloadUndoNotice = null;
        }
        status = "Core 恢复失败，请通过面板重新绑定并同步选择: " + detail;
        return true;
    }

    private void payloadSessionMismatch(String detail) {
        if (payloadUndoNotice != null) {
            undoNotice = payloadUndoNotice;
            payloadUndoNotice = null;
        }
        cancelActivePayload("session-mismatch");
        connected = false;
        automaticConnect = true;
        nextConnect = 0;
        status = "服务会话已变化，正在自动重新连接并保留所有权…";
        reachable = true;
        nextPoll = 0;
        SU2MC.LOGGER.warn("SU2MC payload session mismatch: {}", detail);
    }

    /** ED-00B: abandon upload; next reconnect mints a new request_id (no same-identity loop). */
    private void recoverPayloadSuperseded(String detail) {
        cancelActivePayload("superseded");
        connected = false;
        automaticConnect = true;
        nextConnect = 0;
        status = "分段上传已被新绑定取代，正在重新连接并重建上传: " + detail;
        reachable = true;
        SU2MC.LOGGER.warn("SU2MC payload superseded: {}", detail);
    }

    private void sendNextPayloadPart() {
        if (payloadParts == null) return;
        if (payloadPartIndex >= payloadParts.size()) {
            JsonObject commit = payloadCommit.deepCopy();
            commit.addProperty("session_id", session);
            commit.addProperty("request_id", payloadRequestId);
            commit.addProperty("parts", payloadParts.size());
            String path = "bind".equals(payloadKind) ? "/v1/bind/commit" : "/v1/undo/commit";
            request(path, commit, reply -> {
                if ("bind".equals(payloadKind)) onBindSuccess(reply);
                else onSegmentedUndoSuccess(reply);
            });
            return;
        }
        JsonObject part = new JsonObject();
        part.addProperty("session_id", session);
        part.addProperty("request_id", payloadRequestId);
        part.addProperty("kind", payloadKind);
        part.addProperty("index", payloadPartIndex);
        part.addProperty("text", payloadParts.get(payloadPartIndex));
        int index = payloadPartIndex;
        request("/v1/payload/part", part, reply -> {
            if (payloadPartIndex == index) payloadPartIndex++;
            sendNextPayloadPart();
        });
    }

    private void onSegmentedUndoSuccess(JsonObject reply) {
        confirmUndoFromCore(reply, payloadUndoNotice);
        payloadUndoNotice = null;
        clearPayloadContext();
    }

    /** Shared success path for direct /v1/undo and segmented /v1/undo/commit. */
    private void confirmUndoFromCore(JsonObject reply, JsonObject notice) {
        readCounts(reply);
        if (notice != null && notice.has("undo_id"))
            lastConfirmedUndoId = notice.get("undo_id").getAsString();
        JsonObject keep = notice;
        undoNotice = null;
        undoNoticePersistedCount = 0;
        undoNoticeDirty = 0;
        undoEpochResync = false;
        // Clear before save so a crash/restart cannot revive a confirmed undo as pending.
        undoReconcilePending = false;
        try { saveWorldMetadata(); }
        catch (IOException e) {
            undoNotice = keep;
            if (keep != null && keep.has("positions"))
                undoNoticePersistedCount = keep.getAsJsonArray("positions").size();
            undoReconcilePending = true;
            status = "撤销已确认但状态保存失败：" + concise(e);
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
            status = "撤销已确认，通知文件待清理：" + concise(e);
        }
        // U37: enter ACKED so canStartUndo() accepts the next undo.
        finishUndoTransaction(UndoExecPhase.ACKED);
    }

    /**
     * U37: clear transaction fields and enter terminal phase after Core ACK (or empty-notice clear).
     */
    private void finishUndoTransaction(UndoExecPhase terminal) {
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
        releaseImportChunk();
    }

    private void handleUndoFailure(String detail) {
        String lower = detail.toLowerCase(Locale.ROOT);
        if (lower.contains("non-empty") || lower.contains("must be a non-empty")) {
            clearUndoNotice();
            clearPayloadContext();
            payloadUndoNotice = null;
            status = "撤销通知为空，已丢弃";
        } else if (lower.contains("epoch is ahead")) {
            // Keep deletions; rebind then clamp epoch — do not erase evidence.
            undoEpochResync = true;
            clearPayloadContext();
            // Restore notice into send queue if segmented path held it aside.
            if (payloadUndoNotice != null) {
                undoNotice = payloadUndoNotice;
                payloadUndoNotice = null;
            }
            connected = false;
            automaticConnect = true;
            nextConnect = 0;
            status = "撤销 epoch 超前，保留通知并重新绑定…";
        } else {
            if (payloadUndoNotice != null) {
                undoNotice = payloadUndoNotice;
                payloadUndoNotice = null;
            }
            clearPayloadContext();
            quarantineUndoNotice(detail);
            status = "撤销通知被拒绝，已隔离保留：" + detail;
        }
        reachable = true;
        nextPoll = 0;
    }

    private ServerPlayerEntity prepareWorld(MinecraftServer target, UUID playerId) throws IOException {
        if (target.isDedicated()) throw new IOException("仅支持本机单人世界");
        ServerPlayerEntity player = target.getPlayerManager().getPlayer(playerId);
        if (player == null || player.isSpectator()) throw new IOException("请以非旁观者模式进入世界");
        if (!player.isInCreativeMode()) throw new IOException("SU2MC 仅支持创造模式");
        if (worldLoaded && server == target) {
            if (player.getEntityWorld() != level) throw new IOException("请回到已绑定维度");
            return player;
        }
        Path nextState = target.getSavePath(WorldSavePath.ROOT).resolve("su2mc-state.json");
        // D3-R19: switching archives (or re-entering after a partial stop) must drop prior continuations.
        if (stateFile == null || !Objects.equals(stateFile, nextState))
            clearArchiveDeferredContinuations();
        server=target; level=player.getEntityWorld(); bindChunkScheduler(); anchorDimension=dimension();
        stateFile=nextState;
        // E03/G02: non-blocking idle check before reading WAL / ownership.
        awaitDiskIdleForRecovery(2000);
        if (persistenceWorker == null || persistenceWorker.isShutdown()) {
            persistenceWorker = new PersistenceWorker();
        }
        if (!ArchiveDiskGate.tryAcquire(stateFile, persistenceWorker)
                && !ArchiveDiskGate.tryReclaimTerminated(stateFile, persistenceWorker)) {
            archiveWriteBlocked = true;
            blockPersistence(PersistenceBlockReason.ARCHIVE_GATE, "存档磁盘门仍被旧 Worker 占用，已暂停写入");
            // G05: do not clear recovery state or load owned/WAL while another Worker holds the archive.
            return player;
        }
        if (archiveWriteBlocked && !tryRefreshArchiveGate()) {
            blockPersistence(PersistenceBlockReason.ARCHIVE_GATE, "上一存档磁盘任务未结束，已暂停写入");
            return player;
        }
        archiveWriteBlocked = false;
        ownedCheckpoint = new OwnedCheckpoint(stateFile);
        ownedCheckpointLsn = 0;
        durableAppliedLsn = 0;
        nextWalLsn = 1;
        completedBatchesSinceCheckpoint = 0;
        walBytesSinceCheckpoint = 0;
        walRecoveryBlocked = false;
        walRecoveryError = null;
        walQuarantinePath = null;
        ownedCheckpointBlocked = false;
        batchWalDirty = false;
        commitWalPhase = CommitWalPhase.NOT_WRITTEN;
        batchCommitMetaDurable = false;
        pendingUndoOwnedWal.clear();
        undoOwnedWalBlocked = false;
        undoPersistPhase = UndoPersistPhase.IDLE;
        owned.clear(); undoBlocks.clear(); undoLogPending.clear(); resetUndoLog=false; undoStamp=null; undoCount=0; anchor=null; anchorLocked=false; undoNotice=null; undoReconcilePending=false; undoNoticePersistedCount=0; undoNoticeDirty=0; undoNoticeFileCleanupPending=false; undoNoticeCleanupUndoId=null; openUndoPrepareKeys.clear(); pendingOpenPrepareKeys=null; pendingOpenResultKeys=null; undoChunkOrder.clear(); undoRemainingByChunk.clear(); undoEpochResync=false; lastConfirmedUndoId=null; pendingBatch=null; pendingRecovered=false; bindAfterRecovery=false; recoveryWalReplayed=false; recoveryFocusChunk=null; pendingResultWal.clear(); clearPayloadContext(); payloadUndoNotice=null; payloadOversized=false; payloadSendTerminal=false; payloadTerminalOwnedCount=-1;
        if (Files.exists(stateFile)) {
            JsonObject saved=JsonParser.parseString(Files.readString(stateFile)).getAsJsonObject();
            if (!saved.get("dimension").getAsString().equals(dimension())) throw new IOException("请回到首次绑定的维度");
            worldId=saved.get("world_id").getAsString(); anchor=pos(saved.getAsJsonArray("anchor"));
            userPaused=saved.has("paused") && saved.get("paused").getAsBoolean();
            anchorLocked=saved.has("anchor_locked") && saved.get("anchor_locked").getAsBoolean();
            boolean stateHasUndoNotice=saved.has("undo_notice");
            if(stateHasUndoNotice) undoNotice=saved.getAsJsonObject("undo_notice");
            boolean savedUndoReconcilePending=saved.has("undo_reconcile_pending")
                    && saved.get("undo_reconcile_pending").getAsBoolean();
            if(saved.has("last_confirmed_undo_id")) lastConfirmedUndoId=saved.get("last_confirmed_undo_id").getAsString();
            long savedMetadataLsn = saved.has("owned_checkpoint_lsn")
                    ? saved.get("owned_checkpoint_lsn").getAsLong() : 0;
            // Prefer owned checkpoint file; empty owned map is a legal checkpoint (T02).
            boolean legacyOwnedMigration = false;
            OwnedCheckpoint.Loaded loadedCp = ownedCheckpoint.load();
            if (loadedCp.dualCorruptQuarantined()) {
                // J-03: primary+bak isolated — do not invent ownership; pause generation.
                ownedCheckpointBlocked = true;
                blockPersistence(PersistenceBlockReason.CHECKPOINT, "所有权检查点主备均损坏已隔离，请重新同步后再生成");
                SU2MC.LOGGER.error("SU2MC owned checkpoint primary and bak quarantined; generation paused");
            } else if (loadedCp.source() != null) {
                ownedCheckpointLsn = loadedCp.lsn();
                durableAppliedLsn = Math.max(durableAppliedLsn, ownedCheckpointLsn);
                for (var e : loadedCp.owned().entrySet()) {
                    if (ALLOWED.contains(e.getValue())) owned.put(e.getKey(), e.getValue());
                }
            } else if (saved.has("owned") && saved.get("owned").isJsonArray()) {
            for (JsonElement element:saved.getAsJsonArray("owned")) {
                JsonObject entry=element.getAsJsonObject(); String id=entry.get("block").getAsString();
                if (!ALLOWED.contains(id)) {
                    SU2MC.LOGGER.warn("Ignoring owned block removed from the safe allowlist: {}",id);
                    continue;
                }
                owned.put(pos(entry.getAsJsonArray("pos")),id);
                }
                legacyOwnedMigration = !owned.isEmpty();
                ownedCheckpointLsn = 0;
            }
            // nextWalLsn is an append counter — never use Math.max(state, bak) as the replay floor (T01).
            nextWalLsn = Math.max(1, Math.max(savedMetadataLsn, ownedCheckpointLsn) + 1);
            try {
                long primaryLsn = OwnedCheckpoint.readLsn(ownedCheckpoint.primary);
                if (primaryLsn >= 0) nextWalLsn = Math.max(nextWalLsn, primaryLsn + 1);
            } catch (IOException ignored) { /* primary unreadable — bak may still load */ }
            try {
                long bakLsn = OwnedCheckpoint.readLsn(ownedCheckpoint.backup);
                if (bakLsn >= 0) nextWalLsn = Math.max(nextWalLsn, bakLsn + 1);
            } catch (IOException ignored) { /* bak unreadable — compact will refuse until repaired */ }
            // Persist recovery block across world re-entry even after WAL quarantine (T06).
            if (saved.has("wal_recovery_blocked") && saved.get("wal_recovery_blocked").getAsBoolean()) {
                walRecoveryBlocked = true;
                blockPersistence(PersistenceBlockReason.OTHER, status);
                if (saved.has("wal_recovery_error"))
                    walRecoveryError = saved.get("wal_recovery_error").getAsString();
                if (saved.has("wal_quarantine_path"))
                    walQuarantinePath = saved.get("wal_quarantine_path").getAsString();
                status = walRecoveryError != null && !walRecoveryError.isBlank()
                        ? walRecoveryError : "所有权日志恢复失败，已暂停生成";
            }
            if (saved.has("owned_checkpoint_blocked") && saved.get("owned_checkpoint_blocked").getAsBoolean()) {
                ownedCheckpointBlocked = true;
                blockPersistence(PersistenceBlockReason.CHECKPOINT, status);
                if (status == null || status.isBlank() || "已连接".equals(status))
                    status = "所有权检查点主备均损坏已隔离，请重新同步后再生成";
            }
            boolean needPostLoadCheckpoint = legacyOwnedMigration;
            // Ownership timeline: checkpoint → WAL deltas (incl. undo owned_delta) → undo journal UI/reconcile.
            // If lean state already recorded a recovery block, skip WAL parse — the journal may still be
            // mid-file corrupt or already quarantined, and re-enter must keep the fail-closed gate (T06).
            if (!walRecoveryBlocked && saved.has("pending")) {
                pendingBatch=saved.getAsJsonObject("pending").deepCopy();
                pendingRecovered=saved.has("pending_recovered") && saved.get("pending_recovered").getAsBoolean();
                if (saved.has("commit_durable") && saved.get("commit_durable").getAsBoolean())
                    commitWalPhase = CommitWalPhase.DURABLE;
                else if (saved.has("commit_appended") && saved.get("commit_appended").getAsBoolean())
                    commitWalPhase = CommitWalPhase.APPENDED;
                replayBatchWal(pendingBatch);
                recoveryWalReplayed=true;
                if(!pendingRecovered) {
                    pendingRecovered=recover(pendingBatch);
                    if(recoveryProgressed || pendingRecovered) checkpointBatch(pendingBatch);
                }
                if(pendingRecovered) {
                    // Seal happens when pending is cleared (recoverOwnershipTick / bind cleanup).
                    needPostLoadCheckpoint = true;
                    recoveryFocusChunk=null;
                }
            } else if (!walRecoveryBlocked && Files.isRegularFile(batchWalFile())) {
                // Committed-history WAL may exist without pending — replay owned deltas then compact.
                replayBatchWal(null);
                needPostLoadCheckpoint = true;
            }
            if(saved.has("undo")) {
                JsonObject undo=saved.getAsJsonObject("undo"); undoStamp=undo.get("stamp").getAsString();
                String savedStamp=undoStamp;
                if(undo.has("log")) {
                    Path log=stateFile.resolveSibling("su2mc-undo.jsonl");
                    if(!Files.isRegularFile(log)) throw new IOException("撤销记录文件缺失");
                    readJournal(log,row->{
                        if(row.has("stamp")) { undoStamp=row.get("stamp").getAsString(); undoBlocks.clear(); }
                        else if(row.has("remove")) undoBlocks.remove(pos(row.getAsJsonArray("remove")));
                        else { String id=row.get("block").getAsString(); if(ALLOWED.contains(id)) undoBlocks.put(pos(row.getAsJsonArray("pos")),id); }
                    });
                    // Belt-and-suspenders for pre-2.3b.2 undo journals without owned_delta WAL rows.
                    if(savedStamp.equals(undoStamp) && undo.has("checkpoint"))
                        reconcileUndoOwnership(log,undo.get("checkpoint").getAsLong());
                } else {
                    resetUndoLog=true; JsonObject header=new JsonObject(); header.addProperty("stamp",undoStamp); undoLogPending.add(header);
                    for(var element:undo.getAsJsonArray("blocks")) {
                        var row=element.getAsJsonObject(); String id=row.get("block").getAsString();
                        if(!ALLOWED.contains(id)) continue;
                        undoBlocks.put(pos(row.getAsJsonArray("pos")),id); undoLogPending.add(row.deepCopy());
                    }
                }
                undoCount=undoBlocks.size();
            }
            loadUndoNotice(stateHasUndoNotice);
            // Quarantine may clear undoNotice while leaving reconcile pending across restarts.
            if (savedUndoReconcilePending) undoReconcilePending = true;
            // U13/U14: rebuild from durable RESULT; seed cross-tick recovery (no early COMMIT).
            if (!walRecoveryBlocked) seedUndoRecoveryFromWal();
            // Loaded notice already on disk — allow Core send only when recovery is idle.
            if (undoNotice != null && undoPersistPhase == UndoPersistPhase.IDLE
                    && !undoRecoveryActive && undoRecoveryQueue.isEmpty())
                undoPersistPhase = UndoPersistPhase.READY_TO_SEND;
            // Only after pending + WAL + undo recovery: migrate legacy owned / compact history.
            if (needPostLoadCheckpoint && !walRecoveryBlocked) maybeOwnedCheckpoint(true);
            owned.entrySet().removeIf(e -> hasLoadedChunk(e.getKey())
                    && !Registries.BLOCK.getId(level.getBlockState(e.getKey()).getBlock()).toString()
                    .equals(e.getValue()));
        } else {
            worldId=UUID.randomUUID().toString();
            userPaused=false; persistenceBlocked=false;
        }
        worldLoaded=true; ownedCount=owned.size(); updateAnchorDescription();
        // I05: only clear temporary archive-gate blocks — keep structural / WAL recovery blocks.
        archiveWriteBlocked = false;
        if (persistenceBlockReason == PersistenceBlockReason.ARCHIVE_GATE) {
            clearPersistenceBlock();
        }
        if (walRecoveryBlocked || ownedCheckpointBlocked) {
            blockPersistence(PersistenceBlockReason.STRUCTURAL,
                    walRecoveryError != null ? walRecoveryError : "存档恢复未完成，生成已阻断");
        }
        // J-08: world reload is the repair/rebind path — clear append block like Core repair_wal_tail.
        if (persistenceWorker != null) persistenceWorker.clearAppendBlock();
        return player;
    }

    public void pickReference(MinecraftServer target, UUID playerId, BlockPos candidate) {
        try {
            ServerPlayerEntity player=prepareWorld(target,playerId);
            if (!worldLoaded) throw new IOException(status != null ? status : "存档尚未初始化");
            if (!player.getMainHandStack().isOf(SyncTool.ITEM) && !player.getOffHandStack().isOf(SyncTool.ITEM)) throw new IOException("请手持 SU2MC 同步工具");
            if(anchorLocked) throw new IOException("参考点已锁定，请先解锁");
            HitResult hit=player.raycast(player.getBlockInteractionRange(),1.0f,false);
            if (!(hit instanceof BlockHitResult blockHit) || hit.getType() != HitResult.Type.BLOCK || !blockHit.getBlockPos().equals(candidate))
                throw new IOException("目标已变化或超出拾取距离，请重新拾取");
            BlockPos selected=referenceAbove?candidate.up():candidate;
            setReference(target,player,selected);
        } catch(Exception e) {
            status="参考点设置失败: "+concise(e);
            ServerPlayerEntity player=target.getPlayerManager().getPlayer(playerId);
            if (player!=null) notifyReference(player,status);
        }
    }

    public void setReferenceCoordinates(MinecraftServer target, UUID playerId, String x, String y, String z) {
        try {
            if(anchorLocked) throw new IOException("参考点已锁定，请先解锁");
            ServerPlayerEntity player=prepareWorld(target,playerId);
            if (!worldLoaded) throw new IOException(status != null ? status : "存档尚未初始化");
            BlockPos selected;
            try { selected=new BlockPos(Integer.parseInt(x.trim()),Integer.parseInt(y.trim()),Integer.parseInt(z.trim())); }
            catch(NumberFormatException e) { throw new IOException("坐标必须是整数"); }
            setReference(target,player,selected);
        } catch(Exception e) {
            status="参考点设置失败: "+concise(e);
            ServerPlayerEntity player=target.getPlayerManager().getPlayer(playerId);
            if(player!=null) notifyReference(player,status);
        }
    }

    public void toggleReferenceLock(MinecraftServer target, UUID playerId) {
        try {
            ServerPlayerEntity player=prepareWorld(target,playerId);
            if (!worldLoaded) throw new IOException(status != null ? status : "存档尚未初始化");
            if(anchor==null) throw new IOException("请先设置参考点");
            boolean previous=anchorLocked; anchorLocked=!anchorLocked;
            try { saveWorldMetadata(); }
            catch(IOException e) { anchorLocked=previous; throw e; }
            updateAnchorDescription();
            status=anchorLocked ? "参考点已锁定" : "参考点已解锁";
            notifyReference(player,status);
        } catch(Exception e) { status="参考点锁定失败："+concise(e); }
    }

    private void setReference(MinecraftServer target, ServerPlayerEntity player, BlockPos selected) throws IOException {
        if(target!=server || player==null) throw new IOException("世界已变化，请重试");
        if (!level.isInBuildLimit(selected) || !level.getWorldBorder().contains(selected)) throw new IOException("坐标超出世界边界");
        if (selected.equals(anchor)) {
            notifyReference(player,"模型参考点已确定："+format(selected));
            if (!connected) { automaticConnect=true; referencePlayer=player.getUuid(); nextConnect=0; }
            return;
        }
        if (undoNotice != null) throw new IOException("请等待上一份撤销确认后再移动参考点");
        if (payloadParts != null) throw new IOException("请等待分段上传完成后再移动参考点");
        if (undoRunning || undoRequested || busy || batch!=null || ack!=null) throw new IOException("当前批次尚未完成，请稍后重试");
        BlockPos previous=anchor; anchor=selected.toImmutable();
        try { saveWorldMetadata(); } catch(IOException e) { anchor=previous; throw e; }
        connected=false; generation++; invalidateActivePersistence(); busy=false; updateAnchorDescription();
        referencePlayer=player.getUuid(); automaticConnect=true; nextConnect=0;
        status="模型参考点已确定："+format(selected);
        notifyReference(player,status);
    }

    private static String format(BlockPos pos) { return "("+pos.getX()+", "+pos.getY()+", "+pos.getZ()+")"; }
    private static void notifyReference(ServerPlayerEntity player,String message) {
        player.networkHandler.sendPacket(new OverlayMessageS2CPacket(Text.literal(message)));
    }

    private void updateAnchorDescription() {
        anchorDescription=anchor==null?"模型参考点：尚未设置": "模型参考点："+format(anchor)+(anchorLocked?" · 已锁定":"");
    }

    public void togglePause() {
        if(undoRunning || undoRequested) { status="正在撤销，请等待完成"; return; }
        if(undoNotice != null) { status="撤销尚未完成对账，无法恢复生成"; return; }
        if(stateFile==null || !worldLoaded) { status="请先连接当前世界"; return; }
        // I01: continue clears user pause OR retries typed persistence block — never flip blindly.
        if (userPaused) {
            boolean previous = true;
            userPaused = false;
        try {
            saveWorldMetadata();
                status = "生成已继续";
            } catch (IOException e) {
                userPaused = previous;
                status = "暂停状态保存失败：" + concise(e);
            }
            return;
        }
        if (persistenceBlocked) {
            retryPersistenceBlock();
            return;
        }
        userPaused = true;
        releaseImportChunk(); // G15
        try {
            saveWorldMetadata();
            status = "生成已暂停";
        } catch (IOException e) {
            userPaused = false;
            status = "暂停状态保存失败：" + concise(e);
        }
    }

    /** I01/I06: resume path for persistenceBlocked — typed, never blind clear. */
    private void retryPersistenceBlock() {
        PersistenceBlockReason reason = persistenceBlockReason;
        switch (reason) {
            case CHUNK_LOAD -> {
                chunkLoadFailed = false;
                chunkImports.clearFailed();
                clearPersistenceBlock();
                status = "正在重试区块加载…";
                windowSyncedFocus = null;
                if (importChunk != null) ensureImportChunk(new BlockPos(importChunk.getStartX(), 0, importChunk.getStartZ()));
                else if (!batchChunkOrder.isEmpty()) maybeSyncImportWindow(batchChunkOrder.getFirst(), true);
                else syncImportChunkAlias();
            }
            case WAL_FORCE -> {
                clearPersistenceBlock();
                status = "正在重试 WAL force…";
                if (batchPersistPhase == BatchPersistPhase.FORCE_RETRY_PENDING) retryPendingForce();
            }
            case WAL_APPEND -> {
                clearPersistenceBlock();
                status = "正在重试 WAL 追加…";
                if (batchPersistPhase == BatchPersistPhase.BEGIN_PENDING) retryPendingBegin();
                else if (batchPersistPhase == BatchPersistPhase.FORCE_RETRY_PENDING) retryPendingForce();
            }
            case CHECKPOINT -> {
                status = "正在重试检查点维护…";
                retryCheckpointMaintenance();
            }
            case METADATA_CLEAR -> {
                status = "正在重试清除 pending 元数据…";
                try {
                    finishBatchMetadataAndAck();
                    if (!persistenceBlocked) status = "元数据已恢复";
                } catch (RuntimeException e) {
                    blockPersistence(PersistenceBlockReason.METADATA_CLEAR, "元数据重试失败：" + concise(e));
                }
            }
            case ARCHIVE_GATE -> {
                if (tryRefreshArchiveGate()) {
                    archiveWriteBlocked = false;
                    clearPersistenceBlock();
                    status = "存档磁盘门已恢复";
                } else {
                    status = "存档磁盘门仍被占用，请稍后再试";
                }
            }
            case STRUCTURAL -> status = "存档结构损坏，无法直接恢复；请按提示处理隔离文件";
            case UNDO_LOG -> {
                clearPersistenceBlock();
                status = "已解除撤销日志阻断，请继续或重试撤销";
            }
            case OTHER, NONE -> {
                // Allow tick-driven retries for transient OTHER after user confirms.
                clearPersistenceBlock();
                status = "已尝试恢复生成，请观察同步状态";
            }
        }
    }

    /** J03: async checkpoint / compact maintenance retry with backoff (no blocking encode on tick). */
    private void retryCheckpointMaintenance() {
        if (!checkpointMaintenancePending && persistenceBlockReason != PersistenceBlockReason.CHECKPOINT) {
            clearPersistenceBlock();
            return;
        }
        long now = System.currentTimeMillis();
        if (now < nextCheckpointRetryAt) {
            status = "检查点维护等待重试…";
            return;
        }
        if (batchPersistPhase == BatchPersistPhase.CHECKPOINT_PENDING || forceInFlight()) {
            status = "检查点仍在进行中…";
            return;
        }
        try {
            status = "正在异步重试检查点维护…";
            // Do not clear pending/block here — only after Worker success (noteCheckpointMaintenanceSucceeded).
            writeOwnedCheckpoint();
        } catch (IOException e) {
            // K01: never leave a dead CHECKPOINT_PENDING that blocks all future retries.
            if (batchPersistPhase == BatchPersistPhase.CHECKPOINT_PENDING)
                batchPersistPhase = BatchPersistPhase.IDLE;
            checkpointMaintenancePending = true;
            checkpointMaintenanceError = concise(e);
            checkpointRetryFailures++;
            nextCheckpointRetryAt = now + checkpointRetryBackoffMs();
            blockPersistence(PersistenceBlockReason.CHECKPOINT,
                    "检查点维护重试失败，已暂停：" + checkpointMaintenanceError);
        }
    }

    private long checkpointRetryBackoffMs() {
        if (checkpointRetryFailures <= 1) return 1_000L;
        if (checkpointRetryFailures == 2) return 5_000L;
        return 10_000L;
    }

    private void noteCheckpointMaintenanceSucceeded() {
        checkpointMaintenancePending = false;
        checkpointMaintenanceError = null;
        checkpointRetryFailures = 0;
        nextCheckpointRetryAt = 0;
        if (persistenceBlockReason == PersistenceBlockReason.CHECKPOINT)
            clearPersistenceBlock();
    }

    public void stop(MinecraftServer target) {
        if (target != server) return;
        releaseImportChunk();
        reverseScanning=false; reverseBlocks=null; reverseUpload=null; reverseSentId=null;
        // C08/D01/D02: bump generation, invalidate active handle, drain worker Futures.
        generation++;
        invalidateActivePersistence();
        persistBackpressured = false;
        batchPersistPhase = BatchPersistPhase.IDLE;
        preparedGroup.clear();
        pendingPrepareRows = null;
        pendingApplyResultRows = null;
        // EC-R01: on world exit, shut down the worker and free the archive gate.
        // Do not create a replacement Worker or re-acquire the same save — prepareWorld owns that.
        if (persistenceWorker != null) {
            PersistenceWorker old = persistenceWorker;
            Path gatePath = stateFile;
            boolean stopped = old.shutdownGracefully(2000);
            if (!stopped) {
                SU2MC.LOGGER.warn("PersistenceWorker did not terminate within timeout; keeping archive gate until exit");
                // E04: do not hand the archive to a new Worker while the old one may still write.
                archiveWriteBlocked = true;
                // Keep old worker as gate holder; do not release.
            } else {
                if (gatePath != null) ArchiveDiskGate.release(gatePath, old);
                archiveWriteBlocked = false;
            }
            persistenceWorker = null;
        }
        connected = false; reachable = false; busy = false; userPaused = false; persistenceBlocked = false; persistenceBlockReason=PersistenceBlockReason.NONE; checkpointMaintenancePending=false; checkpointMaintenanceError=null; bindCleanupPending=false; pendingRecovered=false; bindAfterRecovery=false; recoveryWalReplayed=false; recoveryFocusChunk=null;
        creativeParked=false; parkedWantedConnect=false; userConnectWanted=false; lifecycleHold=LifecycleHoldReason.NONE;
        pairingSwitchPending=false; confirmedPairingPort=0; confirmedPairingToken=null; coreRecoveryFaulted=false;
        pairingChangeVotes=0; pendingPairingPort=0; pendingPairingToken=null;
        // D3-R18: invalidate reconnect schedule — next prepareWorld must not inherit WAIT.
        reconnectPhase = ReconnectPhase.IDLE;
        reconnectPlayerId = null;
        requestTicket = ++requestSerial;
        nextConnect = 0;
        nextHeartbeat = 0;
        nextPairingCheck = 0;
        nextBindCleanup = 0;
        // D3-R19: clear archive-scoped deferred continuations (WAL remains recovery source of truth).
        clearArchiveDeferredContinuations();
        // Keep walRecoveryBlocked / error / quarantine path in lean state — restore on next prepareWorld (T06).
        cancelActivePayload("world-exit"); payloadUndoNotice=null; payloadOversized=false; payloadSendTerminal=false; payloadTerminalOwnedCount=-1;
        pendingResultWal.clear();
        pendingUndoOwnedWal.clear();
        undoOwnedWalBlocked = false;
        undoPersistPhase = UndoPersistPhase.IDLE;
        commitWalPhase = CommitWalPhase.NOT_WRITTEN;
        batchCommitMetaDurable = false;
        // The write-ahead journal already describes an unfinished batch.
        server = null; level = null; batch = null; ack = null; pendingBatch=null;
        worldLoaded=false; anchor=null; anchorDimension=null; anchorLocked=false; updateAnchorDescription();
        automaticConnect=false; referencePlayer=null;
        owned.clear(); ownedCount = 0; undoLogPending.clear(); resetUndoLog=false;
        undoBlocks.clear(); undoCount=0; undoRunning=false; undoRequested=false; undoIterator=null;
        undoWorkQueue.clear(); undoCurrent=null;
        undoRecoveryQueue.clear(); undoRecoveryActive=false; undoForceOnlyPending=false;
        pendingUndoResultRows = new ArrayList<>();
        pendingUndoWalBytes = null;
        undoActiveGroup = new ArrayList<>();
        undoExecPhase = UndoExecPhase.IDLE;
        undoCommitPhase = UndoCommitPhase.NOT_WRITTEN;
        undoForceSuccessPhase = UndoExecPhase.IDLE;
        pendingUndoForceRange = WalGroupRange.empty();
        undoChunkOrder.clear();
        undoRemainingByChunk.clear();
        openUndoPrepareKeys.clear();
        pendingOpenPrepareKeys = null;
        pendingOpenResultKeys = null;
        status = "世界已关闭 · 重新进入后连接";
    }

    /**
     * Bound dimension check — compare the player's world to {@link #anchorDimension}.
     * Never retarget {@link #level} to the player's current world.
     */
    private boolean playerInBoundDimension(ServerPlayerEntity player) {
        if (player == null) return false;
        String playerDim = player.getEntityWorld().getRegistryKey().getValue().toString();
        if (anchorDimension != null && !anchorDimension.isEmpty())
            return anchorDimension.equals(playerDim);
        return level != null && player.getEntityWorld() == level;
    }

    private void applyLifecycleHoldStatus(LifecycleHoldReason reason) {
        switch (reason) {
            case OFF_DIMENSION ->
                    status = "SU2MC 已暂停：请返回绑定维度后继续同步";
            case PLAYER_ABSENT ->
                    status = "SU2MC 已暂停：绑定玩家不在线，暂不施工";
            case NON_CREATIVE ->
                    status = "SU2MC 已暂停：切回创造模式后自动继续（不影响其他模组）";
            case USER_PAUSED -> { /* userPaused path sets its own status */ }
            case NONE -> { }
        }
    }

    /**
     * E30-D3.1 soft hold: pause mutation + soft-pause network; keep persistence context.
     * Does not bump generation or invalidate active WAL handles.
     */
    private void enterLifecycleHold(LifecycleHoldReason reason) {
        if (reason == null || reason == LifecycleHoldReason.NONE) return;
        releaseImportChunk(); // G15
        boolean first = lifecycleHold == LifecycleHoldReason.NONE || !creativeParked;
        lifecycleHold = reason;
        creativeParked = true;
        if (first) {
            // D3-R15: preserve explicit connect intent across Soft Hold mid-bind.
            parkedWantedConnect = userConnectWanted || connected || automaticConnect
                    || bindAfterRecovery || payloadParts != null;
            connected = false;
            reachable = false;
            busy = false;
            automaticConnect = false;
            bindCleanupPending = false;
            // D3-R09: invalidate in-flight HTTP without bumping persistence generation.
            requestTicket = ++requestSerial;
            if (payloadUndoNotice != null) {
                undoNotice = payloadUndoNotice;
                payloadUndoNotice = null;
            }
            cancelActivePayload("lifecycle-hold");
            pairingChangeVotes = 0;
            pendingPairingPort = 0;
            pendingPairingToken = null;
        }
        applyLifecycleHoldStatus(reason);
    }

    /** Leave creative: soft hold without wiping world/owned/anchor or persistence context. */
    private void parkForNonCreative() {
        enterLifecycleHold(LifecycleHoldReason.NON_CREATIVE);
    }

    /** Test / direct resume path — clears soft hold; does not clear {@link #userPaused}. */
    private void resumeFromCreativePark() {
        lifecycleHold = LifecycleHoldReason.NONE;
        creativeParked = false;
        if ((parkedWantedConnect || userConnectWanted) && anchor != null && worldLoaded
                && !coreRecoveryFaulted) {
            automaticConnect = true;
            nextConnect = 0;
            status = "已回到创造模式，正在重新连接…";
        }
        parkedWantedConnect = false;
    }

    /** Resume soft hold only when player is creative in the bound dimension. */
    private void resumeLifecycleHoldIfReady(ServerPlayerEntity player) {
        if (lifecycleHold == LifecycleHoldReason.NONE && !creativeParked) return;
        if (player == null || player.isSpectator() || !player.isInCreativeMode()) return;
        if (!playerInBoundDimension(player)) return;
        resumeFromCreativePark();
        if (!userPaused && (status == null || status.startsWith("SU2MC 已暂停")))
            status = "已满足施工条件，正在重新连接…";
    }

    /**
     * Require two consecutive mismatched pairing reads before abandoning the session.
     * SketchUp/core port flaps otherwise interrupt bind/batch mid-flight.
     */
    private boolean pairingRedirected(String message) {
        try {
            Path file=findPairingFile();
            if(file==null) throw new IOException("未找到配对文件");
            JsonObject pairing=JsonParser.parseString(Files.readString(file)).getAsJsonObject();
            int nextPort=pairing.get("port").getAsInt();
            String nextToken=pairing.get("token").getAsString();
            if(nextPort==port && nextToken.equals(token)) {
                pairingChangeVotes=0;
                pendingPairingPort=0;
                pendingPairingToken=null;
                return false;
            }
            if(pendingPairingPort==nextPort && nextToken.equals(pendingPairingToken)) pairingChangeVotes++;
            else {
                pendingPairingPort=nextPort;
                pendingPairingToken=nextToken;
                pairingChangeVotes=1;
            }
            if(pairingChangeVotes<2) {
                status="检测到核心服务切换，确认中…";
                return false;
            }
            // D3-R12: two-phase switch — confirm + isolate HTTP, drain local persistence before
            // publishing port/token or bumping generation / invalidating Active Handle.
            cancelActivePayload("pairing-redirect");
            if (payloadUndoNotice != null) {
                undoNotice = payloadUndoNotice;
                payloadUndoNotice = null;
            }
            pairingFile = file;
            confirmedPairingPort = nextPort;
            confirmedPairingToken = nextToken;
            pairingSwitchPending = true;
            pairingChangeVotes = 0;
            pendingPairingPort = 0;
            pendingPairingToken = null;
            connected = false;
            automaticConnect = true;
            userConnectWanted = true;
            requestTicket = ++requestSerial;
            releaseImportChunk(); // G15
            nextConnect = 0;
            ack = null;
            ackFailures = 0;
            if (reconnectPlayerId == null)
                reconnectPlayerId = referencePlayer;
            reconnectPhase = ReconnectPhase.WAIT_OLD_DISK_TASK;
            status = message;
            return true;
        } catch(Exception ignored) {
            return false;
        }
    }

    /**
     * D3-R12: publish confirmed pairing at the safe boundary.
     * {@link #continueConnectAfterDiskIdle} still bumps generation and invalidates.
     */
    private void applyConfirmedPairingSwitch() {
        if (!pairingSwitchPending) return;
        if (confirmedPairingPort > 0 && confirmedPairingToken != null) {
            port = confirmedPairingPort;
            token = confirmedPairingToken;
        }
        pairingSwitchPending = false;
        confirmedPairingPort = 0;
        confirmedPairingToken = null;
    }

    /**
     * K04/L26: GameTest wait-tick stamp for chunk-wait accounting.
     * Real Tick numbering/GC baseline come from START_SERVER_TICK — do not invent a second seq.
     * Fast Drain callers that need a sim tick should call {@link #noteSimPerfTick()}.
     */
    public void notePerfTick() {
        bridgeTickSeq++;
    }

    /** L26: Fast Drain simulated path tick (separate from real server tick ids). */
    public void noteSimPerfTick() {
        bridgeTickSeq++;
        perf.nextSimTickSeq();
        perf.markGcBaseline();
    }

    public void tick(MinecraftServer target) {
        if (target != server) return;
        long bridgeTickStarted = System.nanoTime();
        bridgeTickSeq++;
        try {
            tickBody(target);
        } finally {
            long elapsed = System.nanoTime() - bridgeTickStarted;
            perf.recordNanos(McPerfStats.BRIDGE_TICK, elapsed);
            double ms = elapsed / 1_000_000.0;
            if (perf.enabled() && ms >= 10.0) {
                perf.noteSlowTick("bridge_tick", ms,
                        undoExecPhase != UndoExecPhase.IDLE ? "undo=" + undoExecPhase : null,
                        slowTickContext(String.valueOf(undoExecPhase), null, -1, -1));
            }
        }
    }

    private void tickBody(MinecraftServer target) {
        // E30-D3.1: admission snapshot — soft hold never early-returns before persistence drain.
        if (referencePlayer != null) {
            ServerPlayerEntity player = target.getPlayerManager().getPlayer(referencePlayer);
            if (player == null) {
                enterLifecycleHold(LifecycleHoldReason.PLAYER_ABSENT);
            } else if (player.isSpectator() || !player.isInCreativeMode()) {
                enterLifecycleHold(LifecycleHoldReason.NON_CREATIVE);
            } else if (!playerInBoundDimension(player)) {
                enterLifecycleHold(LifecycleHoldReason.OFF_DIMENSION);
            } else {
                resumeLifecycleHoldIfReady(player);
            }
        }
        // Non-hot-path async FORCE bridge (2.3c.1): only when not mid-apply / Undo disk busy (U39).
        // Soft holds still allow drain when the archive is valid.
        if (allowsPersistenceDrain()
                && batchWalDirty && !forceInFlight() && !undoDiskBusy() && batch == null && ack == null)
            scheduleForceBatchWalAsync();
        // C02: retry undo persistence by phase before any Core undo send.
        if (allowsPersistenceDrain()) {
            if (undoPersistPhase != UndoPersistPhase.IDLE
                    && undoPersistPhase != UndoPersistPhase.READY_TO_SEND) {
                advanceUndoPersist();
            } else if (undoOwnedWalBlocked || !pendingUndoOwnedWal.isEmpty()) {
                if (undoPersistPhase == UndoPersistPhase.IDLE)
                    undoPersistPhase = UndoPersistPhase.OWNED_WAL_PENDING;
                advanceUndoPersist();
            }
        }
        if(connected && bindCleanupPending) {
            if(System.currentTimeMillis()>=nextBindCleanup) finishBindCleanup();
            if (undoExecBusy()) undoTick();
            keepAlive();
            return;
        }
        if (undoExecBusy()) {
            // undoTick self-gates world mutations under soft hold; FORCE retries still run.
            undoTick();
            keepAlive();
            return;
        }
        if (reverseScanning) scanReverseTick();
        // ED-R01/R02: cancel recovery owns the tick — never send payload parts until IDLE.
        if (payloadCancelPhase != PayloadCancelPhase.IDLE) {
            if (!busy && System.currentTimeMillis() >= nextPairingCheck) {
                nextPairingCheck = System.currentTimeMillis() + 3000;
                if (pairingRedirected("核心服务已更新，正在自动重新连接…")) {
                    if (payloadUndoNotice != null) { undoNotice = payloadUndoNotice; payloadUndoNotice = null; }
                    return;
                }
            }
            if (!busy) tickPayloadCancelRecovery();
            keepAlive();
            return;
        }
        // In-flight segmented bind/undo owns the communication lifecycle until cleared.
        if (payloadParts != null) {
            if (!busy && System.currentTimeMillis() >= nextPairingCheck) {
                nextPairingCheck = System.currentTimeMillis() + 3000;
                if (pairingRedirected("核心服务已更新，正在自动重新连接…")) {
                    // ED-R03: pairingRedirected already cancelled; restore undo notice only.
                    if (payloadUndoNotice != null) { undoNotice = payloadUndoNotice; payloadUndoNotice = null; }
                    return;
                }
            }
            if (!busy && System.currentTimeMillis() >= nextPoll) sendNextPayloadPart();
            return;
        }
        if (connected && !busy && System.currentTimeMillis()>=nextPairingCheck) {
            nextPairingCheck=System.currentTimeMillis()+3000;
            pairingRedirected("核心服务已更新，正在自动重新连接…");
        }
        // D3-R14: Callback flush + persistence drain BEFORE WAIT reconnect admission.
        // Waiting for disk idle must never starve RESULT/FORCE/COMMIT/Metadata retries.
        if (allowsPersistenceDrain()) {
            flushPendingPersistenceCallback(server);
            drainPendingBatchPersistence();
        }
        // G03: disk handoff after drain — ordinary !connected early-return still later.
        if (reconnectPhase == ReconnectPhase.WAIT_OLD_DISK_TASK && server != null && reconnectPlayerId != null) {
            // D3-R09: Soft Hold blocks connect continuation; keep waiting for disk + admission.
            if (lifecycleHold != LifecycleHoldReason.NONE || creativeParked) {
                keepAlive();
                return;
            }
            // D3-R21/R22: Core fault blocks bind continuation; drain already ran above.
            if (coreRecoveryFaulted) {
                keepAlive();
                return;
            }
            if (diskIdleForReconnect()) {
                try {
                    // H01: archive may have been skipped while the old Worker held the disk gate.
                    if (!worldLoaded || archiveWriteBlocked) {
                        prepareWorld(server, reconnectPlayerId);
                        if (!worldLoaded || archiveWriteBlocked) {
                            keepAlive();
                            return;
                        }
                    }
                    // D3-R12: publish confirmed pairing only at the persistence safe boundary.
                    if (pairingSwitchPending)
                        applyConfirmedPairingSwitch();
                    continueConnectAfterDiskIdle(server, reconnectPlayerId);
                } catch (Exception e) {
                    reconnectPhase = ReconnectPhase.IDLE;
                    pairingSwitchPending = false;
                    status = "连接失败：" + concise(e);
                    SU2MC.LOGGER.warn("SU2MC connection preflight failed: {}", status);
                }
            }
            keepAlive();
            return;
        }
        // J03: async maintenance retry with backoff — does not require canGenerate.
        if (checkpointMaintenancePending && !userPaused && !forceInFlight()
                && batchPersistPhase != BatchPersistPhase.CHECKPOINT_PENDING
                && (persistenceBlockReason == PersistenceBlockReason.CHECKPOINT
                        || persistenceBlockReason == PersistenceBlockReason.NONE)
                && System.currentTimeMillis() >= nextCheckpointRetryAt)
            retryCheckpointMaintenance();
        if (!connected) {
            // Soft Hold / lifecycle: do not reconnect until admission resumes.
            if (lifecycleHold != LifecycleHoldReason.NONE || creativeParked) {
                keepAlive();
                return;
            }
            // D3-R21/R22: Core fault or incomplete archive init — no unauthorized network bind.
            if (coreRecoveryFaulted || !worldLoaded || archiveWriteBlocked) {
                keepAlive();
                return;
            }
            if (bindAfterRecovery && !busy && !coreRecoveryFaulted) {
                // Recover until owned is final; then only retry bind — never re-enter recover on null pending.
                if (needsOwnershipRecovery()) {
                    if (canGenerate()) recoverOwnershipTick();
                } else if (System.currentTimeMillis() >= nextConnect) {
                    // paused blocks world generation only — reconnect/bind must still proceed.
                    nextConnect = System.currentTimeMillis() + 2000;
                    requestBind();
                }
                return;
            }
            if (automaticConnect && !busy && !coreRecoveryFaulted
                    && System.currentTimeMillis()>=nextConnect) {
                nextConnect=System.currentTimeMillis()+5000;
                if (ack != null) {
                    request("/v1/ack-next", ack, reply -> {
                        JsonObject next=reply.getAsJsonObject("next");
                        if(next==null) throw new IllegalStateException("ack-next 响应缺少 next");
                        if(!acceptBatch(next)) return;
                        connected=true; automaticConnect=false; ack=null;
                        // D3-R17: batch retired after Core accepts ACK — reset local commit terminal.
                        if(next.get("type").getAsString().equals("idle")) {
                            batch=null;
                            commitWalPhase = CommitWalPhase.NOT_WRITTEN;
                            batchCommitMetaDurable = false;
                        }
                        ackFailures=0; readCounts(reply);
                    });
                } else connect(target,referencePlayer);
            }
            return;
        }
        // Historical recovery only — never treat the active build batch as recovery.
        if (needsOwnershipRecovery()) {
            if (canGenerate()) recoverOwnershipTick();
            keepAlive();
            return;
        }
        // Outstanding undo (including terminal/quarantine) blocks world generation only.
        // Drain already ran above; applyTick only advances PREPARE/world mutate when admitted.
        boolean undoOutstanding = undoReconcilePending;
        if (batch != null && ack == null && canGenerate() && !undoOutstanding
                && batchPersistPhase != BatchPersistPhase.FORCE_RETRY_PENDING
                && batchPersistPhase != BatchPersistPhase.BEGIN_PENDING)
            applyTick();
        if (busy || System.currentTimeMillis() < nextPoll) return;
        if (reverseScanning) { keepAlive(); return; }
        if (reverseUpload!=null) {
            request("/v1/reverse",reverseUpload,reply->{
                reverseSentId=reply.get("job_id").getAsString();
                reverseUpload=null;
                reverseStatus="已发送："+reply.getAsJsonObject("stats").get("merged_faces").getAsInt()+" 个合并面，等待 SketchUp 接收";
            });
            return;
        }
        if (undoNoticeFileCleanupPending) {
            tryRetryUndoNoticeFileCleanup();
        }
        if (undoNotice != null && payloadKind == null && !payloadOversized && !payloadSendTerminal) {
            // C02: only READY_TO_SEND may hit /v1/undo — never send while a persist phase is open.
            if (undoPersistPhase != UndoPersistPhase.READY_TO_SEND
                    && undoPersistPhase != UndoPersistPhase.IDLE) {
                if (!advanceUndoPersist()) {
                    status = "撤销持久化未完成，暂缓通知 Core：" + status;
                    keepAlive();
                    return;
                }
            }
            if (undoPersistPhase == UndoPersistPhase.IDLE
                    && (undoOwnedWalBlocked || !pendingUndoOwnedWal.isEmpty() || undoNoticeDirty > 0)) {
                undoPersistPhase = UndoPersistPhase.OWNED_WAL_PENDING;
                if (!advanceUndoPersist()) {
                    status = "撤销所有权尚未落盘，暂缓通知 Core：" + status;
                    keepAlive();
                    return;
                }
            }
            if (undoPersistPhase != UndoPersistPhase.READY_TO_SEND
                    && undoPersistPhase != UndoPersistPhase.IDLE) {
                keepAlive();
                return;
            }
            JsonArray noticePositions = undoNotice.has("positions") ? undoNotice.getAsJsonArray("positions") : null;
            if (noticePositions == null || noticePositions.isEmpty()) {
                clearUndoNotice();
            } else {
                // U31: production READY_TO_SEND / COMMIT path must not send until COMMIT is DURABLE.
                if (undoCommitPhase != UndoCommitPhase.DURABLE
                        && (undoExecPhase == UndoExecPhase.READY_TO_SEND
                        || undoExecPhase == UndoExecPhase.COMMIT_PENDING
                        || undoPersistPhase == UndoPersistPhase.READY_TO_SEND)) {
                    if (undoExecPhase == UndoExecPhase.READY_TO_SEND
                            || undoExecPhase == UndoExecPhase.COMMIT_PENDING) {
                        undoExecPhase = UndoExecPhase.COMMIT_PENDING;
                        if (undoPersistPhase == UndoPersistPhase.READY_TO_SEND
                                || undoPersistPhase == UndoPersistPhase.IDLE)
                            undoPersistPhase = UndoPersistPhase.NOTICE_PENDING;
                        advanceUndoPersist();
                    }
                    keepAlive();
                    return;
                }
                JsonObject notice=undoNotice.deepCopy();
            notice.addProperty("session_id",session);
                if (undoEpochResync) notice.addProperty("epoch", revokeEpoch);
                else if(!notice.has("epoch")) notice.addProperty("epoch", revokeEpoch);
                if(!notice.has("undo_id")) notice.addProperty("undo_id", UUID.randomUUID().toString());
                String positionsText = notice.getAsJsonArray("positions").toString();
                if (positionsText.length() > PAYLOAD_SOFT_LIMIT) {
                    payloadUndoNotice = notice;
                    JsonObject commit = new JsonObject();
                    commit.addProperty("undo_id", notice.get("undo_id").getAsString());
                    commit.addProperty("epoch", notice.get("epoch").getAsInt());
                    if (notice.has("world_id")) commit.addProperty("world_id", notice.get("world_id").getAsString());
                    if (notice.has("dimension")) commit.addProperty("dimension", notice.get("dimension").getAsString());
                    startPayloadUpload("undo", positionsText, commit);
                    return;
                }
                request("/v1/undo",notice,reply->confirmUndoFromCore(reply, notice));
                return;
            }
        }
        if (undoOutstanding) {
            if (payloadSendTerminal) status = "撤销尚未完成对账，已停止自动重试；生成已暂停";
            else if (status == null || status.isEmpty() || status.startsWith("已连接") || status.startsWith("正在同步"))
                status = "撤销尚未完成对账，暂停生成";
            keepAlive();
            return;
        }
        if (ack != null) {
            request("/v1/ack-next", ack, reply -> {
                JsonObject next=reply.getAsJsonObject("next");
                if(next==null) throw new IllegalStateException("ack-next 响应缺少 next");
                if(!acceptBatch(next)) return;
                ack=null; ackFailures=0;
                if(next.get("type").getAsString().equals("idle")) {
                    batch=null;
                    commitWalPhase = CommitWalPhase.NOT_WRITTEN;
                    batchCommitMetaDurable = false;
                }
                readCounts(reply);
            });
        } else if (batch == null && canGenerate()) {
            request("/v1/batch?session=" + session, null, this::acceptBatch);
        } else {
            keepAlive();
        }
    }

    private boolean needsOwnershipRecovery() {
        if (walRecoveryBlocked) return true;
        return batch == null
                && pendingBatch != null
                && hasModernJournal(pendingBatch)
                && !pendingRecovered;
    }

    private void recoverOwnershipTick() {
        if (walRecoveryBlocked) {
            blockPersistence(PersistenceBlockReason.OTHER, status);
            status = status == null || status.isBlank()
                    ? "所有权日志恢复失败，已暂停生成"
                    : status;
            return;
        }
        if (batch != null) return; // invariant: never scrub an active build batch
        if (pendingBatch == null) return;
        // F02: seal/clear needs the archive gate — wait/retry if a prior Worker still holds it.
        if (!tryRefreshArchiveGate()) {
            blockPersistence(PersistenceBlockReason.OTHER, "存档磁盘门仍被旧 Worker 占用，已暂停写入");
            return;
        }
        try {
            if (!recoveryWalReplayed) {
                replayBatchWal(pendingBatch);
                recoveryWalReplayed = true;
            }
            if (walRecoveryBlocked) return;
            pendingRecovered = recover(pendingBatch);
            if (recoveryProgressed) checkpointBatch(pendingBatch);
            if (pendingRecovered) {
                if (batch == null) {
                    sealRecoveredBatch(pendingBatch);
                    clearCommittedBatch();
                    pendingBatch = null;
                    pendingRecovered = false;
                    recoveryFocusChunk = null;
                    recoveryWalReplayed = false;
                    maybeOwnedCheckpoint(true);
                }
                status = paused() ? "所有权恢复完成（已暂停）" : "所有权恢复完成";
                if (bindAfterRecovery && !connected && !busy) {
                    nextConnect = System.currentTimeMillis() + 2000;
                    requestBind();
                } else if (connected && !busy) {
                    requestBind(); // push final owned to Core
                }
            } else {
                status = paused() ? "正在认领未完成所有权（已暂停）" : "正在认领未完成所有权";
            }
        } catch (IOException e) {
            // Gate / in-flight Worker contention is transient — do not quarantine the WAL (F02).
            if (isTransientArchiveIoFailure(e)) {
                blockPersistence(PersistenceBlockReason.OTHER, concise(e));
                return;
            }
            blockWalRecovery("所有权恢复失败，已暂停：" + concise(e));
        }
    }

    /**
     * Claim or reclaim the archive gate when the previous holder has terminated.
     * Does not steal from idle/shutdown-in-progress holders (F02).
     */
    private boolean tryRefreshArchiveGate() {
        if (stateFile == null) return !archiveWriteBlocked;
        if (persistenceWorker == null || persistenceWorker.isShutdown()) {
            persistenceWorker = new PersistenceWorker();
        }
        if (ArchiveDiskGate.tryAcquire(stateFile, persistenceWorker)
                || ArchiveDiskGate.tryReclaimTerminated(stateFile, persistenceWorker)) {
            archiveWriteBlocked = false;
            return true;
        }
        return !archiveWriteBlocked && !ArchiveDiskGate.blockedByOther(stateFile, persistenceWorker);
    }

    private static boolean isTransientArchiveIoFailure(IOException e) {
        String msg = e.getMessage();
        if (msg == null) return false;
        return msg.contains("archive write blocked")
                || msg.contains("archive disk gate")
                || msg.contains("persistence worker busy")
                || msg.contains("persistence task in flight");
    }

    private void keepAlive() {
        if (!connected || busy || System.currentTimeMillis() < nextHeartbeat || System.currentTimeMillis() < nextPoll) return;
        nextHeartbeat=System.currentTimeMillis()+5000;
        JsonObject heartbeat=new JsonObject(); heartbeat.addProperty("session_id",session);
        request("/v1/heartbeat",heartbeat,this::readCounts);
    }

    private static final String OP_WAITING = "WAITING_CHUNK";
    private static final String OP_PREPARED = "PREPARED";
    private static final String OP_SKIPPED = "SKIPPED_EXISTING";
    private static final String OP_APPLIED = "APPLIED";
    private static final String OP_COMMITTED = "COMMITTED";

    private boolean acceptBatch(JsonObject reply) {
        if (reply.get("type").getAsString().equals("batch")) {
            if (walRecoveryBlocked) {
                status = "所有权日志恢复失败，已暂停生成";
                return false;
            }
            if (ownedCheckpointBlocked) {
                status = "所有权检查点主备均损坏已隔离，请重新同步后再生成";
                return false;
            }
            // U14: unfinished undo recovery must reach a safe boundary before new generation.
            if (undoExecBusy()) {
                status = "撤销恢复未完成，暂缓接收新批次";
                return false;
            }
            if (persistBackpressured || (persistenceWorker != null && persistenceWorker.queueFull())) {
                persistBackpressured = true;
                busy = true;
                status = "持久化队列已满，暂缓接收新批次";
                return false;
            }
            try {
                validateBatch(reply);
                perf.recordAckAccepted();
                JsonArray operations = reply.getAsJsonArray("operations");
                JsonArray states = new JsonArray();
                JsonArray beforeBlocks = new JsonArray();
                JsonArray beforeOwned = new JsonArray();
                JsonArray beforeAir = new JsonArray();
                for (int i = 0; i < operations.size(); i++) {
                    states.add(OP_WAITING);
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
                ack = null;
                // prepareBatch already submitted batch_begin as BEGIN_PENDING (F07/G01).
                // Do not clobber that phase — otherwise !batchBeginDurable + IDLE skips retry
                // until an async failure callback races back into BEGIN_PENDING.
                preparedGroup.clear();
                pendingPrepareRows = null;
                pendingApplyResultRows = null;
                batch = reply; results = emptyResults(operations.size()); cursor = 0;
                rebuildBatchChunkIndex();
                // J02: index only here — window sync runs on first ensure/apply (tickets must not fail accept).
                windowSyncedFocus = null;
                status = "正在生成…";
                return true;
            } catch (Exception e) {
                ack=null; batch=null; ackFailures=0;
                connected = false; automaticConnect=true;
                nextConnect=System.currentTimeMillis()+1000;
                status = "批次拒绝，正在重新绑定: " + concise(e);
                return false;
            }
        } else {
            status = paused() ? "生成已暂停" : (reply.get("pending").getAsInt() == 0 ? "已连接 · 等待模型变化" : "正在同步…");
            readCounts(reply);
            return true;
        }
    }

    private void readCounts(JsonObject reply) {
        if (reverseSentId!=null && reply.has("reverse_pending") && reply.get("reverse_pending").isJsonNull()) {
            reverseSentId=null; reverseStatus="SketchUp 已接收";
        }
        pendingCount = reply.get("pending").getAsInt();
        conflictCount = reply.get("conflicts").getAsInt();
        skippedCount = reply.has("skipped") ? reply.get("skipped").getAsInt() : 0;
        ownedCount = owned.size();
        if (reply.has("revoke_epoch")) revokeEpoch = reply.get("revoke_epoch").getAsInt();
        if (conflictCount > 0) status = "部分位置未加载或无法放置；靠近后可重新提交。已有方块已跳过";
    }

    private static final int WAL_GROUP_DEFAULT = 64;
    /** Mutable for E12 Group-size benchmarks; production stays at {@link #WAL_GROUP_DEFAULT}. */
    private static volatile int walGroupSize = WAL_GROUP_DEFAULT;
    /** L04: per-tick world mutation budget (ns); independent of {@link #walGroupSize}. */
    private static final long WORLD_MUTATE_BUDGET_DEFAULT_NS = 2_000_000L;
    private static volatile long worldMutateBudgetNanos = WORLD_MUTATE_BUDGET_DEFAULT_NS;

    /** GameTest / McPerf only — restores to 64 when {@code size <= 0}. */
    public static void setWalGroupForTest(int size) {
        walGroupSize = size <= 0 ? WAL_GROUP_DEFAULT : size;
    }

    public static int walGroupForTest() {
        return walGroupSize;
    }

    /** GameTest / McPerf only — restores to 2 ms when {@code nanos <= 0}. */
    public static void setWorldMutateBudgetForTest(long nanos) {
        worldMutateBudgetNanos = nanos <= 0L ? WORLD_MUTATE_BUDGET_DEFAULT_NS : nanos;
    }

    public static long worldMutateBudgetForTest() {
        return worldMutateBudgetNanos;
    }

    /**
     * D11: Fast Drain / tests must pump the server execute queue so Worker
     * {@code whenCompleteAsync} callbacks run while still on the server thread loop.
     */
    public void drainPersistenceForTest(MinecraftServer target) {
        if (target != server || target == null) return;
        long deadline = System.nanoTime() + 2_000_000_000L;
        while (System.nanoTime() < deadline) {
            CompletableFuture<?> future = activePersistenceFuture;
            if (future != null && !future.isDone()) {
                try { future.get(50L, TimeUnit.MILLISECONDS); }
                catch (Exception ignored) { /* keep pumping */ }
            }
            flushPendingPersistenceCallback();
            drainServerExecuteQueue(target);
            if (!forceInFlight() && !batchPersistPhasePending()) break;
            try { Thread.sleep(1L); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        flushPendingPersistenceCallback();
        drainServerExecuteQueue(target);
    }

    /** Run a Worker completion hop on the server thread (or park for {@link #drainPersistenceForTest}). */
    private void dispatchPersistenceCallback(MinecraftServer target, Runnable command) {
        dispatchPersistenceCallback(target, activePersistence, command);
    }

    private void dispatchPersistenceCallback(
            MinecraftServer target, ActivePersistenceTask task, Runnable command) {
        if (command == null) return;
        PersistenceContext ctx = task != null ? task.context() : currentPersistenceContext();
        long taskId = task != null ? task.taskId() : 0L;
        PersistenceHop incoming = new PersistenceHop(target, ctx, taskId, command);
        if (target == null) {
            // No server to own the hop — run only the handle-clear path is unsafe here; drop.
            return;
        }
        // D3-R20: Worker only enqueues; Server thread consumes. No peek/poll/run eviction races.
        if (pendingPersistenceHops.size() >= MAX_PERSISTENCE_HOPS) {
            persistBackpressured = true;
            SU2MC.LOGGER.warn(
                    "SU2MC persistence hop queue at capacity; retaining live completion and backpressuring new disk work");
        }
        pendingPersistenceHops.offer(incoming);
        if (pendingPersistenceHops.size() < MAX_PERSISTENCE_HOPS / 2)
            persistBackpressured = false;
        target.execute(() -> flushPendingPersistenceCallback(target));
    }

    private void flushPendingPersistenceCallback() {
        flushPendingPersistenceCallback(server);
    }

    private void flushPendingPersistenceCallback(MinecraftServer expected) {
        if (pendingPersistenceHops.isEmpty()) return;
        List<PersistenceHop> deferred = new ArrayList<>();
        PersistenceHop hop;
        while ((hop = pendingPersistenceHops.poll()) != null) {
            MinecraftServer hopServer = hop.target();
            // D3-R20: foreign server — discard without business side effects; clear matching Active Handle only.
            if (hopServer != null && server != null && hopServer != server) {
                clearActivePersistenceIfTask(hop.taskId());
                continue;
            }
            // Stale generation/context: clear matching handle, skip business mutation.
            if (isStalePersistenceHop(hop)) {
                clearActivePersistenceIfTask(hop.taskId());
                continue;
            }
            // Only run hops scheduled for the execute() target; keep others for later.
            if (expected != null && hopServer != null && hopServer != expected) {
                deferred.add(hop);
                continue;
            }
            hop.command().run();
        }
        for (PersistenceHop keep : deferred)
            pendingPersistenceHops.offer(keep);
        if (pendingPersistenceHops.size() < MAX_PERSISTENCE_HOPS / 2)
            persistBackpressured = false;
    }

    /** Clear Active Handle when a discarded hop belonged to the current in-flight task. */
    private void clearActivePersistenceIfTask(long taskId) {
        if (taskId <= 0L) return;
        ActivePersistenceTask active = activePersistence;
        if (active != null && active.taskId() == taskId) {
            activePersistence = null;
            activePersistenceFuture = null;
        }
    }

    /** Drain MinecraftServer execute queue (Yarn {@code runTasks()} or {@code runTask()} loop). */
    private static void drainServerExecuteQueue(MinecraftServer target) {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                java.lang.reflect.Method method = type.getDeclaredMethod("runTasks");
                if (method.getParameterCount() == 0) {
                    method.setAccessible(true);
                    method.invoke(target);
                    return;
                }
            } catch (ReflectiveOperationException ignored) { /* try superclass */ }
            type = type.getSuperclass();
        }
        while (target.runTask()) { /* public fallback */ }
    }

    private boolean batchPersistPhasePending() {
        return batchPersistPhase == BatchPersistPhase.BEGIN_PENDING
                || batchPersistPhase == BatchPersistPhase.PREPARE_PENDING
                || batchPersistPhase == BatchPersistPhase.RESULT_PENDING
                || batchPersistPhase == BatchPersistPhase.COMMIT_PENDING
                || batchPersistPhase == BatchPersistPhase.METADATA_PENDING
                || batchPersistPhase == BatchPersistPhase.FORCE_RETRY_PENDING
                || batchPersistPhase == BatchPersistPhase.CHECKPOINT_PENDING;
    }

    /** Enter force-only retry; never drop back to world-mutating IDLE (F01). */
    private void enterForceRetry(ForceRetryKind kind, String detail) {
        forceRetryKind = kind;
        batchPersistPhase = BatchPersistPhase.FORCE_RETRY_PENDING;
        blockPersistence(PersistenceBlockReason.WAL_FORCE, detail);
    }

    /** Tick/unpause: retry outstanding force without allowing PREPARE→apply (F01). */
    private void retryPendingForce() {
        if (batchPersistPhase != BatchPersistPhase.FORCE_RETRY_PENDING || forceInFlight()) return;
        if (forceRetryKind == ForceRetryKind.COMMIT || commitWalPhase == CommitWalPhase.APPENDED) {
            submitCommitForceAsync();
            return;
        }
        if (forceRetryKind == ForceRetryKind.GROUP && pendingGroupForceSuccessPhase != null) {
            submitGroupForceAsync(pendingGroupForceSuccessPhase, pendingGroupForceOnSuccess);
        }
    }

    /**
     * E30-D3.2/D3.3: durability-only batch wrap-up — safe under Soft Hold / !connected.
     * Covers BEGIN/RESULT/FORCE plus world-done COMMIT and Metadata clear retry (D3-R11).
     * Never starts PREPARE or world mutation. Returns true when this tick did drain work.
     */
    private boolean drainPendingBatchPersistence() {
        if (ack != null) return false;
        // D3-R11: FORCE / COMMIT-APPENDED retries may continue with pendingBatch only.
        if (batchPersistPhase == BatchPersistPhase.FORCE_RETRY_PENDING) {
            if (!forceInFlight()) retryPendingForce();
            return true;
        }
        if (commitWalPhase == CommitWalPhase.APPENDED && !forceInFlight()
                && (batch != null || pendingBatch != null)) {
            submitCommitForceAsync();
            return true;
        }
        if (persistenceBlockReason == PersistenceBlockReason.METADATA_CLEAR
                && batch != null && results != null && !forceInFlight()) {
            finishBatchMetadataAndAck();
            return true;
        }
        if (batch == null || !batch.has("op_states")) return false;
        if (batchPersistPhase == BatchPersistPhase.BEGIN_PENDING || !batchBeginDurable) {
            if (batchPersistPhase != BatchPersistPhase.BEGIN_PENDING
                    && pendingBeginBytes != null && pendingBeginBytes.length > 0) {
                batchPersistPhase = BatchPersistPhase.BEGIN_PENDING;
            }
            if (batchPersistPhase == BatchPersistPhase.BEGIN_PENDING && !forceInFlight())
                retryPendingBegin();
            return true;
        }
        if (forceInFlight() || persistBackpressured || batchPersistPhasePending())
            return true;
        if (!pendingResultWal.isEmpty() && batchPersistPhase == BatchPersistPhase.IDLE) {
            SerializedWal pendingBytes = serializeWalRows(new ArrayList<>(pendingResultWal));
            List<JsonObject> snapshot = new ArrayList<>(pendingResultWal);
            pendingResultWal.clear();
            pendingGroupForceSuccessPhase = BatchPersistPhase.IDLE;
            pendingGroupForceOnSuccess = null;
            pendingForceRange = pendingBytes.range();
            submitDurableWalAsync(pendingBytes.bytes(), pendingBytes.range(), true,
                    BatchPersistPhase.RESULT_PENDING, BatchPersistPhase.IDLE,
                    null,
                    outcome -> handleWalGroupFailure(outcome, () -> pendingResultWal.addAll(0, snapshot)));
            return true;
        }
        // D3-R11: world-applied wrap-up — COMMIT append retry / Metadata → ACK_READY.
        if (batchPersistPhase == BatchPersistPhase.IDLE && pendingResultWal.isEmpty()) {
            tryCompleteBatchCommit(System.nanoTime());
            return batchPersistPhasePending() || ack != null
                    || commitWalPhase != CommitWalPhase.NOT_WRITTEN
                    || persistenceBlockReason == PersistenceBlockReason.METADATA_CLEAR;
        }
        return false;
    }

    /** G01: resubmit retained batch_begin bytes until durable. */
    private void retryPendingBegin() {
        if (batchPersistPhase != BatchPersistPhase.BEGIN_PENDING || forceInFlight()) return;
        if (pendingBeginBytes == null || pendingBeginBytes.length == 0) return;
        if (persistBackpressured) return;
        byte[] bytes = pendingBeginBytes;
        WalGroupRange range = pendingBeginRange;
        pendingForceRange = range;
        submitDurableWalAsync(bytes, range, false,
                BatchPersistPhase.BEGIN_PENDING, BatchPersistPhase.IDLE,
                () -> {
                    batchBeginDurable = true;
                    pendingBeginBytes = null;
                    pendingBeginRange = WalGroupRange.empty();
                    clearPersistenceBlock();
                    status = "batch_begin 已落盘";
                },
                this::onBeginWalFailure);
    }

    private void onBeginWalFailure(WalWriteOutcome outcome) {
        batchBeginDurable = false;
        if (outcome == WalWriteOutcome.APPENDED_NOT_DURABLE) {
            pendingGroupForceSuccessPhase = BatchPersistPhase.IDLE;
            pendingGroupForceOnSuccess = () -> {
                batchBeginDurable = true;
                pendingBeginBytes = null;
                pendingBeginRange = WalGroupRange.empty();
            };
            handleWalGroupFailure(outcome, null);
            return;
        }
        if (outcome == WalWriteOutcome.TRUNCATION_FAILED) {
            pendingBeginBytes = null;
            pendingBeginRange = WalGroupRange.empty();
            handleWalGroupFailure(outcome, null);
            return;
        }
        // NOT_APPENDED — keep bytes and stay in BEGIN_PENDING for tick retry.
        batchPersistPhase = BatchPersistPhase.BEGIN_PENDING;
        blockPersistence(PersistenceBlockReason.OTHER, "batch_begin 未落盘，等待重试：" + status);
    }

    private record SerializedWal(byte[] bytes, WalGroupRange range) {}

    /** Submit append+force on the Worker; advances {@link #batchPersistPhase} on success (D07/D09/E01/F05). */
    /**
     * D3-R05: after a successful APPEND, FORCE on the same captured Worker.
     * Worker shutdown / reject after APPEND → APPENDED_NOT_DURABLE (failed FORCE result), never NOT_APPENDED.
     */
    private static CompletableFuture<PersistenceResult> composeForceAfterAppend(
            PersistenceWorker worker,
            PersistenceTask forceTask,
            PersistenceResult appendResult
    ) {
        if (appendResult == null || !appendResult.success())
            return CompletableFuture.completedFuture(appendResult);
        try {
            return worker.submit(forceTask).handle((forceResult, forceError) -> {
                if (forceError != null) {
                    return PersistenceResult.failed(
                            forceTask,
                            new IOException("FORCE rejected after APPEND: " + forceError.getMessage(),
                                    forceError instanceof Exception ex ? ex : null),
                            0L,
                            false);
                }
                return forceResult;
            });
        } catch (RuntimeException reject) {
            return CompletableFuture.completedFuture(PersistenceResult.failed(
                    forceTask,
                    new IOException("FORCE rejected after APPEND: " + reject.getMessage(), reject),
                    0L,
                    false));
        }
    }

    private void submitDurableWalAsync(
            byte[] bytes,
            boolean resultWal,
            BatchPersistPhase pendingPhase,
            BatchPersistPhase successPhase,
            Runnable onSuccess,
            Consumer<WalWriteOutcome> onFailure
    ) {
        submitDurableWalAsync(bytes, WalGroupRange.empty(), resultWal, pendingPhase, successPhase, onSuccess, onFailure);
    }

    private void submitDurableWalAsync(
            byte[] bytes,
            WalGroupRange range,
            boolean resultWal,
            BatchPersistPhase pendingPhase,
            BatchPersistPhase successPhase,
            Runnable onSuccess,
            Consumer<WalWriteOutcome> onFailure
    ) {
        WalGroupRange covered = range == null ? WalGroupRange.empty() : range;
        PersistenceContext ctx = currentPersistenceContext();
        Path journal = batchWalFile();
        if (persistenceWorker == null || persistenceWorker.isShutdown() || ctx.stateFile() == null) {
            batchPersistPhase = pendingPhase;
            java.util.concurrent.atomic.AtomicBoolean blocked = new java.util.concurrent.atomic.AtomicBoolean(false);
            try {
                requireDiskExclusive();
                try {
                    WalDisk.appendBytes(journal, bytes, resultWal ? "result-wal" : "prepare-wal", blocked);
                } catch (IOException appendFail) {
                    blockPersistence(PersistenceBlockReason.WAL_APPEND, "同步 WAL 追加失败：" + concise(appendFail));
                    batchPersistPhase = BatchPersistPhase.IDLE;
                    WalWriteOutcome outcome = blocked.get()
                            ? WalWriteOutcome.TRUNCATION_FAILED : WalWriteOutcome.NOT_APPENDED;
                    if (onFailure != null) onFailure.accept(outcome);
                    return;
                }
                try {
                    WalDisk.force(journal, "batch-wal-force");
                } catch (IOException forceFail) {
                    blockPersistence(PersistenceBlockReason.WAL_FORCE, "同步 WAL 刷盘失败：" + concise(forceFail));
                    batchPersistPhase = BatchPersistPhase.IDLE;
                    if (onFailure != null) onFailure.accept(WalWriteOutcome.APPENDED_NOT_DURABLE);
                    return;
                }
                noteDurableWalSuccess(bytes.length, resultWal, covered);
                batchPersistPhase = successPhase;
                if (onSuccess != null) onSuccess.run();
            } catch (IOException e) {
                blockPersistence(PersistenceBlockReason.WAL_APPEND, "同步 WAL 失败：" + concise(e));
                batchPersistPhase = BatchPersistPhase.IDLE;
                if (onFailure != null) onFailure.accept(WalWriteOutcome.NOT_APPENDED);
            }
            return;
        }
        // D3-R05: capture worker for APPEND→FORCE — never re-read the mutable field mid-chain.
        PersistenceWorker worker = persistenceWorker;
        long taskId = nextPersistenceTaskId++;
        ActivePersistenceTask handle = new ActivePersistenceTask(taskId, ctx, walAppendEpoch);
        activePersistence = handle;
        batchPersistPhase = pendingPhase;
        PersistenceTask append = PersistenceTask.appendBytes(ctx, journal, bytes, resultWal ? "result-wal" : "prepare-wal");
        PersistenceTask forceTask = PersistenceTask.force(ctx, journal, "batch-wal-force");
        CompletableFuture<PersistenceResult> chain = worker.submit(append)
                .thenCompose(appendResult -> composeForceAfterAppend(worker, forceTask, appendResult));
        activePersistenceFuture = chain;
        MinecraftServer target = server;
        chain.whenCompleteAsync((result, error) -> {
            boolean matched = activePersistence != null && activePersistence.matches(handle);
            if (matched) activePersistence = null;
            if (activePersistenceFuture == chain) activePersistenceFuture = null;
            // D3-R10: require matching task identity (same as Undo), not only context.
            if (!matched || target == null || target != server
                    || !handle.context().matches(currentPersistenceContext())) {
                return;
            }
            boolean blocked = worker.appendBlocked();
            WalWriteOutcome outcome = WalWriteOutcome.fromChain(error, result, blocked);
            if (outcome != WalWriteOutcome.DURABLE) {
                blockPersistence(PersistenceBlockReason.WAL_APPEND, status);
                status = "异步 WAL 失败（" + outcome + "）：" + concise(
                        error instanceof Exception ex ? ex
                                : (result != null && result.error() != null ? result.error() : new IOException("wal failed")));
                batchPersistPhase = BatchPersistPhase.IDLE;
                if (onFailure != null) onFailure.accept(outcome);
                return;
            }
            recordPersistenceTiming(result, 0);
            if (result.forceExecuted()) perf.addBatchWalForceCall(result.diskNanos());
            noteDurableWalSuccess(bytes.length, resultWal, covered);
            clearPersistenceBlock();
            batchPersistPhase = successPhase;
            if (onSuccess != null) onSuccess.run();
        }, command -> dispatchPersistenceCallback(target, handle, command));
    }

    private void noteDurableWalSuccess(int byteCount, boolean resultWal, WalGroupRange range) {
        walAppendEpoch++;
        batchWalDirty = false;
        walBytesSinceCheckpoint += byteCount;
        perf.addBatchWalBytes(byteCount);
        if (resultWal) perf.addResultWalCall();
        else perf.addPrepareWalCall();
        // F05: advance by this task's lastLsn — not a racing nextWalLsn cursor.
        if (range != null && !range.isEmpty())
            durableAppliedLsn = Math.max(durableAppliedLsn, range.lastLsn());
    }

    private void noteDurableWalSuccess(int byteCount, boolean resultWal) {
        noteDurableWalSuccess(byteCount, resultWal, WalGroupRange.empty());
    }

    private void advanceDurableFromRange(WalGroupRange range) {
        if (range != null && !range.isEmpty())
            durableAppliedLsn = Math.max(durableAppliedLsn, range.lastLsn());
    }

    /** Force-only retry after APPENDED_NOT_DURABLE for PREPARE/RESULT groups (E02/F01). */
    private void submitGroupForceAsync(BatchPersistPhase successPhase, Runnable onSuccess) {
        pendingGroupForceSuccessPhase = successPhase;
        pendingGroupForceOnSuccess = onSuccess;
        forceRetryKind = ForceRetryKind.GROUP;
        Path journal = batchWalFile();
        PersistenceContext ctx = currentPersistenceContext();
        if (persistenceWorker == null || persistenceWorker.isShutdown() || ctx.stateFile() == null) {
            try {
                requireDiskExclusive();
                WalDisk.force(journal, "group-wal-force");
                batchWalDirty = false;
                advanceDurableFromRange(pendingForceRange);
                forceRetryKind = ForceRetryKind.NONE;
                batchPersistPhase = successPhase;
                clearPersistenceBlock();
                if (onSuccess != null) onSuccess.run();
            } catch (IOException e) {
                enterForceRetry(ForceRetryKind.GROUP, "组 WAL 刷盘失败：" + concise(e));
            }
            return;
        }
        PersistenceWorker worker = persistenceWorker;
        long taskId = nextPersistenceTaskId++;
        ActivePersistenceTask handle = new ActivePersistenceTask(taskId, ctx, walAppendEpoch);
        activePersistence = handle;
        batchPersistPhase = BatchPersistPhase.RESULT_PENDING;
        MinecraftServer target = server;
        CompletableFuture<PersistenceResult> submitted =
                worker.submit(PersistenceTask.force(ctx, journal, "group-wal-force"));
        activePersistenceFuture = submitted;
        submitted.whenCompleteAsync((result, error) -> {
            boolean matched = activePersistence != null && activePersistence.matches(handle);
            if (matched) activePersistence = null;
            if (activePersistenceFuture == submitted) activePersistenceFuture = null;
            if (!matched || target == null || target != server
                    || !handle.context().matches(currentPersistenceContext()))
                return;
            if (error != null || result == null || !result.success()) {
                enterForceRetry(ForceRetryKind.GROUP, "组 WAL 刷盘失败：" + concise(
                        error instanceof Exception ex ? ex
                                : (result != null && result.error() != null ? result.error() : new IOException("force failed"))));
                return;
            }
            recordPersistenceTiming(result, 0);
            if (result.forceExecuted()) perf.addBatchWalForceCall(result.diskNanos());
            batchWalDirty = false;
            advanceDurableFromRange(pendingForceRange);
            forceRetryKind = ForceRetryKind.NONE;
            clearPersistenceBlock();
            batchPersistPhase = successPhase;
            if (onSuccess != null) onSuccess.run();
        }, command -> dispatchPersistenceCallback(target, handle, command));
    }

    private void handleWalGroupFailure(WalWriteOutcome outcome, Runnable notAppendedRollback) {
        if (outcome == WalWriteOutcome.TRUNCATION_FAILED) {
            blockWalRecovery("WAL 截断失败，已阻断恢复：" + status);
            return;
        }
        if (outcome == WalWriteOutcome.APPENDED_NOT_DURABLE) {
            // Keep prepared/result evidence; force-only next tick (F01).
            if (pendingGroupForceSuccessPhase != null) {
                submitGroupForceAsync(pendingGroupForceSuccessPhase, pendingGroupForceOnSuccess);
            } else {
                enterForceRetry(ForceRetryKind.GROUP, "WAL 已追加但刷盘未完成");
            }
            return;
        }
        // NOT_APPENDED — rewind caller state so append can be retried.
        if (notAppendedRollback != null) notAppendedRollback.run();
    }

    private SerializedWal serializeWalRows(List<JsonObject> rows) {
        if (rows == null || rows.isEmpty())
            return new SerializedWal(new byte[0], WalGroupRange.empty());
        long first = -1;
        long last = -1;
        StringBuilder text = new StringBuilder();
        for (JsonObject row : rows) {
            long lsn;
            if (!row.has("lsn")) {
                lsn = nextWalLsn++;
                row.addProperty("lsn", lsn);
            } else {
                lsn = row.get("lsn").getAsLong();
                nextWalLsn = Math.max(nextWalLsn, lsn + 1);
            }
            if (first < 0) first = lsn;
            last = lsn;
            text.append(row).append('\n');
        }
        return new SerializedWal(
                text.toString().getBytes(StandardCharsets.UTF_8),
                new WalGroupRange(first, last));
    }

    private void applyTick() {
        if (batch == null || !batch.has("op_states")) {
            // Legacy eligible-only pending must never enter the modern executor.
            batch = null; results = null; cursor = 0;
            batchPersistPhase = BatchPersistPhase.IDLE;
            return;
        }
        // ACK already published — wait for /v1/ack-next; do not re-enter COMMIT append.
        if (ack != null) return;
        // D3-R07: durability drain first (also reachable from tickBody under Soft Hold).
        if (drainPendingBatchPersistence()) return;
        long tickStarted = System.nanoTime();
        JsonArray operations = batch.getAsJsonArray("operations");
        JsonArray states = batch.getAsJsonArray("op_states");
        JsonArray beforeBlocks = batch.getAsJsonArray("before_blocks");
        JsonArray beforeOwned = batch.getAsJsonArray("before_owned");
        JsonArray beforeAir = batch.getAsJsonArray("before_air");
        if (results == null || results.size() != operations.size()) results = emptyResults(operations.size());
        // E30-D3.2: soft hold / pause blocks new prepare+apply; drain already ran above.
        // Keep Soft Hold field checks (not full allowsWorldMutation) so direct GameTest
        // applyTick paths without a full admission snapshot still exercise PREPARE.
        if (userPaused || persistenceBlocked
                || lifecycleHold != LifecycleHoldReason.NONE || creativeParked) {
            finishApplyTick(tickStarted);
            return;
        }
        // D08: after async PREPARE, re-validate world before mutate.
        if (batchPersistPhase == BatchPersistPhase.WORLD_APPLY_READY) {
            applyPreparedGroupWithRecheck(tickStarted);
            return;
        }
        if (batchPersistPhase == BatchPersistPhase.ACK_READY) {
            // Metadata already done — ack is set in commit success path.
            batchPersistPhase = BatchPersistPhase.IDLE;
        }
        // One deadline covers prepare + WAL + apply + result WAL for this group (L04 mutate budget).
        long deadline = System.nanoTime() + worldMutateBudgetNanos;
        List<Integer> prepared = new ArrayList<>();
        List<JsonObject> prepareRows = new ArrayList<>();
        List<JsonObject> earlyResultRows = new ArrayList<>();
        int grouped = 0;
        long scanStarted = System.nanoTime();
        perf.beginTickLocal();
        // Scan by op_states — never rely on a single cursor that can skip WAITING after WAL failure.
        for (int i = 0; i < operations.size() && grouped < walGroupSize && System.nanoTime() < deadline; i++) {
            String stateName = states.get(i).getAsString();
            if (OP_COMMITTED.equals(stateName) || OP_APPLIED.equals(stateName) || OP_SKIPPED.equals(stateName)) {
                if (isBlankResult(i))
                    setResult(i, OP_APPLIED.equals(stateName) || OP_COMMITTED.equals(stateName) ? "ok" : "skipped");
                continue;
            }
            JsonObject operation = operations.get(i).getAsJsonObject();
            BlockPos workPos = pos(operation.getAsJsonArray("pos"));
            if (!level.isInBuildLimit(workPos) || !level.getWorldBorder().contains(workPos)) {
                long buildStarted = System.nanoTime();
                setOpState(i, OP_SKIPPED);
                setResult(i, "conflict");
                earlyResultRows.add(resultRow(i, OP_SKIPPED, "conflict"));
                perf.recordNanos(McPerfStats.PREPARE_ROW_BUILD, System.nanoTime() - buildStarted);
                grouped++;
                continue;
            }
            if (OP_PREPARED.equals(stateName)) {
                // PREPARED is durable intent, not a permanent chunk-loaded guarantee.
                if (!hasLoadedChunk(workPos)) {
                    long chunkStarted = System.nanoTime();
                    ensureImportChunk(workPos);
                    perf.recordNanos(McPerfStats.PREPARE_CHUNK, System.nanoTime() - chunkStarted);
                    break;
                }
                prepared.add(i);
                grouped++;
                continue;
            }
            // J02: window sync is chunk-change driven inside ensureImportChunk / maybeSyncImportWindow.
            long chunkStarted = System.nanoTime();
            boolean loaded = ensureImportChunk(workPos);
            perf.recordNanos(McPerfStats.PREPARE_CHUNK, System.nanoTime() - chunkStarted);
            if (!loaded) break;
            long readStarted = System.nanoTime();
            BlockState actual = level.getBlockState(workPos);
            boolean ownedHere = owned.containsKey(workPos);
            boolean air = actual.isAir();
            String beforeId = Registries.BLOCK.getId(actual.getBlock()).toString();
            beforeBlocks.set(i, new JsonPrimitive(beforeId));
            beforeOwned.set(i, new JsonPrimitive(ownedHere));
            beforeAir.set(i, new JsonPrimitive(air));
            perf.recordNanos(McPerfStats.PREPARE_WORLD_READ, System.nanoTime() - readStarted);
            long buildStarted = System.nanoTime();
            setOpState(i, OP_PREPARED);
            prepareRows.add(prepareRow(i, beforeId, ownedHere, air));
            perf.recordNanos(McPerfStats.PREPARE_ROW_BUILD, System.nanoTime() - buildStarted);
            prepared.add(i);
            grouped++;
        }
        perf.recordNanos(McPerfStats.PREPARE_SCAN, System.nanoTime() - scanStarted);
        // D07: durable PREPARE via Worker before world mutate.
        if (!earlyResultRows.isEmpty() || !prepareRows.isEmpty()) {
            List<JsonObject> prewrite = new ArrayList<>(earlyResultRows.size() + prepareRows.size());
            prewrite.addAll(earlyResultRows);
            prewrite.addAll(prepareRows);
            preparedGroup.clear();
            preparedGroup.addAll(prepared);
            pendingPrepareRows = prewrite;
            SerializedWal bytes = serializeWalRows(prewrite);
            List<JsonObject> earlySnap = new ArrayList<>(earlyResultRows);
            List<JsonObject> prepSnap = new ArrayList<>(prepareRows);
            pendingGroupForceSuccessPhase = BatchPersistPhase.WORLD_APPLY_READY;
            pendingGroupForceOnSuccess = null;
            pendingForceRange = bytes.range();
            submitDurableWalAsync(bytes.bytes(), bytes.range(), false,
                    BatchPersistPhase.PREPARE_PENDING, BatchPersistPhase.WORLD_APPLY_READY,
                    null,
                    outcome -> handleWalGroupFailure(outcome, () -> {
                        for (JsonObject row : earlySnap) {
                            int index = row.get("index").getAsInt();
                            setOpState(index, OP_WAITING);
                            setResult(index, "");
                        }
                        for (JsonObject row : prepSnap)
                            setOpState(row.get("index").getAsInt(), OP_WAITING);
                        preparedGroup.clear();
                        pendingPrepareRows = null;
                        rebuildBatchChunkIndex();
                        windowSyncedFocus = null;
                    }));
            finishApplyTick(tickStarted);
            return;
        }
        // Already-PREPARED ops with no new WAL this tick — apply immediately with recheck.
        if (!prepared.isEmpty()) {
            preparedGroup.clear();
            preparedGroup.addAll(prepared);
            batchPersistPhase = BatchPersistPhase.WORLD_APPLY_READY;
            applyPreparedGroupWithRecheck(tickStarted);
            return;
        }
        ownedCount = owned.size();
        try { flushUndoLog(); }
        catch (IOException e) {
            if (batchWalDirty) scheduleForceBatchWalAsync();
            blockPersistence(PersistenceBlockReason.UNDO_LOG, "撤销日志保存失败，已暂停：" + concise(e));
            finishApplyTick(tickStarted);
            return;
        }
        tryCompleteBatchCommit(tickStarted);
        if (batch != null && batchWalDirty && !forceInFlight() && !batchPersistPhasePending()
                && batchPersistPhase != BatchPersistPhase.ACK_READY) {
            // Soft durability between groups — Worker + D11 drain, not sync force on hot path.
            scheduleForceBatchWalAsync();
        }
        finishApplyTick(tickStarted);
    }

    /**
     * D08: after durable PREPARE, re-read chunk/block/air/owned before mutate.
     * Unloaded ops wait; prepare evidence mismatch → skip/conflict (no rewrite of prepare rows).
     */
    private void applyPreparedGroupWithRecheck(long tickStarted) {
        if (batch == null || !batch.has("op_states")) {
            batchPersistPhase = BatchPersistPhase.IDLE;
            preparedGroup.clear();
            return;
        }
        JsonArray operations = batch.getAsJsonArray("operations");
        JsonArray states = batch.getAsJsonArray("op_states");
        JsonArray beforeBlocks = batch.getAsJsonArray("before_blocks");
        JsonArray beforeOwned = batch.getAsJsonArray("before_owned");
        JsonArray beforeAir = batch.getAsJsonArray("before_air");
        long deadline = System.nanoTime() + worldMutateBudgetNanos;
        List<JsonObject> resultRows = new ArrayList<>();
        List<Integer> stillWaiting = new ArrayList<>();
        int appliedThisTick = 0;
        long applyStarted = System.nanoTime();
        perf.beginTickLocal();
        long mutationsBefore = perf.worldMutations();
        int chunkRequests = 0;
        BlockPos focusPos = null;
        // G09/G14/I02/I03: demand window — fixed focus + remaining PREPARED chunks.
        ChunkPos firstWaiting = null;
        for (int index : preparedGroup) {
            if (!OP_PREPARED.equals(states.get(index).getAsString())) continue;
            BlockPos preview = pos(operations.get(index).getAsJsonObject().getAsJsonArray("pos"));
            if (focusPos == null) focusPos = preview;
            ChunkPos c = ChunkImportScheduler.chunkOf(preview);
            if (!hasLoadedChunk(preview) && firstWaiting == null) firstWaiting = c;
        }
        long windowStarted = System.nanoTime();
        if (firstWaiting != null) {
            maybeSyncImportWindow(firstWaiting, true);
            long reqStarted = System.nanoTime();
            ensureImportChunk(new BlockPos(firstWaiting.getStartX(), 0, firstWaiting.getStartZ()));
            chunkRequests++;
            perf.recordNanos(McPerfStats.CHUNK_REQUEST, System.nanoTime() - reqStarted);
        } else if (!preparedGroup.isEmpty()) {
            BlockPos first = pos(operations.get(preparedGroup.getFirst()).getAsJsonObject().getAsJsonArray("pos"));
            maybeSyncImportWindow(ChunkImportScheduler.chunkOf(first), true);
        }
        perf.recordNanos(McPerfStats.CHUNK_WINDOW, System.nanoTime() - windowStarted);
        for (int index : preparedGroup) {
            if (!OP_PREPARED.equals(states.get(index).getAsString())) continue;
            JsonObject operation = operations.get(index).getAsJsonObject();
            BlockPos workPos = pos(operation.getAsJsonArray("pos"));
            if (!hasLoadedChunk(workPos)) {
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
            BlockState actual = level.getBlockState(workPos);
            boolean currentlyAir = actual.isAir();
            boolean currentlyOwned = owned.containsKey(workPos);
            String actualId = Registries.BLOCK.getId(actual.getBlock()).toString();
            boolean release = operation.get("op").getAsString().equals("release");
            perf.recordNanos(McPerfStats.WORLD_READ, System.nanoTime() - readStarted);
            // Recheck prepare evidence — mismatch is conflict/skip, not a prepare rewrite.
            if (!release && (air != currentlyAir || ownedHere != currentlyOwned
                    || (air && !beforeId.equals(actualId)))) {
                long buildStarted = System.nanoTime();
                setOpState(index, OP_SKIPPED);
                String result = currentlyAir ? "conflict" : "skipped";
                setResult(index, result);
                resultRows.add(resultRow(index, OP_SKIPPED, result));
                perf.recordNanos(McPerfStats.RESULT_BUILD, System.nanoTime() - buildStarted);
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
                setOpState(index, OP_APPLIED);
                result = "ok";
                appliedThisTick++;
                if (release) ownedRemove = true;
                else ownedSet = operation.get("block").getAsString();
            } else {
                setOpState(index, OP_SKIPPED);
                result = level.getBlockState(workPos).isAir() ? "conflict" : "skipped";
            }
            setResult(index, result);
            resultRows.add(resultRow(index, states.get(index).getAsString(), result, ownedSet, ownedRemove));
            perf.recordNanos(McPerfStats.RESULT_BUILD, System.nanoTime() - buildStarted);
        }
        perf.recordNanos(McPerfStats.BLOCK_APPLY, System.nanoTime() - applyStarted);
        long applyMs = (System.nanoTime() - applyStarted) / 1_000_000L;
        if (applyMs >= 10)
            perf.noteSlowTick("block_apply", applyMs, null,
                    slowTickContext(String.valueOf(batchPersistPhase), focusPos,
                            (int) Math.max(0, perf.worldMutations() - mutationsBefore), chunkRequests));
        perf.addBlocksApplied(appliedThisTick);
        preparedGroup.clear();
        preparedGroup.addAll(stillWaiting);
        pendingPrepareRows = null;
        if (!resultRows.isEmpty()) {
            pendingApplyResultRows = resultRows;
            SerializedWal bytes = serializeWalRows(resultRows);
            List<JsonObject> snap = new ArrayList<>(resultRows);
            BatchPersistPhase next = preparedGroup.isEmpty()
                    ? BatchPersistPhase.IDLE
                    : BatchPersistPhase.WORLD_APPLY_READY;
            pendingGroupForceSuccessPhase = next;
            pendingGroupForceOnSuccess = () -> pendingApplyResultRows = null;
            pendingForceRange = bytes.range();
            submitDurableWalAsync(bytes.bytes(), bytes.range(), true, BatchPersistPhase.RESULT_PENDING, next,
                    () -> pendingApplyResultRows = null,
                    outcome -> handleWalGroupFailure(outcome, () -> {
                        pendingResultWal.addAll(snap);
                        pendingApplyResultRows = null;
                    }));
            finishApplyTick(tickStarted);
            return;
        }
        if (!preparedGroup.isEmpty()) {
            batchPersistPhase = BatchPersistPhase.WORLD_APPLY_READY;
            finishApplyTick(tickStarted);
            return;
        }
        batchPersistPhase = BatchPersistPhase.IDLE;
        ownedCount = owned.size();
        try { flushUndoLog(); }
        catch (IOException e) {
            if (batchWalDirty) scheduleForceBatchWalAsync();
            blockPersistence(PersistenceBlockReason.UNDO_LOG, "撤销日志保存失败，已暂停：" + concise(e));
            finishApplyTick(tickStarted);
            return;
        }
        tryCompleteBatchCommit(tickStarted);
        finishApplyTick(tickStarted);
    }

    /** L01/L29: record apply_tick_ms; build context only when enabled and ≥10 ms. */
    private void finishApplyTick(long tickStarted) {
        long elapsed = System.nanoTime() - tickStarted;
        perf.recordNanos(McPerfStats.APPLY_TICK, elapsed);
        double ms = elapsed / 1_000_000.0;
        if (!perf.enabled() || ms < 10.0) return;
        BlockPos focus = null;
        if (!preparedGroup.isEmpty() && batch != null && batch.has("operations")) {
            int idx = preparedGroup.getFirst();
            JsonArray ops = batch.getAsJsonArray("operations");
            if (idx >= 0 && idx < ops.size())
                focus = pos(ops.get(idx).getAsJsonObject().getAsJsonArray("pos"));
        }
        perf.noteSlowTick("apply_tick", ms,
                batchPersistPhase != null ? String.valueOf(batchPersistPhase) : null,
                slowTickContext(batchPersistPhase != null ? String.valueOf(batchPersistPhase) : null,
                        focus, -1, -1));
    }

    /** D09/D10: durable COMMIT via Worker; ACK only after {@link BatchPersistPhase#ACK_READY}. */
    private void tryCompleteBatchCommit(long tickStarted) {
        if (batch == null || !batch.has("op_states") || ack != null) return;
        if (forceInFlight() || batchPersistPhasePending()) return;
        JsonArray operations = batch.getAsJsonArray("operations");
        JsonArray states = batch.getAsJsonArray("op_states");
        boolean allTerminal = true;
        for (int i = 0; i < states.size(); i++) {
            String stateName = states.get(i).getAsString();
            if (!(OP_COMMITTED.equals(stateName) || OP_APPLIED.equals(stateName) || OP_SKIPPED.equals(stateName))) {
                allTerminal = false; break;
            }
        }
        if (!allTerminal || !pendingResultWal.isEmpty()) return;
            releaseImportChunk();
            clearBatchChunkIndex();
            try {
            validateAckResults(operations.size(), states);
            for (int i = 0; i < states.size(); i++) {
                if (OP_APPLIED.equals(states.get(i).getAsString()))
                    states.set(i, new JsonPrimitive(OP_COMMITTED));
            }
            if (!flushPendingUndoOwnedWal()) {
                blockPersistence(PersistenceBlockReason.UNDO_LOG, "撤销所有权尚未落盘，已暂停批次提交：" + status);
                return;
            }
            if (commitWalPhase == CommitWalPhase.DURABLE) {
                finishBatchMetadataAndAck();
                return;
            }
            if (commitWalPhase == CommitWalPhase.APPENDED) {
                // Force-only path — commit row already on disk.
                submitCommitForceAsync();
                return;
            }
            // NOT_WRITTEN: append commit + force on Worker (T04: failure must not re-append).
            JsonObject commitRow = batchCommitRow(batch);
            SerializedWal bytes = serializeWalRows(List.of(commitRow));
            pendingForceRange = bytes.range();
            submitDurableWalAsync(bytes.bytes(), bytes.range(), true,
                    BatchPersistPhase.COMMIT_PENDING, BatchPersistPhase.METADATA_PENDING,
                    () -> {
                        commitWalPhase = CommitWalPhase.DURABLE;
                        if (pendingBatch != null) {
                            pendingBatch.addProperty("commit_durable", true);
                            pendingBatch.remove("commit_appended");
                            try { writeState(pendingBatch); }
                            catch (IOException e) {
                                blockPersistence(PersistenceBlockReason.OTHER, "COMMIT 元数据标记失败，已暂停：" + concise(e));
                                batchPersistPhase = BatchPersistPhase.IDLE;
                                return;
                            }
                        }
                        finishBatchMetadataAndAck();
                    },
                    outcome -> {
                        if (outcome == WalWriteOutcome.TRUNCATION_FAILED) {
                            commitWalPhase = CommitWalPhase.NOT_WRITTEN;
                            blockWalRecovery("COMMIT WAL 截断失败，已阻断：" + status);
                            return;
                        }
                        if (outcome == WalWriteOutcome.APPENDED_NOT_DURABLE) {
                            // Append landed — force-only retry (E01/F01). Never mark APPENDED on append failure.
                            commitWalPhase = CommitWalPhase.APPENDED;
                            if (pendingBatch != null) {
                                pendingBatch.addProperty("commit_appended", true);
                                pendingBatch.remove("commit_durable");
                                try { writeState(pendingBatch); }
                                catch (IOException ignored) { /* paused below */ }
                            }
                            enterForceRetry(ForceRetryKind.COMMIT, "COMMIT 已追加但刷盘未完成");
                            return;
                        }
                        // NOT_APPENDED — stay NOT_WRITTEN so next tick re-appends (no force-only ACK).
                        commitWalPhase = CommitWalPhase.NOT_WRITTEN;
                        if (pendingBatch != null) {
                            pendingBatch.remove("commit_appended");
                            pendingBatch.remove("commit_durable");
                            try { writeState(pendingBatch); }
                            catch (IOException ignored) { /* paused */ }
                        }
                        batchPersistPhase = BatchPersistPhase.IDLE;
                    });
        } catch (IllegalStateException e) {
            blockPersistence(PersistenceBlockReason.OTHER, "批次结果不完整，已暂停：" + concise(e));
        }
    }

    private void submitCommitForceAsync() {
        forceRetryKind = ForceRetryKind.COMMIT;
        Path journal = batchWalFile();
        PersistenceContext ctx = currentPersistenceContext();
        if (persistenceWorker == null || persistenceWorker.isShutdown() || ctx.stateFile() == null) {
            try {
                forceBatchWalIfNeeded(true);
                forceRetryKind = ForceRetryKind.NONE;
                commitWalPhase = CommitWalPhase.DURABLE;
                clearPersistenceBlock();
                if (pendingBatch != null) {
                    pendingBatch.addProperty("commit_durable", true);
                    pendingBatch.remove("commit_appended");
                    writeState(pendingBatch);
                }
                batchPersistPhase = BatchPersistPhase.METADATA_PENDING;
                finishBatchMetadataAndAck();
            } catch (IOException e) {
                commitWalPhase = CommitWalPhase.APPENDED;
                enterForceRetry(ForceRetryKind.COMMIT, "COMMIT 刷盘失败，已暂停：" + concise(e));
            }
            return;
        }
        PersistenceWorker worker = persistenceWorker;
        long taskId = nextPersistenceTaskId++;
        ActivePersistenceTask handle = new ActivePersistenceTask(taskId, ctx, walAppendEpoch);
        activePersistence = handle;
        batchPersistPhase = BatchPersistPhase.COMMIT_PENDING;
        MinecraftServer target = server;
        CompletableFuture<PersistenceResult> submitted =
                worker.submit(PersistenceTask.force(ctx, journal, "batch-wal-force"));
        activePersistenceFuture = submitted;
        submitted.whenCompleteAsync((result, error) -> {
            boolean matched = activePersistence != null && activePersistence.matches(handle);
            if (matched) activePersistence = null;
            if (activePersistenceFuture == submitted) activePersistenceFuture = null;
            if (!matched || target == null || target != server
                    || !handle.context().matches(currentPersistenceContext()))
                return;
            if (error != null || result == null || !result.success()) {
                commitWalPhase = CommitWalPhase.APPENDED;
                enterForceRetry(ForceRetryKind.COMMIT, "COMMIT 刷盘失败，已暂停：" + concise(
                        error instanceof Exception ex ? ex
                                : (result != null && result.error() != null ? result.error() : new IOException("force failed"))));
                return;
            }
            recordPersistenceTiming(result, 0);
            if (result.forceExecuted()) perf.addBatchWalForceCall(result.diskNanos());
            batchWalDirty = false;
            advanceDurableFromRange(pendingForceRange);
            forceRetryKind = ForceRetryKind.NONE;
            commitWalPhase = CommitWalPhase.DURABLE;
            clearPersistenceBlock();
            if (pendingBatch != null) {
                pendingBatch.addProperty("commit_durable", true);
                pendingBatch.remove("commit_appended");
                try { writeState(pendingBatch); }
                catch (IOException e) {
                    blockPersistence(PersistenceBlockReason.OTHER, "COMMIT 元数据标记失败，已暂停：" + concise(e));
                    batchPersistPhase = BatchPersistPhase.IDLE;
                    return;
                }
            }
            batchPersistPhase = BatchPersistPhase.METADATA_PENDING;
            finishBatchMetadataAndAck();
        }, command -> dispatchPersistenceCallback(target, handle, command));
    }

    /** Metadata best-effort then ACK_READY — never publish ack earlier (D10/F06). H02 splits critical clear vs maintenance. */
    private void finishBatchMetadataAndAck() {
        if (batch == null || results == null) {
            batchPersistPhase = BatchPersistPhase.IDLE;
            return;
        }
        batchPersistPhase = BatchPersistPhase.METADATA_PENDING;
        if (!batchCommitMetaDurable) {
            try {
                clearCommittedBatch();
            } catch (IOException clearFail) {
                // Critical lean-pending clear failed — do not pretend ACK cleared durable pending.
                blockPersistence(PersistenceBlockReason.METADATA_CLEAR, "批次已提交，但清除 pending 元数据失败，已暂停：" + concise(clearFail));
                batchPersistPhase = BatchPersistPhase.IDLE;
                return;
            }
            // J04: clear only the METADATA_CLEAR block we just resolved (not STRUCTURAL/CHECKPOINT).
            if (persistenceBlockReason == PersistenceBlockReason.METADATA_CLEAR)
                clearPersistenceBlock();
            try {
                completedBatchesSinceCheckpoint++;
                if (ownedCheckpointDue()) {
                    String batchId = batch.get("batch_id").getAsString();
                    String sessionId = session;
                    PersistenceContext ctx = currentPersistenceContext();
                    pendingAckAfterCheckpoint = new PendingAckContinuation(ctx, sessionId, batchId, () -> {
                        batchCommitMetaDurable = true;
                        publishBatchAck();
                    });
                    writeOwnedCheckpoint();
                    return;
                }
                batchCommitMetaDurable = true;
            } catch (IOException maintenanceFail) {
                // Periodic checkpoint/compact failure — ACK committed batch; retry maintenance independently.
                checkpointMaintenancePending = true;
                checkpointMaintenanceError = concise(maintenanceFail);
                checkpointRetryFailures++;
                nextCheckpointRetryAt = System.currentTimeMillis() + checkpointRetryBackoffMs();
                blockPersistence(PersistenceBlockReason.CHECKPOINT,
                        "批次已提交，检查点维护失败，已暂停：" + checkpointMaintenanceError);
                batchPersistPhase = BatchPersistPhase.IDLE;
                batchCommitMetaDurable = true;
                publishBatchAck();
                return;
            }
        }
        publishBatchAck();
    }

    private void publishBatchAck() {
        if (batch == null || results == null) {
            batchPersistPhase = BatchPersistPhase.IDLE;
            return;
        }
        batchPersistPhase = BatchPersistPhase.ACK_READY;
        ack = new JsonObject();
        ack.addProperty("session_id", session);
        ack.addProperty("batch_id", batch.get("batch_id").getAsString());
        ack.add("results", results);
        if (checkpointMaintenanceError != null)
            status = "批次已执行 · 等待确认（维护待重试：" + checkpointMaintenanceError + "）";
        else
            status = "批次已执行 · 等待确认";
        nextPoll = 0;
        // D3-R17: local Durable COMMIT / Metadata facts must survive network ACK isolation.
        // Reset only when the batch identity is retired (acceptBatch/prepareBatch/stop/abandon).
        if (commitWalPhase == CommitWalPhase.APPENDED || commitWalPhase == CommitWalPhase.NOT_WRITTEN)
            commitWalPhase = CommitWalPhase.DURABLE;
        batchCommitMetaDurable = true;
        batchBeginDurable = true;
        if (pendingBatch != null) {
            pendingBatch.addProperty("commit_durable", true);
            pendingBatch.remove("commit_appended");
            try { writeState(pendingBatch); }
            catch (IOException ignored) { /* lean mark best-effort; WAL already durable */ }
        }
        batchPersistPhase = BatchPersistPhase.IDLE;
        perf.markAckReady();
    }

    private static JsonArray emptyResults(int size) {
        JsonArray values = new JsonArray();
        for (int i = 0; i < size; i++) values.add("");
        return values;
    }

    private boolean isBlankResult(int index) {
        return index >= results.size() || results.get(index).isJsonNull()
                || (results.get(index).isJsonPrimitive() && results.get(index).getAsString().isEmpty());
    }

    private void setResult(int index, String value) {
        while (results.size() <= index) results.add("");
        results.set(index, new JsonPrimitive(value));
    }

    private void validateAckResults(int opCount, JsonArray states) {
        if (results == null || results.size() != opCount)
            throw new IllegalStateException("ACK results size mismatch");
        for (int i = 0; i < opCount; i++) {
            if (isBlankResult(i)) throw new IllegalStateException("ACK missing result at " + i);
            String stateName = states.get(i).getAsString();
            if (!(OP_COMMITTED.equals(stateName) || OP_APPLIED.equals(stateName) || OP_SKIPPED.equals(stateName)))
                throw new IllegalStateException("ACK non-terminal state at " + i);
        }
    }

    private JsonObject prepareRow(int index, String beforeBlock, boolean beforeOwned, boolean beforeAir) {
        JsonObject row = new JsonObject();
        row.addProperty("type", "prepare");
        row.addProperty("batch_id", batch.get("batch_id").getAsString());
        row.addProperty("session_id", batch.get("session_id").getAsString());
        row.addProperty("revision", batch.get("revision").getAsInt());
        row.addProperty("index", index);
        row.addProperty("state", OP_PREPARED);
        row.addProperty("before_block", beforeBlock);
        row.addProperty("before_owned", beforeOwned);
        row.addProperty("before_air", beforeAir);
        return row;
    }

    private JsonObject resultRow(int index, String state, String result) {
        return resultRow(index, state, result, null, null);
    }

    private JsonObject resultRow(int index, String state, String result, String ownedSet, Boolean ownedRemove) {
        JsonObject row = new JsonObject();
        row.addProperty("type", "result");
        row.addProperty("batch_id", batch.get("batch_id").getAsString());
        row.addProperty("session_id", batch.get("session_id").getAsString());
        row.addProperty("index", index);
        row.addProperty("state", state);
        row.addProperty("result", result);
        if (ownedSet != null) row.addProperty("owned_set", ownedSet);
        if (ownedRemove != null && ownedRemove) row.addProperty("owned_remove", true);
        JsonObject op = batch.getAsJsonArray("operations").get(index).getAsJsonObject();
        row.add("pos", op.getAsJsonArray("pos").deepCopy());
        return row;
    }

    private Path batchWalFile() {
        return stateFile.resolveSibling("su2mc-batch.jsonl");
    }

    /** True when Batch WAL bytes were appended without an fsync yet. */
    private boolean batchWalDirty;

    private void appendBatchWalGroup(List<JsonObject> rows) throws IOException {
        appendBatchWalGroup(rows, true, true);
    }

    private void appendBatchWalGroup(List<JsonObject> rows, boolean resultWal) throws IOException {
        // Hot-path prepare/result groups defer fsync so one applyTick can coalesce forces.
        appendBatchWalGroup(rows, resultWal, false);
    }

    private void appendBatchWalGroup(List<JsonObject> rows, boolean resultWal, boolean forceNow) throws IOException {
        if (rows == null || rows.isEmpty()) return;
        if (walRecoveryBlocked)
            throw new IOException("所有权日志恢复失败，禁止写入批次 WAL");
        long started = System.nanoTime();
        Path journal = batchWalFile();
        StringBuilder text = new StringBuilder();
        for (JsonObject row : rows) {
            if (!row.has("lsn")) {
                row.addProperty("lsn", nextWalLsn++);
            } else {
                nextWalLsn = Math.max(nextWalLsn, row.get("lsn").getAsLong() + 1);
            }
            text.append(row).append('\n');
        }
        byte[] bytes = text.toString().getBytes(StandardCharsets.UTF_8);
        requireDiskExclusive();
        java.util.concurrent.atomic.AtomicBoolean blocked = new java.util.concurrent.atomic.AtomicBoolean(false);
        try {
            // D04: shared truncate-on-failure append primitive.
            WalDisk.appendBytes(journal, bytes, "batch-wal-append", blocked);
            if (forceNow) {
                long forceStarted = System.nanoTime();
                // F07: no Worker.join on hot path — sync force for legacy appendBatchWalGroup callers.
                WalDisk.force(journal, "batch-wal-append-force");
                batchWalDirty = false;
                if (nextWalLsn > 1) durableAppliedLsn = Math.max(durableAppliedLsn, nextWalLsn - 1);
                perf.addBatchWalForceCall(System.nanoTime() - forceStarted);
            } else {
                batchWalDirty = true;
            }
        } catch (IOException e) {
            if (blocked.get()) {
                SU2MC.LOGGER.error("Failed to truncate partial Batch WAL append");
                try { quarantineBatchWal("partial WAL append"); }
                catch (IOException ignored) { /* already failing */ }
            }
            throw e;
        }
        walBytesSinceCheckpoint += bytes.length;
        walAppendEpoch++;
        perf.addBatchWalBytes(bytes.length);
        if (resultWal) {
            perf.addResultWalCall();
            perf.recordNanos(McPerfStats.RESULT_WAL, System.nanoTime() - started);
        } else {
            perf.addPrepareWalCall();
            perf.recordNanos(McPerfStats.PREPARE_WAL, System.nanoTime() - started);
        }
    }

    private PersistenceContext currentPersistenceContext() {
        return new PersistenceContext(worldId, session, generation, stateFile);
    }

    private boolean forceInFlight() {
        return activePersistence != null;
    }

    /** D01: drop active handle immediately on generation/world change. */
    private void invalidateActivePersistence() {
        activePersistence = null;
        activePersistenceFuture = null;
        pendingPersistenceHops.clear();
    }

    /** D03/E03/E04: refuse sync disk while Worker still owns the save path or archive gate is held. */
    private void requireDiskExclusive() throws IOException {
        if (archiveWriteBlocked)
            throw new IOException("archive write blocked until previous PersistenceWorker exits");
        if (stateFile != null && ArchiveDiskGate.blockedByOther(stateFile, persistenceWorker))
            throw new IOException("archive disk gate held by previous worker");
        if (activePersistence != null)
            throw new IOException("persistence task in flight");
        if (persistenceWorker != null && !persistenceWorker.isShutdown() && !persistenceWorker.isIdle())
            throw new IOException("persistence worker busy");
        if (persistenceWorker != null && persistenceWorker.appendBlocked())
            throw new IOException("WAL append blocked after truncate failure");
    }

    /**
     * G02: non-blocking idle check before recovery load — no {@link #drainPersistenceForTest}.
     * If prior disk work is still running, set {@link #archiveWriteBlocked} and let the caller
     * skip WAL/owned load (G05) until a later prepare/reconnect.
     */
    private void awaitDiskIdleForRecovery(long timeoutMs) {
        flushPendingPersistenceCallback();
        boolean idle = (activePersistence == null || activePersistenceFuture == null || activePersistenceFuture.isDone())
                && (persistenceWorker == null || persistenceWorker.isShutdown() || persistenceWorker.isIdle());
        if (idle) return;
        // Fail closed — do not block the server thread waiting or pumping the execute queue.
        archiveWriteBlocked = true;
        blockPersistence(PersistenceBlockReason.OTHER, "上一存档磁盘任务未结束，已暂停写入");
    }

    /** Production-safe callback flush (no Future.get / sleep / test drain). */
    private void pumpPersistenceCallbacks() {
        flushPendingPersistenceCallback();
        if (server != null) drainServerExecuteQueue(server);
    }

    /** Synchronous force when dirty — used on routine PREPARE boundaries. */
    private void doForceBatchWal() throws IOException {
        if (!batchWalDirty) return;
        forceBatchWalIfNeeded(false);
    }

    /**
     * F04: force the batch WAL when dirty <em>or</em> when {@code requireAppended} and
     * COMMIT is {@link CommitWalPhase#APPENDED}. Never no-op a required APPENDED force.
     */
    private void forceBatchWalIfNeeded(boolean requireAppended) throws IOException {
        boolean mustForce = batchWalDirty
                || (requireAppended && commitWalPhase == CommitWalPhase.APPENDED);
        if (!mustForce) return;
        requireDiskExclusive();
        Path journal = batchWalFile();
        if (!Files.isRegularFile(journal)) {
            if (requireAppended && commitWalPhase == CommitWalPhase.APPENDED)
                throw new IOException("COMMIT APPENDED but batch WAL missing");
            batchWalDirty = false;
            return;
        }
        long started = System.nanoTime();
        WalDisk.force(journal, "batch-wal-force");
        batchWalDirty = false;
        perf.addBatchWalForceCall(System.nanoTime() - started);
    }

    /**
     * Sync force for apply/undo durability boundaries. Async worker bridge is
     * {@link #scheduleForceBatchWalAsync()} from the normal server {@link #tick}.
     */
    private void forceBatchWal() throws IOException {
        doForceBatchWal();
    }

    private void recordPersistenceTiming(PersistenceResult result, long callbackNanos) {
        if (result == null) return;
        long t3 = System.nanoTime();
        long callback = callbackNanos > 0 ? callbackNanos : (result.t2Nanos() > 0 ? t3 - result.t2Nanos() : 0);
        long e2e = result.t0Nanos() > 0 ? t3 - result.t0Nanos() : result.durationNanos();
        perf.addPersistenceTiming(result.queueWaitNanos(), result.diskNanos(), callback, e2e);
    }

    /**
     * Non-hot-path FORCE via {@link PersistenceWorker}. Does not {@code Future.get()};
     * {@link #forceInFlight()} skips apply until the server-thread callback runs (D01).
     */
    private void scheduleForceBatchWalAsync() {
        // U39: one authoritative disk task per archive — Undo WAL/force owns the gate first.
        if (!batchWalDirty || forceInFlight() || undoDiskBusy()) return;
        Path journal = batchWalFile();
        if (!Files.isRegularFile(journal)) {
            batchWalDirty = false;
            return;
        }
        PersistenceContext ctx = currentPersistenceContext();
        if (ctx.stateFile() == null || persistenceWorker == null || persistenceWorker.isShutdown()) {
            try { doForceBatchWal(); } catch (IOException e) {
                blockPersistence(PersistenceBlockReason.WAL_FORCE, "刷盘失败：" + concise(e));
            }
            return;
        }
        long taskId = nextPersistenceTaskId++;
        ActivePersistenceTask handle = new ActivePersistenceTask(taskId, ctx, walAppendEpoch);
        PersistenceTask task = PersistenceTask.force(ctx, journal, "batch-wal-force");
        CompletableFuture<PersistenceResult> submitted = persistenceWorker.submit(task);
        if (submitted.isCompletedExceptionally()) {
            try {
                submitted.join();
            } catch (CompletionException e) {
                // J-07: Worker still owns the path when the queue is full — sync
                // doForceBatchWal would hit requireDiskExclusive and fail. Back off only.
                persistBackpressured = true;
                busy = true;
                status = "持久化队列已满，已暂停接收";
                return;
            }
        }
        activePersistence = handle;
        activePersistenceFuture = submitted;
        persistBackpressured = false;
        MinecraftServer target = server;
        submitted.whenCompleteAsync((result, error) -> {
            // D01: always clear matching handle, even on generation mismatch.
            if (activePersistence != null && activePersistence.matches(handle))
                activePersistence = null;
            if (activePersistenceFuture == submitted) activePersistenceFuture = null;
            if (target == null || target != server || !handle.context().matches(currentPersistenceContext())) {
                return;
            }
            if (error != null) {
                blockPersistence(PersistenceBlockReason.WAL_FORCE, "异步刷盘失败：" + concise(error instanceof Exception ex ? ex : new IOException(error)));
                return;
            }
            if (result == null) return;
            recordPersistenceTiming(result, 0);
            if (result.success()) {
                if (handle.walEpoch() == walAppendEpoch) batchWalDirty = false;
                if (result.forceExecuted()) perf.addBatchWalForceCall(result.diskNanos());
                if (persistBackpressured) {
                    persistBackpressured = false;
                    busy = false;
                }
            } else {
                blockPersistence(PersistenceBlockReason.WAL_FORCE, "异步刷盘失败：" + concise(result.error() != null ? result.error() : new IOException("force failed")));
            }
        }, command -> dispatchPersistenceCallback(target, handle, command));
    }

    private void clearBatchWal() throws IOException {
        Files.deleteIfExists(batchWalFile());
    }

    private void blockWalRecovery(String message) {
        walRecoveryBlocked = true;
        // U42: freeze Undo pending disk state so retries cannot bypass the structural gate.
        pendingUndoWalBytes = null;
        pendingOpenPrepareKeys = null;
        pendingOpenResultKeys = null;
        undoForceOnlyPending = false;
        undoForceSuccessPhase = UndoExecPhase.IDLE;
        blockPersistence(PersistenceBlockReason.STRUCTURAL, message);
        walRecoveryError = message;
        status = message;
        SU2MC.LOGGER.error("SU2MC WAL recovery blocked: {}", message);
        if (stateFile != null) {
            try { writeState(pendingBatch); }
            catch (IOException e) {
                SU2MC.LOGGER.error("Failed to persist wal_recovery_blocked", e);
            }
        }
    }

    /** U44: undo_ids whose committed WAL span must survive compact until Core ACK. */
    private List<String> currentProtectUndoIds() {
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
    private boolean flushPendingUndoOwnedWal() {
        if (pendingUndoOwnedWal.isEmpty()) {
            undoOwnedWalBlocked = false;
            return true;
        }
        try {
            appendBatchWalGroup(new ArrayList<>(pendingUndoOwnedWal), true, true);
            pendingUndoOwnedWal.clear();
            undoOwnedWalBlocked = false;
            return true;
        } catch (IOException e) {
            undoOwnedWalBlocked = true;
            blockPersistence(PersistenceBlockReason.UNDO_LOG, "撤销所有权尚未落盘：" + concise(e));
            return false;
        }
    }

    /**
     * True when COMMIT is reliably durable — ACK-wait only (C01).
     * APPENDED must not clear pending; force first or recover as unfinished.
     */
    private boolean isAckWaitingBatch(JsonObject pending) {
        if (pending == null) return false;
        if (commitWalPhase == CommitWalPhase.APPENDED) return false;
        if (commitWalPhase == CommitWalPhase.DURABLE) return true;
        if (pending.has("commit_durable") && pending.get("commit_durable").getAsBoolean()) return true;
        if (pending.has("commit_appended") && pending.get("commit_appended").getAsBoolean()) return false;
        try {
            Path journal = batchWalFile();
            if (!Files.isRegularFile(journal)) return false;
            BatchRecovery.WalGrouping grouping = BatchRecovery.groupWalTransactions(
                    BatchRecovery.parseWalLines(
                            Files.readAllLines(journal, StandardCharsets.UTF_8), ownedCheckpointLsn));
            if (!grouping.ok()) return false;
            // WAL batch_commit alone is not enough unless phase is already DURABLE (force done).
            return commitWalPhase == CommitWalPhase.DURABLE
                    && "batch_commit".equals(BatchRecovery.terminalTypeForPending(grouping, pending));
        } catch (Exception e) {
            return false;
        }
    }

    /** Close an open recovered batch without claiming a full successful commit (T03). Idempotent. */
    private void sealRecoveredBatch(JsonObject pending) throws IOException {
        if (pending == null || !pending.has("batch_id") || !pending.has("session_id")) return;
        Path journal = batchWalFile();
        if (Files.isRegularFile(journal)) {
            List<JsonObject> rows = BatchRecovery.parseWalLines(
                    Files.readAllLines(journal, StandardCharsets.UTF_8), ownedCheckpointLsn);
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
        appendBatchWalGroup(List.of(row), false, true);
    }

    /**
     * Validate multi-batch WAL, then commit owned deltas and merge only the pending group's evidence.
     * Never mutates owned before grouping/identity checks succeed.
     */
    private void replayBatchWal(JsonObject pending) throws IOException {
        Path journal = batchWalFile();
        if (!Files.isRegularFile(journal)) return;
        walBytesSinceCheckpoint = Files.size(journal);
        List<String> lines = Files.readAllLines(journal, StandardCharsets.UTF_8);
        List<JsonObject> rows;
        try {
            rows = BatchRecovery.parseWalLines(lines, ownedCheckpointLsn);
        } catch (IllegalArgumentException e) {
            // Mid-file corrupt: keep original WAL, fail closed.
            blockWalRecovery("批次 WAL 损坏，原文件已保留：" + concise(e));
            throw new IOException(status, e);
        }
        if (rows.isEmpty()) return;
        nextWalLsn = Math.max(nextWalLsn, BatchRecovery.maxLsn(rows) + 1);

        BatchRecovery.WalGrouping grouping = BatchRecovery.groupWalTransactions(rows);
        if (!grouping.ok()) {
            quarantineBatchWal(grouping.error);
            blockWalRecovery("批次日志结构异常，已隔离：" + grouping.error);
            return;
        }

        for (BatchRecovery.WalGroup group : grouping.committed) {
            String validation = BatchRecovery.validateWalGroup(group);
            if (validation != null) {
                quarantineBatchWal(validation);
                blockWalRecovery("批次日志内容校验失败，已隔离：" + validation);
                return;
            }
        }
        if (grouping.open != null && pending != null) {
            String pendingId = pending.has("batch_id") ? pending.get("batch_id").getAsString() : null;
            String pendingSession = pending.has("session_id") ? pending.get("session_id").getAsString() : null;
            if (pendingId == null || !pendingId.equals(grouping.open.batchId)
                    || pendingSession == null || !pendingSession.equals(grouping.open.sessionId)) {
                quarantineBatchWal("open WAL batch does not match pending");
                blockWalRecovery("批次日志与快照不一致，已隔离保留日志");
                return;
            }
        }

        // T01: ownership events follow original WAL order (batch result interleaved with undo deltas).
        Map<BlockPos, String> deltaSets = new LinkedHashMap<>();
        List<BlockPos> deltaRemoves = new ArrayList<>();
        BatchRecovery.collectOwnedDeltasInWalOrder(rows, ownedCheckpointLsn, ALLOWED::contains, deltaSets, deltaRemoves);

        if (pending != null) {
            List<JsonObject> pendingRows = BatchRecovery.rowsForPending(grouping, pending);
            if (pendingRows.isEmpty() && grouping.open == null && !rows.isEmpty()
                    && grouping.ownershipDeltas.isEmpty()) {
                // No rows for this pending identity among multi-batch history — quarantine.
                quarantineBatchWal("pending batch absent from WAL groups");
                blockWalRecovery("批次日志与快照不一致，已隔离保留日志");
                return;
            }
            if (!pendingRows.isEmpty()) {
                BatchRecovery.WalMerge merge = BatchRecovery.mergeWalIntoPending(pending, pendingRows);
                if (merge.identityMismatch) {
                    quarantineBatchWal(merge.message);
                    blockWalRecovery("批次日志与快照不一致，已隔离保留日志");
                    return;
                }
            }
        }

        // Validate-then-commit: apply ownership deltas only after structure + identity checks.
        for (BlockPos p : deltaRemoves) owned.remove(p);
        owned.putAll(deltaSets);
    }

    /** Apply ownership SET/REMOVE evidence from result WAL rows (post-checkpoint deltas). */
    private void applyOwnedDeltasFromWal(List<JsonObject> rows) {
        Map<BlockPos, String> sets = new LinkedHashMap<>();
        List<BlockPos> removes = new ArrayList<>();
        BatchRecovery.collectOwnedDeltas(rows, ownedCheckpointLsn, ALLOWED::contains, sets, removes);
        for (BlockPos p : removes) owned.remove(p);
        owned.putAll(sets);
    }

    private void quarantineBatchWal(String reason) throws IOException {
        Path journal = batchWalFile();
        if (!Files.isRegularFile(journal)) return;
        Path isolated = journal.resolveSibling("su2mc-batch.quarantine." + System.currentTimeMillis() + ".jsonl");
        try {
            Files.move(journal, isolated, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(journal, isolated, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        walQuarantinePath = isolated.toString();
        SU2MC.LOGGER.warn("Quarantined batch WAL ({}): {} -> {}", reason, journal, isolated);
        status = "批次日志与快照不一致，已隔离保留日志";
    }

    private void validateBatch(JsonObject value) throws IOException {
        if (!session.equals(value.get("session_id").getAsString())) throw new IOException("过期会话");
        JsonArray operations = value.getAsJsonArray("operations");
        if (operations.isEmpty() || operations.size() > 512) throw new IOException("批次过大");
        Set<BlockPos> seen = new HashSet<>();
        for (JsonElement element : operations) {
            JsonObject op = element.getAsJsonObject(); BlockPos p = pos(op.getAsJsonArray("pos"));
            if (!seen.add(p))
                throw new IOException("批次包含重复坐标");
            String action = op.get("op").getAsString();
            if (action.equals("set")) {
                if (!op.has("block") || !ALLOWED.contains(op.get("block").getAsString())) throw new IOException("方块不在许可列表");
            } else if (!action.equals("release")) {
                throw new IOException("未知操作");
            }
        }
    }

    private boolean canModifyOwnedBlock(BlockPos p, String expectedId) {
        return expectedId != null
                && expectedId.equals(owned.get(p))
                && level.getBlockEntity(p) == null
                && level.getBlockState(p).equals(state(expectedId));
    }

    private boolean applyPrepared(JsonObject op, boolean wasAir, boolean wasOwned) {
        BlockPos p = pos(op.getAsJsonArray("pos"));
        boolean release = op.get("op").getAsString().equals("release");
        long readStarted = System.nanoTime();
        String ownedBlock = owned.get(p);
        boolean currentlyAir = level.getBlockState(p).isAir();
        if (release) {
            if (!canModifyOwnedBlock(p, ownedBlock)) {
                perf.recordNanos(McPerfStats.WORLD_READ, System.nanoTime() - readStarted);
                return false;
            }
        } else {
            // Re-check live world — stale prepare-time wasAir must not authorize overwrites.
            if (!(currentlyAir || canModifyOwnedBlock(p, ownedBlock))) {
                perf.recordNanos(McPerfStats.WORLD_READ, System.nanoTime() - readStarted);
                return false;
            }
            // Prepare evidence that no longer matches the world is a conflict, not a rewrite.
            if (wasAir != currentlyAir) {
                perf.recordNanos(McPerfStats.WORLD_READ, System.nanoTime() - readStarted);
                return false;
            }
            if (wasOwned != owned.containsKey(p)) {
                perf.recordNanos(McPerfStats.WORLD_READ, System.nanoTime() - readStarted);
                return false;
            }
        }
        boolean created = !release && currentlyAir;
        BlockState target = release ? Blocks.AIR.getDefaultState() : state(op.get("block").getAsString());
        if (!release && !target.canPlaceAt(level, p)) {
            perf.recordNanos(McPerfStats.WORLD_READ, System.nanoTime() - readStarted);
            return false;
        }
        BlockState before = level.getBlockState(p);
        boolean needsSet = !before.equals(target);
        perf.recordNanos(McPerfStats.WORLD_READ, System.nanoTime() - readStarted);
        if (needsSet) {
            long setStarted = System.nanoTime();
            if (!level.setBlockState(p, target, 3)) return false;
            ChunkPos setChunk = ChunkImportScheduler.chunkOf(p);
            perf.recordBlockSet(System.nanoTime() - setStarted, setChunk.x, setChunk.z);
            // L18: count only real world mutations (not same-material / ownership-only).
            perf.addWorldMutation(1);
        }
        if (!level.getBlockState(p).equals(target)) return false;
        if (release) {
            owned.remove(p);
            removeUndo(p);
            perf.addOwnershipChange(1);
        } else {
            String block = op.get("block").getAsString();
            String prev = owned.put(p, block);
            if (prev == null || !prev.equals(block)) perf.addOwnershipChange(1);
            if (created) recordUndo(p, block, batch);
            else updateUndoExpected(p, block);
        }
        return true;
    }

    private boolean recover(JsonObject pending) {
        recoveryProgressed = false;
        if (pending == null || !pending.has("operations")) return true;
        JsonArray ops = pending.getAsJsonArray("operations");
        if (ops == null) return true;
        JsonArray done = ensureRecoveryDone(pending, ops.size());
        boolean complete = true;
        // Keep current focus while it still has unloaded ops; otherwise advance to the first unloaded chunk.
        ChunkPos firstUnloaded = null;
        ChunkPos focusStillUnloaded = null;
        if (pending.has("op_states")) {
            JsonArray states = pending.getAsJsonArray("op_states");
            JsonArray beforeAir = pending.getAsJsonArray("before_air");
        for (int i = 0; i < ops.size(); i++) {
                if (done.get(i).getAsBoolean()) continue;
                JsonObject op = ops.get(i).getAsJsonObject();
                BlockPos p = pos(op.getAsJsonArray("pos"));
                ChunkPos chunk = new ChunkPos(ChunkSectionPos.getSectionCoord(p.getX()), ChunkSectionPos.getSectionCoord(p.getZ()));
                String opState = states.get(i).getAsString();
                boolean loaded = hasLoadedChunk(p);
                if (op.get("op").getAsString().equals("release")) {
                    if (!(OP_APPLIED.equals(opState) || OP_COMMITTED.equals(opState))) {
                        markRecoveryDone(done, i);
                        continue;
                    }
                    if (!loaded) {
                        if (firstUnloaded == null) firstUnloaded = chunk;
                        if (recoveryFocusChunk != null && recoveryFocusChunk.equals(chunk)) focusStillUnloaded = chunk;
                        complete = false;
                        continue;
                    }
                    if (level.getBlockState(p).isAir()) {
                        if (owned.remove(p) != null) recoveryProgressed = true;
                        removeUndo(p);
                    } else {
                        reconcileStaleOwned(p); // release applied but world non-air
                    }
                    markRecoveryDone(done, i);
                    continue;
                }
                boolean airBefore = beforeAir != null && i < beforeAir.size() && !beforeAir.get(i).isJsonNull() && beforeAir.get(i).getAsBoolean();
                boolean matches = loaded && level.getBlockState(p).equals(state(op.get("block").getAsString()));
                BatchRecovery.ClaimResult claim = BatchRecovery.classifySet(opState, loaded, airBefore, matches);
                if (claim == BatchRecovery.ClaimResult.UNLOADED) {
                    if (firstUnloaded == null) firstUnloaded = chunk;
                    if (recoveryFocusChunk != null && recoveryFocusChunk.equals(chunk)) focusStillUnloaded = chunk;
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
                boolean created = !owned.containsKey(p);
                if (!block.equals(owned.get(p))) recoveryProgressed = true;
                owned.put(p, block);
                if (created && airBefore && pending.has("undo_tracking")) {
                    String stamp = pending.get("session_id").getAsString() + ":" + pending.get("revision").getAsInt();
                    if (!stamp.equals(undoStamp) || !block.equals(undoBlocks.get(p))) recordUndo(p, block, pending);
                }
                markRecoveryDone(done, i);
            }
            ChunkPos focusNeeded = focusStillUnloaded != null ? focusStillUnloaded : firstUnloaded;
            holdRecoveryFocus(focusNeeded);
            return complete && focusNeeded == null;
        }
        // Legacy eligible[] batches: claim only; never enter applyTick.
        if (!pending.has("eligible")) return true;
        JsonArray checks = pending.getAsJsonArray("eligible");
        for (int i = 0; i < ops.size(); i++) {
            if (done.get(i).getAsBoolean()) continue;
            boolean wasEligible = checks.get(i).getAsBoolean();
            JsonObject op = ops.get(i).getAsJsonObject();
            BlockPos p = pos(op.getAsJsonArray("pos"));
            ChunkPos chunk = new ChunkPos(ChunkSectionPos.getSectionCoord(p.getX()), ChunkSectionPos.getSectionCoord(p.getZ()));
            if (!hasLoadedChunk(p)) {
                if (firstUnloaded == null) firstUnloaded = chunk;
                if (recoveryFocusChunk != null && recoveryFocusChunk.equals(chunk)) focusStillUnloaded = chunk;
                complete = false;
                continue;
            }
            BlockState current = level.getBlockState(p);
            if (op.get("op").getAsString().equals("release")) {
                if (!wasEligible) { markRecoveryDone(done, i); continue; }
                if (current.isAir()) {
                    if (owned.remove(p) != null) recoveryProgressed = true;
                    removeUndo(p);
                } else reconcileStaleOwned(p);
                markRecoveryDone(done, i);
            } else if (BatchRecovery.mayClaimLegacyEligible(wasEligible, current.equals(state(op.get("block").getAsString())))) {
                String block = op.get("block").getAsString();
                boolean created = !owned.containsKey(p);
                if (!block.equals(owned.get(p))) recoveryProgressed = true;
                owned.put(p, block);
                if (created && pending.has("undo_tracking")) {
                    String stamp = pending.get("session_id").getAsString() + ":" + pending.get("revision").getAsInt();
                    if (!stamp.equals(undoStamp) || !block.equals(undoBlocks.get(p))) recordUndo(p, block, pending);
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

    private JsonArray ensureRecoveryDone(JsonObject pending, int opCount) {
        if (!pending.has("recovery_done")) {
            JsonArray done = new JsonArray();
            for (int i = 0; i < opCount; i++) done.add(false);
            pending.add("recovery_done", done);
            recoveryProgressed = true;
            return done;
        }
        JsonArray done = pending.getAsJsonArray("recovery_done");
        while (done.size() < opCount) done.add(false);
        return done;
    }

    private void markRecoveryDone(JsonArray done, int index) {
        if (!done.get(index).getAsBoolean()) {
            done.set(index, new JsonPrimitive(true));
            recoveryProgressed = true;
        }
    }

    private void holdRecoveryFocus(ChunkPos focusNeeded) {
        if (focusNeeded == null) {
            if (recoveryFocusChunk != null) {
                releaseImportChunk();
                recoveryFocusChunk = null;
            }
            return;
        }
        recoveryFocusChunk = focusNeeded;
        BlockPos sample = new BlockPos(focusNeeded.getStartX(), 0, focusNeeded.getStartZ());
        ensureImportChunk(sample);
    }

    /** Drop owned/undo when the live world no longer matches the managed expectation. */
    private void reconcileStaleOwned(BlockPos p) {
        String expected = owned.get(p);
        if (expected == null) return;
        if (level.getBlockState(p).equals(state(expected))) return; // save rollback — keep
        owned.remove(p);
        removeUndo(p);
        recoveryProgressed = true;
    }

    private void abandonUnexecutedOps(JsonObject pending) {
        if (pending == null || !pending.has("op_states")) return;
        JsonArray states = pending.getAsJsonArray("op_states");
        for (int i = 0; i < states.size(); i++) {
            String stateName = states.get(i).getAsString();
            if (OP_WAITING.equals(stateName) || OP_PREPARED.equals(stateName))
                states.set(i, new JsonPrimitive(OP_SKIPPED));
        }
    }

    private BlockState state(String id) { return Registries.BLOCK.get(Identifier.of(id)).getDefaultState(); }
    private String dimension() { return level.getRegistryKey().getValue().toString(); }
    private static BlockPos pos(JsonArray a) {
        if (a.size() != 3) throw new IllegalArgumentException("Invalid position");
        int[] v = new int[3];
        for (int i=0; i<3; i++) { double n=a.get(i).getAsDouble(); if (!Double.isFinite(n) || n!=Math.rint(n) || Math.abs(n)>30_000_000) throw new IllegalArgumentException("Invalid coordinate"); v[i]=(int)n; }
        return new BlockPos(v[0],v[1],v[2]);
    }
    private static JsonArray xyz(BlockPos p) { JsonArray a=new JsonArray(); a.add(p.getX()); a.add(p.getY()); a.add(p.getZ()); return a; }
    private void flushUndoLog() throws IOException {
        Path log=stateFile.resolveSibling("su2mc-undo.jsonl");
        if(undoStamp!=null && !resetUndoLog && Files.notExists(log)) {
            SU2MC.LOGGER.warn("Missing undo journal {}; rebuilding from in-memory history",log);
            List<JsonObject> rebuilt=new ArrayList<>();
            JsonObject header=new JsonObject(); header.addProperty("stamp",undoStamp); rebuilt.add(header);
            for(var entry:undoBlocks.entrySet()) {
                JsonObject row=new JsonObject(); row.add("pos",xyz(entry.getKey())); row.addProperty("block",entry.getValue()); rebuilt.add(row);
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
        perf.addUndoLogBytes(text.length());
        undoLogPending.clear(); resetUndoLog=false;
        perf.addUndoForceCall();
        long elapsed = System.nanoTime() - started;
        perf.recordNanos(McPerfStats.UNDO_LOG, elapsed);
        perf.recordNanos(McPerfStats.UNDO_HISTORY, elapsed);
    }

    private Path undoNoticeFile() {
        return stateFile.resolveSibling("su2mc-undo-notice.jsonl");
    }

    private void readJournal(Path journal, Consumer<JsonObject> read) throws IOException {
        readJournal(journal,0,read);
    }

    private void readJournal(Path journal, long offset, Consumer<JsonObject> read) throws IOException {
        try(var channel=FileChannel.open(journal,StandardOpenOption.READ)) {
            channel.position(offset);
            var lines=new BufferedReader(Channels.newReader(channel,StandardCharsets.UTF_8));
            String line; int number=0;
            while((line=lines.readLine())!=null) {
                number++;
                if(line.isBlank()) continue;
                try { read.accept(JsonParser.parseString(line).getAsJsonObject()); }
                catch(RuntimeException e) {
                    // E4: skip corrupt lines; keep reading valid tail. Original file retained.
                    SU2MC.LOGGER.warn(
                            "Invalid SU2MC journal {} at line {}; skipping line, original retained",
                            journal, number, e);
                }
            }
        }
    }

    private void reconcileUndoOwnership(Path journal, long checkpoint) throws IOException {
        if(checkpoint<0 || checkpoint>Files.size(journal)) {
            SU2MC.LOGGER.warn("Undo journal checkpoint no longer matches {}; preserving ownership",journal);
            return;
        }
        readJournal(journal,checkpoint,row->{
            if(row.has("remove") && row.has("owned_removed") && row.get("owned_removed").getAsBoolean())
                owned.remove(pos(row.getAsJsonArray("remove")));
        });
    }

    private void ensureUndoNoticeTransaction() {
        if (undoNotice != null) return;
        // U45: attempt cleanup before allocating a new undo_id (disk write still gated in persist).
        if (undoNoticeFileCleanupPending && undoNoticeCleanupUndoId != null)
            tryRetryUndoNoticeFileCleanup();
        payloadOversized = false;
        payloadSendTerminal = false;
        undoReconcilePending = true;
        undoNotice = new JsonObject();
        undoNotice.addProperty("undo_id", UUID.randomUUID().toString());
        undoNotice.addProperty("epoch", revokeEpoch);
        if (worldId != null) undoNotice.addProperty("world_id", worldId);
        if (level != null) undoNotice.addProperty("dimension", dimension());
        undoNotice.add("positions", new JsonArray());
    }

    private void clearUndoNotice() {
        String cleanupId = undoNotice != null && undoNotice.has("undo_id")
                ? undoNotice.get("undo_id").getAsString() : undoNoticeCleanupUndoId;
        undoNotice = null;
        undoNoticePersistedCount = 0;
        undoNoticeDirty = 0;
        undoEpochResync = false;
        undoReconcilePending = false;
        finishUndoTransaction(UndoExecPhase.IDLE);
        try {
            if (stateFile != null) Files.deleteIfExists(undoNoticeFile());
            undoNoticeFileCleanupPending = false;
            undoNoticeCleanupUndoId = null;
        } catch (IOException ignored) {
            undoNoticeFileCleanupPending = stateFile != null;
            undoNoticeCleanupUndoId = cleanupId;
        }
    }

    private void tryRetryUndoNoticeFileCleanup() {
        if (!undoNoticeFileCleanupPending || stateFile == null) return;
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
    private void quarantineUndoNotice(String reason) {
        Path journal = stateFile == null ? null : undoNoticeFile();
        JsonObject keep = undoNotice;
        undoNotice = null;
        undoNoticePersistedCount = 0;
        undoNoticeDirty = 0;
        undoEpochResync = false;
        // Keep generation blocked until Core confirms a later successful undo.
        undoReconcilePending = true;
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
                SU2MC.LOGGER.warn("Could not quarantine undo notice: {}", concise(e));
            }
        } else if (keep != null && stateFile != null) {
            try {
                Path isolated = stateFile.resolveSibling("su2mc-undo-notice.quarantine." + System.currentTimeMillis() + ".jsonl");
                Files.writeString(isolated, keep.toString() + '\n', StandardCharsets.UTF_8);
            } catch (IOException ignored) { /* memory already cleared from send queue */ }
        }
        undoNoticeFileCleanupPending = false;
        undoNoticeCleanupUndoId = null;
        if (stateFile != null) {
            try { saveWorldMetadata(); }
            catch (IOException e) { SU2MC.LOGGER.warn("Could not persist undo reconcile pending: {}", concise(e)); }
        }
    }

    private void loadUndoNotice(boolean stateHasUndoNotice) throws IOException {
        Path journal = undoNoticeFile();
        JsonObject fromState = undoNotice;
        JsonObject fromJournal = null;
        JsonArray legacyPositions = new JsonArray();
        Set<BlockPos> seen = new HashSet<>();
        if (Files.isRegularFile(journal)) {
            final JsonObject[] latest = {null};
            readJournal(journal, row -> {
                if (row.has("positions") && row.has("epoch")) {
                    latest[0] = row;
                } else if (row.has("pos")) {
                    JsonArray entry = row.getAsJsonArray("pos");
                    if (seen.add(pos(entry))) legacyPositions.add(entry);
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
            if (seen.add(pos(entry))) positions.add(entry);
        }
        if (fromState != null && fromState.has("positions")) {
            for (JsonElement element : fromState.getAsJsonArray("positions")) {
                JsonArray entry = element.getAsJsonArray();
                if (seen.add(pos(entry))) positions.add(entry);
            }
        }
        if (positions.isEmpty()) { clearUndoNotice(); return; }
        undoNotice = new JsonObject();
        if (fromState != null && fromState.has("undo_id"))
            undoNotice.addProperty("undo_id", fromState.get("undo_id").getAsString());
        else undoNotice.addProperty("undo_id", UUID.randomUUID().toString());
        if (fromState != null && fromState.has("epoch"))
            undoNotice.addProperty("epoch", fromState.get("epoch").getAsInt());
        else undoNotice.addProperty("epoch", revokeEpoch);
        if (fromState != null && fromState.has("world_id"))
            undoNotice.addProperty("world_id", fromState.get("world_id").getAsString());
        else if (worldId != null) undoNotice.addProperty("world_id", worldId);
        if (fromState != null && fromState.has("dimension"))
            undoNotice.addProperty("dimension", fromState.get("dimension").getAsString());
        undoNotice.add("positions", positions);
        undoNoticePersistedCount = positions.size();
        undoReconcilePending = true;
    }

    private void finishBindCleanup() {
        try {
            // New session: claim ownership from evidence, never resume WAITING/PREPARED execution,
            // and never ACK an old batch_id under the new session UUID.
            ack = null;
            batch = null;
            results = null;
            cursor = 0;
            if (pendingBatch != null) {
                if (!recoveryWalReplayed) {
                    replayBatchWal(pendingBatch);
                    recoveryWalReplayed = true;
                }
                abandonUnexecutedOps(pendingBatch);
                if (!pendingRecovered) pendingRecovered = recover(pendingBatch);
                if (recoveryProgressed) checkpointBatch(pendingBatch);
                if (!hasModernJournal(pendingBatch) || pendingRecovered) {
                    if (pendingRecovered) sealRecoveredBatch(pendingBatch);
                    clearCommittedBatch();
                    pendingBatch = null;
                    pendingRecovered = false;
                    recoveryFocusChunk = null;
                    recoveryWalReplayed = false;
                    bindCleanupPending = false;
                    maybeOwnedCheckpoint(true);
                    status = paused() ? "已连接 · 生成已暂停" : "已重新连接 · 等待 SketchUp 同步未完成场景";
                    return;
                }
                // Keep pending for tick-driven ownership recovery; never accept new batches yet.
                checkpointBatch(pendingBatch);
                bindCleanupPending = false;
                status = paused() ? "已连接 · 待认领未完成所有权（已暂停）" : "已连接 · 正在认领未完成所有权";
                return;
            }
            clearCommittedBatch();
            pendingBatch = null; bindCleanupPending = false; pendingRecovered = false;
            maybeOwnedCheckpoint(true);
            status = paused() ? "已连接 · 生成已暂停" : "已重新连接 · 等待 SketchUp 同步未完成场景";
        } catch(IOException e) {
            nextBindCleanup=System.currentTimeMillis()+2000;
            status="已连接但重连日志清理失败，将重试："+concise(e);
        }
    }

    private static boolean hasModernJournal(JsonObject pending) {
        return pending != null && pending.has("op_states");
    }

    private void prepareBatch(JsonObject pending) throws IOException {
        if (walRecoveryBlocked)
            throw new IOException("所有权日志恢复失败，禁止接受新批次");
        if (needsOwnershipRecovery())
            throw new IOException("所有权恢复未完成，拒绝覆盖未恢复批次");
        // Fail closed: batch_begin must hit disk before any world apply.
        if (!flushPendingUndoOwnedWal())
            throw new IOException("撤销所有权尚未落盘，拒绝新批次");
        pendingBatch = pending;
        pendingRecovered = false;
        commitWalPhase = CommitWalPhase.NOT_WRITTEN;
        batchCommitMetaDurable = false;
        batchBeginDurable = false;
        // Lean pending metadata sync so recovery/tests see the open batch immediately.
        writeState(pending);
        // F07/G01: BEGIN append+force via Worker — retain bytes on NOT_APPENDED for tick retry.
        SerializedWal begin = serializeWalRows(List.of(batchBeginRow(pending)));
        pendingBeginBytes = begin.bytes();
        pendingBeginRange = begin.range();
        pendingForceRange = begin.range();
        submitDurableWalAsync(begin.bytes(), begin.range(), false,
                BatchPersistPhase.BEGIN_PENDING, BatchPersistPhase.IDLE,
                () -> {
                    batchBeginDurable = true;
                    pendingBeginBytes = null;
                    pendingBeginRange = WalGroupRange.empty();
                },
                this::onBeginWalFailure);
    }

    private void checkpointBatch(JsonObject pending) throws IOException {
        pendingBatch = pending;
        writeState(pending);
    }

    private void clearCommittedBatch() throws IOException {
        // Persist lean metadata first so a failed write cannot drop in-memory recovery state.
        // Never rewrite the in-memory ACK batch as durable pending.
        writeState(null);
        pendingBatch = null;
        pendingRecovered = false;
    }

    private void saveWorldMetadata() throws IOException {
        // Lean metadata only — callers that need a full owned snapshot call maybeOwnedCheckpoint explicitly.
        writeState(pendingBatch);
    }

    private JsonObject batchBeginRow(JsonObject pending) {
        JsonObject row = new JsonObject();
        row.addProperty("type", "batch_begin");
        row.addProperty("batch_id", pending.get("batch_id").getAsString());
        row.addProperty("session_id", pending.get("session_id").getAsString());
        row.addProperty("revision", pending.get("revision").getAsInt());
        row.add("operations", pending.getAsJsonArray("operations").deepCopy());
        return row;
    }

    private JsonObject batchCommitRow(JsonObject pending) {
        JsonObject row = new JsonObject();
        row.addProperty("type", "batch_commit");
        row.addProperty("batch_id", pending.get("batch_id").getAsString());
        row.addProperty("session_id", pending.get("session_id").getAsString());
        row.addProperty("revision", pending.get("revision").getAsInt());
        return row;
    }

    private boolean ownedCheckpointDue() {
        return completedBatchesSinceCheckpoint >= OwnedCheckpoint.BATCH_INTERVAL
                || walBytesSinceCheckpoint >= OwnedCheckpoint.WAL_BYTES_THRESHOLD;
    }

    private void maybeOwnedCheckpoint(boolean force) throws IOException {
        if (batchPersistPhase == BatchPersistPhase.FORCE_RETRY_PENDING
                || batchPersistPhase == BatchPersistPhase.CHECKPOINT_PENDING)
            throw new IOException("持久化重试/检查点进行中，禁止新检查点");
        if (!flushPendingUndoOwnedWal())
            throw new IOException("撤销所有权尚未落盘，禁止检查点");
        if (!force && !ownedCheckpointDue())
            return;
        // Recovery / explicit force: block until durable. Hot path uses async writeOwnedCheckpoint.
        if (force) writeOwnedCheckpointBlocking();
        else writeOwnedCheckpoint();
    }

    /** Recovery/test path — fully synchronous owned checkpoint + compact. */
    private void writeOwnedCheckpointBlocking() throws IOException {
        if (stateFile == null) return;
        if (walRecoveryBlocked)
            throw new IOException("所有权日志恢复失败，禁止压缩检查点");
        ownedCheckpoint = new OwnedCheckpoint(stateFile);
        long started = System.nanoTime();
        long coveredLsn = Math.max(ownedCheckpointLsn, durableAppliedLsn);
        if (coveredLsn < 1) coveredLsn = 1;
        Map<BlockPos, String> ownedSnap = Map.copyOf(owned);
        JsonArray entries = ownedJsonFrom(ownedSnap);
        JsonObject root = new JsonObject();
        root.addProperty("lsn", coveredLsn);
        root.add("owned", entries);
        ownedCheckpoint.saveBytes(root.toString().getBytes(StandardCharsets.UTF_8));
        long backupLsn;
        try {
            backupLsn = OwnedCheckpoint.readLsn(ownedCheckpoint.backup);
        } catch (IOException e) {
            ownedCheckpointLsn = coveredLsn;
            completedBatchesSinceCheckpoint = 0;
            writeState(pendingBatch);
            recordOwnedCheckpointPerf(entries, started);
            return;
        }
        ownedCheckpointLsn = coveredLsn;
        completedBatchesSinceCheckpoint = 0;
        if (backupLsn < 0) {
            walBytesSinceCheckpoint = Files.isRegularFile(batchWalFile()) ? Files.size(batchWalFile()) : 0;
        } else {
            compactWalThrough(Math.min(coveredLsn, backupLsn));
        }
        writeState(pendingBatch);
        recordOwnedCheckpointPerf(entries, started);
    }

    private void writeOwnedCheckpoint() throws IOException {
        if (stateFile == null) return;
        if (walRecoveryBlocked)
            throw new IOException("所有权日志恢复失败，禁止压缩检查点");
        // Always derive paths from the current stateFile (tests/rebinds may relocate it).
        ownedCheckpoint = new OwnedCheckpoint(stateFile);
        final long started = System.nanoTime();
        // E05: cover only durable/applied LSN — never last-assigned in-flight LSN.
        long rawCovered = Math.max(ownedCheckpointLsn, durableAppliedLsn);
        final long coveredLsn = rawCovered < 1 ? 1 : rawCovered;
        // G06: snapshot on server; sort/JSON encode on Worker.
        Map<BlockPos, String> ownedSnap = Map.copyOf(owned);
        final int ownedCountSnap = ownedSnap.size();
        // K01: only enter CHECKPOINT_PENDING after encode task is successfully queued.
        try {
        saveOwnedCheckpointEncodeAsync(coveredLsn, ownedSnap,
                () -> {
                    try {
                        finishOwnedCheckpointAfterDisk(coveredLsn, ownedCountSnap, started);
                    } catch (IOException e) {
                            checkpointMaintenancePending = true;
                            checkpointMaintenanceError = concise(e);
                            checkpointRetryFailures++;
                            nextCheckpointRetryAt = System.currentTimeMillis() + checkpointRetryBackoffMs();
                            blockPersistence(PersistenceBlockReason.CHECKPOINT, "检查点后续维护失败：" + concise(e));
                        batchPersistPhase = BatchPersistPhase.IDLE;
                        // G04: durable COMMIT ACK is independent of checkpoint maintenance.
                        runPendingAckAfterCheckpoint();
                    }
                },
                err -> {
                        checkpointMaintenancePending = true;
                        checkpointMaintenanceError = concise(err);
                        checkpointRetryFailures++;
                        nextCheckpointRetryAt = System.currentTimeMillis() + checkpointRetryBackoffMs();
                        blockPersistence(PersistenceBlockReason.CHECKPOINT, "检查点写入失败：" + concise(err));
                    batchPersistPhase = BatchPersistPhase.IDLE;
                    runPendingAckAfterCheckpoint();
                });
            batchPersistPhase = BatchPersistPhase.CHECKPOINT_PENDING;
        } catch (IOException submitFail) {
            batchPersistPhase = BatchPersistPhase.IDLE;
            checkpointMaintenancePending = true;
            checkpointMaintenanceError = concise(submitFail);
            checkpointRetryFailures++;
            nextCheckpointRetryAt = System.currentTimeMillis() + checkpointRetryBackoffMs();
            blockPersistence(PersistenceBlockReason.CHECKPOINT, "检查点任务提交失败：" + concise(submitFail));
            throw submitFail;
        }
    }

    /** After owned checkpoint bytes are durable — compact + lean state (F06/G04). */
    private void finishOwnedCheckpointAfterDisk(long coveredLsn, int ownedCountSnap, long started)
            throws IOException {
        long primaryLsn = coveredLsn;
        long backupLsn;
        try {
            backupLsn = OwnedCheckpoint.readLsn(ownedCheckpoint.backup);
        } catch (IOException e) {
            ownedCheckpointLsn = coveredLsn;
            completedBatchesSinceCheckpoint = 0;
            boolean metaOk = true;
            try { writeState(pendingBatch); }
            catch (IOException metaFail) {
                metaOk = false;
                checkpointMaintenancePending = true;
                checkpointMaintenanceError = concise(metaFail);
                checkpointRetryFailures++;
                nextCheckpointRetryAt = System.currentTimeMillis() + checkpointRetryBackoffMs();
                blockPersistence(PersistenceBlockReason.CHECKPOINT, "检查点元数据写入失败：" + concise(metaFail));
            }
            if (metaOk) noteCheckpointMaintenanceSucceeded();
            recordOwnedCheckpointPerf(ownedCountSnap, started);
            batchPersistPhase = BatchPersistPhase.IDLE;
            runPendingAckAfterCheckpoint();
            return;
        }
        ownedCheckpointLsn = coveredLsn;
        completedBatchesSinceCheckpoint = 0;
        if (backupLsn < 0) {
            walBytesSinceCheckpoint = Files.isRegularFile(batchWalFile()) ? Files.size(batchWalFile()) : 0;
            boolean metaOk = true;
            try { writeState(pendingBatch); }
            catch (IOException metaFail) {
                metaOk = false;
                checkpointMaintenancePending = true;
                checkpointMaintenanceError = concise(metaFail);
                checkpointRetryFailures++;
                nextCheckpointRetryAt = System.currentTimeMillis() + checkpointRetryBackoffMs();
                blockPersistence(PersistenceBlockReason.CHECKPOINT, "检查点元数据写入失败：" + concise(metaFail));
            }
            if (metaOk) noteCheckpointMaintenanceSucceeded();
            recordOwnedCheckpointPerf(ownedCountSnap, started);
            batchPersistPhase = BatchPersistPhase.IDLE;
            runPendingAckAfterCheckpoint();
            return;
        }
        long compactLsn = Math.min(primaryLsn, backupLsn);
        compactWalThroughAsync(compactLsn, () -> {
            boolean metaOk = true;
            try {
                writeState(pendingBatch);
                recordOwnedCheckpointPerf(ownedCountSnap, started);
            } catch (IOException e) {
                metaOk = false;
                checkpointMaintenancePending = true;
                checkpointMaintenanceError = concise(e);
                checkpointRetryFailures++;
                nextCheckpointRetryAt = System.currentTimeMillis() + checkpointRetryBackoffMs();
                blockPersistence(PersistenceBlockReason.CHECKPOINT, "检查点元数据写入失败：" + concise(e));
            }
            if (metaOk) noteCheckpointMaintenanceSucceeded();
            batchPersistPhase = BatchPersistPhase.IDLE;
            // G04 independent-maintenance: ACK even when post-compact metadata fails.
            runPendingAckAfterCheckpoint();
        }, err -> {
            checkpointMaintenancePending = true;
            checkpointMaintenanceError = concise(err);
            checkpointRetryFailures++;
            nextCheckpointRetryAt = System.currentTimeMillis() + checkpointRetryBackoffMs();
            blockPersistence(PersistenceBlockReason.CHECKPOINT, "WAL 压缩失败：" + concise(err));
            batchPersistPhase = BatchPersistPhase.IDLE;
            runPendingAckAfterCheckpoint();
        });
    }

    private void recordOwnedCheckpointPerf(JsonArray entries, long started) {
        recordOwnedCheckpointPerf(entries == null ? 0 : entries.size(), started);
    }

    private void recordOwnedCheckpointPerf(int ownedCountSnap, long started) {
        perf.addFullOwnedSnapshot();
        try { perf.addOwnedCheckpointWriteBytes(ownedCheckpoint.sizeBytes()); }
        catch (IOException e) { perf.addOwnedCheckpointWriteBytes(Math.max(0, ownedCountSnap) * 32L); }
        try { perf.addOwnedCheckpointDiskBytes(ownedCheckpoint.sizeBytes()); }
        catch (IOException ignored) {}
        perf.recordNanos(McPerfStats.OWNED_CHECKPOINT, System.nanoTime() - started);
    }

    private void runPendingAckAfterCheckpoint() {
        PendingAckContinuation next = pendingAckAfterCheckpoint;
        pendingAckAfterCheckpoint = null;
        if (next == null) return;
        // D3-R19: refuse cross-archive / cross-batch continuation.
        if (next.context() == null || !next.context().matches(currentPersistenceContext()))
            return;
        if (batch == null || results == null || session == null)
            return;
        if (!Objects.equals(session, next.sessionId()))
            return;
        if (!batch.has("batch_id") || !Objects.equals(batch.get("batch_id").getAsString(), next.batchId()))
            return;
        if (next.action() != null) next.action().run();
    }

    /** D3-R18/R19: drop archive-scoped deferred disk continuations (facts remain in WAL). */
    private void clearArchiveDeferredContinuations() {
        pendingAckAfterCheckpoint = null;
        pendingGroupForceOnSuccess = null;
        pendingGroupForceSuccessPhase = BatchPersistPhase.IDLE;
        pendingForceRange = WalGroupRange.empty();
        pendingBeginBytes = null;
        pendingBeginRange = WalGroupRange.empty();
        forceRetryKind = ForceRetryKind.NONE;
        batchBeginDurable = true;
    }

    /**
     * G06: drop committed history with {@code lsn <= compactLsn} on the Worker
     * (read/parse/filter/rewrite). Always retain the current pending batch group.
     */
    private void compactWalThroughAsync(
            long compactLsn,
            Runnable onSuccess,
            Consumer<IOException> onFailure
    ) throws IOException {
        Path journal = batchWalFile();
        if (!Files.isRegularFile(journal)) {
            walBytesSinceCheckpoint = 0;
            if (onSuccess != null) onSuccess.run();
            return;
        }
        List<String> protectUndoIds = currentProtectUndoIds();
        if (persistenceWorker == null || persistenceWorker.isShutdown() || stateFile == null) {
            // Sync fallback — parse on this thread when Worker unavailable.
            try {
                var computed = com.su2mc.persistence.WalCompactCompute.compute(
                        journal, compactLsn, ownedCheckpointLsn, protectUndoIds);
                if (computed.deleteJournal()) {
                    clearBatchWal();
                    walBytesSinceCheckpoint = 0;
                    perf.addBatchWalCompactBytes(0);
                } else {
                    rewriteWalFileSync(journal, computed.bytes());
                    walBytesSinceCheckpoint = computed.bytes().length;
                    perf.addBatchWalCompactBytes(computed.bytes().length);
                }
                if (onSuccess != null) onSuccess.run();
            } catch (IOException e) {
                boolean structural = false;
                if (e.getMessage() != null && e.getMessage().startsWith("WAL compact parse")) {
                    blockWalRecovery("WAL 压缩时发现损坏行，已保留原文件：" + concise(e));
                    structural = true;
                } else if (e.getMessage() != null && e.getMessage().startsWith("WAL compact structure")) {
                    blockWalRecovery("WAL 压缩时结构异常，已保留原文件：" + concise(e));
                    structural = true;
                }
                if (!structural && onFailure != null) onFailure.accept(e);
                else if (structural) {
                    batchPersistPhase = BatchPersistPhase.IDLE;
                    runPendingAckAfterCheckpoint();
                } else throw e;
            }
            return;
        }
        PersistenceContext ctx = currentPersistenceContext();
        long taskId = nextPersistenceTaskId++;
        ActivePersistenceTask handle = new ActivePersistenceTask(taskId, ctx, walAppendEpoch);
        activePersistence = handle;
        MinecraftServer target = server;
        PersistenceTask task = PersistenceTask.compactWal(
                ctx, journal, compactLsn, ownedCheckpointLsn, protectUndoIds, "wal-compact");
        CompletableFuture<PersistenceResult> submitted = persistenceWorker.submit(task);
        activePersistenceFuture = submitted;
        submitted.whenCompleteAsync((result, error) -> {
            if (activePersistence != null && activePersistence.matches(handle))
                activePersistence = null;
            if (activePersistenceFuture == submitted) activePersistenceFuture = null;
            if (target == null || target != server || !handle.context().matches(currentPersistenceContext()))
                return;
            if (error != null || result == null || !result.success()) {
                IOException fail = error instanceof IOException io ? io
                        : (result != null && result.error() != null ? result.error()
                        : new IOException("WAL compact worker failed", error));
                String msg = fail.getMessage() == null ? "" : fail.getMessage();
                boolean structural = false;
                if (msg.contains("WAL compact parse") || msg.contains("损坏")) {
                    blockWalRecovery("WAL 压缩时发现损坏行，已保留原文件：" + concise(fail));
                    structural = true;
                } else if (msg.contains("WAL compact structure") || msg.contains("结构")) {
                    blockWalRecovery("WAL 压缩时结构异常，已保留原文件：" + concise(fail));
                    structural = true;
                }
                // K02: do not let temporary CHECKPOINT onFailure overwrite STRUCTURAL.
                if (!structural && onFailure != null) onFailure.accept(fail);
                else if (structural) {
                    batchPersistPhase = BatchPersistPhase.IDLE;
                    runPendingAckAfterCheckpoint();
                }
                return;
            }
            recordPersistenceTiming(result, 0);
            try {
                walBytesSinceCheckpoint = Files.isRegularFile(journal) ? Files.size(journal) : 0;
            } catch (IOException ignored) { walBytesSinceCheckpoint = 0; }
            perf.addBatchWalCompactBytes(walBytesSinceCheckpoint);
            if (onSuccess != null) onSuccess.run();
        }, command -> dispatchPersistenceCallback(target, handle, command));
    }

    /** F06: compact rewrite without {@code join}; sync fallback when Worker unavailable. */
    private void submitCompactRewrite(
            Path journal,
            byte[] bytes,
            Runnable onSuccess,
            Consumer<IOException> onFailure
    ) {
        if (persistenceWorker == null || persistenceWorker.isShutdown() || stateFile == null) {
            try {
                rewriteWalFileSync(journal, bytes);
                walBytesSinceCheckpoint = bytes.length;
                perf.addBatchWalCompactBytes(bytes.length);
                if (onSuccess != null) onSuccess.run();
            } catch (IOException e) {
                if (onFailure != null) onFailure.accept(e);
            }
            return;
        }
        PersistenceContext ctx = currentPersistenceContext();
        PersistenceWorker worker = persistenceWorker;
        long taskId = nextPersistenceTaskId++;
        ActivePersistenceTask handle = new ActivePersistenceTask(taskId, ctx, walAppendEpoch);
        activePersistence = handle;
        MinecraftServer target = server;
        CompletableFuture<PersistenceResult> submitted =
                worker.submit(PersistenceTask.compactRewrite(ctx, journal, bytes, "wal-compact"));
        activePersistenceFuture = submitted;
        submitted.whenCompleteAsync((result, error) -> {
            if (activePersistence != null && activePersistence.matches(handle))
                activePersistence = null;
            if (activePersistenceFuture == submitted) activePersistenceFuture = null;
            if (target == null || target != server || !handle.context().matches(currentPersistenceContext()))
                return;
            if (error != null || result == null || !result.success()) {
                IOException fail = error instanceof IOException io ? io
                        : (result != null && result.error() != null ? result.error()
                        : new IOException("WAL compact worker failed", error));
                if (onFailure != null) onFailure.accept(fail);
                return;
            }
            recordPersistenceTiming(result, 0);
            walBytesSinceCheckpoint = bytes.length;
            perf.addBatchWalCompactBytes(bytes.length);
            if (onSuccess != null) onSuccess.run();
        }, command -> dispatchPersistenceCallback(target, handle, command));
    }

    private void rewriteWalFileSync(Path journal, byte[] bytes) throws IOException {
        Path temp = journal.resolveSibling(journal.getFileName().toString() + ".tmp");
        Files.write(temp, bytes, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        try (var channel = FileChannel.open(temp, StandardOpenOption.WRITE)) { channel.force(true); }
        try { Files.move(temp, journal, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
        catch (AtomicMoveNotSupportedException e) { Files.move(temp, journal, StandardCopyOption.REPLACE_EXISTING); }
    }

    /** Sync compact for recovery paths that cannot defer (G02: no test drain). */
    private void compactWalThrough(long compactLsn) throws IOException {
        java.util.concurrent.atomic.AtomicReference<IOException> fail = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean(false);
        compactWalThroughAsync(compactLsn, () -> done.set(true), err -> {
            fail.set(err);
            done.set(true);
        });
        pumpPersistenceCallbacks();
        // D3-R06: single monotonic deadline; never unbounded Future.join().
        long deadlineNanos = System.nanoTime() + compactWaitBudgetNanos;
        while (!done.get() && System.nanoTime() < deadlineNanos) {
            CompletableFuture<?> future = activePersistenceFuture;
            if (future != null && !future.isDone()) {
                long remaining = deadlineNanos - System.nanoTime();
                if (remaining <= 0L) break;
                try {
                    future.get(remaining, TimeUnit.NANOSECONDS);
                } catch (TimeoutException timeout) {
                    break;
                } catch (CancellationException cancelled) {
                    fail.compareAndSet(null, new IOException("WAL compact cancelled", cancelled));
                    done.set(true);
                    break;
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    fail.compareAndSet(null, new IOException("WAL compact interrupted", ie));
                    break;
                } catch (ExecutionException e) {
                    Throwable c = e.getCause();
                    fail.set(c instanceof IOException io ? io : new IOException("WAL compact failed", c));
                    done.set(true);
                    break;
                }
            }
            pumpPersistenceCallbacks();
            if (!done.get()) {
                try { Thread.sleep(5); } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        if (fail.get() != null) throw fail.get();
        if (!done.get()) throw new IOException("WAL compact timed out");
    }

    private void persistUndoNoticeDelta() throws IOException {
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
        if (!undoNotice.has("epoch")) undoNotice.addProperty("epoch", revokeEpoch);
        if (!undoNotice.has("undo_id")) undoNotice.addProperty("undo_id", UUID.randomUUID().toString());
        if (worldId != null && !undoNotice.has("world_id")) undoNotice.addProperty("world_id", worldId);
        if (level != null && !undoNotice.has("dimension")) undoNotice.addProperty("dimension", dimension());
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
        try { perf.addUndoNoticeBytes(Files.size(journal)); }
        catch (IOException ignored) { perf.addUndoNoticeBytes(undoNotice.toString().length()); }
        undoNoticePersistedCount = positions.size();
        undoNoticeDirty = 0;
        perf.recordNanos(McPerfStats.UNDO_NOTICE, System.nanoTime() - started);
    }

    private void writeState(JsonObject pending) throws IOException {
        long started = System.nanoTime();
        JsonObject value = new JsonObject(); value.addProperty("world_id", worldId); value.addProperty("dimension", dimension());
        value.add("anchor", xyz(anchor));
        // Phase 2.3b: lean metadata — full owned lives in OwnedCheckpoint + WAL deltas.
        value.addProperty("owned_checkpoint_lsn", ownedCheckpointLsn);
        value.addProperty("paused",userPaused);
        value.addProperty("anchor_locked",anchorLocked);
            if (walRecoveryBlocked) {
            value.addProperty("wal_recovery_blocked", true);
            if (walRecoveryError != null) value.addProperty("wal_recovery_error", walRecoveryError);
            if (walQuarantinePath != null) value.addProperty("wal_quarantine_path", walQuarantinePath);
        }
        if (ownedCheckpointBlocked) value.addProperty("owned_checkpoint_blocked", true);
        if (persistenceWorker != null && persistenceWorker.appendBlocked())
            value.addProperty("wal_append_blocked", true);
        if(pending!=null) {
            value.add("pending",pending);
            if(pendingRecovered && pending==pendingBatch) value.addProperty("pending_recovered",true);
            if (commitWalPhase == CommitWalPhase.DURABLE) value.addProperty("commit_durable", true);
            else if (commitWalPhase == CommitWalPhase.APPENDED) value.addProperty("commit_appended", true);
        }
        if(undoNotice!=null) value.add("undo_notice",undoNotice);
        if(undoReconcilePending) value.addProperty("undo_reconcile_pending", true);
        if(lastConfirmedUndoId!=null) value.addProperty("last_confirmed_undo_id", lastConfirmedUndoId);
        flushUndoLog();
        if(undoStamp!=null) {
            JsonObject undo=new JsonObject(); undo.addProperty("stamp",undoStamp); undo.addProperty("log","su2mc-undo.jsonl");
            Path log=stateFile.resolveSibling("su2mc-undo.jsonl");
            long checkpoint;
            try { checkpoint=Files.size(log); }
            catch(NoSuchFileException e) { flushUndoLog(); checkpoint=Files.size(log); }
            undo.addProperty("checkpoint",checkpoint); value.add("undo",undo);
        }
        Path temp = stateFile.resolveSibling("su2mc-state.json.tmp");
        long encodeStarted = System.nanoTime();
        String payload = JSON.toJson(value);
        perf.recordNanos(McPerfStats.STATE_JSON_ENCODE, System.nanoTime() - encodeStarted);
        long writeStarted = System.nanoTime();
        Files.writeString(temp, payload, StandardCharsets.UTF_8);
        perf.recordNanos(McPerfStats.STATE_FILE_WRITE, System.nanoTime() - writeStarted);
        long replaceStarted = System.nanoTime();
        try { Files.move(temp,stateFile,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING); }
        catch (AtomicMoveNotSupportedException e) { Files.move(temp,stateFile,StandardCopyOption.REPLACE_EXISTING); }
        perf.recordNanos(McPerfStats.STATE_REPLACE, System.nanoTime() - replaceStarted);
        if (perf.enabled()) {
            try { perf.addStateWrite(Files.size(stateFile)); }
            catch (IOException ignored) { perf.addStateWrite(payload.length()); }
        }
        perf.recordNanos(McPerfStats.STATE_WRITE, System.nanoTime() - started);
    }

    private JsonArray ownedJson() {
        return ownedJsonFrom(owned);
    }

    private JsonArray ownedJsonFrom(Map<BlockPos, String> source) {
        long sortStarted = System.nanoTime();
        List<Map.Entry<BlockPos, String>> ordered = new ArrayList<>(source.entrySet());
        ordered.sort(Comparator.comparingInt((Map.Entry<BlockPos,String> entry) -> entry.getKey().getX())
                        .thenComparingInt(entry -> entry.getKey().getY())
                .thenComparingInt(entry -> entry.getKey().getZ()));
        perf.recordNanos(McPerfStats.OWNED_SORT, System.nanoTime() - sortStarted);
        long buildStarted = System.nanoTime();
        JsonArray entries = new JsonArray();
        for (Map.Entry<BlockPos, String> entry : ordered) {
            JsonObject row = new JsonObject();
            row.add("pos", xyz(entry.getKey()));
            row.addProperty("block", entry.getValue());
                    entries.add(row);
        }
        perf.recordNanos(McPerfStats.OWNED_JSON_BUILD, System.nanoTime() - buildStarted);
        return entries;
    }

    /**
     * G06: snapshot entries on server; Worker sorts + JSON-encodes + writes primary/bak.
     */
    private void saveOwnedCheckpointEncodeAsync(
            long coveredLsn,
            Map<BlockPos, String> ownedSnap,
            Runnable onSuccess,
            Consumer<IOException> onFailure
    ) throws IOException {
        requireDiskExclusive();
        List<com.su2mc.persistence.OwnedCheckpointEncode.Entry> entries = new ArrayList<>(ownedSnap.size());
        for (var e : ownedSnap.entrySet()) {
            BlockPos p = e.getKey();
            entries.add(new com.su2mc.persistence.OwnedCheckpointEncode.Entry(
                    p.getX(), p.getY(), p.getZ(), e.getValue()));
        }
        if (persistenceWorker == null || persistenceWorker.isShutdown() || stateFile == null) {
            byte[] bytes = com.su2mc.persistence.OwnedCheckpointEncode.toRootJson(coveredLsn, entries);
            ownedCheckpoint.saveBytes(bytes);
            if (onSuccess != null) onSuccess.run();
            return;
        }
        PersistenceContext ctx = currentPersistenceContext();
        PersistenceTask task = PersistenceTask.ownedCheckpointEncode(
                ctx, stateFile, coveredLsn, entries, "owned-checkpoint");
        long taskId = nextPersistenceTaskId++;
        ActivePersistenceTask handle = new ActivePersistenceTask(taskId, ctx, walAppendEpoch);
        activePersistence = handle;
        MinecraftServer target = server;
        CompletableFuture<PersistenceResult> submitted = persistenceWorker.submit(task);
        activePersistenceFuture = submitted;
        submitted.whenCompleteAsync((result, error) -> {
            if (activePersistence != null && activePersistence.matches(handle))
                activePersistence = null;
            if (activePersistenceFuture == submitted) activePersistenceFuture = null;
            if (target == null || target != server || !handle.context().matches(currentPersistenceContext()))
                return;
            if (error != null || result == null || !result.success()) {
                IOException fail = error instanceof IOException io ? io
                        : (result != null && result.error() != null ? result.error()
                        : new IOException("owned checkpoint worker failed", error));
                if (onFailure != null) onFailure.accept(fail);
                return;
            }
            recordPersistenceTiming(result, 0);
            if (onSuccess != null) onSuccess.run();
        }, command -> dispatchPersistenceCallback(target, handle, command));
    }
    private void request(String path, JsonObject body, Consumer<JsonObject> success) {
        busy = true;
        long ticket=++requestSerial;
        requestTicket=ticket;
        int requestGeneration = generation;
        MinecraftServer executor = server;
        String requestToken = token;
        URI uri = URI.create("http://127.0.0.1:"+port+path);
        // Use "/v1/payload/part".equals(path) here so the recovery-priority source guard
        // still sees handleCoreRecoveryFailure(detail) before path.equals("/v1/payload/part").
        int timeoutSec = path.equals("/v1/reverse") ? 60
                : (path.equals("/v1/bind") || path.equals("/v1/bind/commit") || "/v1/payload/part".equals(path) ? 30 : 10);
        CompletableFuture.supplyAsync(() -> {
            try {
                return sendHttp(uri, requestToken, body, timeoutSec, true);
            } catch(Exception e) { throw new CompletionException(e); }
        }, io).whenComplete((reply,error) -> executor.execute(() -> {
            if(ticket != requestTicket) return;
            busy=false;
            if(requestGeneration!=generation || executor!=server) {
                nextPoll=0;
                return;
            }
            nextPoll=System.currentTimeMillis()+(error==null?250:2000);
            if(error!=null) {
                reachable=false;
                String detail=httpErrorDetail(error);
                SU2MC.LOGGER.warn("SU2MC request {} failed: {}",path,concise(error));
                // Prefer recovery handling before path-specific 409/retry branches.
                if (handleCoreRecoveryFailure(detail)) return;
                if (path.equals("/v1/ack-next") && (detail.startsWith("HTTP 409") || detail.startsWith("HTTP 401"))) {
                    ack=null; batch=null; ackFailures=0;
                    connected=false;
                    automaticConnect=true; nextConnect=0;
                    status="旧批次会话已失效，正在用已保存所有权重新绑定…";
                    return;
                }
                if (path.equals("/v1/ack-next") && ++ackFailures>=3) {
                    ack=null; batch=null; ackFailures=0;
                    connected=false; automaticConnect=true; nextConnect=0;
                    status="确认连续失败，已改用所有权重新绑定…";
                    return;
                }
                if (path.equals("/v1/reverse") && (detail.startsWith("HTTP 400") || detail.startsWith("HTTP 413") || detail.startsWith("HTTP 409"))) {
                    reverseUpload=null; reverseStatus="导出被拒绝："+detail; reachable=true; return;
                }
                if ((path.equals("/v1/undo") || path.equals("/v1/undo/commit")) && detail.startsWith("HTTP 400")) {
                    handleUndoFailure(detail);
                    return;
                }
                if (path.equals("/v1/payload/part") || path.equals("/v1/bind/commit") || path.equals("/v1/undo/commit")) {
                    String lowerPayload = detail.toLowerCase(Locale.ROOT);
                    String code = payloadErrorCode(error, detail);
                    if (detail.startsWith("HTTP 413") || "PAYLOAD_TOO_LARGE".equals(code)) {
                        boolean wasBind = "bind".equals(payloadKind);
                        cancelActivePayload("too-large");
                        payloadUndoNotice = null;
                        payloadOversized = true;
                        payloadSendTerminal = true;
                        if (wasBind) payloadTerminalOwnedCount = ownedCount;
                        if (undoNotice != null) quarantineUndoNotice(detail);
                        status = "分段上传被拒绝（超过容量上限），已停止自动重试: " + detail;
                        reachable = true;
                        nextPoll = 0;
                        return;
                    }
                    if (detail.startsWith("HTTP 401")) {
                        cancelActivePayload("unauthorized");
                        connected = false;
                        automaticConnect = true;
                        nextConnect = 0;
                        status = "配对失效，正在重新连接…";
                        return;
                    }
                    // ED-R01/R02: staging corrupt — async cancel state machine (never block server).
                    if ("PAYLOAD_STAGING_CORRUPT".equals(code)
                            || (detail.startsWith("HTTP 409") && lowerPayload.contains("staging corrupt"))) {
                        if (payloadCancelPhase == PayloadCancelPhase.IDLE)
                            beginAsyncStagingCorruptCancel(detail);
                        return;
                    }
                    if ("PAYLOAD_UPLOAD_BUSY".equals(code)
                            || (detail.startsWith("HTTP 409") && lowerPayload.contains("another upload"))) {
                        status = "另一上传进行中，稍后重试: " + detail;
                        reachable = true;
                        nextPoll = System.currentTimeMillis() + 3000;
                        return;
                    }
                    if ("PAYLOAD_IDENTITY_CONFLICT".equals(code)) {
                        cancelActivePayload("identity-conflict");
                        connected = false;
                        automaticConnect = true;
                        nextConnect = 0;
                        status = "分段身份冲突，正在重新连接: " + detail;
                        return;
                    }
                    if (detail.startsWith("HTTP 409") && (lowerPayload.contains("binding changed")
                            || lowerPayload.contains("reconnect and synchronize")
                            || "PAYLOAD_BINDING_CHANGED".equals(code))) {
                        payloadSessionMismatch(detail);
                        return;
                    }
                    // ED-00B: SUPERSEDED is session/generation death — reconnect with new identity.
                    if ("PAYLOAD_SUPERSEDED".equals(code)
                            || (detail.startsWith("HTTP 409") && lowerPayload.contains("superseded"))) {
                        recoverPayloadSuperseded(detail);
                        return;
                    }
                    if ("PAYLOAD_EXPIRED".equals(code) || "PAYLOAD_INCOMPLETE".equals(code)
                            || (detail.startsWith("HTTP 409") && (lowerPayload.contains("segment zero")
                            || lowerPayload.contains("expired")
                            || lowerPayload.contains("incomplete")))) {
                        // Staging gone — restart from part 0; same request_id for receipts.
                        payloadPartIndex = 0;
                        status = "分段暂存已过期，正在从头重传…";
                        reachable = true;
                        nextPoll = System.currentTimeMillis() + 2000;
                        return;
                    }
                    if ("PAYLOAD_WRITE_FAILED".equals(code)
                            || (detail.startsWith("HTTP 409") && lowerPayload.contains("rolled back"))) {
                        // Retry current segment index without resetting to zero.
                        status = "分段写入失败已回滚，将重试当前段: " + detail;
                        reachable = true;
                        nextPoll = System.currentTimeMillis() + 1000;
                        return;
                    }
                    if (detail.startsWith("HTTP 409") && (lowerPayload.contains("segment changed")
                            || lowerPayload.contains("commit changed")
                            || "PAYLOAD_SEGMENT_CHANGED".equals(code)
                            || "PAYLOAD_COMMIT_CHANGED".equals(code))) {
                        terminatePayloadSend(detail);
                        return;
                    }
                    if (path.equals("/v1/undo/commit") && detail.startsWith("HTTP 409")) {
                        payloadSessionMismatch(detail);
                        return;
                    }
                    if (path.equals("/v1/bind/commit") && detail.startsWith("HTTP 409")) {
                        cancelActivePayload("bind-commit-reject");
                        connected = false;
                        automaticConnect = true;
                        nextConnect = 0;
                        status = "分段绑定被拒绝，正在重新连接: " + detail;
                        return;
                    }
                    if (detail.startsWith("HTTP 400")) {
                        terminatePayloadSend(detail);
                        return;
                    }
                    // timeout / 5xx / other: keep payload context for tick-driven retry
                    status = "分段上传暂时失败，将自动重试: " + detail;
                    nextPoll = System.currentTimeMillis() + 2000;
                    return;
                }
                if(detail.startsWith("HTTP 409") || detail.startsWith("HTTP 401")) {
                    connected=false;
                    automaticConnect=true;
                    nextConnect=0;
                    status="服务会话已变化，正在自动重新连接并保留所有权…";
                } else status="服务未连接，保留批次并自动重试: "+detail;
                return;
            }
            reachable=true;
            try {
                success.accept(reply);
                if (ack!=null || (batch!=null && canGenerate())) nextPoll=0;
            } catch(Exception e) {
                connected=false; automaticConnect=true; nextConnect=0;
                if(path.equals("/v1/ack-next") && ++ackFailures>=3) {
                    ack=null; batch=null; ackFailures=0;
                    status="确认响应连续无效，已改用所有权重新绑定: "+concise(e);
                } else {
                    status="响应无效，正在自动重连: "+concise(e);
                }
            }
        }));
    }
    /**
     * ED-R04: structured Core HTTP failure — protocol fields stay complete; logs may truncate.
     */
    static final class CoreHttpException extends IOException {
        private final int status;
        private final String code;
        private final String errorMessage;

        CoreHttpException(int status, String code, String errorMessage) {
            super("HTTP " + status + ": " + (errorMessage == null ? "" : errorMessage));
            this.status = status;
            this.code = code;
            this.errorMessage = errorMessage == null ? "" : errorMessage;
        }

        int status() { return status; }
        String code() { return code; }
        String errorMessage() { return errorMessage; }
    }

    /** One-shot retry on keep-alive drops (ClosedChannel / Connection reset) before surfacing failure. */
    private JsonObject sendHttp(URI uri, String requestToken, JsonObject body, int timeoutSec, boolean allowRetry) throws Exception {
        try {
            // Do not set Connection: close — Java HttpClient treats it as a restricted header
            // and fails every request ("restricted header name: Connection").
            HttpRequest.Builder b = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(timeoutSec))
                    .header("Authorization", "Bearer "+requestToken);
            if(body!=null) b.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString()));
            else b.GET();
            HttpResponse<String> response = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if(response.statusCode()!=200) {
                String raw = response.body() == null ? "" : response.body();
                String code = null;
                String message = raw;
                try {
                    JsonObject parsed = JsonParser.parseString(raw).getAsJsonObject();
                    if (parsed.has("code") && parsed.get("code").isJsonPrimitive())
                        code = parsed.get("code").getAsString();
                    if (parsed.has("error") && parsed.get("error").isJsonPrimitive())
                        message = parsed.get("error").getAsString();
                } catch (Exception ignored) {
                    /* non-JSON bodies keep raw text */
                }
                throw new CoreHttpException(response.statusCode(), code, message);
            }
            return JsonParser.parseString(response.body()).getAsJsonObject();
        } catch(Exception e) {
            if(allowRetry && isTransientTransport(e)) return sendHttp(uri, requestToken, body, timeoutSec, false);
            throw e;
        }
    }

    private static boolean isTransientTransport(Throwable e) {
        for(Throwable t=e; t!=null; t=t.getCause()) {
            String name=t.getClass().getSimpleName();
            // J-02: do not treat HttpTimeout as retryable — POST may have already applied.
            if(name.contains("ClosedChannel") || name.contains("ConnectionReset"))
                return true;
            String msg=t.getMessage();
            if(msg!=null) {
                String lower=msg.toLowerCase(Locale.ROOT);
                if(lower.contains("connection reset") || lower.contains("broken pipe") || lower.contains("closed channel"))
                    return true;
            }
        }
        return false;
    }

    private static String concise(Throwable e) {
        while(e.getCause()!=null) e=e.getCause();
        if (e instanceof CoreHttpException http) {
            String msg = "HTTP " + http.status() + ": " + http.errorMessage();
            if (http.code() != null) msg += " [" + http.code() + "]";
            return msg.substring(0, Math.min(msg.length(), 160));
        }
        String s=e.getMessage(); return s==null?e.getClass().getSimpleName():s.substring(0,Math.min(s.length(),160));
    }

    /** Prefer structured code from {@link CoreHttpException}; fall back to truncated detail parse. */
    static String payloadErrorCode(Throwable error, String detail) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof CoreHttpException http && http.code() != null && !http.code().isBlank())
                return http.code();
        }
        return payloadErrorCode(detail);
    }

    static String httpErrorDetail(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof CoreHttpException http)
                return "HTTP " + http.status() + ": " + http.errorMessage()
                        + (http.code() != null ? " {\"code\":\"" + http.code() + "\"}" : "");
        }
        return concise(error);
    }

    private static Path findPairingFile() {
        // GameTest / CI: isolate from the developer's real ~/.su2mc/connection.json.
        String override = System.getenv("SU2MC_PAIRING_HOME");
        if (override == null || override.isBlank())
            override = System.getProperty("su2mc.pairing.home");
        if (override != null && !override.isBlank()) {
            Path isolated = Path.of(override, ".su2mc", "connection.json");
            return Files.isRegularFile(isolated) ? isolated : null;
        }
        LinkedHashSet<String> homes=new LinkedHashSet<>();
        homes.add(System.getenv("USERPROFILE"));
        homes.add(System.getProperty("user.home"));
        homes.add(System.getenv("HOME"));
        Path newest=null;
        for(String home:homes) {
            if(home==null || home.isBlank()) continue;
            Path candidate=Path.of(home,".su2mc","connection.json");
            if(!Files.isRegularFile(candidate)) continue;
            try {
                if(newest==null || Files.getLastModifiedTime(candidate).compareTo(Files.getLastModifiedTime(newest))>0)
                    newest=candidate;
            } catch(IOException e) { SU2MC.LOGGER.warn("Cannot inspect SU2MC pairing file {}",candidate,e); }
        }
        return newest;
    }

    private static String pairingPathHint() {
        String override = System.getenv("SU2MC_PAIRING_HOME");
        if (override == null || override.isBlank())
            override = System.getProperty("su2mc.pairing.home");
        if (override != null && !override.isBlank())
            return Path.of(override, ".su2mc", "connection.json").toString();
        String home=System.getenv("USERPROFILE");
        if(home==null || home.isBlank()) home=System.getProperty("user.home");
        return Path.of(home,".su2mc","connection.json").toString();
    }
}
