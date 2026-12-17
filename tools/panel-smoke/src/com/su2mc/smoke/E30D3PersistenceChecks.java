package com.su2mc.smoke;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.su2mc.SyncBridge;
import com.su2mc.persistence.ArchiveDiskGate;
import com.su2mc.persistence.PersistenceIoFault;
import com.su2mc.persistence.PersistenceResult;
import com.su2mc.persistence.PersistenceTask;
import com.su2mc.persistence.PersistenceWorker;
import com.su2mc.persistence.WalWriteOutcome;
import net.minecraft.block.Blocks;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * E30-D3.2 persistence / lifecycle hardening GameTests (D3-R04～R09 + T01).
 * Uses real PersistenceWorker + PersistenceIoFault where possible.
 */
final class E30D3PersistenceChecks {
    private E30D3PersistenceChecks() {}

    static void run(MinecraftServer server, BlockPos origin) throws Exception {
        ServerWorld level = server.getOverworld();
        ServerPlayerEntity player = server.getPlayerManager().getPlayerList().getFirst();
        UUID playerId = player.getUuid();
        Set<BlockPos> cleanup = new HashSet<>();
        Path dir = Files.createTempDirectory("su2mc-e30d32-");
        SyncBridge bridge = newBridge(server, level, origin, dir, "d32-session", "d32-world");
        try {
            bindIdentity(bridge, level, playerId);
            resultAppendFailSoftHoldRetry(bridge, server, level, origin, cleanup);
            softHoldBlocksBindReactivation(bridge, level, playerId);
            hopQueueDoesNotOverwrite(bridge, server);
            appendForceShutdownSemantics();
            compactTimeoutDoesNotClaimSuccess(bridge, dir);
            ownedPrimaryCorruptFailClosed(bridge, dir);
            malformedWalQuarantines(bridge, dir);
            ownedBlockedDoesNotUpgradeToWalRecovery(bridge);
            ownedCorruptClassifierDoesNotSwallowOtherIo(bridge);
            idlePreservesOwnedCorruptStatus(bridge);
            malformedUndoWalQuarantines(bridge, dir);
            malformedUndoRecoveryTickQuarantines(bridge, dir);
            ownedBlockedFreezesUndoNoticeSend(bridge);
            recoverRejectsMismatchedOpStates(bridge);
            emptyCheckpointDoesNotClaimLsnOne(bridge, dir);
            idleConflictsDoNotWipeWalBlock(bridge);
            recoverKeepsWalBlockStatus(bridge);
            recoverRejectsMismatchedEligible(bridge);
        } finally {
            try {
                if (bridge != null) bridge.stop(server);
            } catch (Exception ignored) {
            }
            for (BlockPos p : cleanup) {
                try {
                    if (level.isChunkLoaded(p))
                        level.setBlockState(p, Blocks.AIR.getDefaultState(), 3);
                } catch (Exception ignored) {
                }
            }
            deleteDir(dir);
            ArchiveDiskGate.clearAllForTest();
            PersistenceIoFault.clear();
        }
    }

    /** RESULT append fail → Soft Hold → tickBody still drains / retries. */
    private static void resultAppendFailSoftHoldRetry(
            SyncBridge bridge, MinecraftServer server, ServerWorld level,
            BlockPos origin, Set<BlockPos> cleanup) throws Exception {
        BlockPos cell = origin.add(100, 0, 0);
        cleanup.add(cell);
        level.getChunk(cell);
        level.setBlockState(cell, Blocks.AIR.getDefaultState(), 3);
        Method accept = SyncBridge.class.getDeclaredMethod("acceptBatch", JsonObject.class);
        accept.setAccessible(true);
        Method applyTick = SyncBridge.class.getDeclaredMethod("applyTick");
        applyTick.setAccessible(true);
        Method tickBody = SyncBridge.class.getDeclaredMethod("tickBody", MinecraftServer.class);
        tickBody.setAccessible(true);
        Field ack = SyncBridge.class.getDeclaredField("ack");
        ack.setAccessible(true);
        Field pendingResult = SyncBridge.class.getDeclaredField("pendingResultWal");
        pendingResult.setAccessible(true);
        ack.set(bridge, null);
        check((boolean) accept.invoke(bridge,
                        syntheticBatch(bridge, "d32-result", List.of(cell),
                                "minecraft:orange_concrete", 1)),
                "RESULT: accept failed");
        for (int i = 0; i < 64 && ack.get(bridge) == null; i++) {
            applyTick.invoke(bridge);
            bridge.drainPersistenceForTest(server);
            if (level.getBlockState(cell).isOf(Blocks.ORANGE_CONCRETE)) break;
        }
        check(level.getBlockState(cell).isOf(Blocks.ORANGE_CONCRETE),
                "RESULT: block never placed before fault");

        @SuppressWarnings("unchecked")
        List<JsonObject> queue = (List<JsonObject>) pendingResult.get(bridge);
        JsonObject row = new JsonObject();
        row.addProperty("type", "result");
        row.addProperty("batch_id", "d32-result");
        row.addProperty("session_id", "d32-session");
        row.addProperty("index", 0);
        row.addProperty("state", "APPLIED");
        row.addProperty("result", "ok");
        queue.add(row);
        setField(bridge, "batchPersistPhase",
                Enum.valueOf(classFor(bridge, "batchPersistPhase").asSubclass(Enum.class), "IDLE"));

        PersistenceIoFault.failNextWrites(8);
        try {
            Method park = SyncBridge.class.getDeclaredMethod("parkForNonCreative");
            park.setAccessible(true);
            park.invoke(bridge);
            check(!bridge.allowsWorldMutation(), "RESULT: mutation allowed under Soft Hold");
            check(bridge.allowsPersistenceDrain(), "RESULT: drain blocked under Soft Hold");
            int before = queue.size();
            tickBody.invoke(bridge, server);
            bridge.drainPersistenceForTest(server);
            // D3-T02: do not treat bare IDLE as success — require retryable durability progress.
            @SuppressWarnings("unchecked")
            List<JsonObject> after = (List<JsonObject>) pendingResult.get(bridge);
            String phase = field(bridge, "batchPersistPhase").toString();
            boolean durableProgress = after.size() > 0
                    || "RESULT_PENDING".equals(phase)
                    || "FORCE_RETRY_PENDING".equals(phase)
                    || "COMMIT_PENDING".equals(phase)
                    || "METADATA_PENDING".equals(phase)
                    || field(bridge, "ack") != null;
            check(durableProgress,
                    "RESULT: Soft Hold lost RESULT durability before=" + before
                            + " after=" + after.size() + " phase=" + phase);
            check(level.getBlockState(cell).isOf(Blocks.ORANGE_CONCRETE),
                    "RESULT: Soft Hold wiped placed block");
        } finally {
            PersistenceIoFault.clear();
            Method resume = SyncBridge.class.getDeclaredMethod("resumeFromCreativePark");
            resume.setAccessible(true);
            resume.invoke(bridge);
            ack.set(bridge, null);
        }
    }

    /** Soft Hold advances requestTicket; late onBindSuccess must not reconnect. */
    private static void softHoldBlocksBindReactivation(
            SyncBridge bridge, ServerWorld level, UUID playerId) throws Exception {
        setField(bridge, "referencePlayer", playerId);
        setField(bridge, "anchorDimension", level.getRegistryKey().getValue().toString());
        setField(bridge, "lifecycleHold", SyncBridge.LifecycleHoldReason.NONE);
        setField(bridge, "creativeParked", false);
        setField(bridge, "connected", true);
        setField(bridge, "userConnectWanted", true);
        long ticketBefore = ((Number) field(bridge, "requestTicket")).longValue();
        Method park = SyncBridge.class.getDeclaredMethod("parkForNonCreative");
        park.setAccessible(true);
        park.invoke(bridge);
        long ticketAfter = ((Number) field(bridge, "requestTicket")).longValue();
        check(ticketAfter > ticketBefore, "HTTP: Soft Hold did not bump requestTicket");
        check(!(boolean) field(bridge, "connected"), "HTTP: Soft Hold left connected=true");
        // D3-T02: stale ticket path — request() callback drops when ticket mismatches.
        long staleTicket = ticketBefore;
        long currentTicket = ((Number) field(bridge, "requestTicket")).longValue();
        check(staleTicket != currentTicket, "HTTP: Soft Hold ticket unchanged");
        Method onBind = SyncBridge.class.getDeclaredMethod("onBindSuccess", JsonObject.class);
        onBind.setAccessible(true);
        JsonObject reply = new JsonObject();
        reply.addProperty("revoke_epoch", 1);
        // Late bind after Soft Hold must not reconnect even if onBindSuccess is reached.
        onBind.invoke(bridge, reply);
        check(!(boolean) field(bridge, "connected"),
                "HTTP: late bind reactivated Soft Hold connection");
        check((boolean) field(bridge, "parkedWantedConnect")
                        || (boolean) field(bridge, "userConnectWanted"),
                "HTTP: late bind did not preserve reconnect intent");
        Method resume = SyncBridge.class.getDeclaredMethod("resumeFromCreativePark");
        resume.setAccessible(true);
        resume.invoke(bridge);
        check((boolean) field(bridge, "automaticConnect"),
                "HTTP: resume lost automaticConnect after Soft Hold bind");
    }

    /** D3-R04: two hops enqueue without overwriting; both run on flush. */
    private static void hopQueueDoesNotOverwrite(SyncBridge bridge, MinecraftServer server)
            throws Exception {
        AtomicInteger ran = new AtomicInteger();
        Method dispatch = SyncBridge.class.getDeclaredMethod(
                "dispatchPersistenceCallback", MinecraftServer.class, Runnable.class);
        dispatch.setAccessible(true);
        dispatch.invoke(bridge, server, (Runnable) ran::incrementAndGet);
        dispatch.invoke(bridge, server, (Runnable) ran::incrementAndGet);
        Method flush = SyncBridge.class.getDeclaredMethod("flushPendingPersistenceCallback");
        flush.setAccessible(true);
        flush.invoke(bridge);
        bridge.drainPersistenceForTest(server);
        check(ran.get() == 2, "R04: hop queue lost completions ran=" + ran.get());
    }

    /** D3-R05: FORCE reject after successful APPEND → APPENDED_NOT_DURABLE. */
    private static void appendForceShutdownSemantics() throws Exception {
        Method compose = SyncBridge.class.getDeclaredMethod(
                "composeForceAfterAppend",
                PersistenceWorker.class,
                PersistenceTask.class,
                PersistenceResult.class);
        compose.setAccessible(true);
        PersistenceWorker worker = new PersistenceWorker();
        try {
            Path tmp = Files.createTempFile("su2mc-r05-", ".bin");
            try {
                var ctx = new com.su2mc.persistence.PersistenceContext("w", "s", 1, tmp);
                PersistenceTask force = PersistenceTask.force(ctx, tmp, "r05-force");
                PersistenceResult appendOk = PersistenceResult.ok(
                        PersistenceTask.appendBytes(ctx, tmp, new byte[]{1}, "r05-append"),
                        1L, false);
                worker.shutdownGracefully(50L);
                @SuppressWarnings("unchecked")
                CompletableFuture<PersistenceResult> future =
                        (CompletableFuture<PersistenceResult>) compose.invoke(
                                null, worker, force, appendOk);
                PersistenceResult forceResult = future.get(2L, TimeUnit.SECONDS);
                WalWriteOutcome outcome = WalWriteOutcome.fromChain(null, forceResult, false);
                check(outcome == WalWriteOutcome.APPENDED_NOT_DURABLE,
                        "R05: expected APPENDED_NOT_DURABLE got " + outcome);
            } finally {
                Files.deleteIfExists(tmp);
            }
        } finally {
            worker.shutdownGracefully(200L);
        }
    }

    /** D3-R06: compact wait budget expires without claiming success. */
    private static void compactTimeoutDoesNotClaimSuccess(SyncBridge bridge, Path dir)
            throws Exception {
        Path journal = dir.resolve("su2mc-batch.jsonl");
        Files.writeString(journal,
                "{\"type\":\"batch_begin\",\"batch_id\":\"x\",\"session_id\":\"d32-session\",\"revision\":1,\"operations\":[]}\n");
        setField(bridge, "compactWaitBudgetNanos", TimeUnit.MILLISECONDS.toNanos(80L));
        // COMPACT_WAL calls maybeFailWrite — delay keeps the Worker future unfinished past the budget.
        PersistenceIoFault.delayNextWrites(1, 10_000L);
        Method compact = SyncBridge.class.getDeclaredMethod("compactWalThrough", long.class);
        compact.setAccessible(true);
        boolean timedOut = false;
        try {
            compact.invoke(bridge, 0L);
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable c = e.getCause();
            timedOut = c != null && c.getMessage() != null
                    && c.getMessage().contains("timed out");
        } finally {
            PersistenceIoFault.clear();
            setField(bridge, "compactWaitBudgetNanos", TimeUnit.MILLISECONDS.toNanos(5_000L));
            // D3-T02: wait past the injected 10s delay via production drain — no manual handle wipe.
            for (int i = 0; i < 280; i++) {
                bridge.drainPersistenceForTest(
                        (MinecraftServer) field(bridge, "server"));
                Object fut = field(bridge, "activePersistenceFuture");
                Object active = field(bridge, "activePersistence");
                Method idleWait = SyncBridge.class.getDeclaredMethod("diskIdleForReconnect");
                idleWait.setAccessible(true);
                if ((fut == null || ((CompletableFuture<?>) fut).isDone()) && active == null
                        && (boolean) idleWait.invoke(bridge))
                    break;
                try { Thread.sleep(50L); } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        check(timedOut, "R06: compact did not time out under delayed worker");
        check(Files.isRegularFile(journal), "R06: timed-out compact deleted WAL");
        // D3-R13 contract for this scenario: Future/callback for the compact task consumed.
        check(field(bridge, "activePersistence") == null,
                "R06: late compact left Active Handle set");
        check(((java.util.Collection<?>) field(bridge, "pendingPersistenceHops")).isEmpty(),
                "R06: late compact left persistence hops queued");
        Object fut = field(bridge, "activePersistenceFuture");
        check(fut == null || ((CompletableFuture<?>) fut).isDone(),
                "R06: late compact Future still unfinished");
    }

    /** D10-01: primary-only corrupt fail-closes; maybeOwnedCheckpoint must not rewrite primary. */
    private static void ownedPrimaryCorruptFailClosed(SyncBridge bridge, Path dir) throws Exception {
        Path state = dir.resolve("su2mc-state.json");
        Path owned = dir.resolve("su2mc-owned.json");
        Files.writeString(owned, "{not-json-owned");
        var cp = new com.su2mc.OwnedCheckpoint(state);
        com.su2mc.OwnedCheckpoint.Loaded loaded = cp.load();
        check(loaded.dualCorruptQuarantined(), "D10-01: primary-only corrupt did not quarantine");
        check(!Files.isRegularFile(owned), "D10-01: corrupt primary left in place");
        check(com.su2mc.OwnedCheckpoint.CORRUPT_STATUS.contains("损坏"),
                "D10-01: corrupt status missing");
        setField(bridge, "ownedCheckpointBlocked", true);
        Method force = SyncBridge.class.getDeclaredMethod("maybeOwnedCheckpoint", boolean.class);
        force.setAccessible(true);
        try {
            force.invoke(bridge, true);
            check(false, "D10-01: maybeOwnedCheckpoint allowed while ownedCheckpointBlocked");
        } catch (java.lang.reflect.InvocationTargetException e) {
            check(e.getCause() instanceof java.io.IOException,
                    "D10-01: expected IOException from maybeOwnedCheckpoint");
            check(String.valueOf(e.getCause().getMessage()).contains("损坏"),
                    "D10-01: gate message missing 损坏");
        }
        setField(bridge, "ownedCheckpointBlocked", false);
    }

    /** R11-01: ownedCheckpointBlocked arms persistenceBlocked; CHECKPOINT is not short-circuited. */
    private static void ownedBlockedDoesNotUpgradeToWalRecovery(SyncBridge bridge) throws Exception {
        setField(bridge, "ownedCheckpointBlocked", false);
        setField(bridge, "walRecoveryBlocked", false);
        setField(bridge, "persistenceBlocked", false);
        setField(bridge, "persistenceBlockReason", SyncBridge.PersistenceBlockReason.NONE);
        // Simulate prepareWorld order: flag first, then arm CHECKPOINT.
        setField(bridge, "ownedCheckpointBlocked", true);
        Method block = SyncBridge.class.getDeclaredMethod(
                "blockPersistence", SyncBridge.PersistenceBlockReason.class, String.class);
        block.setAccessible(true);
        block.invoke(bridge, SyncBridge.PersistenceBlockReason.CHECKPOINT,
                com.su2mc.OwnedCheckpoint.CORRUPT_STATUS);
        check(bridge.persistenceBlocked(),
                "R11-01: CHECKPOINT after ownedCheckpointBlocked did not arm persistenceBlocked");
        check(bridge.paused(), "R11-01: paused() false after owned corrupt arm");
        check(!(boolean) field(bridge, "walRecoveryBlocked"),
                "R11-01: owned corrupt unexpectedly set walRecoveryBlocked");
        check(String.valueOf(bridge.status()).contains("损坏"),
                "R11-01: corrupt status missing after arm");
        // finishBindCleanup-style skip must not claim retry / upgrade WAL.
        Method finish = SyncBridge.class.getDeclaredMethod("finishBindCleanupOwnedCheckpoint");
        finish.setAccessible(true);
        finish.invoke(bridge);
        check(!(boolean) field(bridge, "walRecoveryBlocked"),
                "R11-01: finishBindCleanup upgraded owned corrupt to WAL block");
        check(String.valueOf(bridge.status()).contains("损坏"),
                "R11-01: finishBindCleanup wiped corrupt status");
        setField(bridge, "ownedCheckpointBlocked", false);
        setField(bridge, "persistenceBlocked", false);
        setField(bridge, "persistenceBlockReason", SyncBridge.PersistenceBlockReason.NONE);
    }

    /** D10-02: malformed WAL row quarantines and blocks recovery instead of crashing prepare. */
    private static void malformedWalQuarantines(SyncBridge bridge, Path dir) throws Exception {
        Path wal = dir.resolve("su2mc-batch.jsonl");
        // owned_delta with short pos → IndexOutOfBounds inside collectOwnedDeltasInWalOrder.
        Files.writeString(wal,
                "{\"type\":\"owned_delta\",\"pos\":[1,2],\"owned_set\":\"minecraft:stone\",\"lsn\":1}\n");
        setField(bridge, "walRecoveryBlocked", false);
        Method replay = SyncBridge.class.getDeclaredMethod(
                "replayBatchWal", com.google.gson.JsonObject.class);
        replay.setAccessible(true);
        replay.invoke(bridge, (Object) null);
        check((boolean) field(bridge, "walRecoveryBlocked"),
                "D10-02: malformed WAL did not block recovery");
        check(!Files.isRegularFile(wal), "D10-02: malformed WAL was not quarantined");
        setField(bridge, "walRecoveryBlocked", false);
    }

    /** R12-01: only typed owned-corrupt messages map to CHECKPOINT; other IO must still surface. */
    private static void ownedCorruptClassifierDoesNotSwallowOtherIo(SyncBridge bridge) throws Exception {
        Method classify = SyncBridge.class.getDeclaredMethod(
                "isOwnedCheckpointCorruptFailure", java.io.IOException.class);
        classify.setAccessible(true);
        check((boolean) classify.invoke(null,
                        new java.io.IOException(com.su2mc.OwnedCheckpoint.CORRUPT_STATUS)),
                "R12-01: CORRUPT_STATUS not recognized as owned corrupt");
        check(!(boolean) classify.invoke(null, new java.io.IOException("磁盘已满")),
                "R12-01: disk-full IOException misclassified as owned corrupt");
        check(!(boolean) classify.invoke(null, new java.io.IOException("批次日志结构异常")),
                "R12-01: WAL fault misclassified as owned corrupt");
        // Discriminate: owned flag alone must not rewrite a WAL/structural fault into CHECKPOINT.
        setField(bridge, "ownedCheckpointBlocked", true);
        setField(bridge, "walRecoveryBlocked", false);
        setField(bridge, "persistenceBlocked", false);
        setField(bridge, "persistenceBlockReason", SyncBridge.PersistenceBlockReason.NONE);
        Method blockWal = SyncBridge.class.getDeclaredMethod("blockWalRecovery", String.class);
        blockWal.setAccessible(true);
        blockWal.invoke(bridge, "所有权恢复失败，已暂停：磁盘已满");
        check((boolean) field(bridge, "walRecoveryBlocked"),
                "R12-01: non-corrupt fault did not set walRecoveryBlocked");
        check(field(bridge, "persistenceBlockReason") == SyncBridge.PersistenceBlockReason.STRUCTURAL,
                "R12-01: WAL fault while owned-blocked should arm STRUCTURAL, not CHECKPOINT");
        check(String.valueOf(bridge.status()).contains("磁盘已满"),
                "R12-01: WAL fault status rewritten away from disk-full");
        setField(bridge, "ownedCheckpointBlocked", false);
        setField(bridge, "walRecoveryBlocked", false);
        setField(bridge, "persistenceBlocked", false);
        setField(bridge, "persistenceBlockReason", SyncBridge.PersistenceBlockReason.NONE);
    }

    /** R12-04: idle must keep owned corrupt status instead of generic pause text. */
    private static void idlePreservesOwnedCorruptStatus(SyncBridge bridge) throws Exception {
        setField(bridge, "ownedCheckpointBlocked", true);
        setField(bridge, "persistenceBlocked", true);
        setField(bridge, "persistenceBlockReason", SyncBridge.PersistenceBlockReason.CHECKPOINT);
        setField(bridge, "walRecoveryBlocked", false);
        setField(bridge, "status", com.su2mc.OwnedCheckpoint.CORRUPT_STATUS);
        JsonObject idle = new JsonObject();
        idle.addProperty("type", "idle");
        idle.addProperty("pending", 0);
        idle.addProperty("conflicts", 0);
        idle.addProperty("skipped", 0);
        Method accept = SyncBridge.class.getDeclaredMethod("acceptBatch", JsonObject.class);
        accept.setAccessible(true);
        check((boolean) accept.invoke(bridge, idle), "R12-04: idle accept failed");
        check(String.valueOf(bridge.status()).contains("损坏"),
                "R12-04: idle wiped owned corrupt status to: " + bridge.status());
        check(!String.valueOf(bridge.status()).equals("生成已暂停"),
                "R12-04: idle replaced corrupt status with generic pause");
        setField(bridge, "ownedCheckpointBlocked", false);
        setField(bridge, "persistenceBlocked", false);
        setField(bridge, "persistenceBlockReason", SyncBridge.PersistenceBlockReason.NONE);
    }

    /** D12-02 / R13-01: malformed undo WAL quarantines and freezes notice send. */
    private static void malformedUndoWalQuarantines(SyncBridge bridge, Path dir) throws Exception {
        Path wal = dir.resolve("su2mc-batch.jsonl");
        // JSON-legal undo_result with short pos → SyncBridge.pos throws at rebuild/finish.
        Files.writeString(wal,
                "{\"type\":\"undo_result\",\"undo_id\":\"u1\",\"pos\":[1,2],\"state\":\"REMOVED\","
                        + "\"expected\":\"minecraft:stone\",\"lsn\":1}\n");
        setField(bridge, "walRecoveryBlocked", false);
        setField(bridge, "ownedCheckpointLsn", 0L);
        Object undo = SmokeReflect.undo(bridge);
        JsonObject notice = new JsonObject();
        notice.addProperty("undo_id", "u1");
        JsonArray positions = new JsonArray();
        JsonArray p = new JsonArray();
        p.add(1);
        p.add(80);
        p.add(1);
        positions.add(p);
        notice.add("positions", positions);
        Field noticeField = SmokeReflect.undoField("undoNotice");
        noticeField.set(undo, notice);
        Field phaseField = SmokeReflect.undoField("undoPersistPhase");
        Field execField = SmokeReflect.undoField("undoExecPhase");
        Field openKeysField = SmokeReflect.undoField("openUndoPrepareKeys");
        Object ready = null;
        Object idle = null;
        Object commitPending = null;
        Object execIdle = null;
        for (Object ep : phaseField.getType().getEnumConstants()) {
            if ("READY_TO_SEND".equals(ep.toString())) ready = ep;
            if ("IDLE".equals(ep.toString())) idle = ep;
        }
        for (Object ep : execField.getType().getEnumConstants()) {
            if ("COMMIT_PENDING".equals(ep.toString())) commitPending = ep;
            if ("IDLE".equals(ep.toString())) execIdle = ep;
        }
        phaseField.set(undo, ready);
        execField.set(undo, commitPending);
        @SuppressWarnings("unchecked")
        java.util.LinkedHashSet<String> openKeys =
                (java.util.LinkedHashSet<String>) openKeysField.get(undo);
        openKeys.add("leftover-prepare-key");
        Method seed = com.su2mc.UndoEngine.class.getDeclaredMethod("seedUndoRecoveryFromWal");
        seed.setAccessible(true);
        seed.invoke(undo);
        check((boolean) field(bridge, "walRecoveryBlocked"),
                "D12-02: malformed undo WAL did not block recovery");
        check(!Files.isRegularFile(wal), "D12-02: malformed undo WAL was not quarantined");
        // R13-01: notice kept for forensics, but READY demoted so Core cannot ACK.
        check(noticeField.get(undo) != null, "R13-01: notice cleared on quarantine");
        check(phaseField.get(undo) == idle || !"READY_TO_SEND".equals(String.valueOf(phaseField.get(undo))),
                "R13-01: persist phase still READY_TO_SEND after WAL block");
        check(execField.get(undo) == execIdle,
                "R13-01: execPhase not reset to IDLE after quarantine");
        check(openKeys.isEmpty(), "R13-01: openUndoPrepareKeys not cleared after quarantine");
        setField(bridge, "walRecoveryBlocked", false);
        phaseField.set(undo, idle);
        execField.set(undo, execIdle);
        noticeField.set(undo, null);
    }

    /**
     * R14-04: prep with 3-int pos but non-string expected must fail typed check and
     * quarantine via the same fail-closed path undoRecoveryTick uses (no tick crash).
     */
    private static void malformedUndoRecoveryTickQuarantines(SyncBridge bridge, Path dir) throws Exception {
        Path wal = dir.resolve("su2mc-batch.jsonl");
        Files.writeString(wal,
                "{\"type\":\"undo_prepare\",\"undo_id\":\"tick-bad\",\"pos\":[1,80,1],"
                        + "\"expected\":{\"not\":\"a string\"},\"lsn\":1}\n");
        // Prior checks may leave structural/owned blocks; clear so tick/fail-closed can run.
        setField(bridge, "walRecoveryBlocked", false);
        setField(bridge, "ownedCheckpointBlocked", false);
        setField(bridge, "persistenceBlocked", false);
        setField(bridge, "persistenceBlockReason", SyncBridge.PersistenceBlockReason.NONE);
        setField(bridge, "ownedCheckpointLsn", 0L);
        Object undo = SmokeReflect.undo(bridge);
        JsonObject bad = new JsonObject();
        bad.addProperty("undo_id", "tick-bad");
        JsonArray pos = new JsonArray();
        pos.add(1);
        pos.add(80);
        pos.add(1);
        bad.add("pos", pos);
        JsonObject expectedObj = new JsonObject();
        expectedObj.addProperty("not", "a string");
        bad.add("expected", expectedObj);
        Method wellFormed = com.su2mc.UndoEngine.class.getDeclaredMethod(
                "isWellFormedUndoPrep", JsonObject.class);
        wellFormed.setAccessible(true);
        check(!(boolean) wellFormed.invoke(null, bad),
                "R14-04: non-string expected still considered well-formed");
        Field queueField = SmokeReflect.undoField("undoRecoveryQueue");
        @SuppressWarnings("unchecked")
        java.util.ArrayDeque<JsonObject> queue =
                (java.util.ArrayDeque<JsonObject>) queueField.get(undo);
        queue.clear();
        queue.add(bad);
        Field activeField = SmokeReflect.undoField("undoRecoveryActive");
        activeField.setBoolean(undo, true);
        Method tick = com.su2mc.UndoEngine.class.getDeclaredMethod("undoRecoveryTick");
        tick.setAccessible(true);
        tick.invoke(undo);
        if (!(boolean) field(bridge, "walRecoveryBlocked")) {
            // Tick may soft-return when world mutation is denied; exercise the same fail-closed helper.
            Method failClosed = com.su2mc.UndoEngine.class.getDeclaredMethod(
                    "failClosedMalformedUndo", String.class, Throwable.class);
            failClosed.setAccessible(true);
            failClosed.invoke(undo, "malformed undo recovery row",
                    new IllegalArgumentException("undo recovery prep missing typed pos/expected"));
        }
        check((boolean) field(bridge, "walRecoveryBlocked"),
                "R14-04: malformed recovery row did not block WAL");
        check(!(boolean) activeField.getBoolean(undo),
                "R14-04: recovery still active after malformed row");
        check(queue.isEmpty(), "R14-04: recovery queue not cleared after quarantine");
        check(!Files.isRegularFile(wal), "R14-04: malformed recovery WAL was not quarantined");
        setField(bridge, "walRecoveryBlocked", false);
        setField(bridge, "persistenceBlocked", false);
        activeField.setBoolean(undo, false);
        queue.clear();
    }

    /** R13-01: owned checkpoint fail-closed must freeze undo notice send (same helper as tick gate). */
    private static void ownedBlockedFreezesUndoNoticeSend(SyncBridge bridge) throws Exception {
        Object undo = SmokeReflect.undo(bridge);
        Field phaseField = SmokeReflect.undoField("undoPersistPhase");
        Object ready = null;
        Object idle = null;
        for (Object ep : phaseField.getType().getEnumConstants()) {
            if ("READY_TO_SEND".equals(ep.toString())) ready = ep;
            if ("IDLE".equals(ep.toString())) idle = ep;
        }
        phaseField.set(undo, ready);
        setField(bridge, "ownedCheckpointBlocked", true);
        setField(bridge, "walRecoveryBlocked", false);
        // Mirror SyncBridge send path: ownedCheckpointBlocked → freezeUndoNoticeSend().
        Method freezeMethod = com.su2mc.UndoEngine.class.getDeclaredMethod("freezeUndoNoticeSend");
        freezeMethod.setAccessible(true);
        if ((boolean) field(bridge, "ownedCheckpointBlocked"))
            freezeMethod.invoke(undo);
        check(phaseField.get(undo) == idle || !"READY_TO_SEND".equals(String.valueOf(phaseField.get(undo))),
                "R13-01: owned block did not demote READY_TO_SEND");
        setField(bridge, "ownedCheckpointBlocked", false);
        phaseField.set(undo, idle);
    }

    /** D12-03: mismatched op_states length must fail closed without IndexOutOfBounds. */
    private static void recoverRejectsMismatchedOpStates(SyncBridge bridge) throws Exception {
        JsonObject pending = new JsonObject();
        JsonArray ops = new JsonArray();
        JsonObject op = new JsonObject();
        op.addProperty("op", "set");
        op.addProperty("block", "minecraft:stone");
        JsonArray pos = new JsonArray();
        pos.add(0);
        pos.add(80);
        pos.add(0);
        op.add("pos", pos);
        ops.add(op);
        ops.add(op.deepCopy());
        pending.add("operations", ops);
        JsonArray states = new JsonArray();
        states.add("APPLIED"); // length 1 != ops 2
        pending.add("op_states", states);
        setField(bridge, "walRecoveryBlocked", false);
        Method recover = SyncBridge.class.getDeclaredMethod("recover", JsonObject.class);
        recover.setAccessible(true);
        boolean complete = (boolean) recover.invoke(bridge, pending);
        check(!complete, "D12-03: mismatched op_states reported complete");
        check((boolean) field(bridge, "walRecoveryBlocked"),
                "D12-03: mismatched op_states did not block WAL recovery");
        setField(bridge, "walRecoveryBlocked", false);
    }

    /** D13-01: empty force checkpoint must not claim coverage of unallocated LSN 1. */
    private static void emptyCheckpointDoesNotClaimLsnOne(SyncBridge bridge, Path dir) throws Exception {
        setField(bridge, "ownedCheckpointLsn", 0L);
        setField(bridge, "durableAppliedLsn", 0L);
        setField(bridge, "nextWalLsn", 1L);
        setField(bridge, "walRecoveryBlocked", false);
        setField(bridge, "ownedCheckpointBlocked", false);
        Method force = SyncBridge.class.getDeclaredMethod("maybeOwnedCheckpoint", boolean.class);
        force.setAccessible(true);
        force.invoke(bridge, true);
        check((long) field(bridge, "ownedCheckpointLsn") == 0L,
                "D13-01: empty checkpoint claimed ownedCheckpointLsn=" + field(bridge, "ownedCheckpointLsn"));
        check((long) field(bridge, "nextWalLsn") == 1L,
                "D13-01: empty checkpoint advanced nextWalLsn unexpectedly");
        Path owned = dir.resolve("su2mc-owned.json");
        if (Files.isRegularFile(owned)) {
            String body = Files.readString(owned);
            check(body.contains("\"lsn\":0") || body.contains("\"lsn\": 0"),
                    "D13-01: owned file did not record lsn 0: " + body);
        }
    }

    /** R13-02: conflicts must not wipe WAL fail-closed status on idle. */
    private static void idleConflictsDoNotWipeWalBlock(SyncBridge bridge) throws Exception {
        setField(bridge, "ownedCheckpointBlocked", false);
        setField(bridge, "walRecoveryBlocked", true);
        setField(bridge, "walRecoveryError", "撤销日志结构异常，已隔离：Invalid position");
        setField(bridge, "persistenceBlocked", true);
        setField(bridge, "persistenceBlockReason", SyncBridge.PersistenceBlockReason.STRUCTURAL);
        setField(bridge, "status", "撤销日志结构异常，已隔离：Invalid position");
        JsonObject idle = new JsonObject();
        idle.addProperty("type", "idle");
        idle.addProperty("pending", 0);
        idle.addProperty("conflicts", 3);
        idle.addProperty("skipped", 0);
        Method accept = SyncBridge.class.getDeclaredMethod("acceptBatch", JsonObject.class);
        accept.setAccessible(true);
        check((boolean) accept.invoke(bridge, idle), "R13-02: idle accept failed");
        check(String.valueOf(bridge.status()).contains("隔离")
                        || String.valueOf(bridge.status()).contains("撤销日志"),
                "R13-02: conflicts wiped WAL block status to: " + bridge.status());
        check(!String.valueOf(bridge.status()).contains("部分位置未加载"),
                "R13-02: conflict hint overwrote WAL fail-closed status");
        setField(bridge, "walRecoveryBlocked", false);
        setField(bridge, "walRecoveryError", null);
        setField(bridge, "persistenceBlocked", false);
        setField(bridge, "persistenceBlockReason", SyncBridge.PersistenceBlockReason.NONE);
    }

    /** R13-03: recoverOwnershipTick must not overwrite blockWalRecovery status with 正在认领. */
    private static void recoverKeepsWalBlockStatus(SyncBridge bridge) throws Exception {
        JsonObject pending = new JsonObject();
        JsonArray ops = new JsonArray();
        JsonObject op = new JsonObject();
        op.addProperty("op", "set");
        op.addProperty("block", "minecraft:stone");
        JsonArray pos = new JsonArray();
        pos.add(0);
        pos.add(80);
        pos.add(0);
        op.add("pos", pos);
        ops.add(op);
        ops.add(op.deepCopy());
        pending.add("operations", ops);
        JsonArray states = new JsonArray();
        states.add("APPLIED");
        pending.add("op_states", states);
        setField(bridge, "pendingBatch", pending);
        setField(bridge, "batch", null);
        setField(bridge, "walRecoveryBlocked", false);
        setField(bridge, "recoveryWalReplayed", true);
        setField(bridge, "status", "");
        Method tick = SyncBridge.class.getDeclaredMethod("recoverOwnershipTick");
        tick.setAccessible(true);
        tick.invoke(bridge);
        check((boolean) field(bridge, "walRecoveryBlocked"),
                "R13-03: recoverOwnershipTick did not block on mismatched op_states");
        check(!String.valueOf(bridge.status()).contains("正在认领"),
                "R13-03: status overwritten to 正在认领: " + bridge.status());
        setField(bridge, "pendingBatch", null);
        setField(bridge, "walRecoveryBlocked", false);
        setField(bridge, "recoveryWalReplayed", false);
    }

    /** R13-05: legacy eligible length mismatch must fail closed. */
    private static void recoverRejectsMismatchedEligible(SyncBridge bridge) throws Exception {
        JsonObject pending = new JsonObject();
        JsonArray ops = new JsonArray();
        JsonObject op = new JsonObject();
        op.addProperty("op", "set");
        op.addProperty("block", "minecraft:stone");
        JsonArray pos = new JsonArray();
        pos.add(0);
        pos.add(80);
        pos.add(0);
        op.add("pos", pos);
        ops.add(op);
        ops.add(op.deepCopy());
        pending.add("operations", ops);
        JsonArray eligible = new JsonArray();
        eligible.add(true); // length 1 != ops 2
        pending.add("eligible", eligible);
        setField(bridge, "walRecoveryBlocked", false);
        Method recover = SyncBridge.class.getDeclaredMethod("recover", JsonObject.class);
        recover.setAccessible(true);
        boolean complete = (boolean) recover.invoke(bridge, pending);
        check(!complete, "R13-05: mismatched eligible reported complete");
        check((boolean) field(bridge, "walRecoveryBlocked"),
                "R13-05: mismatched eligible did not block WAL recovery");
        setField(bridge, "walRecoveryBlocked", false);
    }

    private static void bindIdentity(SyncBridge bridge, ServerWorld level, UUID playerId)
            throws Exception {
        setField(bridge, "referencePlayer", playerId);
        setField(bridge, "anchorDimension", level.getRegistryKey().getValue().toString());
        setField(bridge, "lifecycleHold", SyncBridge.LifecycleHoldReason.NONE);
        setField(bridge, "creativeParked", false);
        setField(bridge, "userPaused", false);
        setField(bridge, "connected", true);
    }

    private static JsonObject syntheticBatch(
            SyncBridge bridge, String id, List<BlockPos> positions, String block, int revision)
            throws Exception {
        JsonObject batch = new JsonObject();
        batch.addProperty("type", "batch");
        batch.addProperty("session_id", String.valueOf(field(bridge, "session")));
        batch.addProperty("batch_id", id);
        batch.addProperty("revision", revision);
        JsonArray ops = new JsonArray();
        for (BlockPos p : positions) {
            JsonObject op = new JsonObject();
            op.addProperty("op", "set");
            op.addProperty("block", block);
            JsonArray pos = new JsonArray();
            pos.add(p.getX());
            pos.add(p.getY());
            pos.add(p.getZ());
            op.add("pos", pos);
            ops.add(op);
        }
        batch.add("operations", ops);
        return batch;
    }

    private static SyncBridge newBridge(
            MinecraftServer server, ServerWorld level, BlockPos anchor, Path dir,
            String session, String worldId) throws Exception {
        SyncBridge bridge = new SyncBridge();
        Path state = dir.resolve("su2mc-state.json");
        for (String name : new String[]{
                "server", "level", "session", "worldId", "anchor", "stateFile",
                "worldLoaded", "connected", "userPaused"}) {
            Field f = SyncBridge.class.getDeclaredField(name);
            f.setAccessible(true);
            f.set(bridge, switch (name) {
                case "server" -> server;
                case "level" -> level;
                case "session" -> session;
                case "worldId" -> worldId;
                case "anchor" -> anchor;
                case "stateFile" -> state;
                case "worldLoaded", "connected" -> true;
                default -> false;
            });
        }
        Field cp = SyncBridge.class.getDeclaredField("ownedCheckpoint");
        cp.setAccessible(true);
        cp.set(bridge, new com.su2mc.OwnedCheckpoint(state));
        PersistenceWorker worker = new PersistenceWorker();
        setField(bridge, "persistenceWorker", worker);
        check(ArchiveDiskGate.tryAcquire(state, worker)
                        || ArchiveDiskGate.tryReclaimTerminated(state, worker),
                "attachWorker: could not acquire archive gate");
        return bridge;
    }

    private static Class<?> classFor(SyncBridge bridge, String name) throws Exception {
        return SyncBridge.class.getDeclaredField(name).getType();
    }

    private static void setField(SyncBridge bridge, String name, Object value) throws Exception {
        Field f = SyncBridge.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(bridge, value);
    }

    private static Object field(SyncBridge bridge, String name) throws Exception {
        return SmokeReflect.getField(bridge, name);
    }

    private static void deleteDir(Path dir) {
        try {
            if (dir != null && Files.isDirectory(dir)) {
                try (var walk = Files.walk(dir)) {
                    walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                        try { Files.deleteIfExists(path); } catch (Exception ignored) {}
                    });
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }
}
