package com.su2mc.smoke;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.su2mc.SyncBridge;
import com.su2mc.persistence.ArchiveDiskGate;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.block.Blocks;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import net.minecraft.block.BlockState;

/**
 * E27: real Core HTTP ↔ SyncBridge production tick/request/ack-next (cross Real Tick).
 * SketchUp live NOT RUN — fixtures posted via HTTP.
 */
final class Phase23eE27Checks {
    private Phase23eE27Checks() {}

    static void run(ClientGameTestContext c, TestSingleplayerContext world, BlockPos origin)
            throws Exception {
        Path repo = CoreHttpHarness.findRepoRoot();
        Path pairingHome = Files.createTempDirectory("su2mc-e27-pairing-");
        // Prefer system property isolation; env SU2MC_PAIRING_HOME wins in SyncBridge if set.
        String previousProperty = System.getProperty("su2mc.pairing.home");
        String envPairingHome = System.getenv("SU2MC_PAIRING_HOME");
        if (envPairingHome != null && !envPairingHome.isBlank()) {
            throw new IllegalStateException(
                    "E27 requires SU2MC_PAIRING_HOME unset so su2mc.pairing.home temp isolation applies");
        }
        System.setProperty("su2mc.pairing.home", pairingHome.toString());
        Path pairingFile = pairingHome.resolve(".su2mc").resolve("connection.json");
        Set<BlockPos> cleanup = new HashSet<>();
        SyncBridge[] bridgeH = new SyncBridge[1];
        Path[] dirH = new Path[1];
        try (CoreHttpHarness core = CoreHttpHarness.start(repo)) {
            installPairing(pairingFile, core.port(), core.token());
            UUID[] playerH = new UUID[1];
            world.getServer().runOnServer(server -> {
                try {
                    ServerWorld level = server.getOverworld();
                    playerH[0] = server.getPlayerManager().getPlayerList().getFirst().getUuid();
                    Path dir = Files.createTempDirectory("su2mc-e27-mc-");
                    dirH[0] = dir;
                    // Session assigned by production connect(); placeholder until then.
                    SyncBridge bridge = newBridge(server, level, origin, dir, "e27-pending",
                            core.port(), core.token());
                    Field bindCleanup = SyncBridge.class.getDeclaredField("bindCleanupPending");
                    bindCleanup.setAccessible(true);
                    bindCleanup.set(bridge, false);
                    Method connect = SyncBridge.class.getDeclaredMethod(
                            "connect", MinecraftServer.class, UUID.class);
                    connect.setAccessible(true);
                    connect.invoke(bridge, server, playerH[0]);
                    unpause(bridge);
                    bridgeH[0] = bridge;
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            waitConnected(c, world, bridgeH[0], 20_000L);
            SyncBridge bridge = bridgeH[0];
            String session = world.getServer().computeOnServer(s -> {
                try {
                    return (String) field(bridge, "session");
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            check(session != null && !session.isBlank(), "E27: session missing after connect");
            // Bind using MC's live identity (sticky or prepareWorld-loaded) — never invent a second world/anchor.
            String[] worldIdH = {null};
            int[] anchorH = {0, 0, 0};
            world.getServer().runOnServer(s -> {
                try {
                    worldIdH[0] = (String) field(bridge, "worldId");
                    BlockPos a = (BlockPos) field(bridge, "anchor");
                    check(a != null, "E27: anchor missing after connect");
                    anchorH[0] = a.getX();
                    anchorH[1] = a.getY();
                    anchorH[2] = a.getZ();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            core.bind(session, worldIdH[0], anchorH[0], anchorH[1], anchorH[2]);

            e27_01FirstPlace(c, world, core, bridge, session, cleanup);
            e27_02NoChange(c, world, core, bridge, session);
            e27_03Add(c, world, core, bridge, session, cleanup);
            e27_04Recolor(c, world, core, bridge, session);
            e27_05ShrinkNonDestructive(c, world, core, bridge, session, cleanup);
            e27_06OverlapRevision(c, world, core, bridge, session, cleanup);
            e27_07PlayerProtect(c, world, core, bridge, session);
            e27_08Undo(c, world, core, bridge, session, playerH[0]);
            e27_09CoreRestart(c, world, core, bridge, session, origin, pairingFile, cleanup);
            e27_10ExitReenter(world, bridge, origin, playerH[0], cleanup);
        } finally {
            try {
                world.getServer().runOnServer(server -> {
                    try {
                        if (bridgeH[0] != null) bridgeH[0].stop(server);
                    } catch (Exception ignored) {}
                    ServerWorld level = server.getOverworld();
                    for (BlockPos p : cleanup) {
                        try {
                            level.getChunk(p);
                            level.setBlockState(p, Blocks.AIR.getDefaultState(), 3);
                        } catch (Exception ignored) {}
                    }
                    ArchiveDiskGate.clearAllForTest();
                });
            } catch (Exception ignored) {}
            deleteDir(dirH[0]);
            deleteDir(pairingHome);
            // Restore prior system property only — never copy env into the property.
            if (previousProperty != null)
                System.setProperty("su2mc.pairing.home", previousProperty);
            else
                System.clearProperty("su2mc.pairing.home");
        }
    }

    private static void e27_01FirstPlace(
            ClientGameTestContext c, TestSingleplayerContext world, CoreHttpHarness core,
            SyncBridge bridge, String session, Set<BlockPos> cleanup) throws Exception {
        core.postScene(session, "e27-01", "minecraft:white_concrete", 0, 0, true);
        drainProduction(c, world, bridge, core, 30_000L);
        Map<BlockPos, String> owned = ownedSnapshot(world, bridge);
        check(!owned.isEmpty(), "E27-01: owned empty status=" + bridge.status());
        cleanup.addAll(owned.keySet());
        assertOwnedWorld(world, owned, Blocks.WHITE_CONCRETE, "minecraft:white_concrete", "E27-01");
        assertCoreDesiredAck(core, owned, "minecraft:white_concrete", "E27-01");
    }

    private static void e27_02NoChange(
            ClientGameTestContext c, TestSingleplayerContext world, CoreHttpHarness core,
            SyncBridge bridge, String session) throws Exception {
        world.getServer().runOnServer(s -> {
            bridge.enablePerfStats();
            bridge.resetPerfStats();
        });
        int rev = core.getJson("/v1/status").get("revision").getAsInt();
        core.postScene(session, "e27-02", "minecraft:white_concrete", 0, rev, false);
        drainProduction(c, world, bridge, core, 15_000L);
        long mutations = world.getServer().computeOnServer(s -> bridge.perfStats().worldMutations());
        check(mutations == 0L, "E27-02: mutations=" + mutations);
    }

    private static void e27_03Add(
            ClientGameTestContext c, TestSingleplayerContext world, CoreHttpHarness core,
            SyncBridge bridge, String session, Set<BlockPos> cleanup) throws Exception {
        int rev = core.getJson("/v1/status").get("revision").getAsInt();
        core.postScene(session, "e27-03", "minecraft:white_concrete", new int[]{0, 2}, rev, false);
        drainProduction(c, world, bridge, core, 30_000L);
        Map<BlockPos, String> owned = ownedSnapshot(world, bridge);
        check(owned.size() >= 2, "E27-03: owned size=" + owned.size());
        cleanup.addAll(owned.keySet());
        assertOwnedWorld(world, owned, Blocks.WHITE_CONCRETE, "minecraft:white_concrete", "E27-03");
    }

    private static void e27_04Recolor(
            ClientGameTestContext c, TestSingleplayerContext world, CoreHttpHarness core,
            SyncBridge bridge, String session) throws Exception {
        int rev = core.getJson("/v1/status").get("revision").getAsInt();
        core.postScene(session, "e27-04", "minecraft:orange_concrete", new int[]{0, 2}, rev, false);
        drainProduction(c, world, bridge, core, 30_000L);
        Map<BlockPos, String> owned = ownedSnapshot(world, bridge);
        check(!owned.isEmpty(), "E27-04: owned empty");
        assertOwnedWorld(world, owned, Blocks.ORANGE_CONCRETE, "minecraft:orange_concrete", "E27-04");
        assertCoreDesiredAck(core, owned, "minecraft:orange_concrete", "E27-04");
    }

    private static void e27_05ShrinkNonDestructive(
            ClientGameTestContext c, TestSingleplayerContext world, CoreHttpHarness core,
            SyncBridge bridge, String session, Set<BlockPos> cleanup) throws Exception {
        Map<BlockPos, String> before = ownedSnapshot(world, bridge);
        check(before.size() >= 2, "E27-05: need multi-cell footprint before shrink");
        cleanup.addAll(before.keySet());
        Map<BlockPos, BlockState> priorStates = new HashMap<>();
        world.getServer().runOnServer(server -> {
            ServerWorld level = server.getOverworld();
            for (BlockPos p : before.keySet()) {
                level.getChunk(p);
                priorStates.put(p, level.getBlockState(p));
            }
        });
        int rev = core.getJson("/v1/status").get("revision").getAsInt();
        // Shrink to single cube at x=0. Core does not enqueue release (non-destructive).
        core.postScene(session, "e27-05", "minecraft:orange_concrete", 0, rev, true);
        drainProduction(c, world, bridge, core, 30_000L);
        Path stateFile = core.dataDir().resolve("core-state.json");
        JsonObject snap = JsonParser.parseString(Files.readString(stateFile)).getAsJsonObject();
        Map<String, String> desired = decodePositions(snap.get("desired"));
        check(desired.size() < before.size(),
                "E27-05: desired did not shrink size=" + desired.size() + " before=" + before.size());
        Set<BlockPos> exited = new HashSet<>();
        for (BlockPos p : before.keySet()) {
            String key = p.getX() + "," + p.getY() + "," + p.getZ();
            if (!desired.containsKey(key)) exited.add(p);
        }
        check(!exited.isEmpty(), "E27-05: no cells exited desired");
        world.getServer().runOnServer(server -> {
            ServerWorld level = server.getOverworld();
            for (BlockPos p : exited) {
                level.getChunk(p);
                BlockState now = level.getBlockState(p);
                BlockState prior = priorStates.get(p);
                check(prior != null && Objects.equals(now, prior),
                        "E27-05: exited desired wiped/changed at " + p + " prior=" + prior + " now=" + now);
            }
        });
    }

    private static void e27_06OverlapRevision(
            ClientGameTestContext c, TestSingleplayerContext world, CoreHttpHarness core,
            SyncBridge bridge, String session, Set<BlockPos> cleanup) throws Exception {
        int revA = core.getJson("/v1/status").get("revision").getAsInt();
        core.postScene(session, "e27-06a", "minecraft:white_concrete", 4, revA, false);
        long deadline = System.currentTimeMillis() + 15_000L;
        boolean overlapped = false;
        while (System.currentTimeMillis() < deadline) {
            world.getServer().runOnServer(server -> {
                try {
                    Field nextPoll = SyncBridge.class.getDeclaredField("nextPoll");
                    nextPoll.setAccessible(true);
                    nextPoll.setLong(bridge, 0L);
                    Method tickBody = SyncBridge.class.getDeclaredMethod(
                            "tickBody", MinecraftServer.class);
                    tickBody.setAccessible(true);
                    tickBody.invoke(bridge, server);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            c.waitTick();
            JsonObject status = core.getJson("/v1/status");
            int inflight = status.has("inflight") ? status.get("inflight").getAsInt() : 0;
            Boolean hasBatch = world.getServer().computeOnServer(s -> {
                try {
                    return field(bridge, "batch") != null;
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            if (inflight > 0 || Boolean.TRUE.equals(hasBatch)) {
                overlapped = true;
                break;
            }
        }
        check(overlapped, "E27-06: never observed inflight/batch for scene A before B");
        int revB = core.getJson("/v1/status").get("revision").getAsInt();
        core.postScene(session, "e27-06b", "minecraft:blue_concrete", 4, revB, false);
        drainProduction(c, world, bridge, core, 45_000L);
        Path stateFile = core.dataDir().resolve("core-state.json");
        JsonObject snap = JsonParser.parseString(Files.readString(stateFile)).getAsJsonObject();
        Map<String, String> desired = decodePositions(snap.get("desired"));
        check(!desired.isEmpty(), "E27-06: desired empty after B");
        for (Map.Entry<String, String> e : desired.entrySet()) {
            check("minecraft:blue_concrete".equals(e.getValue()),
                    "E27-06: desired " + e.getKey() + "=" + e.getValue());
            String[] xyz = e.getKey().split(",");
            BlockPos pos = new BlockPos(
                    Integer.parseInt(xyz[0]), Integer.parseInt(xyz[1]), Integer.parseInt(xyz[2]));
            cleanup.add(pos);
            world.getServer().runOnServer(server -> {
                server.getOverworld().getChunk(pos);
                check(server.getOverworld().getBlockState(pos).isOf(Blocks.BLUE_CONCRETE),
                        "E27-06: world not blue at " + pos);
            });
        }
        Map<BlockPos, String> owned = ownedSnapshot(world, bridge);
        cleanup.addAll(owned.keySet());
        for (Map.Entry<BlockPos, String> e : owned.entrySet()) {
            String key = e.getKey().getX() + "," + e.getKey().getY() + "," + e.getKey().getZ();
            if (desired.containsKey(key))
                check("minecraft:blue_concrete".equals(e.getValue()),
                        "E27-06: owned " + key + "=" + e.getValue());
        }
    }

    private static void e27_07PlayerProtect(
            ClientGameTestContext c, TestSingleplayerContext world, CoreHttpHarness core,
            SyncBridge bridge, String session) throws Exception {
        Map<BlockPos, String> owned = ownedSnapshot(world, bridge);
        check(!owned.isEmpty(), "E27-07: owned empty");
        BlockPos cell = owned.keySet().iterator().next();
        world.getServer().runOnServer(server ->
                server.getOverworld().setBlockState(cell, Blocks.STONE.getDefaultState(), 3));
        int rev = core.getJson("/v1/status").get("revision").getAsInt();
        core.postScene(session, "e27-07", "minecraft:lime_concrete",
                new int[]{0, 2, 4}, rev, false);
        drainProduction(c, world, bridge, core, 30_000L);
        world.getServer().runOnServer(server ->
                check(server.getOverworld().getBlockState(cell).isOf(Blocks.STONE),
                        "E27-07: player stone overwritten at " + cell));
    }

    private static void e27_08Undo(
            ClientGameTestContext c, TestSingleplayerContext world, CoreHttpHarness core,
            SyncBridge bridge, String session, UUID playerId) throws Exception {
        world.getServer().runOnServer(server -> {
            try {
                Phase23eEbChecks.confirmUndoFromCore(bridge, "E27-08-prior");
                unpause(bridge);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        // E27-07 may leave an empty undo window (player-only cells). Seed a removable
        // cell so undo reaches READY_TO_SEND/COMMIT DURABLE instead of IDLE no-op.
        int revSeed = core.getJson("/v1/status").get("revision").getAsInt();
        core.postScene(session, "e27-08-seed", "minecraft:yellow_concrete", 8, revSeed, false);
        drainProduction(c, world, bridge, core, 30_000L);
        world.getServer().runOnServer(server -> {
            try {
                // Drain leftover Worker force so undoTick is not stuck before COMMIT.
                Method forceInFlight = SyncBridge.class.getDeclaredMethod("forceInFlight");
                forceInFlight.setAccessible(true);
                for (int i = 0; i < 2_000; i++) {
                    bridge.drainPersistenceForTest(server);
                    if (!(boolean) forceInFlight.invoke(bridge)) break;
                }
                check(!(boolean) forceInFlight.invoke(bridge), "E27-08: force still in flight before undo");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        Boolean can = world.getServer().computeOnServer(s -> bridge.canUndo());
        check(Boolean.TRUE.equals(can), "E27-08: canUndo() false — undo precondition failed");
        Map<BlockPos, String> before = ownedSnapshot(world, bridge);
        Map<BlockPos, Boolean> stonePrior = new HashMap<>();
        // D3-T05: snapshot expected undo targets before undoImport (ACK may clear notice).
        Set<BlockPos> expectedTargets = new HashSet<>();
        world.getServer().runOnServer(server -> {
            ServerWorld level = server.getOverworld();
            for (BlockPos p : before.keySet())
                stonePrior.put(p, level.getBlockState(p).isOf(Blocks.STONE));
            try {
                @SuppressWarnings("unchecked")
                Map<BlockPos, String> undoBlocks =
                        (Map<BlockPos, String>) field(bridge, "undoBlocks");
                if (undoBlocks != null && !undoBlocks.isEmpty())
                    expectedTargets.addAll(undoBlocks.keySet());
                else
                    expectedTargets.addAll(before.keySet());
                bridge.undoImport(server, playerId);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        check(!expectedTargets.isEmpty(), "E27-08: expected undo targets empty before undo");
        long deadline = System.currentTimeMillis() + 60_000L;
        boolean reachedReady = false;
        Set<BlockPos> capturedTargets = new HashSet<>();
        while (System.currentTimeMillis() < deadline) {
            world.getServer().runOnServer(server -> {
                try {
                    Method undoTick = SmokeReflect.undoMethod("undoTick");
                    undoTick.setAccessible(true);
                    // Several undoTicks per client tick — persistence/COMMIT can need multiple pumps.
                    for (int i = 0; i < 8; i++)
                        undoTick.invoke(SmokeReflect.undo(bridge));
                    // Snapshot notice positions before tickBody may Core-ACK and clear them.
                    Object noticeSnap = field(bridge, "undoNotice");
                    if (noticeSnap instanceof JsonObject notice && notice.has("positions")
                            && capturedTargets.isEmpty()) {
                        for (JsonElement el : notice.getAsJsonArray("positions")) {
                            JsonArray a = el.getAsJsonArray();
                            capturedTargets.add(new BlockPos(
                                    a.get(0).getAsInt(), a.get(1).getAsInt(), a.get(2).getAsInt()));
                        }
                    }
                    Method tickBody = SyncBridge.class.getDeclaredMethod(
                            "tickBody", MinecraftServer.class);
                    tickBody.setAccessible(true);
                    Field nextPoll = SyncBridge.class.getDeclaredField("nextPoll");
                    nextPoll.setAccessible(true);
                    nextPoll.setLong(bridge, 0L);
                    if (!(boolean) field(bridge, "busy"))
                        tickBody.invoke(bridge, server);
                    bridge.drainPersistenceForTest(server);
                    ServerWorld level = server.getOverworld();
                    Object ticket = field(bridge, "importChunk");
                    if (ticket instanceof net.minecraft.util.math.ChunkPos chunk)
                        level.getChunk(chunk.x, chunk.z);
                    @SuppressWarnings("unchecked")
                    java.util.List<Map.Entry<BlockPos, String>> active =
                            (java.util.List<Map.Entry<BlockPos, String>>) field(bridge, "undoActiveGroup");
                    if (active != null) {
                        for (Map.Entry<BlockPos, String> e : active)
                            level.getChunk(e.getKey());
                    }
                    level.getChunkManager().tick(() -> true, true);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            c.waitTick();
            Boolean done = world.getServer().computeOnServer(s -> {
                try {
                    Field exec = SmokeReflect.undoField("undoExecPhase");
                    exec.setAccessible(true);
                    Field commit = SmokeReflect.undoField("undoCommitPhase");
                    commit.setAccessible(true);
                    Field running = SmokeReflect.undoField("undoRunning");
                    running.setAccessible(true);
                    Field requested = SmokeReflect.undoField("undoRequested");
                    requested.setAccessible(true);
                    String phase = String.valueOf(exec.get(SmokeReflect.undo(bridge)));
                    String cp = String.valueOf(commit.get(SmokeReflect.undo(bridge)));
                    boolean busyUndo = (boolean) running.get(SmokeReflect.undo(bridge)) || (boolean) requested.get(SmokeReflect.undo(bridge));
                    // READY_TO_SEND can precede COMMIT DURABLE (async force). Wait for both.
                    // tickBody may Core-ACK mid-wait: finishUndoTransaction(ACKED) resets
                    // undoCommitPhase to NOT_WRITTEN and clears notice — treat ACKED as done.
                    if (!busyUndo && "ACKED".equals(phase))
                        return true;
                    return !busyUndo && "DURABLE".equals(cp) && "READY_TO_SEND".equals(phase);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            if (Boolean.TRUE.equals(done)) {
                reachedReady = true;
                break;
            }
        }
        check(reachedReady, "E27-08: undo wait timed out phase="
                + world.getServer().computeOnServer(s -> {
                    try {
                        return field(bridge, "undoExecPhase") + "/" + field(bridge, "undoCommitPhase")
                                + " running=" + field(bridge, "undoRunning")
                                + " status=" + bridge.status();
                    } catch (Exception e) {
                        return e.toString();
                    }
                }));
        world.getServer().runOnServer(server -> {
            try {
                Field exec = SmokeReflect.undoField("undoExecPhase");
                exec.setAccessible(true);
                Field commit = SmokeReflect.undoField("undoCommitPhase");
                commit.setAccessible(true);
                String phase = String.valueOf(exec.get(SmokeReflect.undo(bridge)));
                String cp = String.valueOf(commit.get(SmokeReflect.undo(bridge)));
                Set<BlockPos> targets = new HashSet<>(expectedTargets);
                if (!capturedTargets.isEmpty())
                    targets.addAll(capturedTargets);
                if (!"ACKED".equals(phase)) {
                    check("READY_TO_SEND".equals(phase), "E27-08: unexpected phase=" + phase);
                    check("DURABLE".equals(cp), "E27-08: undoCommitPhase=" + cp);
                    Object noticeObj = field(bridge, "undoNotice");
                    check(noticeObj instanceof JsonObject, "E27-08: undoNotice missing at READY_TO_SEND");
                    JsonObject notice = (JsonObject) noticeObj;
                    check(notice.has("positions"), "E27-08: undoNotice.positions missing");
                    for (JsonElement el : notice.getAsJsonArray("positions")) {
                        JsonArray a = el.getAsJsonArray();
                        targets.add(new BlockPos(a.get(0).getAsInt(), a.get(1).getAsInt(), a.get(2).getAsInt()));
                    }
                }
                check(!targets.isEmpty(), "E27-08: undo targets empty");
                ServerWorld level = server.getOverworld();
                // Only undo targets must clear; non-destructive leftovers stay put.
                for (BlockPos p : targets) {
                    level.getChunk(p);
                    Boolean wasStone = stonePrior.get(p);
                    if (Boolean.TRUE.equals(wasStone))
                        check(level.getBlockState(p).isOf(Blocks.STONE),
                                "E27-08: stone not retained at " + p);
                    else
                        check(level.getBlockState(p).isAir(),
                                "E27-08: non-stone undo target not cleared at " + p);
                }
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        drainProduction(c, world, bridge, core, 30_000L);
        world.getServer().runOnServer(server -> {
            try {
                check(field(bridge, "undoNotice") == null, "E27-08: undoNotice still present");
                Phase23eEbChecks.confirmUndoFromCore(bridge, "E27-08");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    private static void e27_09CoreRestart(
            ClientGameTestContext c, TestSingleplayerContext world, CoreHttpHarness core,
            SyncBridge bridge, String session, BlockPos origin, Path pairingFile,
            Set<BlockPos> cleanup) throws Exception {
        core.restart();
        installPairing(pairingFile, core.port(), core.token());
        world.getServer().runOnServer(server -> {
            try {
                Field nextPairing = SyncBridge.class.getDeclaredField("nextPairingCheck");
                nextPairing.setAccessible(true);
                nextPairing.setLong(bridge, 0L);
                Field nextPoll = SyncBridge.class.getDeclaredField("nextPoll");
                nextPoll.setAccessible(true);
                nextPoll.setLong(bridge, 0L);
                Field nextConnect = SyncBridge.class.getDeclaredField("nextConnect");
                nextConnect.setAccessible(true);
                nextConnect.setLong(bridge, 0L);
                unpause(bridge);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        long deadline = System.currentTimeMillis() + 60_000L;
        while (System.currentTimeMillis() < deadline) {
            world.getServer().runOnServer(server -> {
                try {
                    Field nextPoll = SyncBridge.class.getDeclaredField("nextPoll");
                    nextPoll.setAccessible(true);
                    nextPoll.setLong(bridge, 0L);
                    Field nextPairing = SyncBridge.class.getDeclaredField("nextPairingCheck");
                    nextPairing.setAccessible(true);
                    nextPairing.setLong(bridge, 0L);
                    Method tickBody = SyncBridge.class.getDeclaredMethod(
                            "tickBody", MinecraftServer.class);
                    tickBody.setAccessible(true);
                    tickBody.invoke(bridge, server);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            c.waitTick();
            Boolean ok = world.getServer().computeOnServer(s -> {
                try {
                    return (boolean) field(bridge, "connected")
                            && (boolean) field(bridge, "reachable");
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            if (Boolean.TRUE.equals(ok)) break;
        }
        check(Boolean.TRUE.equals(world.getServer().computeOnServer(s -> {
            try {
                return (boolean) field(bridge, "connected");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        })), "E27-09: not connected after Core restart status=" + bridge.status());
        // Production reconnect must bind — no harness core.bind().
        String liveSession = world.getServer().computeOnServer(s -> {
            try {
                return (String) field(bridge, "session");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        check(liveSession != null && !liveSession.isBlank(), "E27-09: session missing after reconnect");
        JsonObject status = core.getJson("/v1/status");
        check(status.has("binding") && !status.get("binding").isJsonNull(),
                "E27-09: Core binding missing after production reconnect");
        int rev = status.get("revision").getAsInt();
        core.postScene(liveSession, "e27-09", "minecraft:cyan_concrete", 6, rev, false);
        drainProduction(c, world, bridge, core, 30_000L);
        Map<BlockPos, String> owned = ownedSnapshot(world, bridge);
        cleanup.addAll(owned.keySet());
        check(owned.containsValue("minecraft:cyan_concrete"),
                "E27-09: new scene after restart did not place cyan");
    }

    /**
     * E27-10 test level: OwnedCheckpoint force-save + manual reload on the same temp archive.
     * Proves checkpoint read/write fidelity, not the full production prepareWorld() re-enter path
     * (covered by E25-10 / E30 lifecycle).
     */
    private static void e27_10ExitReenter(
            TestSingleplayerContext world, SyncBridge bridge, BlockPos origin, UUID playerId,
            Set<BlockPos> cleanup) throws Exception {
        Map<BlockPos, String> ownedBefore = ownedSnapshot(world, bridge);
        cleanup.addAll(ownedBefore.keySet());
        check(!ownedBefore.isEmpty(), "E27-10: owned empty before exit");
        world.getServer().runOnServer(server -> {
            try {
                Path state = (Path) field(bridge, "stateFile");
                int port = (int) field(bridge, "port");
                String token = (String) field(bridge, "token");
                Method forceCp = SyncBridge.class.getDeclaredMethod(
                        "maybeOwnedCheckpoint", boolean.class);
                forceCp.setAccessible(true);
                forceCp.invoke(bridge, true);
                bridge.stop(server);
                ArchiveDiskGate.clearAllForTest();
                // Checkpoint-level restore only (not world-save prepareWorld).
                SyncBridge again = newBridge(
                        server, server.getOverworld(), origin, state.getParent(),
                        "e27-reenter", port, token);
                com.su2mc.OwnedCheckpoint.Loaded loaded =
                        ((com.su2mc.OwnedCheckpoint) field(again, "ownedCheckpoint")).load();
                @SuppressWarnings("unchecked")
                Map<BlockPos, String> ownedMap = (Map<BlockPos, String>) field(again, "owned");
                ownedMap.clear();
                if (loaded.source() != null)
                    ownedMap.putAll(loaded.owned());
                check(ownedBefore.equals(ownedMap),
                        "E27-10: owned map mismatch before=" + ownedBefore.size()
                                + " after=" + ownedMap.size());
                ServerWorld level = server.getOverworld();
                for (Map.Entry<BlockPos, String> e : ownedBefore.entrySet()) {
                    BlockPos p = e.getKey();
                    level.getChunk(p);
                    // Owned map must round-trip; world may differ after E27-07 player protect
                    // (owned stays orange, world is stone) — only require non-air footprint.
                    check(e.getValue().equals(ownedMap.get(p)),
                            "E27-10: ownedAfter material mismatch at " + p);
                    check(!level.getBlockState(p).isAir(), "E27-10: world air at owned " + p);
                }
                again.stop(server);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    /** Production tick drain: tickBody → async request → waitTick → apply. No acceptBatch. */
    private static void drainProduction(
            ClientGameTestContext c, TestSingleplayerContext world, SyncBridge bridge,
            CoreHttpHarness core, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        int idle = 0;
        while (System.currentTimeMillis() < deadline) {
            JsonObject status = core.getJson("/v1/status");
            int pending = status.has("pending") ? status.get("pending").getAsInt() : 0;
            int inflight = status.has("inflight") ? status.get("inflight").getAsInt() : 0;
            boolean coreIdle = pending == 0 && inflight == 0;
            Boolean[] needPump = {true};
            Boolean quiet = world.getServer().computeOnServer(s -> {
                try {
                    boolean noWork = field(bridge, "batch") == null && field(bridge, "ack") == null;
                    // busy alone is HTTP heartbeat/poll chatter — not outstanding world work.
                    needPump[0] = !noWork || !coreIdle;
                    return noWork && coreIdle;
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            if (Boolean.TRUE.equals(quiet)) {
                if (++idle > 8) return;
            } else idle = 0;

            final boolean pump = needPump[0] || idle < 2;
            world.getServer().runOnServer(server -> {
                try {
                    Field nextPairing = SyncBridge.class.getDeclaredField("nextPairingCheck");
                    nextPairing.setAccessible(true);
                    nextPairing.setLong(bridge, Long.MAX_VALUE / 4);
                    Field bindCleanup = SyncBridge.class.getDeclaredField("bindCleanupPending");
                    bindCleanup.setAccessible(true);
                    bindCleanup.set(bridge, false);
                    unpause(bridge);
                    if (pump) {
                        Field nextPoll = SyncBridge.class.getDeclaredField("nextPoll");
                        nextPoll.setAccessible(true);
                        nextPoll.setLong(bridge, 0L);
                        Method tickBody = SyncBridge.class.getDeclaredMethod(
                                "tickBody", MinecraftServer.class);
                        tickBody.setAccessible(true);
                        tickBody.invoke(bridge, server);
                    }
                    Method applyTick = SyncBridge.class.getDeclaredMethod("applyTick");
                    applyTick.setAccessible(true);
                    if (!(boolean) field(bridge, "busy") && field(bridge, "batch") != null)
                        applyTick.invoke(bridge);
                    Object ticket = field(bridge, "importChunk");
                    if (ticket instanceof net.minecraft.util.math.ChunkPos chunk)
                        server.getOverworld().getChunk(chunk.x, chunk.z);
                    bridge.drainPersistenceForTest(server);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            c.waitTick();
        }
        throw new AssertionError("E27 HTTP drain timed out: " + bridge.status()
                + " batch=" + world.getServer().computeOnServer(s -> {
                    try { return field(bridge, "batch") != null; } catch (Exception e) { return true; }
                })
                + " ack=" + world.getServer().computeOnServer(s -> {
                    try { return field(bridge, "ack") != null; } catch (Exception e) { return true; }
                })
                + " busy=" + world.getServer().computeOnServer(s -> {
                    try { return field(bridge, "busy"); } catch (Exception e) { return true; }
                })
                + " core=" + core.getJson("/v1/status"));
    }

    private static void waitConnected(
            ClientGameTestContext c, TestSingleplayerContext world, SyncBridge bridge, long timeoutMs)
            throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            world.getServer().runOnServer(server -> {
                try {
                    Field nextPoll = SyncBridge.class.getDeclaredField("nextPoll");
                    nextPoll.setAccessible(true);
                    nextPoll.setLong(bridge, 0L);
                    Method tickBody = SyncBridge.class.getDeclaredMethod(
                            "tickBody", MinecraftServer.class);
                    tickBody.setAccessible(true);
                    tickBody.invoke(bridge, server);
                    unpause(bridge);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            c.waitTick();
            Boolean ok = world.getServer().computeOnServer(s -> {
                try {
                    return (boolean) field(bridge, "connected");
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            if (Boolean.TRUE.equals(ok)) return;
        }
        throw new AssertionError("E27 connect timed out: " + bridge.status());
    }

    private static Map<BlockPos, String> ownedSnapshot(
            TestSingleplayerContext world, SyncBridge bridge) {
        return world.getServer().computeOnServer(s -> {
            try {
                @SuppressWarnings("unchecked")
                Map<BlockPos, String> owned = (Map<BlockPos, String>) field(bridge, "owned");
                return new HashMap<>(owned);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    private static void assertOwnedWorld(
            TestSingleplayerContext world, Map<BlockPos, String> owned,
            net.minecraft.block.Block block, String blockId, String label) {
        world.getServer().runOnServer(server -> {
            ServerWorld level = server.getOverworld();
            for (Map.Entry<BlockPos, String> e : owned.entrySet()) {
                check(blockId.equals(e.getValue()),
                        label + ": owned map " + e.getKey() + "=" + e.getValue());
                check(level.getBlockState(e.getKey()).isOf(block),
                        label + ": world " + e.getKey() + " state=" + level.getBlockState(e.getKey()));
            }
        });
    }

    private static void assertCoreDesiredAck(
            CoreHttpHarness core, Map<BlockPos, String> owned, String block, String label)
            throws Exception {
        // Scene checkpoints rewrite desired on disk; ACK colors may lag until WAL
        // checkpoint interval — live convergence is pending/inflight=0 from drain.
        Path stateFile = core.dataDir().resolve("core-state.json");
        check(Files.isRegularFile(stateFile), label + ": missing core-state.json");
        JsonObject snap = JsonParser.parseString(Files.readString(stateFile)).getAsJsonObject();
        Map<String, String> desired = decodePositions(snap.get("desired"));
        JsonObject status = core.getJson("/v1/status");
        int pending = status.has("pending") ? status.get("pending").getAsInt() : 0;
        int inflight = status.has("inflight") ? status.get("inflight").getAsInt() : 0;
        check(pending == 0 && inflight == 0, label + ": core still pending=" + pending
                + " inflight=" + inflight);
        for (Map.Entry<BlockPos, String> e : owned.entrySet()) {
            String key = e.getKey().getX() + "," + e.getKey().getY() + "," + e.getKey().getZ();
            check(desired.containsKey(key), label + ": desired missing " + key);
            check(block.equals(desired.get(key)), label + ": desired " + key + "=" + desired.get(key));
        }
        int ownedBlocks = status.has("owned_blocks") ? status.get("owned_blocks").getAsInt() : 0;
        check(ownedBlocks >= owned.size(),
                label + ": owned_blocks=" + ownedBlocks + " mcOwned=" + owned.size());
    }

    private static void assertCoreHasBlock(CoreHttpHarness core, String block, String label)
            throws Exception {
        Path stateFile = core.dataDir().resolve("core-state.json");
        JsonObject snap = JsonParser.parseString(Files.readString(stateFile)).getAsJsonObject();
        Map<String, String> desired = decodePositions(snap.get("desired"));
        Map<String, String> ack = decodePositions(snap.get("acknowledged"));
        check(desired.containsValue(block) || ack.containsValue(block),
                label + ": core missing " + block);
    }

    private static Map<String, String> decodePositions(JsonElement el) {
        Map<String, String> out = new HashMap<>();
        if (el == null || el.isJsonNull()) return out;
        if (el.isJsonArray()) {
            for (JsonElement row : el.getAsJsonArray()) {
                JsonArray a = row.getAsJsonArray();
                // Core snapshot: [[x,y,z], "block"]
                if (a.size() >= 2 && a.get(0).isJsonArray()) {
                    JsonArray pos = a.get(0).getAsJsonArray();
                    out.put(pos.get(0).getAsInt() + "," + pos.get(1).getAsInt() + "," + pos.get(2).getAsInt(),
                            a.get(1).getAsString());
                } else if (a.size() >= 4) {
                    out.put(a.get(0).getAsInt() + "," + a.get(1).getAsInt() + "," + a.get(2).getAsInt(),
                            a.get(3).getAsString());
                }
            }
        } else if (el.isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : el.getAsJsonObject().entrySet())
                out.put(e.getKey(), e.getValue().getAsString());
        }
        return out;
    }

    private static SyncBridge newBridge(
            MinecraftServer server, ServerWorld level, BlockPos anchor, Path dir,
            String session, int port, String token) throws Exception {
        SyncBridge bridge = new SyncBridge();
        // D5-R08: bindAdmissionOk requires live save identity; keep sticky worldLoaded/anchor.
        Path state = server.getSavePath(net.minecraft.util.WorldSavePath.ROOT).resolve("su2mc-state.json");
        for (String name : new String[]{
                "server", "level", "session", "worldId", "anchor", "stateFile",
                "worldLoaded", "userPaused", "port", "token"}) {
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
                case "worldLoaded" -> true;
                default -> false;
            });
        }
        Field cp = SyncBridge.class.getDeclaredField("ownedCheckpoint");
        cp.setAccessible(true);
        cp.set(bridge, new com.su2mc.OwnedCheckpoint(state));
        var worker = new com.su2mc.persistence.PersistenceWorker();
        Field pw = SyncBridge.class.getDeclaredField("persistenceWorker");
        pw.setAccessible(true);
        pw.set(bridge, worker);
        // Prior GameTest cases may leave the live-save gate held; clear before E27 attach.
        ArchiveDiskGate.clearAllForTest();
        check(ArchiveDiskGate.tryAcquire(state, worker)
                        || ArchiveDiskGate.tryReclaimTerminated(state, worker),
                "E27 attachWorker");
        Method bindSched = SyncBridge.class.getDeclaredMethod("bindChunkScheduler");
        bindSched.setAccessible(true);
        bindSched.invoke(bridge);
        Field reachable = SyncBridge.class.getDeclaredField("reachable");
        reachable.setAccessible(true);
        reachable.set(bridge, true);
        return bridge;
    }

    private static void unpause(SyncBridge bridge) throws Exception {
        Field userPaused = SyncBridge.class.getDeclaredField("userPaused");
        userPaused.setAccessible(true);
        userPaused.set(bridge, false);
        Field persistenceBlocked = SyncBridge.class.getDeclaredField("persistenceBlocked");
        persistenceBlocked.setAccessible(true);
        persistenceBlocked.set(bridge, false);
    }

    private static void installPairing(Path pairing, int port, String token) throws Exception {
        Files.createDirectories(pairing.getParent());
        Files.writeString(pairing, "{\"port\":" + port + ",\"token\":\"" + token + "\"}\n",
                StandardCharsets.UTF_8);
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
        return SmokeReflect.getField(bridge, name);
    }

    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }
}
