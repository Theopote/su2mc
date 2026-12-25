package com.su2mc;

import com.google.gson.*;
import net.fabricmc.loader.api.FabricLoader;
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
import com.su2mc.persistence.OwnedCheckpointEncode;
import com.su2mc.persistence.PersistenceContext;
import com.su2mc.persistence.PersistenceResult;
import com.su2mc.persistence.PersistenceTask;
import com.su2mc.persistence.PersistenceWorker;
import com.su2mc.persistence.WalDisk;
import com.su2mc.persistence.WalGroupRange;

import java.io.IOException;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
/** World access is confined to the integrated server thread. HTTP never touches a world. */
public final class SyncBridge {
    private static final Gson JSON = new GsonBuilder().setPrettyPrinting().create();
    static final Set<String> ALLOWED = new HashSet<>();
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
    final CoreHttpClient coreHttp = new CoreHttpClient();
    // R10-08: keep normal HTTP requests (incl. /v1/bind) strictly FIFO on one thread so rapid
    // world switches cannot reorder binds at Core; isolate /v1/payload/cancel on cancelIo so
    // cancels are never head-of-line blocked by slow /v1/reverse or /v1/payload/part calls.
    final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "su2mc-http"); t.setDaemon(true); return t;
    });
    final ExecutorService cancelIo = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "su2mc-http-cancel"); t.setDaemon(true); return t;
    });
    /** Lease keepalive independent of server-tick / busy single-flight. */
    final HeartbeatLoop heartbeatLoop = new HeartbeatLoop(coreHttp);
    final UndoEngine undo = new UndoEngine(this);
    final BatchEngine batchEngine = new BatchEngine(this);
    final PayloadSession payload = new PayloadSession(this);
    final LifecycleController life = new LifecycleController(this);

    /** Thin delegates — GameTest still resolves these on SyncBridge after BatchEngine extract. */
    SyncBridge.SerializedWal serializeWalRows(java.util.List<com.google.gson.JsonObject> rows) {
        return batchEngine.serializeWalRows(rows);
    }
    Path batchWalFile() { return stateFile == null ? null : stateFile.resolveSibling("su2mc-batch.jsonl"); }
    void quarantineBatchWal(String reason) throws java.io.IOException { batchEngine.quarantineBatchWal(reason); }
    void forceBatchWal() throws java.io.IOException { batchEngine.forceBatchWal(); }
    boolean acceptBatch(com.google.gson.JsonObject reply) { return batchEngine.acceptBatch(reply); }
    void applyTick() { batchEngine.applyTick(); }
    boolean drainPendingBatchPersistence() { return batchEngine.drainPendingBatchPersistence(); }
    void scheduleForceBatchWalAsync() { batchEngine.scheduleForceBatchWalAsync(); }
    void rebuildBatchChunkIndex() { batchEngine.rebuildBatchChunkIndex(); }
    void clearBatchChunkIndex() { batchEngine.clearBatchChunkIndex(); }
    void publishBatchAck() { batchEngine.publishBatchAck(); }
    void doForceBatchWal() throws java.io.IOException { batchEngine.doForceBatchWal(); }
    void forceBatchWalIfNeeded(boolean requireAppended) throws java.io.IOException {
        batchEngine.forceBatchWalIfNeeded(requireAppended);
    }
    boolean isAckWaitingBatch(com.google.gson.JsonObject pending) { return batchEngine.isAckWaitingBatch(pending); }
    void sealRecoveredBatch(com.google.gson.JsonObject pending) throws java.io.IOException {
        batchEngine.sealRecoveredBatch(pending);
    }
    void replayBatchWal(com.google.gson.JsonObject pending) throws java.io.IOException {
        batchEngine.replayBatchWal(pending);
    }
    void applyOwnedDeltasFromWal(java.util.List<com.google.gson.JsonObject> rows) {
        batchEngine.applyOwnedDeltasFromWal(rows);
    }
    void validateBatch(com.google.gson.JsonObject value) throws java.io.IOException {
        batchEngine.validateBatch(value);
    }
    boolean applyPrepared(com.google.gson.JsonObject op, boolean wasAir, boolean wasOwned) {
        return batchEngine.applyPrepared(op, wasAir, wasOwned);
    }
    boolean recover(com.google.gson.JsonObject pending) { return batchEngine.recover(pending); }
    void abandonUnexecutedOps(com.google.gson.JsonObject pending) { batchEngine.abandonUnexecutedOps(pending); }
    void prepareBatch(com.google.gson.JsonObject pending) throws java.io.IOException {
        batchEngine.prepareBatch(pending);
    }
    void checkpointBatch(com.google.gson.JsonObject pending) throws java.io.IOException {
        batchEngine.checkpointBatch(pending);
    }
    void clearCommittedBatch() throws java.io.IOException { batchEngine.clearCommittedBatch(); }
    void clearBatchWal() throws java.io.IOException { batchEngine.clearBatchWal(); }
    void applyPreparedGroupWithRecheck(long tickStarted) { batchEngine.applyPreparedGroupWithRecheck(tickStarted); }
    boolean batchPersistPhasePending() { return batchEngine.batchPersistPhasePending(); }
    void enterForceRetry(BatchEngine.ForceRetryKind kind, String detail) { batchEngine.enterForceRetry(kind, detail); }
    void retryPendingForce() { batchEngine.retryPendingForce(); }


    /* PayloadSession / LifecycleController delegates (GameTest + tickBody). */
    void startPayloadUpload(String kind, String assembledJson, JsonObject commitMeta) {
        payload.startPayloadUpload(kind, assembledJson, commitMeta);
    }
    void clearPayloadContext() { payload.clearPayloadContext(); }
    void cancelActivePayload(String reason) { payload.cancelActivePayload(reason); }
    /** L16-01: reconnect waits briefly so cancel HTTP races less with the next part(0). */
    void cancelActivePayloadAwait(String reason, long timeoutMs) {
        payload.cancelActivePayloadAwait(reason, timeoutMs);
    }
    void beginAsyncStagingCorruptCancel(String detail) { payload.beginAsyncStagingCorruptCancel(detail); }
    void capturePayloadCancelIdentity() { payload.capturePayloadCancelIdentity(); }
    void remintPayloadAfterCancelOk() { payload.remintPayloadAfterCancelOk(); }
    void tickPayloadCancelRecovery() { payload.tickPayloadCancelRecovery(); }
    void terminatePayloadSend(String detail) { payload.terminatePayloadSend(detail); }
    void payloadSessionMismatch(String detail) { payload.payloadSessionMismatch(detail); }
    void recoverPayloadSuperseded(String detail) { payload.recoverPayloadSuperseded(detail); }
    void sendNextPayloadPart() { payload.sendNextPayloadPart(); }
    void retryFailedPayloadCancelRecovery() { payload.retryFailedPayloadCancelRecovery(); }
    void onPayloadCancelHttpDone(long ticket, int cancelGeneration, PayloadCancelIdentity snap, Exception error) {
        payload.onPayloadCancelHttpDone(ticket, cancelGeneration, snap, error);
    }
    boolean diskIdleForReconnect() { return life.diskIdleForReconnect(); }
    void continueConnectAfterDiskIdle(MinecraftServer target, UUID playerId) throws Exception {
        life.continueConnectAfterDiskIdle(target, playerId);
    }
    void enterLifecycleHold(LifecycleHoldReason reason) { life.enterLifecycleHold(reason); }
    void parkForNonCreative() { life.parkForNonCreative(); }
    void resumeFromCreativePark() { life.resumeFromCreativePark(); }
    void resumeLifecycleHoldIfReady(ServerPlayerEntity player) { life.resumeLifecycleHoldIfReady(player); }

    public String undoStatus() { return undo.undoStatus; }
    public boolean canStartUndo() { return undo.canStartUndo(); }
    public boolean canUndo() {
        MinecraftServer s = server;
        if (s != null && !s.isOnThread()) return canUndoSnapshot;
        return undo.canUndo();
    }
    public void undoImport(MinecraftServer target, UUID playerId) { undo.undoImport(target, playerId); }
    public long undoWalSubmitCountForTest() { return undo.undoWalSubmitCountForTest(); }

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
        else if (undo.undoNotice != null && undo.undoNotice.has("undo_id"))
            ctx.addProperty("batch_id", undo.undoNotice.get("undo_id").getAsString());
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













































    final Map<BlockPos, String> owned = new HashMap<>();
    volatile String status = "未连接";
    private volatile String lastCoreVersionMismatch;
    volatile boolean connected, reachable;
    /** User-initiated pause — highest priority; never cleared by disk callbacks (H03). */
    volatile boolean userPaused;
    /** Persistence/disk failure pause — cleared when the blocking condition recovers (H03). */
    volatile boolean persistenceBlocked;
    /** Independent of batch FSM: periodic owned-checkpoint / compact maintenance (H02). */
    boolean checkpointMaintenancePending;
    String checkpointMaintenanceError;
    ChunkImportScheduler chunkImports = new ChunkImportScheduler();
    /** J02: ordered unique chunks in current batch (accept/rebuild). */
    final List<ChunkPos> batchChunkOrder = new ArrayList<>();
    /** J02: remaining WAITING ops per chunk. */
    final Map<ChunkPos, Integer> waitingChunkOps = new LinkedHashMap<>();
    /** J02: remaining PREPARED ops per chunk (must retain tickets). */
    final Map<ChunkPos, Integer> preparedChunkOps = new LinkedHashMap<>();
    /** Last focus used for chunk-change-driven window sync. */
    ChunkPos windowSyncedFocus;
    /** J07: monotonic stamp incremented once per SyncBridge.tick(). */
    private long bridgeTickSeq;
    /** J03: backoff for async checkpoint maintenance retries. */
    long nextCheckpointRetryAt;
    int checkpointRetryFailures;
    /** GameTest / McPerf Experiment A — replace scheduler window size (I09). */
    public void replaceChunkImportsForTest(ChunkImportScheduler scheduler) {
        if (scheduler == null) throw new IllegalArgumentException("scheduler");
        chunkImports.releaseAll();
        chunkImports = scheduler;
        if (level != null) bindChunkScheduler();
    }
    volatile int ownedCount, conflictCount, pendingCount, skippedCount;
    MinecraftServer server;
    ServerWorld level;
    volatile BlockPos anchor;
    Path stateFile;
    private OwnedCheckpoint ownedCheckpoint;
    /** Covered WAL LSN from the loaded checkpoint file (replay filter floor). */
    long ownedCheckpointLsn;
    /** Next LSN to assign on WAL append (monotonic; independent of replay floor). */
    long nextWalLsn = 1;
    /**
     * Highest LSN that has completed append+force and is safe for checkpoint coverage (E05).
     * Never advance past in-flight assigned LSNs that are still queued or not durable.
     */
    private long durableAppliedLsn;
    /** True when a previous Worker still holds this archive — block new writes (E04). */
    boolean archiveWriteBlocked;
    /** F03: tick-driven reconnect disk handoff (no sync sleep on warm reconnect). */
    enum ReconnectPhase {
        IDLE,
        RECONNECT_REQUESTED,
        WAIT_OLD_DISK_TASK,
        RECOVER_OWNERSHIP,
        REQUEST_BIND
    }
    ReconnectPhase reconnectPhase = ReconnectPhase.IDLE;
    UUID reconnectPlayerId;
    long completedBatchesSinceCheckpoint;
    long walBytesSinceCheckpoint;
    /** True when WAL/checkpoint recovery failed closed — blocks further generation. */
    boolean walRecoveryBlocked;
    /** J-03: both owned checkpoint files quarantined — pause until operator rebuilds ownership. */
    boolean ownedCheckpointBlocked;
    String walRecoveryError;
    String walQuarantinePath;
    BatchEngine.CommitWalPhase commitWalPhase = BatchEngine.CommitWalPhase.NOT_WRITTEN;
    boolean batchCommitMetaDurable;
    BatchEngine.BatchPersistPhase batchPersistPhase = BatchEngine.BatchPersistPhase.IDLE;
    /** Ops prepared in the current async prepare group (indices into batch). */
    final List<Integer> preparedGroup = new ArrayList<>();
    List<JsonObject> pendingPrepareRows;
    List<JsonObject> pendingApplyResultRows;
    /** After APPENDED_NOT_DURABLE on PREPARE/RESULT — force-only then advance to this phase. */
    BatchEngine.BatchPersistPhase pendingGroupForceSuccessPhase;
    Runnable pendingGroupForceOnSuccess;
    BatchEngine.ForceRetryKind forceRetryKind = BatchEngine.ForceRetryKind.NONE;
    /** LSN span awaiting force after APPENDED_NOT_DURABLE (F05). */
    WalGroupRange pendingForceRange = WalGroupRange.empty();
    /** F07: batch_begin durable before applyTick may mutate the world. */
    boolean batchBeginDurable = true;
    /** G01: serialized batch_begin retained for NOT_APPENDED retry. */
    byte[] pendingBeginBytes;
    WalGroupRange pendingBeginRange = WalGroupRange.empty();
    /**
     * D3-R19: deferred ACK after async checkpoint — bound to PersistenceContext + batch identity.
     * Must not publish ACK for a different archive/session/batch.
     */
    record PendingAckContinuation(
            PersistenceContext context,
            String sessionId,
            String batchId,
            Runnable action
    ) {}
    PendingAckContinuation pendingAckAfterCheckpoint;
    /** Async persistence worker; FORCE/append may leave the server thread. */
    volatile PersistenceWorker persistenceWorker = new PersistenceWorker();
    /** Set true on CLIENT_STOPPING so Server thread stops starting new HTTP/WAL work immediately. */
    volatile boolean clientStopping;
    /** In-flight async persistence handle — never leave stuck after generation change (D01). */
    ActivePersistenceTask activePersistence;
    /** Latest Worker future — GameTest drain joins this before pumping server tasks (D11). */
    volatile CompletableFuture<?> activePersistenceFuture;
    /*
      D3-R04/R10: bounded server-bound hop queue — never a single shared Runnable slot.
      Each hop captures server + PersistenceContext + taskId; overflow drops only stale hops.
     */
    /** D3-R06: monotonic compact wait budget (production 5s; GameTest may shorten). */
    private long compactWaitBudgetNanos = TimeUnit.MILLISECONDS.toNanos(5_000L);
    private static final int MAX_PERSISTENCE_HOPS = 64;
    private final ConcurrentLinkedQueue<PersistenceHop> pendingPersistenceHops = new ConcurrentLinkedQueue<>();
    private final java.util.concurrent.atomic.AtomicInteger pendingPersistenceHopCount = new java.util.concurrent.atomic.AtomicInteger();
    private record PersistenceHop(
            MinecraftServer target,
            PersistenceContext context,
            long taskId,
            Runnable command
    ) {}
    long nextPersistenceTaskId = 1;
    /** Bumped on every WAL append; async FORCE callback only clears dirty if unchanged. */
    long walAppendEpoch;
    /** Backpressure when the persistence queue rejects submit (kept separate from HTTP busy). */
    volatile boolean persistBackpressured;
    /** Render-thread-safe snapshot of canUndo() published from the server thread. */
    private volatile boolean canUndoSnapshot;
    /** Client-thread-safe snapshot of syncInProgress() published from the server thread. */
    private volatile boolean syncInProgressSnapshot;
    /** Throttle WAIT_OLD_DISK_TASK pairing-drift retries so server thread does not poll disk 20x/s. */
    private long nextWaitDiskRetryMs;
    Path pairingFile;
    String worldId;
    volatile String session, token;
    volatile int port, generation;
    int cursor;
    boolean busy;
    /** Wall-clock when busy became true; 0 when idle. S-6 watchdog clears stuck busy. */
    long busySinceMs;
    /** Last time pendingCount decreased or a batch was accepted — stall UX (S-6). */
    long lastPendingProgressMs;
    int lastObservedPending = -1;
    long nextPoll, nextHeartbeat, nextBindCleanup;
    long requestSerial, requestTicket;
    int ackFailures;
    /** Consecutive ClosedChannel/ConnectionReset failures — escalates nextPoll backoff. */
    int transportFailures;
    JsonObject batch, ack, pendingBatch;
    JsonArray results;
    boolean worldLoaded;
    boolean automaticConnect;
    boolean bindCleanupPending, pendingRecovered, bindAfterRecovery, recoveryWalReplayed;
    ChunkPos recoveryFocusChunk;
    boolean recoveryProgressed;
    final List<JsonObject> pendingResultWal = new ArrayList<>();
    final McPerfStats perf = new McPerfStats();
    int revokeEpoch;
    int lastImportEpoch;
    /** Soft limit before switching bind/undo to segmented /v1/payload uploads. */
    static final int PAYLOAD_SOFT_LIMIT = 6 * 1024 * 1024;
    /** Hard assemble cap — must match Core MAX_PAYLOAD_BYTES. */
    static final int MAX_PAYLOAD_BYTES = 256 * 1024 * 1024;
    static final int PAYLOAD_PART_CHARS = 4 * 1024 * 1024;
    List<String> payloadParts;
    int payloadPartIndex;
    String payloadRequestId, payloadKind;
    JsonObject payloadCommit;
    JsonObject payloadUndoNotice; // original notice while segmented undo is in flight
    /**
     * ED-00C: immutable connection identity for cancel — captured when upload starts,
     * never uses post-reconnect token/port.
     */
    PayloadCancelIdentity payloadCancelIdentity;

    /** Snapshot of cancel identity; public so GameTest observers can inspect without static token copies. */
    public record PayloadCancelIdentity(
            String session, String requestId, String kind, String token, int port, int generation) {}

    /** ED-R01/R02: async StagingCorrupt cancel — never block the server thread. */
    enum PayloadCancelPhase { IDLE, CANCEL_PENDING, CANCEL_RETRY_WAIT, CANCEL_FAILED }

    static final int MAX_PAYLOAD_RECOVERY_CYCLES = 3;

    PayloadCancelPhase payloadCancelPhase = PayloadCancelPhase.IDLE;
    int payloadCancelAttempts;
    /** Full cancel→remint cycles for one logical upload (ED-R05 / P2-01). */
    int payloadRecoveryCycles;
    long nextPayloadCancelAt;
    long payloadCancelSerial;
    long payloadCancelTicket;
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
    boolean payloadOversized;
    /** Terminal: permanent protocol/HTTP reject — keep notice, stop auto-send. */
    boolean payloadSendTerminal;
    /** Owned size when bind oversized terminal was set; unchanged size skips reserialize. */
    int payloadTerminalOwnedCount = -1;
    long nextConnect;
    private long nextPairingCheck;
    /** Soft-park when the reference player leaves creative — keep world/owned/anchor. */
    boolean creativeParked;
    boolean parkedWantedConnect;
    /** D3-R15: explicit user/auto connect intent — not inferred from generic busy. */
    boolean userConnectWanted;
    /** D3-R12: pairing confirmed; wait for persistence boundary before publishing port/token. */
    boolean pairingSwitchPending;
    private int confirmedPairingPort;
    private String confirmedPairingToken;
    /** D3-R16: Core RECOVERY_REQUIRED — pause auto-reconnect; keep local txn for drain. */
    boolean coreRecoveryFaulted;
    /**
     * E30-D3.1: why world mutation is held. Soft holds must not invalidate persistence.
     * {@link #creativeParked} remains true whenever this is not {@code NONE} (GameTest compat).
     */
    public enum LifecycleHoldReason {
        NONE, USER_PAUSED, NON_CREATIVE, OFF_DIMENSION, PLAYER_ABSENT
    }
    LifecycleHoldReason lifecycleHold = LifecycleHoldReason.NONE;
    /** Debounce pairing file port/token flips before abandoning the live session. */
    int pairingChangeVotes;
    int pendingPairingPort;
    String pendingPairingToken;
    private UUID referencePlayer;
    private volatile String anchorDimension;
    private volatile boolean referenceAbove, anchorLocked;
    private volatile String anchorDescription = "模型参考点：尚未设置";
    JsonObject reverseUpload;
    JsonArray reverseBlocks, reversePalette;
    private final Map<String,Integer> reversePaletteIds = new HashMap<>();
    private JsonArray reverseRun;
    private int reverseLastIndex;
    private int reverseRadius, reverseYMin, reverseCursor;
    private volatile String reverseStatus = "";
    volatile boolean reverseScanning;
    String reverseSentId;
    long reverseSentAtMs;
    int reverseRetryCount;
    private static final int MAX_REVERSE_COMPUTING_RETRIES = 5;
    private static final long REVERSE_AWAITING_SENTINEL_TTL_MS = 15_000L;
    public String reverseStatus() { return reverseStatus; }

    public void exportArea(MinecraftServer target, UUID playerId, int radius) {
        exportArea(target, playerId, radius, radius);
    }

    public void exportArea(MinecraftServer target, UUID playerId, int radius, int below) {
        if (target != server || !connected() || anchor == null) { reverseStatus="请先设置参考点并连接服务"; return; }
        var player=target.getPlayerManager().getPlayer(playerId);
        if (player==null || player.getEntityWorld()!=level) { reverseStatus="请回到已绑定维度"; return; }
        if ("awaiting".equals(reverseSentId) && System.currentTimeMillis() - reverseSentAtMs > REVERSE_AWAITING_SENTINEL_TTL_MS) {
            reverseSentId = null;
            reverseSentAtMs = 0L;
        }
        if (reverseSentId != null) { reverseStatus="上一份导出仍在等待 SketchUp 接收，请先接收后再导出"; return; }
        if (undo.undoRunning || undo.undoRequested || reverseScanning || reverseUpload!=null || busy || batch!=null || ack!=null || pendingCount>0) { reverseStatus="正在处理，请等待生成或上次导出完成"; return; }
        if (radius<1 || radius>64) { reverseStatus="导出半径必须为 1–64 格"; return; }
        int clampedBelow = Math.max(0, Math.min(radius, below));
        reverseRadius=radius; reverseYMin=-clampedBelow; reverseCursor=0; reverseRetryCount=0; reverseBlocks=new JsonArray(); reversePalette=new JsonArray(); reversePaletteIds.clear(); reverseRun=null; reverseScanning=true;
        reverseStatus="正在分帧扫描方块…";
    }

    // Wave B: multi-ticket sliding window via ChunkImportScheduler (G07–G15).
    boolean chunkLoadFailed;
    /** Chunk currently shown as "loading", and when that wait started. Cleared on success, release, or timeout. */
    private ChunkPos chunkWaitPos;
    private long chunkWaitSinceMs;
    /** Backstop when a ticket never makes the chunk addressable. Pause enters the existing CHUNK_LOAD retry. */
    static final long CHUNK_WAIT_TIMEOUT_MS = 60_000L;
    /** Reflection/GameTest alias for current focus ticket (kept in sync with scheduler). */
    private ChunkPos importChunk;
    private CompletableFuture<?> importChunkFuture;
    void bindChunkScheduler() {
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
    void syncImportChunkAlias() {
        importChunk = chunkImports.importChunk();
        importChunkFuture = chunkImports.importChunkFuture();
    }
    void releaseImportChunk() {
        chunkImports.releaseAll();
        syncImportChunkAlias();
        windowSyncedFocus = null;
        clearChunkWait();
    }






    static void decChunkCount(Map<ChunkPos, Integer> map, ChunkPos c) {
        Integer n = map.get(c);
        if (n == null) return;
        if (n <= 1) map.remove(c);
        else map.put(c, n - 1);
    }







    boolean ensureImportChunk(BlockPos p) {
        bindChunkScheduler();
        ChunkPos chunk = ChunkImportScheduler.chunkOf(p);
        batchEngine.maybeSyncImportWindow(chunk, false);
        if (chunkImports.ensure(p)) {
            chunkLoadFailed = false;
            clearChunkWait();
            syncImportChunkAlias();
            return true;
        }
        syncImportChunkAlias();
        if (chunkImports.isFailed()) {
            failChunkLoad("区块加载失败，已暂停；可继续重试");
            return false;
        }
        long now = System.currentTimeMillis();
        if (chunkWaitPos == null || !chunkWaitPos.equals(chunk)) {
            chunkWaitPos = chunk;
            chunkWaitSinceMs = now;
        }
        long waitedMs = Math.max(0L, now - chunkWaitSinceMs);
        if (waitedMs >= CHUNK_WAIT_TIMEOUT_MS) {
            failChunkLoad("区块 " + chunk.x + ", " + chunk.z + " 加载超过 "
                    + (CHUNK_WAIT_TIMEOUT_MS / 1000) + " 秒，已暂停；暂停后可重试");
            return false;
        }
        status = "正在加载模型区块 " + chunk.x + ", " + chunk.z
                + "… 已等待 " + (waitedMs / 1000) + " 秒（可暂停后继续）";
        return false;
    }

    private void clearChunkWait() {
        chunkWaitPos = null;
        chunkWaitSinceMs = 0L;
    }

    private void failChunkLoad(String message) {
        SU2MC.LOGGER.warn("SU2MC {}", message);
        chunkLoadFailed = true;
        blockPersistence(PersistenceBlockReason.CHUNK_LOAD, message);
        chunkImports.releaseAll();
        windowSyncedFocus = null;
        clearChunkWait();
        syncImportChunkAlias();
    }

    /** Query the server chunk cache without requesting chunk loading/generation. */
    boolean hasLoadedChunk(BlockPos pos) {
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
            int x=index%side-reverseRadius, y=(index/side)%side+reverseYMin, z=index/(side*side)-reverseRadius;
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
                if(reverseBlocks.size()>500_000) { reverseScanning=false; reverseBlocks=null; reverseStatus="模型过于碎片化（超过 50 万段），请缩小导出半径"; return; }
            }
            reverseLastIndex=index;
        }
        reverseStatus="扫描方块 "+reverseCursor+" / "+total;
        if (reverseCursor==total) {
            reverseScanning=false; reverseUpload=new JsonObject();
            reverseUpload.addProperty("session_id",session); reverseUpload.addProperty("job_id",UUID.randomUUID().toString());
            reverseUpload.addProperty("radius",reverseRadius); reverseUpload.addProperty("y_min",reverseYMin); reverseUpload.add("runs",reverseBlocks); reverseUpload.add("palette",reversePalette); reverseBlocks=null;
            reverseStatus="正在合并表面并发送到 SketchUp…";
        }
    }

    public String status() { return status; }
    static boolean supportsBlock(String id) { return ALLOWED.contains(id); }
    public boolean connected() { return connected && reachable; }
    /**
     * True while bind upload, batch apply, undo, reverse export, or pending Core work is active.
     * Used by the client close-panel confirm dialog.
     */
    public boolean syncInProgress() {
        MinecraftServer s = server;
        if (s != null && !s.isOnThread()) return syncInProgressSnapshot;
        return computeSyncInProgress();
    }

    private boolean computeSyncInProgress() {
        if (payloadParts != null) return true;
        if (busy) return true;
        if (batch != null || ack != null) return true;
        if (undo.undoRunning || undo.undoRequested) return true;
        if (reverseScanning || reverseUpload != null) return true;
        if (bindAfterRecovery || bindCleanupPending) return true;
        if (payloadCancelPhase != PayloadCancelPhase.IDLE) return true;
        if (reconnectPhase != ReconnectPhase.IDLE) return true;
        if (connected && reachable && !userPaused && pendingCount > 0) return true;
        return false;
    }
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

    /**
     * D5-R02: formal Core bind admission — ArchiveDiskGate idle is not enough.
     * Gate early-return from {@link #prepareWorld} must re-run init before bind.
     * WAL / owned-checkpoint structural blocks stay on existing persistence paths
     * (do not permanently stall connect WAIT here).
     */
    boolean bindAdmissionOk(MinecraftServer target, UUID playerId) {
        if (target == null || playerId == null) return false;
        if (!worldLoaded || level == null || server == null) return false;
        if (server != target) return false;
        if (stateFile == null) return false;
        Path expected = target.getSavePath(WorldSavePath.ROOT).resolve("su2mc-state.json")
                .toAbsolutePath().normalize();
        if (!stateFile.toAbsolutePath().normalize().equals(expected)) return false;
        if (archiveWriteBlocked || !tryRefreshArchiveGate()) return false;
        if (ownedCheckpoint == null || persistenceWorker == null || persistenceWorker.isShutdown()) return false;
        if (activePersistence != null) return false;
        if (hasPendingPersistenceHopsForServer(target)) return false;
        if (commitWalPhase == BatchEngine.CommitWalPhase.APPENDED) return false;
        if (batchPersistPhase == BatchEngine.BatchPersistPhase.BEGIN_PENDING
                || batchPersistPhase == BatchEngine.BatchPersistPhase.RESULT_PENDING
                || batchPersistPhase == BatchEngine.BatchPersistPhase.COMMIT_PENDING
                || batchPersistPhase == BatchEngine.BatchPersistPhase.METADATA_PENDING
                || batchPersistPhase == BatchEngine.BatchPersistPhase.FORCE_RETRY_PENDING)
            return false;
        if (!pendingResultWal.isEmpty()) return false;
        if (undo != null && undo.undoDiskBusy()) return false;
        ServerPlayerEntity player = target.getPlayerManager().getPlayer(playerId);
        if (player == null || player.isSpectator() || !player.isInCreativeMode()) return false;
        if (player.getEntityWorld() != level) return false;
        return true;
    }
    /** Production mutation gate for new SET batches — includes player/dimension/creative soft holds. */
    public boolean canGenerate() { return allowsWorldMutation(); }
    public PersistenceBlockReason persistenceBlockReason() { return persistenceBlockReason; }
    /** Typed persistence / disk failure reasons for resume (I01). */
    public enum PersistenceBlockReason {
        NONE, CHUNK_LOAD, WAL_APPEND, WAL_FORCE, CHECKPOINT, METADATA_CLEAR, ARCHIVE_GATE, STRUCTURAL, UNDO_LOG, OTHER
    }
    PersistenceBlockReason persistenceBlockReason = PersistenceBlockReason.NONE;
    void blockPersistence(String message) {
        blockPersistence(PersistenceBlockReason.OTHER, message);
    }
    void blockPersistence(PersistenceBlockReason reason, String message) {
        PersistenceBlockReason next = reason == null ? PersistenceBlockReason.OTHER : reason;
        // K02: STRUCTURAL / WAL-recovery must not be downgraded by temporary reasons.
        if (persistenceBlockReason == PersistenceBlockReason.STRUCTURAL || walRecoveryBlocked) {
            if (next != PersistenceBlockReason.STRUCTURAL) {
                if (message != null) status = message;
                return;
            }
        }
        // R11-01: ownedCheckpointBlocked must still allow CHECKPOINT/STRUCTURAL to arm
        // persistenceBlocked (flag is set before the arming call). Weaker reasons stay rejected.
        if (ownedCheckpointBlocked
                && next != PersistenceBlockReason.STRUCTURAL
                && next != PersistenceBlockReason.CHECKPOINT) {
            if (message != null) status = message;
            return;
        }
        persistenceBlocked = true;
        persistenceBlockReason = next;
        if (message != null) status = message;
    }
    void clearPersistenceBlock() {
        persistenceBlocked = false;
        persistenceBlockReason = PersistenceBlockReason.NONE;
    }

    /** U39: Undo success only clears temporary Undo/WAL-force blocks — never STRUCTURAL/CHECKPOINT/etc. */
    void clearUndoTempPersistenceBlock() {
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
    public int ownedCount() { return ownedCount; }
    public int pendingCount() { return pendingCount; }
    public int skippedCount() { return skippedCount; }
    public int conflictCount() { return conflictCount; }
    public boolean isPaused() { return userPaused; }
    public String anchorDescription() { return anchorDescription; }
    public BlockPos referenceAnchor() { return anchor; }
    public String referenceDimension() { return anchorDimension; }
    public boolean referenceLocked() { return anchorLocked; }
    public boolean referenceAbove() { return referenceAbove; }
    public void toggleReferenceAbove() { referenceAbove = !referenceAbove; }

    public void connect(MinecraftServer target, UUID playerId) {
        SU2MC.LOGGER.info("SU2MC connect() invoked: player={}, connected={}, busy={}, reconnectPhase={}, payloadKind={}, batchPersistPhase={}, undoRunning={}, worldLoaded={}, anchor={}, archiveWriteBlocked={}, persistenceBlocked={}",
                playerId, connected, busy, reconnectPhase, payloadKind, batchPersistPhase,
                undo.undoRunning || undo.undoRequested, worldLoaded, anchor, archiveWriteBlocked, persistenceBlocked);
        // ED-R05: CANCEL_FAILED recovery must work while still connected / with undo notice.
        if (payloadCancelPhase == PayloadCancelPhase.CANCEL_FAILED) {
            SU2MC.LOGGER.warn("SU2MC connect() blocked: payloadCancelPhase=CANCEL_FAILED; retrying cancel recovery");
            retryFailedPayloadCancelRecovery();
            return;
        }
        // R16-01: refuse gates that would abort AFTER demote must run BEFORE tearing down connected.
        if (undo.undoRunning || undo.undoRequested) {
            status="请等待撤销完成";
            SU2MC.LOGGER.warn("SU2MC connect() blocked: undo active (running={}, requested={})", undo.undoRunning, undo.undoRequested);
            return;
        }
        if (target.isDedicated()) {
            status = "预览版只支持本机单人世界";
            SU2MC.LOGGER.warn("SU2MC connect() blocked: dedicated server not supported");
            return;
        }
        // Allow manual reconnect to abandon a stuck/dead segmented bind upload (never drop undo).
        if (payloadParts != null) {
            if ("bind".equals(payloadKind)) {
                SU2MC.LOGGER.info("SU2MC connect(): cancelling stale segmented bind upload");
                cancelActivePayloadAwait("manual-reconnect", 1500L);
                busy = false;
                requestTicket = ++requestSerial;
                transportFailures = 0;
            } else {
                status = "撤销分段上传进行中，请稍候…";
                reconnectPlayerId = playerId;
                userConnectWanted = true;
                SU2MC.LOGGER.warn("SU2MC connect() deferred: active non-bind payloadKind={}", payloadKind);
                return;
            }
        }
        if (reconnectPhase == ReconnectPhase.WAIT_OLD_DISK_TASK) {
            status = "等待磁盘任务后连接…";
            reconnectPlayerId = playerId;
            userConnectWanted = true;
            SU2MC.LOGGER.warn("SU2MC connect() deferred: reconnectPhase=WAIT_OLD_DISK_TASK (diskIdle={}, activePersistence={}, pendingHops={}, batchPersistPhase={})",
                    diskIdleForReconnect(), activePersistence != null, hasPendingPersistenceHopsForServer(server), batchPersistPhase);
            return;
        }
        // Manual reconnect: force-cancel any stuck in-flight request or stale connected state
        // (never aborts active undo or pending disk persistence).
        if (forceInFlight() || batchPersistPhase != BatchEngine.BatchPersistPhase.IDLE) {
            reconnectPhase = ReconnectPhase.WAIT_OLD_DISK_TASK;
            reconnectPlayerId = playerId;
            userConnectWanted = true;
            status = "等待磁盘任务后重连…";
            SU2MC.LOGGER.warn("SU2MC connect() deferred: forceInFlight={}, batchPersistPhase={}", forceInFlight(), batchPersistPhase);
            return;
        }
        if (connected || busy || reconnectPhase != ReconnectPhase.IDLE) {
            SU2MC.LOGGER.info("SU2MC connect(): force-demoting prior state (connected={}, busy={}, reconnectPhase={})", connected, busy, reconnectPhase);
            beginForceRebindDemote("正在强制重新连接核心…");
            reconnectPhase = ReconnectPhase.IDLE;
            busy = false;
            transportFailures = 0;
            heartbeatLoop.resetBackoff();
        }
        try {
            // D3-R15: explicit connect intent survives Soft Hold mid-bind.
            userConnectWanted = true;
            automaticConnect = true;
            coreRecoveryFaulted = false;
            reconnectPhase = ReconnectPhase.RECONNECT_REQUESTED;
            reconnectPlayerId = playerId;
            prepareWorld(target, playerId);
            if (anchor == null) {
                reconnectPhase = ReconnectPhase.IDLE;
                automaticConnect = false;
                status = "请先设置模型参考点后再连接";
                SU2MC.LOGGER.warn("SU2MC connect() blocked: anchor is null after prepareWorld (worldLoaded={}, stateFile={})", worldLoaded, stateFile);
                ServerPlayerEntity player = target.getPlayerManager().getPlayer(playerId);
                if (player != null) notifyReference(player, status);
                return;
            }
            referencePlayer=playerId;
            // F03: never bind until prior disk work is idle.
            if (!diskIdleForReconnect()) {
                reconnectPhase = ReconnectPhase.WAIT_OLD_DISK_TASK;
                status = "等待上一存档磁盘任务结束后再连接…";
                SU2MC.LOGGER.warn("SU2MC connect() deferred: !diskIdleForReconnect (activePersistence={}, pendingHops={}, workerIdle={}, pendingResultWal={}, commitWalPhase={}, batchPersistPhase={}, undoBusy={}, undoExecPhase={})",
                        activePersistence != null, hasPendingPersistenceHopsForServer(server),
                        persistenceWorker == null || persistenceWorker.isShutdown() || persistenceWorker.isIdle(),
                        pendingResultWal.size(), commitWalPhase, batchPersistPhase,
                        undo.undoDiskBusy(), undo.undoExecPhase);
                return;
            }
            // D5-R02: prepareWorld may return early while gate is held — world not initialized.
            if (!worldLoaded || archiveWriteBlocked) {
                reconnectPhase = ReconnectPhase.WAIT_OLD_DISK_TASK;
                status = "存档尚未完成初始化，等待磁盘门后重试…";
                SU2MC.LOGGER.warn("SU2MC connect() deferred: worldLoaded={}, archiveWriteBlocked={}", worldLoaded, archiveWriteBlocked);
                return;
            }
            continueConnectAfterDiskIdle(target, playerId);
        } catch (Exception e) {
            // R16-01: demote already dropped connected — keep auto-retry so the click is not a one-way loss.
            reconnectPhase = ReconnectPhase.IDLE;
            status = "连接失败，将自动重试：" + concise(e);
            SU2MC.LOGGER.warn("SU2MC connect() threw exception: {}", concise(e), e);
            automaticConnect = true;
            userConnectWanted = true;
            if (referencePlayer == null) referencePlayer = playerId;
            nextConnect = System.currentTimeMillis() + 2000;
        }
    }

    /**
     * R16-01/R16-03: tear down a soft-demoted connection only after refuse gates passed.
     * Bumps generation so stale heartbeat callbacks cannot rewrite reachable on the new attempt.
     */
    private void beginForceRebindDemote(String message) {
        stopBackgroundHeartbeat();
        connected = false;
        reachable = false;
        generation++;
        requestTicket = ++requestSerial;
        nextPoll = 0;
        nextHeartbeat = 0;
        automaticConnect = true;
        userConnectWanted = true;
        status = message;
    }

    /**
     * D3-R13: Worker Future done ≠ business callback consumed.
     * Reconnect / pairing switch requires handle cleared, hops drained, and durable wrap-up safe.
     */

    boolean hasPendingPersistenceHopsForServer(MinecraftServer expected) {
        if (pendingPersistenceHops.isEmpty()) return false;
        for (PersistenceHop hop : pendingPersistenceHops) {
            if (hop == null) continue;
            if (isStalePersistenceHop(hop)) continue;
            if (expected != null && hop.target() != null && hop.target() != expected) continue;
            return true;
        }
        return false;
    }

    boolean isStalePersistenceHop(PersistenceHop hop) {
        if (hop == null) return true;
        if (hop.target() != null && server != null && hop.target() != server) return true;
        if (hop.context() == null) return true;
        return !hop.context().matches(currentPersistenceContext());
    }


    void requestBind() {
        if (anchor == null) {
            status = "请先设置模型参考点后再连接";
            automaticConnect = false;
            return;
        }
        if (!undo.flushPendingUndoOwnedWal()) {
            status = "撤销所有权尚未落盘，暂缓绑定：" + status;
            return;
        }
        // Oversized terminal: skip full owned serialization until owned size changes or bind succeeds.
        if (payloadOversized && payloadTerminalOwnedCount >= 0 && ownedCount == payloadTerminalOwnedCount) {
            automaticConnect = false;
            status = "模型数据超过 " + (MAX_PAYLOAD_BYTES / 1024 / 1024) + " MiB 上限，请点“清除”重置历史（不删方块）";
            return;
        }
        String ownedText = encodeOwnedArrayJson(owned);
        if (ownedText.getBytes(StandardCharsets.UTF_8).length > MAX_PAYLOAD_BYTES) {
            int cleared = owned.size();
            SU2MC.LOGGER.warn("SU2MC owned history ({} blocks) exceeded {} MiB cap; auto-clearing management history (world blocks untouched) and continuing bind",
                    cleared, MAX_PAYLOAD_BYTES / 1024 / 1024);
            owned.clear();
            ownedCount = 0;
            undo.undoBlocks.clear();
            undo.undoLogPending.clear();
            undo.undoCount = 0;
            undo.undoStamp = null;
            undo.resetUndoLog = false;
            undo.undoNotice = null;
            undo.undoReconcilePending = false;
            ownedCheckpointLsn = 0;
            durableAppliedLsn = 0;
            nextWalLsn = 1;
            completedBatchesSinceCheckpoint = 0;
            walBytesSinceCheckpoint = 0;
            payloadOversized = false;
            payloadSendTerminal = false;
            payloadTerminalOwnedCount = -1;
            WalDisk.deleteHistoryFilesKeepState(stateFile);
            try { writeState(null); } catch (IOException ignored) { /* best-effort metadata refresh */ }
            status = "历史超上限，已自动清理管理记录（方块不变），正在连接…";
            ServerPlayerEntity player = server != null && referencePlayer != null
                    ? server.getPlayerManager().getPlayer(referencePlayer) : null;
            if (player != null) {
                notifyReference(player, "已管理历史超上限，已自动清理管理记录（世界方块不变）并继续同步");
            }
            ownedText = "[]";
        }
        status = "正在连接本机服务…";
        if (ownedText.length() <= PAYLOAD_SOFT_LIMIT) {
            JsonObject hello = new JsonObject();
            hello.addProperty("world_id", worldId); hello.addProperty("dimension", dimension());
            hello.addProperty("session_id", session); hello.add("anchor", xyz(anchor));
            hello.add("owned", JsonParser.parseString(ownedText).getAsJsonArray());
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
    void putBuildHeight(JsonObject target) {
        if (level == null) return;
        target.addProperty("build_min_y", level.getBottomY());
        target.addProperty("build_max_y", level.getTopYInclusive());
    }

    void onBindSuccess(JsonObject reply) {
        reconnectPhase = ReconnectPhase.IDLE;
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
        startBackgroundHeartbeat();
        clearPayloadContext();
        payloadOversized = false;
        payloadSendTerminal = false;
        payloadTerminalOwnedCount = -1;
        checkCoreVersion(reply);
        if (reply.has("revoke_epoch")) revokeEpoch = reply.get("revoke_epoch").getAsInt();
        if (undo.undoEpochResync && undo.undoNotice != null) {
            undo.undoNotice.addProperty("epoch", revokeEpoch);
            undo.undoEpochResync = false;
        }
        bindCleanupPending = true;
                finishBindCleanup();
    }

    static String modVersion() {
        try {
            return FabricLoader.getInstance()
                    .getModContainer(SU2MC.MOD_ID)
                    .map(c -> c.getMetadata().getVersion().getFriendlyString())
                    .orElse(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    void checkCoreVersion(JsonObject reply) {
        if (reply == null || !reply.has("core_version") || !reply.get("core_version").isJsonPrimitive()) {
            return;
        }
        String coreVersion = reply.get("core_version").getAsString();
        String localVersion = modVersion();
        if (coreVersion == null || coreVersion.isBlank() || localVersion == null || localVersion.isBlank()) {
            return;
        }
        if (coreVersion.equals(localVersion)) {
            lastCoreVersionMismatch = null;
            return;
        }
        String key = coreVersion + "->" + localVersion;
        if (!key.equals(lastCoreVersionMismatch)) {
            lastCoreVersionMismatch = key;
            SU2MC.LOGGER.warn("SU2MC Core version {} does not match mod version {}; update JAR and RBZ together",
                    coreVersion, localVersion);
        }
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

    /** D5-R06: undo-scoped Core persist failure — same undo_id may retry without full recovery fault. */
    public static boolean isUndoCheckpointRecovery(String detail) {
        return isCoreRecoveryFailure(detail)
                && detail != null
                && detail.contains("Undo checkpoint failed");
    }

    /**
     * D5-R06 / 0.10.57: keep undo notice for identical-id retry; do not set {@link #coreRecoveryFaulted}.
     * Segmented undo: retain request_id / parts / commit meta and retry COMMIT (avoid PAYLOAD_UPLOAD_BUSY).
     * Other Recovery Required faults still use {@link #handleCoreRecoveryFailure}.
     */
    private boolean handleUndoCheckpointRecovery(String detail) {
        if (!isUndoCheckpointRecovery(detail)) return false;
        boolean keepSegmented = "undo".equals(payloadKind)
                && payloadParts != null && !payloadParts.isEmpty()
                && payloadCommit != null
                && payloadRequestId != null && !payloadRequestId.isBlank();
        if (keepSegmented) {
            // Parts already staged under this request_id — retry COMMIT only.
            payloadPartIndex = payloadParts.size();
            status = "撤销落盘恢复中，重试同一分段 COMMIT: " + detail;
        } else {
            if (payloadUndoNotice != null) {
                undo.undoNotice = payloadUndoNotice;
                payloadUndoNotice = null;
            }
            clearPayloadContext();
            status = "撤销落盘恢复中，将重试同一 undo_id: " + detail;
        }
        // Stay connected so tick can re-POST the same undo_id / COMMIT once Core flush succeeds.
        reachable = true;
        nextPoll = System.currentTimeMillis() + 2000;
        return true;
    }

    private boolean handleCoreRecoveryFailure(String detail) {
        if (!isCoreRecoveryFailure(detail)) return false;
        // D3-R16/R21: Core fault ≠ local txn fault — keep world/Owned/pending; allow drain; no auto-reconnect.
        connected = false;
        stopBackgroundHeartbeat();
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
            undo.undoNotice = payloadUndoNotice;
            payloadUndoNotice = null;
        }
        status = "Core 恢复失败，请通过面板重新绑定并同步选择: " + detail;
        return true;
    }


    /** ED-00B: abandon upload; next reconnect mints a new request_id (no same-identity loop). */






    ServerPlayerEntity prepareWorld(MinecraftServer target, UUID playerId) throws IOException {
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
        if (stateFile == null || !Objects.equals(stateFile, nextState)) {
            clearArchiveDeferredContinuations();
            walRecoveryBlocked = false;
            walRecoveryError = null;
            walQuarantinePath = null;
            ownedCheckpointBlocked = false;
            undo.undoNotice = null;
            undo.undoReconcilePending = false;
            undo.lastConfirmedUndoId = null;
        }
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
        commitWalPhase = BatchEngine.CommitWalPhase.NOT_WRITTEN;
        batchCommitMetaDurable = false;
        undo.pendingUndoOwnedWal.clear();
        undo.undoOwnedWalBlocked = false;
        undo.undoPersistPhase = UndoEngine.UndoPersistPhase.IDLE;
        owned.clear(); undo.undoBlocks.clear(); undo.undoLogPending.clear(); undo.resetUndoLog=false; undo.undoStamp=null; undo.undoCount=0; anchor=null; anchorLocked=false; undo.undoNotice=null; undo.undoReconcilePending=false; undo.undoNoticePersistedCount=0; undo.undoNoticeDirty=0; undo.undoNoticeFileCleanupPending=false; undo.undoNoticeCleanupUndoId=null; undo.openUndoPrepareKeys.clear(); undo.pendingOpenPrepareKeys=null; undo.pendingOpenResultKeys=null; undo.undoChunkOrder.clear(); undo.undoRemainingByChunk.clear(); undo.undoEpochResync=false; undo.lastConfirmedUndoId=null; pendingBatch=null; pendingRecovered=false; bindAfterRecovery=false; recoveryWalReplayed=false; recoveryFocusChunk=null; pendingResultWal.clear(); clearPayloadContext(); payloadUndoNotice=null; payloadOversized=false; payloadSendTerminal=false; payloadTerminalOwnedCount=-1;
        if (Files.exists(stateFile)) {
            JsonObject saved=JsonParser.parseString(Files.readString(stateFile)).getAsJsonObject();
            if (!saved.get("dimension").getAsString().equals(dimension())) throw new IOException("请回到首次绑定的维度");
            worldId=saved.get("world_id").getAsString();
            if (saved.has("anchor") && saved.get("anchor").isJsonArray())
                anchor = pos(saved.getAsJsonArray("anchor"));
            else
                anchor = null;
            userPaused=saved.has("paused") && saved.get("paused").getAsBoolean();
            anchorLocked=anchor != null && saved.has("anchor_locked") && saved.get("anchor_locked").getAsBoolean();
            lastImportEpoch = saved.has("import_epoch") ? saved.get("import_epoch").getAsInt() : 0;
            boolean stateHasUndoNotice=saved.has("undo_notice");
            if(stateHasUndoNotice) undo.undoNotice=saved.getAsJsonObject("undo_notice");
            boolean savedUndoReconcilePending=saved.has("undo_reconcile_pending")
                    && saved.get("undo_reconcile_pending").getAsBoolean();
            if(saved.has("last_confirmed_undo_id")) undo.lastConfirmedUndoId=saved.get("last_confirmed_undo_id").getAsString();
            long savedMetadataLsn = saved.has("owned_checkpoint_lsn")
                    ? saved.get("owned_checkpoint_lsn").getAsLong() : 0;
            // Prefer owned checkpoint file; empty owned map is a legal checkpoint (T02).
            boolean legacyOwnedMigration = false;
            OwnedCheckpoint.Loaded loadedCp = ownedCheckpoint.load();
            if (loadedCp.dualCorruptQuarantined()) {
                // J-03 / D10-01: primary (and bak if present) isolated — do not invent ownership.
                ownedCheckpointBlocked = true;
                blockPersistence(PersistenceBlockReason.CHECKPOINT, OwnedCheckpoint.CORRUPT_STATUS);
                SU2MC.LOGGER.error("SU2MC owned checkpoint quarantined; generation paused");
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
                    status = OwnedCheckpoint.CORRUPT_STATUS;
            }
            boolean needPostLoadCheckpoint = legacyOwnedMigration;
            // Ownership timeline: checkpoint → WAL deltas (incl. undo owned_delta) → undo journal UI/reconcile.
            // If lean state already recorded a recovery block, skip WAL parse — the journal may still be
            // mid-file corrupt or already quarantined, and re-enter must keep the fail-closed gate (T06).
            if (!walRecoveryBlocked && saved.has("pending")) {
                pendingBatch=saved.getAsJsonObject("pending").deepCopy();
                pendingRecovered=saved.has("pending_recovered") && saved.get("pending_recovered").getAsBoolean();
                if (saved.has("commit_durable") && saved.get("commit_durable").getAsBoolean())
                    commitWalPhase = BatchEngine.CommitWalPhase.DURABLE;
                else if (saved.has("commit_appended") && saved.get("commit_appended").getAsBoolean())
                    commitWalPhase = BatchEngine.CommitWalPhase.APPENDED;
                batchEngine.replayBatchWal(pendingBatch);
                recoveryWalReplayed=true;
                if(!pendingRecovered) {
                    pendingRecovered=batchEngine.recover(pendingBatch);
                    if(recoveryProgressed || pendingRecovered) batchEngine.checkpointBatch(pendingBatch);
                }
                if(pendingRecovered) {
                    // Seal happens when pending is cleared (recoverOwnershipTick / bind cleanup).
                    needPostLoadCheckpoint = true;
                    recoveryFocusChunk=null;
                }
            } else if (!walRecoveryBlocked && Files.isRegularFile(batchWalFile())) {
                // Committed-history WAL may exist without pending — replay owned deltas then compact.
                batchEngine.replayBatchWal(null);
                needPostLoadCheckpoint = true;
            }
            if(saved.has("undo")) {
                JsonObject undoMeta=saved.getAsJsonObject("undo"); undo.undoStamp=undoMeta.get("stamp").getAsString();
                String savedStamp=undo.undoStamp;
                if(undoMeta.has("log")) {
                    Path log=stateFile.resolveSibling("su2mc-undo.jsonl");
                    if(!Files.isRegularFile(log)) throw new IOException("撤销记录文件缺失");
                    readJournal(log,row->{
                        if(row.has("stamp")) { undo.undoStamp=row.get("stamp").getAsString(); undo.undoBlocks.clear(); }
                        else if(row.has("remove")) undo.undoBlocks.remove(pos(row.getAsJsonArray("remove")));
                        else { String id=row.get("block").getAsString(); if(ALLOWED.contains(id)) undo.undoBlocks.put(pos(row.getAsJsonArray("pos")),id); }
                    });
                    // Belt-and-suspenders for pre-2.3b.2 undo journals without owned_delta WAL rows.
                    if(savedStamp.equals(undo.undoStamp) && undoMeta.has("checkpoint"))
                        undo.reconcileUndoOwnership(log,undoMeta.get("checkpoint").getAsLong());
                } else {
                    undo.resetUndoLog=true; JsonObject header=new JsonObject(); header.addProperty("stamp",undo.undoStamp); undo.undoLogPending.add(header);
                    for(var element:undoMeta.getAsJsonArray("blocks")) {
                        var row=element.getAsJsonObject(); String id=row.get("block").getAsString();
                        if(!ALLOWED.contains(id)) continue;
                        undo.undoBlocks.put(pos(row.getAsJsonArray("pos")),id); undo.undoLogPending.add(row.deepCopy());
                    }
                }
                undo.undoCount=undo.undoBlocks.size();
            }
            undo.loadUndoNotice(stateHasUndoNotice);
            // Quarantine may clear undo.undoNotice while leaving reconcile pending across restarts.
            if (savedUndoReconcilePending) undo.undoReconcilePending = true;
            // U13/U14: rebuild from durable RESULT; seed cross-tick recovery (no early COMMIT).
            if (!walRecoveryBlocked) undo.seedUndoRecoveryFromWal();
            // R13-01: never promote READY_TO_SEND after WAL fail-closed (seed quarantine path).
            if (walRecoveryBlocked) undo.freezeUndoNoticeSend();
            if (undo.undoNotice != null && undo.undoPersistPhase == UndoEngine.UndoPersistPhase.IDLE
                    && !undo.undoRecoveryActive && undo.undoRecoveryQueue.isEmpty()
                    && !walRecoveryBlocked)
                undo.undoPersistPhase = UndoEngine.UndoPersistPhase.READY_TO_SEND;
            // Only after pending + WAL + undo recovery: migrate legacy owned / compact history.
            // D10-01: never rewrite a fresh primary while owned checkpoint is fail-closed.
            if (needPostLoadCheckpoint && !walRecoveryBlocked && !ownedCheckpointBlocked)
                maybeOwnedCheckpoint(true);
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
            String blockMsg;
            if (walRecoveryBlocked && walRecoveryError != null && !walRecoveryError.isBlank())
                blockMsg = walRecoveryError;
            else if (ownedCheckpointBlocked)
                blockMsg = OwnedCheckpoint.CORRUPT_STATUS;
            else
                blockMsg = "存档恢复未完成，生成已阻断";
            blockPersistence(PersistenceBlockReason.STRUCTURAL, blockMsg);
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

    /** Clear the model reference point after the client confirm dialog. */
    public void clearReference(MinecraftServer target, UUID playerId) {
        try {
            ServerPlayerEntity player = prepareWorld(target, playerId);
            if (!worldLoaded) throw new IOException(status != null ? status : "存档尚未初始化");
            if (anchor == null) {
                status = "参考点尚未设置";
                notifyReference(player, status);
                return;
            }
            if (anchorLocked) throw new IOException("参考点已锁定，请先解锁");
            // R17-01: all rejection gates BEFORE cancelling any active payload; never cancel segmented undo.
            if (undo.undoNotice != null || "undo".equals(payloadKind) || payloadUndoNotice != null)
                throw new IOException("请等待上一份撤销确认后再清除参考点");
            if (undo.undoRunning || undo.undoRequested || batch != null || ack != null
                    || reverseScanning || reverseUpload != null)
                throw new IOException("当前批次尚未完成，请稍后重试");
            if (forceInFlight() || batchPersistPhase != BatchEngine.BatchPersistPhase.IDLE)
                throw new IOException("当前磁盘持久化尚未完成，请稍后重试");
            if (busy && connected) throw new IOException("当前请求尚未完成，请稍后重试");
            // Explicit user clear abandons only a stuck segmented bind (never undo).
            if (payloadParts != null && "bind".equals(payloadKind)) cancelActivePayload("clear-reference");
            if (busy && !connected) {
                requestTicket = ++requestSerial;
                busy = false;
            }
            if (busy) throw new IOException("当前请求尚未完成，请稍后重试");
            BlockPos previous = anchor;
            boolean previousLocked = anchorLocked;
            String oldSession = session;
            int oldPort = port;
            String oldToken = token;
            anchor = null;
            anchorLocked = false;
            stopBackgroundHeartbeat();
            connected = false;
            reachable = false;
            automaticConnect = false;
            userConnectWanted = false;
            parkedWantedConnect = false;
            bindAfterRecovery = false;
            bindCleanupPending = false;
            reverseSentId = null;
            reverseSentAtMs = 0L;
            reverseRetryCount = 0;
            reconnectPhase = ReconnectPhase.IDLE;
            clearConfirmedPairingSnapshot();
            pendingCount = 0;
            conflictCount = 0;
            skippedCount = 0;
            transportFailures = 0;
            requestTicket = ++requestSerial;
            releaseImportChunk();
            generation++;
            invalidateActivePersistence();
            busy = false;
            // Clear historical owned/undo/WAL state so the next reference starts 100% fresh
            // (blocks already placed in the world remain untouched and protected as non-air).
            owned.clear();
            ownedCount = 0;
            ownedCheckpointLsn = 0;
            durableAppliedLsn = 0;
            nextWalLsn = 1;
            completedBatchesSinceCheckpoint = 0;
            walBytesSinceCheckpoint = 0;
            batchWalDirty = false;
            pendingBatch = null;
            pendingRecovered = false;
            undo.undoBlocks.clear();
            undo.undoCount = 0;
            undo.undoLogPending.clear();
            undo.resetUndoLog = false;
            undo.undoStamp = null;
            worldId = UUID.randomUUID().toString();
            java.util.List<String> failedDeletes = stateFile != null
                    ? WalDisk.deleteArchiveFilesForFreshSession(stateFile)
                    : java.util.List.of();
            updateAnchorDescription();
            // R17-02 / R18-01: bounded retry notify Core and surface failure to player.
            notifyCoreUnbindAsync(target, playerId, oldSession, oldPort, oldToken);
            if (!failedDeletes.isEmpty()) {
                SU2MC.LOGGER.warn("SU2MC clearReference failed to delete archive file(s): {}", failedDeletes);
                status = "参考点已清除，但部分历史文件删除失败（" + String.join(", ", failedDeletes) + "）；重进世界可能残留旧记录";
            } else {
                status = "参考点与历史记录已清除（世界已有方块保留）；请重新设点后连接";
            }
            notifyReference(player, status);
        } catch (Exception e) {
            status = "参考点清除失败：" + concise(e);
            ServerPlayerEntity player = target.getPlayerManager().getPlayer(playerId);
            if (player != null) notifyReference(player, status);
        }
    }

    private void notifyCoreUnbindAsync(MinecraftServer target, UUID playerId, String oldSession, int oldPort, String oldToken) {
        if (oldSession == null || oldPort <= 0 || oldToken == null) return;
        JsonObject unbindBody = new JsonObject();
        unbindBody.addProperty("session_id", oldSession);
        int expectedGeneration = generation;
        CompletableFuture.runAsync(() -> {
            Exception lastError = null;
            for (int attempt = 0; attempt < 3; attempt++) {
                try {
                    sendHttp(URI.create("http://127.0.0.1:" + oldPort + "/v1/unbind"),
                            oldToken, unbindBody, 5, true);
                    return;
                } catch (Exception e) {
                    lastError = e;
                    if (attempt < 2) {
                        try { Thread.sleep(1000L); }
                        catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }
            }
            String errText = concise(lastError);
            SU2MC.LOGGER.warn("SU2MC /v1/unbind failed after 3 attempts: {}", errText);
            runOnServerQuietly(target, () -> {
                if (generation != expectedGeneration || connected) return;
                status = "核心未确认旧绑定解除（" + errText + "）；重新连接后将自动同步新状态";
                ServerPlayerEntity p = target.getPlayerManager().getPlayer(playerId);
                if (p != null) notifyReference(p, status);
            });
        }, cancelIo);
    }

    private void setReference(MinecraftServer target, ServerPlayerEntity player, BlockPos selected) throws IOException {
        if(target!=server || player==null) throw new IOException("世界已变化，请重试");
        if (!level.isInBuildLimit(selected) || !level.getWorldBorder().contains(selected)) throw new IOException("坐标超出世界边界");
        if (selected.equals(anchor)) {
            notifyReference(player,"模型参考点已确定："+format(selected));
            if (!connected) { automaticConnect=true; referencePlayer=player.getUuid(); nextConnect=0; }
            return;
        }
        // R17-01: all rejection gates BEFORE cancelling any active payload; never cancel segmented undo.
        if (undo.undoNotice != null || "undo".equals(payloadKind) || payloadUndoNotice != null)
            throw new IOException("请等待上一份撤销确认后再移动参考点");
        if (undo.undoRunning || undo.undoRequested || batch != null || ack != null
                || reverseScanning || reverseUpload != null)
            throw new IOException("当前批次尚未完成，请稍后重试");
        if (forceInFlight() || batchPersistPhase != BatchEngine.BatchPersistPhase.IDLE)
            throw new IOException("当前磁盘持久化尚未完成，请稍后重试");
        if (busy && connected) throw new IOException("当前批次尚未完成，请稍后重试");
        // Explicit set abandons only a stuck segmented bind (never undo).
        if (payloadParts != null && "bind".equals(payloadKind)) cancelActivePayload("set-reference");
        if (busy && !connected) {
            requestTicket = ++requestSerial;
            busy = false;
        }
        if (busy) throw new IOException("当前批次尚未完成，请稍后重试");
        String oldSession = session;
        int oldPort = port;
        String oldToken = token;
        BlockPos previous=anchor; anchor=selected.toImmutable();
        try { saveWorldMetadata(); } catch(IOException e) { anchor=previous; throw e; }
        reverseSentId = null;
        reverseSentAtMs = 0L;
        stopBackgroundHeartbeat();
        connected=false; reachable=false; generation++; invalidateActivePersistence(); busy=false; updateAnchorDescription();
        // R17-02: notify Core to drop stale anchor/reverse state before re-binding at the new anchor.
        notifyCoreUnbindAsync(target, player.getUuid(), oldSession, oldPort, oldToken);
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
        if(undo.undoRunning || undo.undoRequested) { status="正在撤销，请等待完成"; return; }
        if(undo.undoNotice != null) { status="撤销尚未完成对账，无法恢复生成"; return; }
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
                else if (!batchChunkOrder.isEmpty()) batchEngine.maybeSyncImportWindow(batchChunkOrder.getFirst(), true);
                else syncImportChunkAlias();
            }
            case WAL_FORCE -> {
                clearPersistenceBlock();
                status = "正在重试 WAL force…";
                if (batchPersistPhase == BatchEngine.BatchPersistPhase.FORCE_RETRY_PENDING) batchEngine.retryPendingForce();
            }
            case WAL_APPEND -> {
                clearPersistenceBlock();
                status = "正在重试 WAL 追加…";
                if (batchPersistPhase == BatchEngine.BatchPersistPhase.BEGIN_PENDING) batchEngine.retryPendingBegin();
                else if (batchPersistPhase == BatchEngine.BatchPersistPhase.FORCE_RETRY_PENDING) batchEngine.retryPendingForce();
            }
            case CHECKPOINT -> {
                status = "正在重试检查点维护…";
                retryCheckpointMaintenance();
            }
            case METADATA_CLEAR -> {
                status = "正在重试清除 pending 元数据…";
                try {
                    batchEngine.finishBatchMetadataAndAck();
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
        if (batchPersistPhase == BatchEngine.BatchPersistPhase.CHECKPOINT_PENDING || forceInFlight()) {
            status = "检查点仍在进行中…";
            return;
        }
        try {
            status = "正在异步重试检查点维护…";
            // Do not clear pending/block here — only after Worker success (noteCheckpointMaintenanceSucceeded).
            writeOwnedCheckpoint();
        } catch (IOException e) {
            // K01: never leave a dead CHECKPOINT_PENDING that blocks all future retries.
            if (batchPersistPhase == BatchEngine.BatchPersistPhase.CHECKPOINT_PENDING)
                batchPersistPhase = BatchEngine.BatchPersistPhase.IDLE;
            checkpointMaintenancePending = true;
            checkpointMaintenanceError = concise(e);
            checkpointRetryFailures++;
            nextCheckpointRetryAt = now + checkpointRetryBackoffMs();
            blockPersistence(PersistenceBlockReason.CHECKPOINT,
                    "检查点维护重试失败，已暂停：" + checkpointMaintenanceError);
        }
    }

    long checkpointRetryBackoffMs() {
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

    public void shutdownExecutors() {
        long started = System.nanoTime();
        clientStopping = true;
        stopBackgroundHeartbeat();
        heartbeatLoop.shutdownNow();
        io.shutdownNow();
        cancelIo.shutdownNow();
        boolean serverActive = server != null;
        // When a singleplayer world is still open, SERVER_STOPPING (stop()) owns PersistenceWorker teardown
        // on the Server thread; shutting it down here avoids cross-thread races while keeping title-screen exit clean.
        if (!serverActive) {
            PersistenceWorker worker = persistenceWorker;
            if (worker != null) {
                worker.shutdownGracefully(500);
                persistenceWorker = null;
            }
        }
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        SU2MC.LOGGER.info("SU2MC CLIENT_STOPPING finished in {} ms (serverActive={})", elapsedMs, serverActive);
    }

    /**
     * S-1: submit to cancelIo when alive; otherwise a one-shot daemon thread.
     * Must never throw RejectedExecutionException into Fabric lifecycle hooks.
     */
    void runBestEffortOnCancelIo(Runnable task) {
        if (task == null) return;
        if (!cancelIo.isShutdown()) {
            try {
                cancelIo.execute(task);
                return;
            } catch (RejectedExecutionException ignored) {
                // Fall through to one-shot thread.
            }
        }
        Thread fallback = new Thread(task, "su2mc-http-cancel-exit");
        fallback.setDaemon(true);
        fallback.start();
    }

    public void stop(MinecraftServer target) {
        if (target != server) return;
        long stopStarted = System.nanoTime();
        SU2MC.LOGGER.info("SU2MC SERVER_STOPPING start (clientStopping={}, owned={})", clientStopping, owned.size());
        // Best-effort Core unbind only — never delete owned/state/WAL here.
        // Deleting the archive on clean exit broke E25-10 (and real re-enter): prepareWorld
        // must restore ownership after leave/rejoin. Fresh wipe stays on clearReference.
        String exitSession = session;
        int exitPort = port;
        String exitToken = token;
        releaseImportChunk();
        reverseScanning=false; reverseBlocks=null; reverseUpload=null; reverseSentId=null;
        // C08/D01/D02: bump generation, invalidate active handle, drain worker Futures.
        generation++;
        invalidateActivePersistence();
        persistBackpressured = false;
        batchPersistPhase = BatchEngine.BatchPersistPhase.IDLE;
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
                if (gatePath != null) {
                    WalDisk.cleanTempJunk(gatePath);
                    ArchiveDiskGate.release(gatePath, old);
                }
                archiveWriteBlocked = false;
            }
            persistenceWorker = null;
        }
        if (exitSession != null && exitPort > 0 && exitToken != null) {
            JsonObject unbindBody = new JsonObject();
            unbindBody.addProperty("session_id", exitSession);
            // S-1: CLIENT_STOPPING may have already shutdownNow(cancelIo). Never let
            // RejectedExecutionException escape SERVER_STOPPING and abort vanilla close.
            runBestEffortOnCancelIo(() -> {
                try {
                    sendHttp(URI.create("http://127.0.0.1:" + exitPort + "/v1/unbind"),
                            exitToken, unbindBody, 2, true);
                } catch (Exception ignored) {
                    // World is closing; Core may already be offline.
                }
            });
        }
        stopBackgroundHeartbeat();
        connected = false; reachable = false; busy = false; userPaused = false; persistenceBlocked = false; persistenceBlockReason=PersistenceBlockReason.NONE; checkpointMaintenancePending=false; checkpointMaintenanceError=null; bindCleanupPending=false; pendingRecovered=false; bindAfterRecovery=false; recoveryWalReplayed=false; recoveryFocusChunk=null; transportFailures=0;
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
        undo.pendingUndoOwnedWal.clear();
        undo.undoOwnedWalBlocked = false;
        undo.undoPersistPhase = UndoEngine.UndoPersistPhase.IDLE;
        commitWalPhase = BatchEngine.CommitWalPhase.NOT_WRITTEN;
        batchCommitMetaDurable = false;
        // The write-ahead journal already describes an unfinished batch.
        server = null; level = null; batch = null; ack = null; pendingBatch=null;
        worldLoaded=false; anchor=null; anchorDimension=null; anchorLocked=false; lastImportEpoch=0; updateAnchorDescription();
        automaticConnect=false; referencePlayer=null;
        owned.clear(); ownedCount = 0; undo.undoLogPending.clear(); undo.resetUndoLog=false;
        undo.undoBlocks.clear(); undo.undoCount=0; undo.undoRunning=false; undo.undoRequested=false; undo.undoIterator=null;
        undo.undoWorkQueue.clear(); undo.undoCurrent=null;
        undo.undoRecoveryQueue.clear(); undo.undoRecoveryActive=false; undo.undoForceOnlyPending=false;
        undo.pendingUndoResultRows = new ArrayList<>();
        undo.pendingUndoWalBytes = null;
        undo.undoActiveGroup = new ArrayList<>();
        undo.undoExecPhase = UndoEngine.UndoExecPhase.IDLE;
        undo.undoCommitPhase = UndoEngine.UndoCommitPhase.NOT_WRITTEN;
        undo.undoForceSuccessPhase = UndoEngine.UndoExecPhase.IDLE;
        undo.pendingUndoForceRange = WalGroupRange.empty();
        undo.undoChunkOrder.clear();
        undo.undoRemainingByChunk.clear();
        undo.openUndoPrepareKeys.clear();
        undo.pendingOpenPrepareKeys = null;
        undo.pendingOpenResultKeys = null;
        pendingCount = 0;
        conflictCount = 0;
        skippedCount = 0;
        canUndoSnapshot = false;
        syncInProgressSnapshot = false;
        status = "世界已关闭 · 重新进入后连接";
        SU2MC.LOGGER.info("SU2MC SERVER_STOPPING finished in {} ms",
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stopStarted));
    }

    /**
     * Bound dimension check — compare the player's world to {@link #anchorDimension}.
     * Never retarget {@link #level} to the player's current world.
     */
    boolean playerInBoundDimension(ServerPlayerEntity player) {
        if (player == null) return false;
        String playerDim = player.getEntityWorld().getRegistryKey().getValue().toString();
        if (anchorDimension != null && !anchorDimension.isEmpty())
            return anchorDimension.equals(playerDim);
        return level != null && player.getEntityWorld() == level;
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
                undo.undoNotice = payloadUndoNotice;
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
     * D3-R12 / D5-R03: publish confirmed pairing at the safe boundary.
     * {@link #continueConnectAfterDiskIdle} must cancel with the old identity first, then call this
     * (or set port/token after {@link #clearConfirmedPairingSnapshot()}).
     */
    void applyConfirmedPairingSwitch() {
        if (!pairingSwitchPending) return;
        if (confirmedPairingPort > 0 && confirmedPairingToken != null) {
            port = confirmedPairingPort;
            token = confirmedPairingToken;
        }
        clearConfirmedPairingSnapshot();
    }

    /** D5-R07: drop confirmed snapshot without publishing credentials. */
    void clearConfirmedPairingSnapshot() {
        pairingSwitchPending = false;
        confirmedPairingPort = 0;
        confirmedPairingToken = null;
    }

    /** D5-R03: confirmed pairing identity for bind (0/null if none). */
    int confirmedPairingPort() { return confirmedPairingPort; }
    String confirmedPairingToken() { return confirmedPairingToken; }
    boolean pairingSwitchPending() { return pairingSwitchPending; }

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
        if (clientStopping || target != server) return;
        long bridgeTickStarted = System.nanoTime();
        bridgeTickSeq++;
        try {
            tickBody(target);
        } finally {
            canUndoSnapshot = undo.canUndo();
            syncInProgressSnapshot = computeSyncInProgress();
            long elapsed = System.nanoTime() - bridgeTickStarted;
            perf.recordNanos(McPerfStats.BRIDGE_TICK, elapsed);
            double ms = elapsed / 1_000_000.0;
            if (perf.enabled() && ms >= 10.0) {
                perf.noteSlowTick("bridge_tick", ms,
                        undo.undoExecPhase != UndoEngine.UndoExecPhase.IDLE ? "undo=" + undo.undoExecPhase : null,
                        slowTickContext(String.valueOf(undo.undoExecPhase), null, -1, -1));
            }
        }
    }

    private void tickBody(MinecraftServer target) {
        // S-6: HTTP completion resets busy on the server thread; if that callback never
        // runs (tick stalled / cancelled ticket), free the single-flight gate.
        if (busy && busySinceMs > 0L) {
            long stuckMs = System.currentTimeMillis() - busySinceMs;
            if (stuckMs > 90_000L) {
                SU2MC.LOGGER.warn("SU2MC busy watchdog: clearing stuck busy after {}ms", stuckMs);
                busy = false;
                busySinceMs = 0L;
                nextPoll = 0L;
            }
        }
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
                && batchWalDirty && !forceInFlight() && !undo.undoDiskBusy() && batch == null && ack == null)
            batchEngine.scheduleForceBatchWalAsync();
        // C02: retry undo persistence by phase before any Core undo send.
        if (allowsPersistenceDrain()) {
            if (undo.undoPersistPhase != UndoEngine.UndoPersistPhase.IDLE
                    && undo.undoPersistPhase != UndoEngine.UndoPersistPhase.READY_TO_SEND) {
                undo.advanceUndoPersist();
            } else if (undo.undoOwnedWalBlocked || !undo.pendingUndoOwnedWal.isEmpty()) {
                if (undo.undoPersistPhase == UndoEngine.UndoPersistPhase.IDLE)
                    undo.undoPersistPhase = UndoEngine.UndoPersistPhase.OWNED_WAL_PENDING;
                undo.advanceUndoPersist();
            }
        }
        if(connected && bindCleanupPending) {
            if(System.currentTimeMillis()>=nextBindCleanup) finishBindCleanup();
            if (undo.undoExecBusy()) undo.undoTick();
            keepAlive();
            return;
        }
        if (undo.undoExecBusy()) {
            // undoTick self-gates world mutations under soft hold; FORCE retries still run.
            undo.undoTick();
            keepAlive();
            return;
        }
        if (reverseScanning) scanReverseTick();
        // ED-R01/R02: cancel recovery owns the tick — never send payload parts until IDLE.
        if (payloadCancelPhase != PayloadCancelPhase.IDLE) {
            if (!busy && System.currentTimeMillis() >= nextPairingCheck) {
                nextPairingCheck = System.currentTimeMillis() + 3000;
                if (pairingRedirected("核心服务已更新，正在自动重新连接…")) {
                    if (payloadUndoNotice != null) { undo.undoNotice = payloadUndoNotice; payloadUndoNotice = null; }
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
                    if (payloadUndoNotice != null) { undo.undoNotice = payloadUndoNotice; payloadUndoNotice = null; }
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
            batchEngine.drainPendingBatchPersistence();
        }
        // G03: disk handoff after drain — ordinary !connected early-return still later.
        if (reconnectPhase == ReconnectPhase.WAIT_OLD_DISK_TASK && server != null && reconnectPlayerId != null) {
            // D5-R07: accumulate pairingRedirected votes while disconnected (not only when connected).
            if (!busy && System.currentTimeMillis() >= nextPairingCheck) {
                nextPairingCheck = System.currentTimeMillis() + 3000;
                pairingRedirected("核心服务已更新，正在自动重新连接…");
            }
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
            if (diskIdleForReconnect() && System.currentTimeMillis() >= nextWaitDiskRetryMs) {
                try {
                    // H01 / D5-R02: archive may have been skipped while the old Worker held the disk gate.
                    if (!worldLoaded || archiveWriteBlocked) {
                        prepareWorld(server, reconnectPlayerId);
                        if (!worldLoaded || archiveWriteBlocked) {
                            nextWaitDiskRetryMs = System.currentTimeMillis() + 500;
                            keepAlive();
                            return;
                        }
                    }
                    // D5-R03: continueConnect consumes confirmed pairing snapshot (do not clear here).
                    continueConnectAfterDiskIdle(server, reconnectPlayerId);
                    if (reconnectPhase == ReconnectPhase.WAIT_OLD_DISK_TASK) {
                        nextWaitDiskRetryMs = System.currentTimeMillis() + 500;
                    } else {
                        nextWaitDiskRetryMs = 0;
                    }
                } catch (Exception e) {
                    // R16-01: keep auto-retry after a demoted/reminted connect attempt fails mid-WAIT.
                    reconnectPhase = ReconnectPhase.IDLE;
                    pairingSwitchPending = false;
                    automaticConnect = true;
                    userConnectWanted = true;
                    nextConnect = System.currentTimeMillis() + 2000;
                    status = "连接失败，将自动重试：" + concise(e);
                    SU2MC.LOGGER.warn("SU2MC connection preflight failed: {}", status);
                }
            }
            keepAlive();
            return;
        }
        // J03: async maintenance retry with backoff — does not require canGenerate.
        if (checkpointMaintenancePending && !userPaused && !forceInFlight()
                && batchPersistPhase != BatchEngine.BatchPersistPhase.CHECKPOINT_PENDING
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
                        if(!batchEngine.acceptBatch(next)) return;
                        connected=true; automaticConnect=false; ack=null;
                        startBackgroundHeartbeat();
                        // D3-R17: batch retired after Core accepts ACK — reset local commit terminal.
                        if(next.get("type").getAsString().equals("idle")) {
                            batch=null;
                            commitWalPhase = BatchEngine.CommitWalPhase.NOT_WRITTEN;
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
        boolean undoOutstanding = undo.undoReconcilePending;
        if (batch != null && ack == null && canGenerate() && !undoOutstanding
                && batchPersistPhase != BatchEngine.BatchPersistPhase.FORCE_RETRY_PENDING
                && batchPersistPhase != BatchEngine.BatchPersistPhase.BEGIN_PENDING)
            batchEngine.applyTick();
        if (busy || System.currentTimeMillis() < nextPoll) return;
        if (reverseScanning) { keepAlive(); return; }
        if (reverseUpload!=null) {
            request("/v1/reverse",reverseUpload,reply->{
                reverseSentId=reply.get("job_id").getAsString();
                reverseSentAtMs=System.currentTimeMillis();
                reverseUpload=null;
                reverseRetryCount=0;
                reverseStatus="已发送："+reply.getAsJsonObject("stats").get("merged_faces").getAsInt()+" 个合并面，等待 SketchUp 接收";
            });
            return;
        }
        if (undo.undoNoticeFileCleanupPending) {
            undo.tryRetryUndoNoticeFileCleanup();
        }
        if (undo.undoNotice != null && payloadKind == null && !payloadOversized && !payloadSendTerminal) {
            // R13-01: WAL / owned fail-closed freezes notice send (Core must not ACK quarantined undo).
            if (walRecoveryBlocked || ownedCheckpointBlocked) {
                undo.freezeUndoNoticeSend();
                keepAlive();
                return;
            }
            // C02: only READY_TO_SEND may hit /v1/undo — never send while a persist phase is open.
            if (undo.undoPersistPhase != UndoEngine.UndoPersistPhase.READY_TO_SEND
                    && undo.undoPersistPhase != UndoEngine.UndoPersistPhase.IDLE) {
                if (!undo.advanceUndoPersist()) {
                    status = "撤销持久化未完成，暂缓通知 Core：" + status;
                    keepAlive();
                    return;
                }
            }
            if (undo.undoPersistPhase == UndoEngine.UndoPersistPhase.IDLE
                    && (undo.undoOwnedWalBlocked || !undo.pendingUndoOwnedWal.isEmpty() || undo.undoNoticeDirty > 0)) {
                undo.undoPersistPhase = UndoEngine.UndoPersistPhase.OWNED_WAL_PENDING;
                if (!undo.advanceUndoPersist()) {
                    status = "撤销所有权尚未落盘，暂缓通知 Core：" + status;
                    keepAlive();
                    return;
                }
            }
            if (undo.undoPersistPhase != UndoEngine.UndoPersistPhase.READY_TO_SEND
                    && undo.undoPersistPhase != UndoEngine.UndoPersistPhase.IDLE) {
                keepAlive();
                return;
            }
            JsonArray noticePositions = undo.undoNotice.has("positions") ? undo.undoNotice.getAsJsonArray("positions") : null;
            if (noticePositions == null || noticePositions.isEmpty()) {
                undo.clearUndoNotice();
            } else {
                // U31: production READY_TO_SEND / COMMIT path must not send until COMMIT is DURABLE.
                if (undo.undoCommitPhase != UndoEngine.UndoCommitPhase.DURABLE
                        && (undo.undoExecPhase == UndoEngine.UndoExecPhase.READY_TO_SEND
                        || undo.undoExecPhase == UndoEngine.UndoExecPhase.COMMIT_PENDING
                        || undo.undoPersistPhase == UndoEngine.UndoPersistPhase.READY_TO_SEND)) {
                    if (undo.undoExecPhase == UndoEngine.UndoExecPhase.READY_TO_SEND
                            || undo.undoExecPhase == UndoEngine.UndoExecPhase.COMMIT_PENDING) {
                        undo.undoExecPhase = UndoEngine.UndoExecPhase.COMMIT_PENDING;
                        if (undo.undoPersistPhase == UndoEngine.UndoPersistPhase.READY_TO_SEND
                                || undo.undoPersistPhase == UndoEngine.UndoPersistPhase.IDLE)
                            undo.undoPersistPhase = UndoEngine.UndoPersistPhase.NOTICE_PENDING;
                        undo.advanceUndoPersist();
                    }
                    keepAlive();
                    return;
                }
                JsonObject notice=undo.undoNotice.deepCopy();
            notice.addProperty("session_id",session);
                if (undo.undoEpochResync) notice.addProperty("epoch", revokeEpoch);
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
                request("/v1/undo",notice,reply->undo.confirmUndoFromCore(reply, notice));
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
                if(!batchEngine.acceptBatch(next)) return;
                ack=null; ackFailures=0;
                if(next.get("type").getAsString().equals("idle")) {
                    batch=null;
                    commitWalPhase = BatchEngine.CommitWalPhase.NOT_WRITTEN;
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

    boolean needsOwnershipRecovery() {
        if (walRecoveryBlocked) return true;
        return batch == null
                && pendingBatch != null
                && BatchEngine.hasModernJournal(pendingBatch)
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
                batchEngine.replayBatchWal(pendingBatch);
                recoveryWalReplayed = true;
            }
            if (walRecoveryBlocked) return;
            pendingRecovered = batchEngine.recover(pendingBatch);
            if (recoveryProgressed) batchEngine.checkpointBatch(pendingBatch);
            if (pendingRecovered) {
                if (batch == null) {
                    batchEngine.sealRecoveredBatch(pendingBatch);
                    batchEngine.clearCommittedBatch();
                    pendingBatch = null;
                    pendingRecovered = false;
                    recoveryFocusChunk = null;
                    recoveryWalReplayed = false;
                    // R11-01: owned fail-closed must not throw into blockWalRecovery.
                    if (!ownedCheckpointBlocked) maybeOwnedCheckpoint(true);
                }
                if (ownedCheckpointBlocked) {
                    blockPersistence(PersistenceBlockReason.CHECKPOINT, OwnedCheckpoint.CORRUPT_STATUS);
                    status = OwnedCheckpoint.CORRUPT_STATUS;
                } else if (!walRecoveryBlocked) {
                    status = paused() ? "所有权恢复完成（已暂停）" : "所有权恢复完成";
                }
                if (bindAfterRecovery && !connected && !busy) {
                    nextConnect = System.currentTimeMillis() + 2000;
                    requestBind();
                } else if (connected && !busy) {
                    requestBind(); // push final owned to Core
                }
            } else if (!walRecoveryBlocked) {
                // R13-03: length/structure block must keep fail-closed text, not 「正在认领」.
                status = paused() ? "正在认领未完成所有权（已暂停）" : "正在认领未完成所有权";
            }
        } catch (IOException e) {
            // Gate / in-flight Worker contention is transient — do not quarantine the WAL (F02).
            if (isTransientArchiveIoFailure(e)) {
                blockPersistence(PersistenceBlockReason.OTHER, concise(e));
                return;
            }
            // R12-01: only typed owned-corrupt refusals map to CHECKPOINT — never any IOException
            // while ownedCheckpointBlocked (disk full / WAL faults must still surface).
            if (isOwnedCheckpointCorruptFailure(e)) {
                blockPersistence(PersistenceBlockReason.CHECKPOINT, OwnedCheckpoint.CORRUPT_STATUS);
                return;
            }
            blockWalRecovery("所有权恢复失败，已暂停：" + concise(e));
        }
    }

    /**
     * Claim or reclaim the archive gate when the previous holder has terminated.
     * Does not steal from idle/shutdown-in-progress holders (F02).
     */
    boolean tryRefreshArchiveGate() {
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
        // Core lease is maintained by startBackgroundHeartbeat() — not gated by busy or
        // server-tick backlog. Tick-path keepAlive remains a no-op for HTTP.
    }

    private final HeartbeatLoop.Callbacks heartbeatCallbacks = new HeartbeatLoop.Callbacks() {
        @Override public HeartbeatLoop.Snapshot snapshot() {
            if (server == null) return null;
            return new HeartbeatLoop.Snapshot(connected, reachable, session, token, port, generation);
        }
        @Override public void onImmediateDemote() {
            reachable = false;
        }
        @Override public void onSuccess(int snapGeneration, JsonObject reply) {
            runOnServerQuietly(server, () -> {
                if (snapGeneration != generation || !connected) return;
                boolean recovered = !reachable;
                reachable = true;
                transportFailures = 0;
                nextHeartbeat = System.currentTimeMillis() + 5000;
                if (recovered && "核心心跳失败，游戏侧暂不可达；可点重连".equals(status)) {
                    status = "已连接";
                }
                try {
                    readCounts(reply);
                } catch (Exception ignored) {
                    /* counts are best-effort on keepalive */
                }
            });
        }
        @Override public void onFailure(int snapGeneration, int fails) {
            runOnServerQuietly(server, () -> {
                if (snapGeneration != generation || !connected) return;
                transportFailures = Math.min(transportFailures + 1, 6);
                if (fails >= HEARTBEAT_FAIL_DEMOTE || transportFailures >= HEARTBEAT_FAIL_DEMOTE) {
                    reachable = false;
                    status = "核心心跳失败，游戏侧暂不可达；可点重连";
                }
            });
        }
    };

    void startBackgroundHeartbeat() {
        heartbeatLoop.start(heartbeatCallbacks,
                t -> SU2MC.LOGGER.warn("SU2MC background heartbeat schedule guard: {}", concise(t)));
    }

    void stopBackgroundHeartbeat() {
        heartbeatLoop.stop();
    }

    /** Soft demote after this many consecutive background heartbeat failures (R15-01). */
    static final int HEARTBEAT_FAIL_DEMOTE = HeartbeatLoop.FAIL_DEMOTE_THRESHOLD;

    /** Independent of SyncBridge.busy / applyTick — keeps minecraft_online lease alive. */
    public void backgroundHeartbeatTick() {
        try {
            heartbeatLoop.tick(heartbeatCallbacks);
        } catch (Throwable t) {
            // R16-04: keep the scheduled executor alive even if unexpected errors escape.
            SU2MC.LOGGER.warn("SU2MC background heartbeat tick aborted: {}", concise(t));
        }
    }

    /** R16-04: server shutdown / reject must not kill the heartbeat scheduler thread. */
    private static void runOnServerQuietly(MinecraftServer executor, Runnable task) {
        if (executor == null || task == null) return;
        try {
            executor.execute(task);
        } catch (RejectedExecutionException | IllegalStateException ignored) {
            /* world unloading */
        }
    }

    static final String OP_WAITING = "WAITING_CHUNK";
    static final String OP_PREPARED = "PREPARED";
    static final String OP_SKIPPED = "SKIPPED_EXISTING";
    static final String OP_APPLIED = "APPLIED";
    static final String OP_COMMITTED = "COMMITTED";


    void readCounts(JsonObject reply) {
        if (reverseSentId!=null && reply.has("reverse_pending") && reply.get("reverse_pending").isJsonNull()) {
            reverseSentId=null; reverseSentAtMs=0L; reverseStatus="SketchUp 已接收";
        }
        int newPending = reply.get("pending").getAsInt();
        notePendingProgress(newPending);
        pendingCount = newPending;
        conflictCount = reply.get("conflicts").getAsInt();
        skippedCount = reply.has("skipped") ? reply.get("skipped").getAsInt() : 0;
        ownedCount = owned.size();
        if (reply.has("revoke_epoch")) revokeEpoch = reply.get("revoke_epoch").getAsInt();
        // R13-02: never wipe owned/WAL fail-closed status with a transient conflict hint.
        if (conflictCount > 0 && !ownedCheckpointBlocked && !walRecoveryBlocked)
            status = "部分位置未加载或无法放置；靠近后可重新提交。已有方块已跳过";
        else
            maybeAnnounceSyncStall(reply);
    }

    void notePendingProgress(int newPending) {
        long now = System.currentTimeMillis();
        if (lastObservedPending < 0 || newPending < lastObservedPending || newPending == 0) {
            lastPendingProgressMs = now;
        } else if (lastPendingProgressMs == 0L) {
            lastPendingProgressMs = now;
        }
        lastObservedPending = newPending;
    }

    void maybeAnnounceSyncStall(JsonObject reply) {
        if (paused() || ownedCheckpointBlocked || walRecoveryBlocked) return;
        // Chunk-load line already carries the elapsed time and the pause hint. A poll must not replace it.
        if (chunkWaitPos != null) return;
        if (pendingCount <= 0 || lastPendingProgressMs <= 0L) return;
        long stalledMs = System.currentTimeMillis() - lastPendingProgressMs;
        if (stalledMs < 15_000L) return;
        int owned = reply.has("owned_blocks") ? reply.get("owned_blocks").getAsInt() : ownedCount;
        int target = reply.has("target_blocks") ? reply.get("target_blocks").getAsInt() : 0;
        String base = target > 0
                ? ("同步停滞 " + (stalledMs / 1000) + "s · " + owned + "/" + target + " · 待处理 " + pendingCount)
                : ("同步停滞 " + (stalledMs / 1000) + "s · 待处理 " + pendingCount);
        status = base + "（可暂停后重连）";
    }

    /** High-throughput construction budget: WAL Group 512, 8ms per-tick world mutation. */
    private static final int WAL_GROUP_DEFAULT = 512;
    /** Mutable for E12 Group-size benchmarks; production stays at {@link #WAL_GROUP_DEFAULT}. */
    static volatile int walGroupSize = WAL_GROUP_DEFAULT;
    /** L04: per-tick world mutation soft budget. */
    private static final long WORLD_MUTATE_BUDGET_DEFAULT_NS = 8_000_000L;
    static volatile long worldMutateBudgetNanos = WORLD_MUTATE_BUDGET_DEFAULT_NS;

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
            if (!forceInFlight() && !batchEngine.batchPersistPhasePending()) break;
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
    void dispatchPersistenceCallback(MinecraftServer target, Runnable command) {
        dispatchPersistenceCallback(target, activePersistence, command);
    }

    void dispatchPersistenceCallback(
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
        int depth = pendingPersistenceHopCount.incrementAndGet();
        if (depth >= MAX_PERSISTENCE_HOPS) {
            persistBackpressured = true;
            SU2MC.LOGGER.warn(
                    "SU2MC persistence hop queue at capacity ({}); retaining live completion and backpressuring new disk work",
                    depth);
        }
        pendingPersistenceHops.offer(incoming);
        target.execute(() -> flushPendingPersistenceCallback(target));
    }

    private void flushPendingPersistenceCallback() {
        flushPendingPersistenceCallback(server);
    }

    private void flushPendingPersistenceCallback(MinecraftServer expected) {
        // D3-R24: only the live archive's server thread may consume the shared hop queue.
        if (expected == null || expected != server) return;
        if (!expected.isOnThread()) return;
        if (pendingPersistenceHops.isEmpty()) return;
        List<PersistenceHop> deferred = new ArrayList<>();
        PersistenceHop hop;
        while ((hop = pendingPersistenceHops.poll()) != null) {
            pendingPersistenceHopCount.decrementAndGet();
            MinecraftServer hopServer = hop.target();
            // D3-R20: foreign server — discard without business side effects; clear matching Active Handle only.
            if (hopServer != null && hopServer != server) {
                clearActivePersistenceIfTask(hop.taskId());
                continue;
            }
            // Stale generation/context: clear matching handle, skip business mutation.
            if (isStalePersistenceHop(hop)) {
                clearActivePersistenceIfTask(hop.taskId());
                continue;
            }
            // Only run hops scheduled for the execute() target; keep others for later.
            if (hopServer != null && hopServer != expected) {
                deferred.add(hop);
                continue;
            }
            hop.command().run();
        }
        for (PersistenceHop keep : deferred) {
            pendingPersistenceHopCount.incrementAndGet();
            pendingPersistenceHops.offer(keep);
        }
        if (pendingPersistenceHopCount.get() < MAX_PERSISTENCE_HOPS / 2)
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







    record SerializedWal(byte[] bytes, WalGroupRange range) {}

    /** Submit append+force on the Worker; advances {@link #batchPersistPhase} on success (D07/D09/E01/F05). */
    /**
     * D3-R05: after a successful APPEND, FORCE on the same captured Worker.
     * Worker shutdown / reject after APPEND → APPENDED_NOT_DURABLE (failed FORCE result), never NOT_APPENDED.
     */
    static CompletableFuture<PersistenceResult> composeForceAfterAppend(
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



    void noteDurableWalSuccess(int byteCount, boolean resultWal, WalGroupRange range) {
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

    void noteDurableWalSuccess(int byteCount, boolean resultWal) {
        noteDurableWalSuccess(byteCount, resultWal, WalGroupRange.empty());
    }

    void advanceDurableFromRange(WalGroupRange range) {
        if (range != null && !range.isEmpty())
            durableAppliedLsn = Math.max(durableAppliedLsn, range.lastLsn());
    }


















    /** True when Batch WAL bytes were appended without an fsync yet. */
    boolean batchWalDirty;

    void appendBatchWalGroup(List<JsonObject> rows) throws IOException {
        appendBatchWalGroup(rows, true, true);
    }

    void appendBatchWalGroup(List<JsonObject> rows, boolean resultWal) throws IOException {
        // Hot-path prepare/result groups defer fsync so one applyTick can coalesce forces.
        appendBatchWalGroup(rows, resultWal, false);
    }

    void appendBatchWalGroup(List<JsonObject> rows, boolean resultWal, boolean forceNow) throws IOException {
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
                try { batchEngine.quarantineBatchWal("partial WAL append"); }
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

    PersistenceContext currentPersistenceContext() {
        return new PersistenceContext(worldId, session, generation, stateFile);
    }

    boolean forceInFlight() {
        return activePersistence != null;
    }

    /** D01: drop active handle immediately on generation/world change. */
    void invalidateActivePersistence() {
        activePersistence = null;
        activePersistenceFuture = null;
        while (pendingPersistenceHops.poll() != null) {
            pendingPersistenceHopCount.decrementAndGet();
        }
    }

    /** D03/E03/E04: refuse sync disk while Worker still owns the save path or archive gate is held. */
    void requireDiskExclusive() throws IOException {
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




    void recordPersistenceTiming(PersistenceResult result, long callbackNanos) {
        if (result == null) return;
        long t3 = System.nanoTime();
        long callback = callbackNanos > 0 ? callbackNanos : (result.t2Nanos() > 0 ? t3 - result.t2Nanos() : 0);
        long e2e = result.t0Nanos() > 0 ? t3 - result.t0Nanos() : result.durationNanos();
        perf.addPersistenceTiming(result.queueWaitNanos(), result.diskNanos(), callback, e2e);
    }



    void blockWalRecovery(String message) {
        walRecoveryBlocked = true;
        // U42: freeze Undo pending disk state so retries cannot bypass the structural gate.
        undo.pendingUndoWalBytes = null;
        undo.pendingOpenPrepareKeys = null;
        undo.pendingOpenResultKeys = null;
        undo.undoForceOnlyPending = false;
        undo.undoForceSuccessPhase = UndoEngine.UndoExecPhase.IDLE;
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









    boolean canModifyOwnedBlock(BlockPos p, String expectedId) {
        return expectedId != null
                && expectedId.equals(owned.get(p))
                && level.getBlockEntity(p) == null
                && level.getBlockState(p).equals(state(expectedId));
    }








    BlockState state(String id) { return Registries.BLOCK.get(Identifier.of(id)).getDefaultState(); }
    String dimension() { return level.getRegistryKey().getValue().toString(); }
    static BlockPos pos(JsonArray a) {
        if (a.size() != 3) throw new IllegalArgumentException("Invalid position");
        int[] v = new int[3];
        for (int i=0; i<3; i++) { double n=a.get(i).getAsDouble(); if (!Double.isFinite(n) || n!=Math.rint(n) || Math.abs(n)>30_000_000) throw new IllegalArgumentException("Invalid coordinate"); v[i]=(int)n; }
        return new BlockPos(v[0],v[1],v[2]);
    }
    static JsonArray xyz(BlockPos p) { JsonArray a=new JsonArray(); a.add(p.getX()); a.add(p.getY()); a.add(p.getZ()); return a; }


    void readJournal(Path journal, Consumer<JsonObject> read) throws IOException {
        readJournal(journal,0,read);
    }

    void readJournal(Path journal, long offset, Consumer<JsonObject> read) throws IOException {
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







    void finishBindCleanup() {
        try {
            // New session: claim ownership from evidence, never resume WAITING/PREPARED execution,
            // and never ACK an old batch_id under the new session UUID.
            ack = null;
            batch = null;
            results = null;
            cursor = 0;
            if (pendingBatch != null) {
                if (!recoveryWalReplayed) {
                    batchEngine.replayBatchWal(pendingBatch);
                    recoveryWalReplayed = true;
                }
                batchEngine.abandonUnexecutedOps(pendingBatch);
                if (!pendingRecovered) pendingRecovered = batchEngine.recover(pendingBatch);
                if (recoveryProgressed) batchEngine.checkpointBatch(pendingBatch);
                if (!BatchEngine.hasModernJournal(pendingBatch) || pendingRecovered) {
                    if (pendingRecovered) batchEngine.sealRecoveredBatch(pendingBatch);
                    batchEngine.clearCommittedBatch();
                    pendingBatch = null;
                    pendingRecovered = false;
                    recoveryFocusChunk = null;
                    recoveryWalReplayed = false;
                    bindCleanupPending = false;
                    finishBindCleanupOwnedCheckpoint();
                    return;
                }
                // Keep pending for tick-driven ownership recovery; never accept new batches yet.
                batchEngine.checkpointBatch(pendingBatch);
                bindCleanupPending = false;
                status = paused() ? "已连接 · 待认领未完成所有权（已暂停）" : "已连接 · 正在认领未完成所有权";
                return;
            }
            batchEngine.clearCommittedBatch();
            pendingBatch = null; bindCleanupPending = false; pendingRecovered = false;
            finishBindCleanupOwnedCheckpoint();
        } catch(IOException e) {
            // R12-01/R11-04: only typed owned-corrupt is terminal; other IO still retries.
            if (isOwnedCheckpointCorruptFailure(e)) {
                bindCleanupPending = false;
                blockPersistence(PersistenceBlockReason.CHECKPOINT, OwnedCheckpoint.CORRUPT_STATUS);
                status = OwnedCheckpoint.CORRUPT_STATUS;
                return;
            }
            nextBindCleanup=System.currentTimeMillis()+2000;
            status="已连接但重连日志清理失败，将重试："+concise(e);
        }
    }

    /** R11-01: skip owned rewrite when fail-closed; keep corrupt status visible. */
    private void finishBindCleanupOwnedCheckpoint() throws IOException {
        if (ownedCheckpointBlocked) {
            blockPersistence(PersistenceBlockReason.CHECKPOINT, OwnedCheckpoint.CORRUPT_STATUS);
            status = OwnedCheckpoint.CORRUPT_STATUS;
            return;
        }
        maybeOwnedCheckpoint(true);
        status = paused() ? "已连接 · 生成已暂停" : "已重新连接 · 等待 SketchUp 同步未完成场景";
    }

    static boolean isOwnedCheckpointCorruptFailure(IOException e) {
        if (e == null) return false;
        String msg = e.getMessage();
        return msg != null && msg.contains("所有权检查点损坏");
    }





    void saveWorldMetadata() throws IOException {
        // Lean metadata only — callers that need a full owned snapshot call maybeOwnedCheckpoint explicitly.
        writeState(pendingBatch);
    }



    boolean ownedCheckpointDue() {
        return completedBatchesSinceCheckpoint >= OwnedCheckpoint.BATCH_INTERVAL
                || walBytesSinceCheckpoint >= OwnedCheckpoint.WAL_BYTES_THRESHOLD;
    }

    void maybeOwnedCheckpoint(boolean force) throws IOException {
        if (ownedCheckpointBlocked)
            throw new IOException(OwnedCheckpoint.CORRUPT_STATUS);
        if (batchPersistPhase == BatchEngine.BatchPersistPhase.FORCE_RETRY_PENDING
                || batchPersistPhase == BatchEngine.BatchPersistPhase.CHECKPOINT_PENDING)
            throw new IOException("持久化重试/检查点进行中，禁止新检查点");
        if (!undo.flushPendingUndoOwnedWal())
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
        if (ownedCheckpointBlocked)
            throw new IOException(OwnedCheckpoint.CORRUPT_STATUS);
        if (walRecoveryBlocked)
            throw new IOException("所有权日志恢复失败，禁止压缩检查点");
        ownedCheckpoint = new OwnedCheckpoint(stateFile);
        long started = System.nanoTime();
        // D13-01: empty world must not claim coverage of unallocated LSN 1.
        long coveredLsn = Math.max(ownedCheckpointLsn, durableAppliedLsn);
        List<OwnedCheckpointEncode.Entry> entries = snapshotOwnedEntries(owned);
        int ownedCountSnap = entries.size();
        ownedCheckpoint.saveStreaming(coveredLsn, entries);
        long backupLsn;
        try {
            backupLsn = OwnedCheckpoint.readLsn(ownedCheckpoint.backup);
        } catch (IOException e) {
            ownedCheckpointLsn = coveredLsn;
            completedBatchesSinceCheckpoint = 0;
            writeState(pendingBatch);
            recordOwnedCheckpointPerf(ownedCountSnap, started);
            return;
        }
        ownedCheckpointLsn = coveredLsn;
        completedBatchesSinceCheckpoint = 0;
        // D13-01: coveredLsn 0 means nothing durable to drop — skip compact (avoids validating dirty WAL).
        if (backupLsn < 0 || coveredLsn < 1) {
            walBytesSinceCheckpoint = Files.isRegularFile(batchWalFile()) ? Files.size(batchWalFile()) : 0;
        } else {
            compactWalThrough(Math.min(coveredLsn, backupLsn));
        }
        writeState(pendingBatch);
        recordOwnedCheckpointPerf(ownedCountSnap, started);
    }

    void writeOwnedCheckpoint() throws IOException {
        if (stateFile == null) return;
        if (ownedCheckpointBlocked)
            throw new IOException(OwnedCheckpoint.CORRUPT_STATUS);
        if (walRecoveryBlocked)
            throw new IOException("所有权日志恢复失败，禁止压缩检查点");
        // Always derive paths from the current stateFile (tests/rebinds may relocate it).
        ownedCheckpoint = new OwnedCheckpoint(stateFile);
        final long started = System.nanoTime();
        // E05: cover only durable/applied LSN — never last-assigned in-flight LSN.
        // D13-01: allow coveredLsn=0 on empty world (do not pretend LSN 1 is covered).
        final long coveredLsn = Math.max(ownedCheckpointLsn, durableAppliedLsn);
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
                        batchPersistPhase = BatchEngine.BatchPersistPhase.IDLE;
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
                    batchPersistPhase = BatchEngine.BatchPersistPhase.IDLE;
                    runPendingAckAfterCheckpoint();
                });
            batchPersistPhase = BatchEngine.BatchPersistPhase.CHECKPOINT_PENDING;
        } catch (IOException submitFail) {
            batchPersistPhase = BatchEngine.BatchPersistPhase.IDLE;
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
            batchPersistPhase = BatchEngine.BatchPersistPhase.IDLE;
            runPendingAckAfterCheckpoint();
            return;
        }
        ownedCheckpointLsn = coveredLsn;
        completedBatchesSinceCheckpoint = 0;
        long compactLsn = Math.min(primaryLsn, backupLsn);
        // D13-01: no positive coverage yet — do not compact / structure-validate leftover WAL.
        if (backupLsn < 0 || compactLsn < 1) {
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
            batchPersistPhase = BatchEngine.BatchPersistPhase.IDLE;
            runPendingAckAfterCheckpoint();
            return;
        }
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
            batchPersistPhase = BatchEngine.BatchPersistPhase.IDLE;
            // G04 independent-maintenance: ACK even when post-compact metadata fails.
            runPendingAckAfterCheckpoint();
        }, err -> {
            checkpointMaintenancePending = true;
            checkpointMaintenanceError = concise(err);
            checkpointRetryFailures++;
            nextCheckpointRetryAt = System.currentTimeMillis() + checkpointRetryBackoffMs();
            blockPersistence(PersistenceBlockReason.CHECKPOINT, "WAL 压缩失败：" + concise(err));
            batchPersistPhase = BatchEngine.BatchPersistPhase.IDLE;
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
        catch (IOException e) { SU2MC.LOGGER.debug("SU2MC owned checkpoint size read skipped", e); }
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
        pendingGroupForceSuccessPhase = BatchEngine.BatchPersistPhase.IDLE;
        pendingForceRange = WalGroupRange.empty();
        pendingBeginBytes = null;
        pendingBeginRange = WalGroupRange.empty();
        forceRetryKind = BatchEngine.ForceRetryKind.NONE;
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
        List<String> protectUndoIds = undo.currentProtectUndoIds();
        if (persistenceWorker == null || persistenceWorker.isShutdown() || stateFile == null) {
            // Sync fallback — parse on this thread when Worker unavailable.
            try {
                var computed = com.su2mc.persistence.WalCompactCompute.compute(
                        journal, compactLsn, ownedCheckpointLsn, protectUndoIds);
                if (computed.deleteJournal()) {
                    batchEngine.clearBatchWal();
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
                    batchPersistPhase = BatchEngine.BatchPersistPhase.IDLE;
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
                    batchPersistPhase = BatchEngine.BatchPersistPhase.IDLE;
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


    /**
     * Scheme A: when Core starts a new independent import ({@code import_epoch} bumped),
     * release prior ownership/undo history so each import stays lightweight without
     * touching any placed world blocks or the player's reference anchor.
     */
    void resetOwnedForFreshImport(int newImportEpoch) {
        if (newImportEpoch <= 0 || newImportEpoch == lastImportEpoch) return;
        int clearedOwned = owned.size();
        owned.clear();
        ownedCount = 0;
        undo.undoBlocks.clear();
        undo.undoLogPending.clear();
        undo.undoCount = 0;
        undo.undoStamp = null;
        undo.resetUndoLog = false;
        undo.undoNotice = null;
        undo.undoReconcilePending = false;
        ownedCheckpointLsn = 0;
        durableAppliedLsn = 0;
        nextWalLsn = 1;
        completedBatchesSinceCheckpoint = 0;
        walBytesSinceCheckpoint = 0;
        payloadOversized = false;
        payloadSendTerminal = false;
        payloadTerminalOwnedCount = -1;
        lastImportEpoch = newImportEpoch;
        WalDisk.deleteHistoryFilesKeepState(stateFile);
        SU2MC.LOGGER.info("SU2MC fresh import epoch={}: cleared {} prior owned history (world blocks & anchor preserved)",
                newImportEpoch, clearedOwned);
    }

    void writeState(JsonObject pending) throws IOException {
        long started = System.nanoTime();
        JsonObject value = new JsonObject(); value.addProperty("world_id", worldId); value.addProperty("dimension", dimension());
        if (anchor != null) value.add("anchor", xyz(anchor));
        else value.add("anchor", com.google.gson.JsonNull.INSTANCE);
        // Phase 2.3b: lean metadata — full owned lives in OwnedCheckpoint + WAL deltas.
        value.addProperty("owned_checkpoint_lsn", ownedCheckpointLsn);
        value.addProperty("paused",userPaused);
        value.addProperty("anchor_locked", anchor != null && anchorLocked);
        value.addProperty("import_epoch", lastImportEpoch);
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
            if (commitWalPhase == BatchEngine.CommitWalPhase.DURABLE) value.addProperty("commit_durable", true);
            else if (commitWalPhase == BatchEngine.CommitWalPhase.APPENDED) value.addProperty("commit_appended", true);
        }
        if(undo.undoNotice!=null) value.add("undo_notice",undo.undoNotice);
        if(undo.undoReconcilePending) value.addProperty("undo_reconcile_pending", true);
        if(undo.lastConfirmedUndoId!=null) value.addProperty("last_confirmed_undo_id", undo.lastConfirmedUndoId);
        undo.flushUndoLog();
        if(undo.undoStamp!=null) {
            JsonObject undoMeta=new JsonObject(); undoMeta.addProperty("stamp",undo.undoStamp); undoMeta.addProperty("log","su2mc-undo.jsonl");
            Path log=stateFile.resolveSibling("su2mc-undo.jsonl");
            long checkpoint;
            try { checkpoint=Files.size(log); }
            catch(NoSuchFileException e) { undo.flushUndoLog(); checkpoint=Files.size(log); }
            undoMeta.addProperty("checkpoint",checkpoint); value.add("undo",undoMeta);
        }
        Path temp = stateFile.resolveSibling("su2mc-state.json.tmp");
        long encodeStarted = System.nanoTime();
        String payload = JSON.toJson(value);
        perf.recordNanos(McPerfStats.STATE_JSON_ENCODE, System.nanoTime() - encodeStarted);
        long writeStarted = System.nanoTime();
        WalDisk.writeAndForce(temp, payload.getBytes(StandardCharsets.UTF_8));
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

    private List<OwnedCheckpointEncode.Entry> snapshotOwnedEntries(Map<BlockPos, String> source) {
        List<OwnedCheckpointEncode.Entry> entries = new ArrayList<>(source.size());
        for (Map.Entry<BlockPos, String> entry : source.entrySet()) {
            BlockPos p = entry.getKey();
            entries.add(new OwnedCheckpointEncode.Entry(p.getX(), p.getY(), p.getZ(), entry.getValue()));
        }
        return entries;
    }

    private String encodeOwnedArrayJson(Map<BlockPos, String> source) {
        long buildStarted = System.nanoTime();
        String json = OwnedCheckpointEncode.toOwnedArrayJson(snapshotOwnedEntries(source));
        perf.recordNanos(McPerfStats.OWNED_JSON_BUILD, System.nanoTime() - buildStarted);
        return json;
    }

    JsonArray ownedJson() {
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
            ownedCheckpoint.saveStreaming(coveredLsn, entries);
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
    void request(String path, JsonObject body, Consumer<JsonObject> success) {
        MinecraftServer executor = server;
        if (executor == null || clientStopping || io.isShutdown()) {
            busy = false;
            busySinceMs = 0L;
            return;
        }
        busy = true;
        busySinceMs = System.currentTimeMillis();
        long ticket=++requestSerial;
        requestTicket=ticket;
        int requestGeneration = generation;
        String requestToken = token;
        URI uri = URI.create("http://127.0.0.1:"+port+path);
        // Use "/v1/payload/part".equals(path) here so the recovery-priority source guard
        // still sees handleCoreRecoveryFailure(detail) before path.equals("/v1/payload/part").
        int timeoutSec = path.equals("/v1/reverse") ? 60
                : (path.equals("/v1/bind") || path.equals("/v1/bind/commit") || "/v1/payload/part".equals(path) ? 30 : 25);
        try {
            CompletableFuture.supplyAsync(() -> {
                try {
                    return sendHttp(uri, requestToken, body, timeoutSec, true);
                } catch(Exception e) { throw new CompletionException(e); }
            }, io).whenComplete((reply,error) -> executor.execute(() -> {
            if(ticket != requestTicket) return;
            busy=false;
            busySinceMs = 0L;
            if(requestGeneration!=generation || executor!=server) {
                nextPoll=0;
                return;
            }
            if (error == null) {
                transportFailures = 0;
                nextPoll = System.currentTimeMillis() + 250;
            } else {
                Throwable transport = error;
                while (transport instanceof CompletionException && transport.getCause() != null)
                    transport = transport.getCause();
                if (CoreHttpClient.isTransientTransport(transport)) {
                    transportFailures = Math.min(transportFailures + 1, 6);
                    // 2s, 4s, 8s, 16s, then cap at 30s during Core restart windows.
                    long backoffMs = Math.min(30_000L, 2_000L * (1L << Math.min(transportFailures - 1, 4)));
                    nextPoll = System.currentTimeMillis() + backoffMs;
                } else {
                    transportFailures = 0;
                    nextPoll = System.currentTimeMillis() + 2000;
                }
            }
            if(error!=null) {
                reachable=false;
                String detail=httpErrorDetail(error);
                SU2MC.LOGGER.warn("SU2MC request {} failed: {}",path,concise(error));
                // Prefer recovery handling before path-specific 409/retry branches.
                // D5-R06: undo checkpoint RECOVERY_REQUIRED is retryable for the same undo_id.
                if ((path.equals("/v1/undo") || path.equals("/v1/undo/commit"))
                        && handleUndoCheckpointRecovery(detail)) return;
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
                    // D17-01: bounded retry on transient REVERSE_COMPUTING; clear UX on REVERSE_AWAITING_RECEIPT.
                    String revCode = payloadErrorCode(error, detail);
                    if (detail.startsWith("HTTP 409") && ("REVERSE_COMPUTING".equals(revCode) || detail.contains("Reverse export computing"))) {
                        if (++reverseRetryCount <= MAX_REVERSE_COMPUTING_RETRIES) {
                            reverseStatus = "核心正在处理导出，稍后自动重试（" + reverseRetryCount + "/" + MAX_REVERSE_COMPUTING_RETRIES + "）…";
                            reachable = true;
                            nextPoll = System.currentTimeMillis() + 2000;
                            return;
                        }
                        reverseUpload = null;
                        reverseRetryCount = 0;
                        reverseStatus = "核心导出持续忙碌，已停止重试，请稍后再试";
                        reachable = true;
                        return;
                    }
                    if (detail.startsWith("HTTP 409") && ("REVERSE_AWAITING_RECEIPT".equals(revCode) || detail.contains("awaiting SketchUp receipt"))) {
                        reverseUpload = null;
                        reverseRetryCount = 0;
                        if (reverseSentId == null) {
                            reverseSentId = "awaiting";
                            reverseSentAtMs = System.currentTimeMillis();
                        }
                        reverseStatus = "上一份导出仍在等待 SketchUp 接收，请先在 SketchUp 接收后再导出";
                        reachable = true;
                        return;
                    }
                    reverseUpload=null; reverseRetryCount=0; reverseStatus="导出被拒绝："+detail; reachable=true; return;
                }
                if ((path.equals("/v1/undo") || path.equals("/v1/undo/commit")) && detail.startsWith("HTTP 400")) {
                    undo.handleUndoFailure(detail);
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
                        if (undo.undoNotice != null) undo.quarantineUndoNotice(detail);
                        status = "分段上传被拒绝（超过容量上限），已停止自动重试: " + detail;
                        reachable = true;
                        nextPoll = 0;
                        return;
                    }
                    if (detail.startsWith("HTTP 401")) {
                        if (payloadUndoNotice != null) {
                            undo.undoNotice = payloadUndoNotice;
                            payloadUndoNotice = null;
                        }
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
                        // Core abandons idle staging after PAYLOAD_ABANDON_SECONDS; back off so reclaim can win.
                        status = "另一上传残留中，等待核心释放后重试…";
                        reachable = true;
                        nextPoll = System.currentTimeMillis() + 8000;
                        return;
                    }
                    if ("PAYLOAD_IDENTITY_CONFLICT".equals(code)) {
                        if (payloadUndoNotice != null) {
                            undo.undoNotice = payloadUndoNotice;
                            payloadUndoNotice = null;
                        }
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
                    // Abandon dead segmented bind after 3 consecutive transport failures (e.g. ClosedChannelException)
                    // instead of looping forever every 2s against an offline/restarted Core.
                    if ("bind".equals(payloadKind) && transportFailures >= 3) {
                        cancelActivePayload("core-unreachable");
                        connected = false;
                        automaticConnect = false;
                        userConnectWanted = false;
                        reconnectPhase = ReconnectPhase.IDLE;
                        status = "无法连接核心服务，请在 SketchUp 启动并连接后再点重新连接";
                        return;
                    }
                    // timeout / 5xx / other: keep payload context for tick-driven retry (preserve exponential backoff).
                    status = "分段上传暂时失败，将自动重试: " + detail;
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
        } catch (RejectedExecutionException ignored) {
            busy = false;
            busySinceMs = 0L;
        }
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

    JsonObject sendHttp(URI uri, String requestToken, JsonObject body, int timeoutSec, boolean allowRetry) throws Exception {
        return coreHttp.sendHttp(uri, requestToken, body, timeoutSec, allowRetry);
    }

    static String concise(Throwable e) {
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
        return CoreHttpClient.httpErrorDetail(error);
    }

    static Path findPairingFile() {
        return CoreHttpClient.findPairingFile();
    }

    static String pairingPathHint() {
        return CoreHttpClient.pairingPathHint();
    }
}
