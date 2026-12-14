package com.su2mc.smoke;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.su2mc.SyncBridge;
import com.su2mc.persistence.ArchiveDiskGate;
import com.su2mc.persistence.PersistenceContext;
import com.su2mc.persistence.PersistenceWorker;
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
import java.util.concurrent.atomic.AtomicInteger;

/**
 * E30-D3.4 archive lifecycle GameTests (D3-R17～R22 + T03).
 * Critical scenarios reuse ONE SyncBridge instance across A→B→A (production BRIDGE reuse).
 */
final class E30D3ArchiveLifecycleChecks {
    private E30D3ArchiveLifecycleChecks() {}

    static void run(MinecraftServer server, BlockPos origin) throws Exception {
        ServerWorld level = server.getOverworld();
        ServerPlayerEntity player = server.getPlayerManager().getPlayerList().getFirst();
        UUID playerId = player.getUuid();
        Set<BlockPos> cleanup = new HashSet<>();
        Path dirA = Files.createTempDirectory("su2mc-e30d34-a-");
        Path dirB = Files.createTempDirectory("su2mc-e30d34-b-");
        SyncBridge bridge = newBridge(server, level, origin, dirA, "d34-session", "d34-world-a");
        try {
            bindIdentity(bridge, level, playerId);
            commitTerminalNoDuplicate(bridge, server, level, origin, cleanup, dirA);
            ackRejectsNonDurableCommit(bridge);
            sameBridgeAToBToA(bridge, server, level, origin, cleanup, dirA, dirB, playerId);
            checkpointContinuationIsolated(bridge, server, level, origin, dirA, dirB, playerId);
            coreFaultBlocksBindAfterRecovery(bridge, server, playerId);
            foreignServerFlushDoesNotRunBusiness(bridge, server);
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
            deleteDir(dirA);
            deleteDir(dirB);
            ArchiveDiskGate.clearAllForTest();
        }
    }

    /** D3-R17: ACK clear + drain must not append a second batch_commit. */
    private static void commitTerminalNoDuplicate(
            SyncBridge bridge, MinecraftServer server, ServerWorld level,
            BlockPos origin, Set<BlockPos> cleanup, Path dir) throws Exception {
        BlockPos cell = origin.add(160, 0, 0);
        cleanup.add(cell);
        level.getChunk(cell);
        level.setBlockState(cell, Blocks.PURPLE_CONCRETE.getDefaultState(), 3);

        Path journal = dir.resolve("su2mc-batch.jsonl");
        String begin = "{\"type\":\"batch_begin\",\"batch_id\":\"d34-commit\",\"session_id\":\""
                + field(bridge, "session") + "\",\"revision\":1,\"operations\":[]}\n";
        String commit = "{\"type\":\"batch_commit\",\"batch_id\":\"d34-commit\",\"session_id\":\""
                + field(bridge, "session") + "\",\"revision\":1}\n";
        Files.writeString(journal, begin + commit);

        JsonObject batch = syntheticBatch(bridge, "d34-commit", List.of(cell),
                "minecraft:purple_concrete", 1);
        JsonArray states = new JsonArray();
        states.add("COMMITTED");
        batch.add("op_states", states);
        setField(bridge, "batch", batch);
        setField(bridge, "pendingBatch", batch.deepCopy());
        setField(bridge, "results", resultsOk(1));
        setField(bridge, "batchBeginDurable", true);
        setField(bridge, "batchCommitMetaDurable", true);
        setField(bridge, "commitWalPhase",
                Enum.valueOf(classFor(bridge, "commitWalPhase").asSubclass(Enum.class), "DURABLE"));
        setField(bridge, "batchPersistPhase",
                Enum.valueOf(classFor(bridge, "batchPersistPhase").asSubclass(Enum.class), "IDLE"));
        setField(bridge, "pendingResultWal", new java.util.ArrayList<>());

        Method publish = SyncBridge.class.getDeclaredMethod("publishBatchAck");
        publish.setAccessible(true);
        publish.invoke(bridge);
        check(field(bridge, "ack") != null, "R17: publishBatchAck did not set ack");
        check("DURABLE".equals(String.valueOf(field(bridge, "commitWalPhase"))),
                "R17: publishBatchAck reset COMMIT away from DURABLE");
        check((boolean) field(bridge, "batchCommitMetaDurable"),
                "R17: publishBatchAck cleared batchCommitMetaDurable");

        int commitsBefore = countWalType(journal, "batch_commit");
        setField(bridge, "ack", null); // network isolation
        Method drain = SyncBridge.class.getDeclaredMethod("drainPendingBatchPersistence");
        drain.setAccessible(true);
        Method tickBody = SyncBridge.class.getDeclaredMethod("tickBody", MinecraftServer.class);
        tickBody.setAccessible(true);
        for (int i = 0; i < 6; i++) {
            drain.invoke(bridge);
            tickBody.invoke(bridge, server);
            bridge.drainPersistenceForTest(server);
        }
        int commitsAfter = countWalType(journal, "batch_commit");
        check(commitsAfter == commitsBefore,
                "R17: duplicate batch_commit after ACK clear before=" + commitsBefore
                        + " after=" + commitsAfter);
        check("DURABLE".equals(String.valueOf(field(bridge, "commitWalPhase"))),
                "R17: drain cleared durable COMMIT after ACK isolation");
        check(level.getBlockState(cell).isOf(Blocks.PURPLE_CONCRETE),
                "R17: Owned/world block lost after ACK isolation drain");
    }

    /** D3-R23: publishBatchAck must not promote APPENDED/NOT_WRITTEN to DURABLE. */
    private static void ackRejectsNonDurableCommit(SyncBridge bridge) throws Exception {
        Method publish = SyncBridge.class.getDeclaredMethod("publishBatchAck");
        publish.setAccessible(true);
        for (String phase : new String[]{"NOT_WRITTEN", "APPENDED"}) {
            JsonObject batch = syntheticBatch(bridge, "d34-r23-" + phase,
                    List.of(new BlockPos(0, 80, 0)), "minecraft:stone", 1);
            setField(bridge, "batch", batch);
            setField(bridge, "results", resultsOk(1));
            setField(bridge, "ack", null);
            setField(bridge, "batchCommitMetaDurable", true);
            setField(bridge, "commitWalPhase",
                    Enum.valueOf(classFor(bridge, "commitWalPhase").asSubclass(Enum.class), phase));
            setField(bridge, "persistenceBlocked", false);
            publish.invoke(bridge);
            check(field(bridge, "ack") == null,
                    "R23: ACK published while commitWalPhase=" + phase);
            check(phase.equals(String.valueOf(field(bridge, "commitWalPhase"))),
                    "R23: publishBatchAck promoted phase from " + phase + " to "
                            + field(bridge, "commitWalPhase"));
            check((boolean) field(bridge, "persistenceBlocked"),
                    "R23: non-durable ACK did not fail-closed phase=" + phase);
        }
        // Restore durable facts for later scenarios on the same bridge.
        setField(bridge, "batch", null);
        setField(bridge, "results", null);
        setField(bridge, "ack", null);
        setField(bridge, "persistenceBlocked", false);
        setField(bridge, "persistenceBlockReason", SyncBridge.PersistenceBlockReason.NONE);
        setField(bridge, "commitWalPhase",
                Enum.valueOf(classFor(bridge, "commitWalPhase").asSubclass(Enum.class), "NOT_WRITTEN"));
        setField(bridge, "batchCommitMetaDurable", false);
    }

    /** D3-R18/T03/T04: same Bridge A WAIT → stop → B work → stop → re-enter A. */
    private static void sameBridgeAToBToA(
            SyncBridge bridge, MinecraftServer server, ServerWorld level, BlockPos origin,
            Set<BlockPos> cleanup, Path dirA, Path dirB, UUID playerId) throws Exception {
        setField(bridge, "reconnectPhase",
                Enum.valueOf(classFor(bridge, "reconnectPhase").asSubclass(Enum.class),
                        "WAIT_OLD_DISK_TASK"));
        setField(bridge, "reconnectPlayerId", playerId);
        setField(bridge, "pendingAckAfterCheckpoint", dummyContinuation(bridge, "leak-a"));
        setField(bridge, "ack", new JsonObject());
        setField(bridge, "batch", syntheticBatch(bridge, "leak-batch",
                List.of(origin.add(170, 0, 0)), "minecraft:stone", 1));

        bridge.stop(server);
        // T04: production stop() alone must clear reconnect / continuation / batch identity.
        check("IDLE".equals(String.valueOf(field(bridge, "reconnectPhase"))),
                "R18: stop left reconnectPhase=" + field(bridge, "reconnectPhase"));
        check(field(bridge, "reconnectPlayerId") == null, "R18: stop left reconnectPlayerId");
        check(field(bridge, "pendingAckAfterCheckpoint") == null,
                "R19: stop left pendingAckAfterCheckpoint");
        check(field(bridge, "batch") == null, "T04: stop left batch");
        check(field(bridge, "ack") == null, "T04: stop left ack");
        check(field(bridge, "server") == null, "T04: stop left server");

        // Re-enter archive B via attach helpers only — do not wipe stop()-owned fields again.
        reattach(bridge, server, level, origin.add(32, 0, 0), dirB, "d34-session-b", "d34-world-b");
        bindIdentity(bridge, level, playerId);
        check("IDLE".equals(String.valueOf(field(bridge, "reconnectPhase"))),
                "R18: B inherited WAIT reconnectPhase");
        check(field(bridge, "pendingAckAfterCheckpoint") == null,
                "R19: B inherited A checkpoint continuation");

        BlockPos bCell = origin.add(176, 0, 0);
        cleanup.add(bCell);
        level.getChunk(bCell);
        level.setBlockState(bCell, Blocks.YELLOW_CONCRETE.getDefaultState(), 3);
        @SuppressWarnings("unchecked")
        java.util.Map<BlockPos, String> owned =
                (java.util.Map<BlockPos, String>) field(bridge, "owned");
        owned.put(bCell, "minecraft:yellow_concrete");

        bridge.stop(server);
        reattach(bridge, server, level, origin, dirA, "d34-session", "d34-world-a");
        bindIdentity(bridge, level, playerId);
        check("IDLE".equals(String.valueOf(field(bridge, "reconnectPhase"))),
                "R18: A re-entry inherited reconnect WAIT");
        check(field(bridge, "reconnectPlayerId") == null, "R18: A re-entry left reconnectPlayerId");
        check(field(bridge, "pendingAckAfterCheckpoint") == null,
                "R19: A re-entry left checkpoint continuation");
    }

    /** D3-R24: flush with a foreign expected server must not run queued business hops. */
    private static void foreignServerFlushDoesNotRunBusiness(
            SyncBridge bridge, MinecraftServer server) throws Exception {
        AtomicInteger ran = new AtomicInteger();
        @SuppressWarnings("unchecked")
        java.util.Queue<Object> hops =
                (java.util.Queue<Object>) field(bridge, "pendingPersistenceHops");
        Class<?> hopClass = null;
        for (Class<?> c : SyncBridge.class.getDeclaredClasses()) {
            if (c.getSimpleName().equals("PersistenceHop")) hopClass = c;
        }
        check(hopClass != null, "R24: PersistenceHop missing");
        PersistenceContext ctx = new PersistenceContext(
                String.valueOf(field(bridge, "worldId")),
                String.valueOf(field(bridge, "session")),
                ((Number) field(bridge, "generation")).intValue(),
                (Path) field(bridge, "stateFile"));
        var ctor = hopClass.getDeclaredConstructor(
                MinecraftServer.class, PersistenceContext.class, long.class, Runnable.class);
        ctor.setAccessible(true);
        // Queue a hop owned by the live server, then flush with a null expected (foreign/mismatched entry).
        hops.offer(ctor.newInstance(server, ctx, 0L, (Runnable) ran::incrementAndGet));
        Method flush = SyncBridge.class.getDeclaredMethod(
                "flushPendingPersistenceCallback", MinecraftServer.class);
        flush.setAccessible(true);
        flush.invoke(bridge, new Object[]{null});
        check(ran.get() == 0, "R24: null expected flush ran business hop");
        check(!hops.isEmpty(), "R24: null expected flush drained queue");
        // Live server+thread flush must still consume.
        flush.invoke(bridge, server);
        check(ran.get() == 1, "R24: live server flush did not run hop");
        check(hops.isEmpty(), "R24: live server flush left hops");
    }

    /** D3-R19: A continuation must not publish B ACK after stop/reattach. */
    private static void checkpointContinuationIsolated(
            SyncBridge bridge, MinecraftServer server, ServerWorld level, BlockPos origin,
            Path dirA, Path dirB, UUID playerId) throws Exception {
        reattach(bridge, server, level, origin, dirA, "d34-cp-a", "d34-world-a");
        bindIdentity(bridge, level, playerId);
        JsonObject batchA = syntheticBatch(bridge, "d34-cp-a", List.of(origin.add(180, 0, 0)),
                "minecraft:blue_concrete", 1);
        setField(bridge, "batch", batchA);
        setField(bridge, "results", resultsOk(1));
        setField(bridge, "pendingAckAfterCheckpoint", dummyContinuation(bridge, "d34-cp-a"));

        bridge.stop(server);
        check(field(bridge, "pendingAckAfterCheckpoint") == null,
                "R19: continuation survived stop");

        reattach(bridge, server, level, origin.add(48, 0, 0), dirB, "d34-cp-b", "d34-world-b");
        bindIdentity(bridge, level, playerId);
        JsonObject batchB = syntheticBatch(bridge, "d34-cp-b", List.of(origin.add(184, 0, 0)),
                "minecraft:red_concrete", 1);
        setField(bridge, "batch", batchB);
        setField(bridge, "results", resultsOk(1));
        setField(bridge, "ack", null);

        // Inject a stale continuation that points at A identity while bridge is on B.
        Class<?> contClass = null;
        for (Class<?> c : SyncBridge.class.getDeclaredClasses()) {
            if (c.getSimpleName().equals("PendingAckContinuation")) contClass = c;
        }
        check(contClass != null, "R19: PendingAckContinuation missing");
        PersistenceContext stale = new PersistenceContext("d34-world-a", "d34-cp-a", 1,
                dirA.resolve("su2mc-state.json"));
        var ctor = contClass.getDeclaredConstructor(
                PersistenceContext.class, String.class, String.class, Runnable.class);
        ctor.setAccessible(true);
        AtomicInteger ran = new AtomicInteger();
        Object staleCont = ctor.newInstance(stale, "d34-cp-a", "d34-cp-a", (Runnable) ran::incrementAndGet);
        setField(bridge, "pendingAckAfterCheckpoint", staleCont);

        Method run = SyncBridge.class.getDeclaredMethod("runPendingAckAfterCheckpoint");
        run.setAccessible(true);
        run.invoke(bridge);
        check(ran.get() == 0, "R19: stale A continuation published on B");
        check(field(bridge, "ack") == null, "R19: B ack published by A continuation");
    }

    /** D3-R21: bindAfterRecovery + RECOVERY_REQUIRED must not auto requestBind. */
    private static void coreFaultBlocksBindAfterRecovery(
            SyncBridge bridge, MinecraftServer server, UUID playerId) throws Exception {
        setField(bridge, "referencePlayer", playerId);
        setField(bridge, "worldLoaded", true);
        setField(bridge, "connected", false);
        setField(bridge, "busy", false);
        setField(bridge, "bindAfterRecovery", true);
        setField(bridge, "automaticConnect", false);
        setField(bridge, "coreRecoveryFaulted", false);
        setField(bridge, "lifecycleHold", SyncBridge.LifecycleHoldReason.NONE);
        setField(bridge, "creativeParked", false);
        setField(bridge, "userPaused", false);
        setField(bridge, "nextConnect", 0L);

        Method handle = SyncBridge.class.getDeclaredMethod("handleCoreRecoveryFailure", String.class);
        handle.setAccessible(true);
        handle.invoke(bridge, "RECOVERY_REQUIRED");
        check(!(boolean) field(bridge, "bindAfterRecovery"), "R21: bindAfterRecovery not cleared");

        long ticketBefore = ((Number) field(bridge, "requestTicket")).longValue();
        Method tickBody = SyncBridge.class.getDeclaredMethod("tickBody", MinecraftServer.class);
        tickBody.setAccessible(true);
        tickBody.invoke(bridge, server);
        long ticketAfter = ((Number) field(bridge, "requestTicket")).longValue();
        // requestBind would bump requestTicket via request(); ensure no new bind was issued.
        check(ticketAfter == ticketBefore,
                "R21: tick issued network request after Core fault ticketBefore="
                        + ticketBefore + " after=" + ticketAfter);
        check((boolean) field(bridge, "coreRecoveryFaulted"), "R21: fault cleared unexpectedly");
    }

    private static Object dummyContinuation(SyncBridge bridge, String batchId) throws Exception {
        Class<?> contClass = null;
        for (Class<?> c : SyncBridge.class.getDeclaredClasses()) {
            if (c.getSimpleName().equals("PendingAckContinuation")) contClass = c;
        }
        if (contClass == null) return null;
        PersistenceContext ctx = new PersistenceContext(
                String.valueOf(field(bridge, "worldId")),
                String.valueOf(field(bridge, "session")),
                ((Number) field(bridge, "generation")).intValue(),
                (Path) field(bridge, "stateFile"));
        var ctor = contClass.getDeclaredConstructor(
                PersistenceContext.class, String.class, String.class, Runnable.class);
        ctor.setAccessible(true);
        return ctor.newInstance(ctx, String.valueOf(field(bridge, "session")), batchId, (Runnable) () -> {});
    }

    /**
     * T04: attach next archive after production {@code stop()} — do not manually clear
     * reconnect/ACK/continuation fields under test (those must already be idle from stop).
     */
    private static void reattach(
            SyncBridge bridge, MinecraftServer server, ServerWorld level, BlockPos anchor,
            Path dir, String session, String worldId) throws Exception {
        Path state = dir.resolve("su2mc-state.json");
        check("IDLE".equals(String.valueOf(field(bridge, "reconnectPhase"))),
                "T04: reattach while reconnectPhase=" + field(bridge, "reconnectPhase"));
        check(field(bridge, "pendingAckAfterCheckpoint") == null,
                "T04: reattach while pendingAckAfterCheckpoint still set");
        check(field(bridge, "batch") == null && field(bridge, "ack") == null,
                "T04: reattach while batch/ack still set");
        // Release any prior Worker/gate before acquiring the next archive (same Bridge reuse).
        Object prevWorker = field(bridge, "persistenceWorker");
        Path prevState = (Path) field(bridge, "stateFile");
        if (prevWorker instanceof PersistenceWorker pw) {
            pw.shutdownGracefully(500L);
            if (prevState != null) ArchiveDiskGate.release(prevState, pw);
        }
        setField(bridge, "persistenceWorker", null);
        setField(bridge, "server", server);
        setField(bridge, "level", level);
        setField(bridge, "anchor", anchor);
        setField(bridge, "stateFile", state);
        setField(bridge, "session", session);
        setField(bridge, "worldId", worldId);
        setField(bridge, "worldLoaded", true);
        setField(bridge, "connected", false);
        setField(bridge, "archiveWriteBlocked", false);
        setField(bridge, "pendingBatch", null);
        setField(bridge, "coreRecoveryFaulted", false);
        setField(bridge, "pairingSwitchPending", false);
        setField(bridge, "bindAfterRecovery", false);
        setField(bridge, "automaticConnect", false);
        Field cp = SyncBridge.class.getDeclaredField("ownedCheckpoint");
        cp.setAccessible(true);
        cp.set(bridge, new com.su2mc.OwnedCheckpoint(state));
        PersistenceWorker worker = new PersistenceWorker();
        setField(bridge, "persistenceWorker", worker);
        check(ArchiveDiskGate.tryAcquire(state, worker)
                        || ArchiveDiskGate.tryReclaimTerminated(state, worker),
                "reattach: archive gate state=" + state);
        @SuppressWarnings("unchecked")
        java.util.Map<?, ?> owned = (java.util.Map<?, ?>) field(bridge, "owned");
        owned.clear();
    }

    private static void bindIdentity(SyncBridge bridge, ServerWorld level, UUID playerId)
            throws Exception {
        setField(bridge, "referencePlayer", playerId);
        setField(bridge, "anchorDimension", level.getRegistryKey().getValue().toString());
        setField(bridge, "lifecycleHold", SyncBridge.LifecycleHoldReason.NONE);
        setField(bridge, "creativeParked", false);
        setField(bridge, "userPaused", false);
        setField(bridge, "connected", true);
        setField(bridge, "coreRecoveryFaulted", false);
        setField(bridge, "pairingSwitchPending", false);
        setField(bridge, "userConnectWanted", false);
        setField(bridge, "worldLoaded", true);
    }

    private static int countWalType(Path journal, String type) throws Exception {
        if (!Files.isRegularFile(journal)) return 0;
        int n = 0;
        for (String line : Files.readAllLines(journal)) {
            if (line.contains("\"type\":\"" + type + "\"")) n++;
        }
        return n;
    }

    private static JsonArray resultsOk(int n) {
        JsonArray a = new JsonArray();
        for (int i = 0; i < n; i++) a.add("ok");
        return a;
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
