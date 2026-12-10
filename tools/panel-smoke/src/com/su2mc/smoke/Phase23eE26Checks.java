package com.su2mc.smoke;

import com.google.gson.JsonObject;
import com.su2mc.SyncBridge;
import com.su2mc.persistence.ArchiveDiskGate;
import com.su2mc.persistence.PersistenceWorker;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Wave E-D E26 MC subset — async cancel recovery / observer / cycle budget.
 * Full Scene/Bind/Undo segment matrix lives in Core {@code test_phase23e_e26}.
 */
final class Phase23eE26Checks {
    private Phase23eE26Checks() {}

    static void run(MinecraftServer server, BlockPos origin) throws Exception {
        ServerWorld level = server.getOverworld();
        Path dir = Files.createTempDirectory("su2mc-23e-e26-");
        SyncBridge bridge = newBridge(server, level, origin, dir);
        try {
            e26_08AsyncCancelThenManualRecover(bridge, server);
            edR06ManualRecoverResetsCycleBudget(bridge, server);
            e26_08OldCallbackIgnoredAfterGenerationBump(bridge);
            e26_observerDoesNotRetainStaticToken();
        } finally {
            SyncBridge.testCancelHttpDelayMs = 0L;
            SyncBridge.testCancelHttpForceFail = false;
            SyncBridge.testOnCancelHttp = null;
            try {
                if (field(bridge, "server") == server) bridge.stop(server);
            } catch (Exception ignored) {}
            deleteDir(dir);
            ArchiveDiskGate.clearAllForTest();
        }
    }

    /** E26-08 + ED-R05: CANCEL_FAILED → connect recovers without clearing notice; cancel HTTP fires. */
    private static void e26_08AsyncCancelThenManualRecover(SyncBridge bridge, MinecraftServer server)
            throws Exception {
        armPayload(bridge, "e26-08");
        JsonObject notice = new JsonObject();
        notice.addProperty("undo_id", "e26-08-notice");
        Field undoNotice = SyncBridge.class.getDeclaredField("undoNotice");
        undoNotice.setAccessible(true);
        undoNotice.set(bridge, notice);
        Field connected = SyncBridge.class.getDeclaredField("connected");
        connected.setAccessible(true);
        connected.set(bridge, true);
        @SuppressWarnings({"unchecked", "rawtypes"})
        Class phaseCls = Class.forName("com.su2mc.SyncBridge$PayloadCancelPhase");
        Field phaseF = SyncBridge.class.getDeclaredField("payloadCancelPhase");
        phaseF.setAccessible(true);
        phaseF.set(bridge, Enum.valueOf(phaseCls, "CANCEL_FAILED"));
        Field attempts = SyncBridge.class.getDeclaredField("payloadCancelAttempts");
        attempts.setAccessible(true);
        attempts.setInt(bridge, 3);

        AtomicInteger cancels = new AtomicInteger();
        SyncBridge.testOnCancelHttp = snap -> cancels.incrementAndGet();
        SyncBridge.testCancelHttpForceFail = true;
        bridge.connect(server, server.getPlayerManager().getPlayerList().getFirst().getUuid());
        check(field(bridge, "undoNotice") == notice, "E26-08: notice cleared by connect recover");
        check(field(bridge, "payloadParts") != null, "E26-08: payload cleared by connect recover");
        // Observer runs on io thread inside sendCancelHttp — no server.execute pump required.
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < deadline && cancels.get() == 0)
            Thread.sleep(20L);
        check(cancels.get() >= 1, "E26-08: connect recover did not fire cancel HTTP");
        SyncBridge.testCancelHttpForceFail = false;
        SyncBridge.testOnCancelHttp = null;
        clearPayload(bridge);
        undoNotice.set(bridge, null);
    }

    /** ED-R06: Connect after auto budget exhaust resets cycles and fires cancel. */
    private static void edR06ManualRecoverResetsCycleBudget(SyncBridge bridge, MinecraftServer server)
            throws Exception {
        armPayload(bridge, "ed-r06");
        JsonObject notice = new JsonObject();
        notice.addProperty("undo_id", "ed-r06-notice");
        Field undoNotice = SyncBridge.class.getDeclaredField("undoNotice");
        undoNotice.setAccessible(true);
        undoNotice.set(bridge, notice);
        Field connected = SyncBridge.class.getDeclaredField("connected");
        connected.setAccessible(true);
        connected.set(bridge, true);
        @SuppressWarnings({"unchecked", "rawtypes"})
        Class phaseCls = Class.forName("com.su2mc.SyncBridge$PayloadCancelPhase");
        Field phaseF = SyncBridge.class.getDeclaredField("payloadCancelPhase");
        phaseF.setAccessible(true);
        phaseF.set(bridge, Enum.valueOf(phaseCls, "CANCEL_FAILED"));
        Field cycles = SyncBridge.class.getDeclaredField("payloadRecoveryCycles");
        cycles.setAccessible(true);
        cycles.setInt(bridge, 3);
        AtomicInteger cancels = new AtomicInteger();
        SyncBridge.testOnCancelHttp = snap -> cancels.incrementAndGet();
        SyncBridge.testCancelHttpForceFail = true;
        bridge.connect(server, server.getPlayerManager().getPlayerList().getFirst().getUuid());
        check(((Number) field(bridge, "payloadRecoveryCycles")).intValue() == 0,
                "ED-R06: cycles not reset on manual Connect");
        check(field(bridge, "undoNotice") == notice, "ED-R06: undo notice cleared");
        check(field(bridge, "payloadParts") != null, "ED-R06: payload cleared");
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < deadline && cancels.get() == 0)
            Thread.sleep(20L);
        check(cancels.get() >= 1, "ED-R06: manual recover did not fire cancel HTTP");
        check(bridge.status() != null && bridge.status().contains("手动"),
                "ED-R06: status should mark manual recover: " + bridge.status());
        SyncBridge.testCancelHttpForceFail = false;
        SyncBridge.testOnCancelHttp = null;
        clearPayload(bridge);
        undoNotice.set(bridge, null);
    }

    /** Late cancel callback after generation bump must not remint. */
    private static void e26_08OldCallbackIgnoredAfterGenerationBump(SyncBridge bridge)
            throws Exception {
        armPayload(bridge, "e26-gen");
        Method capture = SyncBridge.class.getDeclaredMethod("capturePayloadCancelIdentity");
        capture.setAccessible(true);
        capture.invoke(bridge);
        Field ticketF = SyncBridge.class.getDeclaredField("payloadCancelTicket");
        ticketF.setAccessible(true);
        ticketF.setLong(bridge, 7L);
        @SuppressWarnings({"unchecked", "rawtypes"})
        Class phaseCls = Class.forName("com.su2mc.SyncBridge$PayloadCancelPhase");
        Field phaseF = SyncBridge.class.getDeclaredField("payloadCancelPhase");
        phaseF.setAccessible(true);
        phaseF.set(bridge, Enum.valueOf(phaseCls, "CANCEL_PENDING"));
        Object snap = field(bridge, "payloadCancelIdentity");
        Field gen = SyncBridge.class.getDeclaredField("generation");
        gen.setAccessible(true);
        int oldGen = gen.getInt(bridge);
        gen.setInt(bridge, oldGen + 1);
        Method onDone = SyncBridge.class.getDeclaredMethod(
                "onPayloadCancelHttpDone", long.class, int.class,
                SyncBridge.PayloadCancelIdentity.class, Exception.class);
        onDone.setAccessible(true);
        String ridBefore = String.valueOf(field(bridge, "payloadRequestId"));
        onDone.invoke(bridge, 7L, oldGen, snap, null);
        check(ridBefore.equals(String.valueOf(field(bridge, "payloadRequestId"))),
                "E26-08: stale cancel reminted request id");
        clearPayload(bridge);
    }

    private static void e26_observerDoesNotRetainStaticToken() throws Exception {
        Field tokenField = SyncBridge.class.getDeclaredField("testOnCancelHttp");
        check(tokenField.getType().getName().contains("Consumer"),
                "E26: expected Consumer observer, not static token field");
        try {
            SyncBridge.class.getDeclaredField("testLastCancelToken");
            throw new AssertionError("E26: testLastCancelToken must be removed");
        } catch (NoSuchFieldException expected) {
            // ok
        }
    }

    private static void armPayload(SyncBridge bridge, String rid) throws Exception {
        Field parts = SyncBridge.class.getDeclaredField("payloadParts");
        parts.setAccessible(true);
        parts.set(bridge, List.of("[]"));
        Field ridF = SyncBridge.class.getDeclaredField("payloadRequestId");
        ridF.setAccessible(true);
        ridF.set(bridge, rid);
        Field kind = SyncBridge.class.getDeclaredField("payloadKind");
        kind.setAccessible(true);
        kind.set(bridge, "undo");
        Field commit = SyncBridge.class.getDeclaredField("payloadCommit");
        commit.setAccessible(true);
        commit.set(bridge, new JsonObject());
        Field token = SyncBridge.class.getDeclaredField("token");
        token.setAccessible(true);
        token.set(bridge, "test-token-e26-abcdefgh");
        Field port = SyncBridge.class.getDeclaredField("port");
        port.setAccessible(true);
        port.setInt(bridge, 32123);
        Method capture = SyncBridge.class.getDeclaredMethod("capturePayloadCancelIdentity");
        capture.setAccessible(true);
        capture.invoke(bridge);
    }

    private static void clearPayload(SyncBridge bridge) throws Exception {
        Method clear = SyncBridge.class.getDeclaredMethod("clearPayloadContext");
        clear.setAccessible(true);
        clear.invoke(bridge);
    }

    private static SyncBridge newBridge(
            MinecraftServer server, ServerWorld level, BlockPos anchor, Path dir) throws Exception {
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
                case "session" -> "e26-session";
                case "worldId" -> "e26-world";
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
        Field pw = SyncBridge.class.getDeclaredField("persistenceWorker");
        pw.setAccessible(true);
        pw.set(bridge, worker);
        check(ArchiveDiskGate.tryAcquire(state, worker)
                        || ArchiveDiskGate.tryReclaimTerminated(state, worker),
                "E26 attachWorker: gate");
        return bridge;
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
        } catch (Exception ignored) {}
    }

    private static Object field(SyncBridge bridge, String name) throws Exception {
        Field f = SyncBridge.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(bridge);
    }

    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }
}
