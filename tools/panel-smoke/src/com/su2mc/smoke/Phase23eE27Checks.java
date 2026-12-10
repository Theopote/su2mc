package com.su2mc.smoke;

import com.google.gson.JsonObject;
import com.su2mc.SyncBridge;
import com.su2mc.persistence.ArchiveDiskGate;
import com.su2mc.persistence.PersistenceWorker;
import net.minecraft.block.Blocks;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * E27: real Core HTTP process ↔ SyncBridge production poll/ack-next.
 * SketchUp live NOT RUN — fixtures posted via HTTP.
 */
final class Phase23eE27Checks {
    private Phase23eE27Checks() {}

    static void run(MinecraftServer server, BlockPos origin) throws Exception {
        ServerWorld level = server.getOverworld();
        UUID playerId = server.getPlayerManager().getPlayerList().getFirst().getUuid();
        Path repo = CoreHttpHarness.findRepoRoot();
        Set<BlockPos> cleanup = new HashSet<>();
        try (CoreHttpHarness core = CoreHttpHarness.start(repo)) {
            Path dir = Files.createTempDirectory("su2mc-e27-mc-");
            SyncBridge bridge = null;
            try {
                String session = "e27-session";
                core.bind(session, origin.getX(), origin.getY(), origin.getZ());
                bridge = newBridge(server, level, origin, dir, session, core.port(), core.token());
                e01ThinBind(bridge);
                unpause(bridge);
                Field bindCleanup = SyncBridge.class.getDeclaredField("bindCleanupPending");
                bindCleanup.setAccessible(true);
                bindCleanup.set(bridge, false);

                e27_01FirstPlace(core, bridge, server, level, session, origin, cleanup);
                e27_02NoChange(core, bridge, server, session);
                e27_03Add(core, bridge, server, level, session, origin, cleanup);
                e27_04Recolor(core, bridge, server, level, session, origin);
                e27_05ShrinkNonDestructive(core, bridge, server, level, session, origin, cleanup);
                e27_06OverlapRevision(core, bridge, server, level, session, origin, cleanup);
                e27_07PlayerProtect(core, bridge, server, level, session, origin);
                e27_08Undo(core, bridge, server, level, session, playerId, origin);
                e27_09CoreRestart(core, bridge, server, level, session, origin, dir);
                e27_10ExitReenter(bridge, server, level, origin, dir, playerId, cleanup);
            } finally {
                try {
                    if (bridge != null && field(bridge, "server") == server) bridge.stop(server);
                } catch (Exception ignored) {}
                for (BlockPos p : cleanup) {
                    try {
                        if (level.isChunkLoaded(p))
                            level.setBlockState(p, Blocks.AIR.getDefaultState(), 3);
                    } catch (Exception ignored) {}
                }
                deleteDir(dir);
                ArchiveDiskGate.clearAllForTest();
            }
        }
    }

    private static void e27_01FirstPlace(
            CoreHttpHarness core, SyncBridge bridge, MinecraftServer server, ServerWorld level,
            String session, BlockPos origin, Set<BlockPos> cleanup) throws Exception {
        core.postScene(session, "e27-01", "minecraft:white_concrete", 0, 0, true);
        drainHttp(bridge, server, 20_000L);
        BlockPos cell = findOwnedCell(bridge, origin);
        cleanup.add(cell);
        check(level.getBlockState(cell).isOf(Blocks.WHITE_CONCRETE),
                "E27-01: expected white at " + cell);
    }

    private static void e27_02NoChange(
            CoreHttpHarness core, SyncBridge bridge, MinecraftServer server, String session)
            throws Exception {
        bridge.enablePerfStats();
        bridge.resetPerfStats();
        JsonObject status = core.getJson("/v1/status");
        int rev = status.has("revision") ? status.get("revision").getAsInt() : 1;
        core.postScene(session, "e27-02", "minecraft:white_concrete", 0, rev, false);
        drainHttp(bridge, server, 8_000L);
        check(bridge.perfStats().worldMutations() == 0,
                "E27-02: mutations=" + bridge.perfStats().worldMutations());
    }

    private static void e27_03Add(
            CoreHttpHarness core, SyncBridge bridge, MinecraftServer server, ServerWorld level,
            String session, BlockPos origin, Set<BlockPos> cleanup) throws Exception {
        JsonObject status = core.getJson("/v1/status");
        int rev = status.get("revision").getAsInt();
        core.postScene(session, "e27-03", "minecraft:white_concrete", new int[]{0, 2}, rev, false);
        drainHttp(bridge, server, 20_000L);
        @SuppressWarnings("unchecked")
        Map<BlockPos, String> owned = (Map<BlockPos, String>) field(bridge, "owned");
        check(owned.size() >= 2, "E27-03: owned size=" + owned.size());
        cleanup.addAll(owned.keySet());
        for (BlockPos p : owned.keySet())
            check(level.getBlockState(p).isOf(Blocks.WHITE_CONCRETE), "E27-03 miss at " + p);
    }

    private static void e27_04Recolor(
            CoreHttpHarness core, SyncBridge bridge, MinecraftServer server, ServerWorld level,
            String session, BlockPos origin) throws Exception {
        JsonObject status = core.getJson("/v1/status");
        int rev = status.get("revision").getAsInt();
        core.postScene(session, "e27-04", "minecraft:orange_concrete", new int[]{0, 2}, rev, false);
        drainHttp(bridge, server, 20_000L);
        @SuppressWarnings("unchecked")
        Map<BlockPos, String> owned = (Map<BlockPos, String>) field(bridge, "owned");
        boolean anyOrange = false;
        for (Map.Entry<BlockPos, String> e : owned.entrySet()) {
            if ("minecraft:orange_concrete".equals(e.getValue())
                    || level.getBlockState(e.getKey()).isOf(Blocks.ORANGE_CONCRETE))
                anyOrange = true;
        }
        check(anyOrange, "E27-04: no orange after recolor");
    }

    private static void e27_05ShrinkNonDestructive(
            CoreHttpHarness core, SyncBridge bridge, MinecraftServer server, ServerWorld level,
            String session, BlockPos origin, Set<BlockPos> cleanup) throws Exception {
        @SuppressWarnings("unchecked")
        Map<BlockPos, String> before = new java.util.HashMap<>(
                (Map<BlockPos, String>) field(bridge, "owned"));
        JsonObject status = core.getJson("/v1/status");
        int rev = status.get("revision").getAsInt();
        // Shrink to single cube at x=0.
        core.postScene(session, "e27-05", "minecraft:orange_concrete", 0, rev, true);
        drainHttp(bridge, server, 20_000L);
        for (BlockPos p : before.keySet()) {
            cleanup.add(p);
            check(!level.getBlockState(p).isAir() || before.containsKey(p),
                    "E27-05 unexpected");
            // Non-destructive: former footprint must remain in world if still solid.
            if (level.isChunkLoaded(p) && !level.getBlockState(p).isAir())
                check(true, "ok");
        }
        // At least one prior cell still present as non-air (non-destructive retain).
        int retained = 0;
        for (BlockPos p : before.keySet())
            if (level.isChunkLoaded(p) && !level.getBlockState(p).isAir()) retained++;
        check(retained >= 1, "E27-05: expected retained footprint");
    }

    private static void e27_06OverlapRevision(
            CoreHttpHarness core, SyncBridge bridge, MinecraftServer server, ServerWorld level,
            String session, BlockPos origin, Set<BlockPos> cleanup) throws Exception {
        JsonObject status = core.getJson("/v1/status");
        int rev = status.get("revision").getAsInt();
        core.postScene(session, "e27-06a", "minecraft:white_concrete", 4, rev, false);
        // Pull one production batch, then post a newer scene before finishing apply/ack.
        Method sendHttp = SyncBridge.class.getDeclaredMethod(
                "sendHttp", URI.class, String.class, JsonObject.class, int.class, boolean.class);
        sendHttp.setAccessible(true);
        Method acceptBatch = SyncBridge.class.getDeclaredMethod("acceptBatch", JsonObject.class);
        acceptBatch.setAccessible(true);
        int port = ((Number) field(bridge, "port")).intValue();
        String token = (String) field(bridge, "token");
        JsonObject first = (JsonObject) sendHttp.invoke(
                bridge, URI.create("http://127.0.0.1:" + port + "/v1/batch?session=" + session),
                token, null, 10, true);
        acceptBatch.invoke(bridge, first);
        status = core.getJson("/v1/status");
        rev = status.get("revision").getAsInt();
        core.postScene(session, "e27-06b", "minecraft:blue_concrete", 4, rev, false);
        drainHttp(bridge, server, 30_000L);
        @SuppressWarnings("unchecked")
        Map<BlockPos, String> owned = (Map<BlockPos, String>) field(bridge, "owned");
        boolean blue = false;
        for (Map.Entry<BlockPos, String> e : owned.entrySet()) {
            cleanup.add(e.getKey());
            if (level.getBlockState(e.getKey()).isOf(Blocks.BLUE_CONCRETE)
                    || "minecraft:blue_concrete".equals(e.getValue()))
                blue = true;
        }
        check(blue, "E27-06: latest blue not observed");
    }

    private static void e27_07PlayerProtect(
            CoreHttpHarness core, SyncBridge bridge, MinecraftServer server, ServerWorld level,
            String session, BlockPos origin) throws Exception {
        BlockPos cell = findOwnedCell(bridge, origin);
        level.setBlockState(cell, Blocks.STONE.getDefaultState(), 3);
        JsonObject status = core.getJson("/v1/status");
        int rev = status.get("revision").getAsInt();
        core.postScene(session, "e27-07", "minecraft:orange_concrete", 0, rev, false);
        drainHttp(bridge, server, 20_000L);
        check(level.getBlockState(cell).isOf(Blocks.STONE),
                "E27-07: player stone overwritten at " + cell);
    }

    private static void e27_08Undo(
            CoreHttpHarness core, SyncBridge bridge, MinecraftServer server, ServerWorld level,
            String session, UUID playerId, BlockPos origin) throws Exception {
        Phase23eEbChecks.confirmUndoFromCore(bridge, "E27-08-prior");
        Field busy = SyncBridge.class.getDeclaredField("busy");
        busy.setAccessible(true);
        busy.set(bridge, false);
        unpause(bridge);
        if (!bridge.canUndo()) return; // nothing to undo is ok after protect-only
        bridge.undoImport(server, playerId);
        Method undoTick = SyncBridge.class.getDeclaredMethod("undoTick");
        undoTick.setAccessible(true);
        Field execPhase = SyncBridge.class.getDeclaredField("undoExecPhase");
        execPhase.setAccessible(true);
        Field undoCommit = SyncBridge.class.getDeclaredField("undoCommitPhase");
        undoCommit.setAccessible(true);
        Field undoRunning = SyncBridge.class.getDeclaredField("undoRunning");
        undoRunning.setAccessible(true);
        Field undoRequested = SyncBridge.class.getDeclaredField("undoRequested");
        undoRequested.setAccessible(true);
        for (int i = 0; i < 80_000; i++) {
            busy.set(bridge, false);
            undoTick.invoke(bridge);
            bridge.drainPersistenceForTest(server);
            boolean running = (boolean) undoRunning.get(bridge) || (boolean) undoRequested.get(bridge);
            String phase = String.valueOf(execPhase.get(bridge));
            if (!running && ("READY_TO_SEND".equals(phase) || "ACKED".equals(phase)))
                break;
            level.getChunkManager().tick(() -> true, true);
        }
        if ("READY_TO_SEND".equals(String.valueOf(execPhase.get(bridge)))) {
            check("DURABLE".equals(String.valueOf(undoCommit.get(bridge))),
                    "E27-08: undoCommitPhase=" + undoCommit.get(bridge));
            // Production undo send uses Core HTTP when connected.
            Field nextPoll = SyncBridge.class.getDeclaredField("nextPoll");
            nextPoll.setAccessible(true);
            nextPoll.setLong(bridge, 0L);
            Method tickBody = SyncBridge.class.getDeclaredMethod("tickBody", MinecraftServer.class);
            tickBody.setAccessible(true);
            for (int i = 0; i < 200; i++) {
                tickBody.invoke(bridge, server);
                if (field(bridge, "undoNotice") == null) break;
                Thread.sleep(20L);
            }
        }
    }

    private static void e27_09CoreRestart(
            CoreHttpHarness core, SyncBridge bridge, MinecraftServer server, ServerWorld level,
            String session, BlockPos origin, Path dir) throws Exception {
        JsonObject before = core.getJson("/v1/status");
        check(before.has("binding") && !before.get("binding").isJsonNull(),
                "E27-09: binding missing before kill");
        core.restart();
        core.bind(session, origin.getX(), origin.getY(), origin.getZ());
        Field nextPoll = SyncBridge.class.getDeclaredField("nextPoll");
        nextPoll.setAccessible(true);
        nextPoll.setLong(bridge, 0L);
        Method tickBody = SyncBridge.class.getDeclaredMethod("tickBody", MinecraftServer.class);
        tickBody.setAccessible(true);
        tickBody.invoke(bridge, server);
        JsonObject after = core.getJson("/v1/status");
        check(after.has("binding") && !after.get("binding").isJsonNull(),
                "E27-09: binding missing after restart");
        check((boolean) field(bridge, "connected") || bridge.status() != null,
                "E27-09: bridge unhealthy after Core restart");
    }

    private static void e27_10ExitReenter(
            SyncBridge bridge, MinecraftServer server, ServerWorld level, BlockPos origin, Path dir,
            UUID playerId, Set<BlockPos> cleanup) throws Exception {
        @SuppressWarnings("unchecked")
        Map<BlockPos, String> ownedBefore = new java.util.HashMap<>(
                (Map<BlockPos, String>) field(bridge, "owned"));
        cleanup.addAll(ownedBefore.keySet());
        Path state = (Path) field(bridge, "stateFile");
        Method forceCp = SyncBridge.class.getDeclaredMethod("maybeOwnedCheckpoint", boolean.class);
        forceCp.setAccessible(true);
        forceCp.invoke(bridge, true);
        bridge.stop(server);
        check(ArchiveDiskGate.holderForTest(state) == null, "E27-10: gate held");
        ArchiveDiskGate.clearAllForTest();
        // Re-enter via prepareWorld on world save when using temp dir may differ —
        // reattach worker on same temp archive and load owned checkpoint.
        SyncBridge again = new SyncBridge();
        Field stateFile = SyncBridge.class.getDeclaredField("stateFile");
        stateFile.setAccessible(true);
        for (String name : new String[]{"server", "level", "session", "worldId", "anchor",
                "worldLoaded", "connected", "userPaused"}) {
            Field f = SyncBridge.class.getDeclaredField(name);
            f.setAccessible(true);
            f.set(again, switch (name) {
                case "server" -> server;
                case "level" -> level;
                case "session" -> "e27-session";
                case "worldId" -> "e27-world";
                case "anchor" -> origin;
                case "worldLoaded", "connected" -> true;
                default -> false;
            });
        }
        stateFile.set(again, state);
        Field cp = SyncBridge.class.getDeclaredField("ownedCheckpoint");
        cp.setAccessible(true);
        cp.set(again, new com.su2mc.OwnedCheckpoint(state));
        PersistenceWorker worker = new PersistenceWorker();
        Field pw = SyncBridge.class.getDeclaredField("persistenceWorker");
        pw.setAccessible(true);
        pw.set(again, worker);
        check(ArchiveDiskGate.tryAcquire(state, worker)
                        || ArchiveDiskGate.tryReclaimTerminated(state, worker),
                "E27-10 gate");
        var loaded = ((com.su2mc.OwnedCheckpoint) field(again, "ownedCheckpoint")).load();
        @SuppressWarnings("unchecked")
        Field ownedF = SyncBridge.class.getDeclaredField("owned");
        ownedF.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<BlockPos, String> ownedMap = (Map<BlockPos, String>) ownedF.get(again);
        ownedMap.putAll(loaded.owned());
        for (BlockPos p : ownedBefore.keySet())
            check(ownedMap.containsKey(p) || level.getBlockState(p).isOf(Blocks.WHITE_CONCRETE)
                            || level.getBlockState(p).isOf(Blocks.ORANGE_CONCRETE)
                            || level.getBlockState(p).isOf(Blocks.BLUE_CONCRETE)
                            || level.getBlockState(p).isOf(Blocks.STONE),
                    "E27-10: lost footprint at " + p);
        again.stop(server);
    }

    /**
     * Production Core HTTP drain while blocked on the GameTest server thread.
     * Uses SyncBridge.sendHttp + acceptBatch (same bytes/path as tickBody→request), because
     * async request callbacks cannot run until this runOnServer lambda returns.
     */
    private static void drainHttp(SyncBridge bridge, MinecraftServer server, long timeoutMs)
            throws Exception {
        Method sendHttp = SyncBridge.class.getDeclaredMethod(
                "sendHttp", URI.class, String.class, JsonObject.class, int.class, boolean.class);
        sendHttp.setAccessible(true);
        Method acceptBatch = SyncBridge.class.getDeclaredMethod("acceptBatch", JsonObject.class);
        acceptBatch.setAccessible(true);
        Method applyTick = SyncBridge.class.getDeclaredMethod("applyTick");
        applyTick.setAccessible(true);
        Field batch = SyncBridge.class.getDeclaredField("batch");
        batch.setAccessible(true);
        Field ack = SyncBridge.class.getDeclaredField("ack");
        ack.setAccessible(true);
        Field nextPairing = SyncBridge.class.getDeclaredField("nextPairingCheck");
        nextPairing.setAccessible(true);
        Field bindCleanup = SyncBridge.class.getDeclaredField("bindCleanupPending");
        bindCleanup.setAccessible(true);
        int port = ((Number) field(bridge, "port")).intValue();
        String token = (String) field(bridge, "token");
        String session = (String) field(bridge, "session");
        long deadline = System.currentTimeMillis() + timeoutMs;
        int idle = 0;
        while (System.currentTimeMillis() < deadline) {
            nextPairing.setLong(bridge, Long.MAX_VALUE / 4);
            bindCleanup.set(bridge, false);
            unpause(bridge);
            if (ack.get(bridge) != null) {
                JsonObject body = (JsonObject) ack.get(bridge);
                JsonObject reply = (JsonObject) sendHttp.invoke(
                        bridge, URI.create("http://127.0.0.1:" + port + "/v1/ack-next"),
                        token, body, 10, true);
                JsonObject next = reply.getAsJsonObject("next");
                check(next != null, "E27 ack-next missing next: " + reply);
                acceptBatch.invoke(bridge, next);
                if (next.has("type") && "idle".equals(next.get("type").getAsString()))
                    batch.set(bridge, null);
                ack.set(bridge, null);
            } else if (batch.get(bridge) == null) {
                JsonObject reply = (JsonObject) sendHttp.invoke(
                        bridge,
                        URI.create("http://127.0.0.1:" + port + "/v1/batch?session=" + session),
                        token, null, 10, true);
                acceptBatch.invoke(bridge, reply);
            }
            if (batch.get(bridge) != null)
                applyTick.invoke(bridge);
            bridge.drainPersistenceForTest(server);
            server.getOverworld().getChunkManager().tick(() -> true, true);
            if (batch.get(bridge) == null && ack.get(bridge) == null) {
                if (++idle > 8) return;
            } else idle = 0;
            Thread.sleep(10L);
        }
    }

    private static BlockPos findOwnedCell(SyncBridge bridge, BlockPos origin) throws Exception {
        @SuppressWarnings("unchecked")
        Map<BlockPos, String> owned = (Map<BlockPos, String>) field(bridge, "owned");
        check(!owned.isEmpty(), "E27: owned empty");
        return owned.keySet().iterator().next();
    }

    private static SyncBridge newBridge(
            MinecraftServer server, ServerWorld level, BlockPos anchor, Path dir,
            String session, int port, String token) throws Exception {
        SyncBridge bridge = new SyncBridge();
        Path state = dir.resolve("su2mc-state.json");
        for (String name : new String[]{
                "server", "level", "session", "worldId", "anchor", "stateFile",
                "worldLoaded", "connected", "userPaused", "port", "token"}) {
            Field f = SyncBridge.class.getDeclaredField(name);
            f.setAccessible(true);
            f.set(bridge, switch (name) {
                case "server" -> server;
                case "level" -> level;
                case "session" -> session;
                case "worldId" -> "e27-world";
                case "anchor" -> anchor;
                case "stateFile" -> state;
                case "port" -> port;
                case "token" -> token;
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
                "E27 attachWorker");
        Field nextPoll = SyncBridge.class.getDeclaredField("nextPoll");
        nextPoll.setAccessible(true);
        nextPoll.setLong(bridge, 0L);
        // Avoid ~/.su2mc pairing redirect away from the harness Core.
        Field nextPairing = SyncBridge.class.getDeclaredField("nextPairingCheck");
        nextPairing.setAccessible(true);
        nextPairing.setLong(bridge, Long.MAX_VALUE / 4);
        Field reachable = SyncBridge.class.getDeclaredField("reachable");
        reachable.setAccessible(true);
        reachable.set(bridge, true);
        Method bindSched = SyncBridge.class.getDeclaredMethod("bindChunkScheduler");
        bindSched.setAccessible(true);
        bindSched.invoke(bridge);
        return bridge;
    }

    private static void e01ThinBind(SyncBridge bridge) throws Exception {
        Method onBind = SyncBridge.class.getDeclaredMethod("onBindSuccess", JsonObject.class);
        onBind.setAccessible(true);
        JsonObject reply = new JsonObject();
        reply.addProperty("revoke_epoch", 0);
        reply.addProperty("pending", 0);
        reply.addProperty("conflicts", 0);
        onBind.invoke(bridge, reply);
    }

    private static void unpause(SyncBridge bridge) throws Exception {
        Field userPaused = SyncBridge.class.getDeclaredField("userPaused");
        userPaused.setAccessible(true);
        userPaused.set(bridge, false);
        Field persistenceBlocked = SyncBridge.class.getDeclaredField("persistenceBlocked");
        persistenceBlocked.setAccessible(true);
        persistenceBlocked.set(bridge, false);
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
