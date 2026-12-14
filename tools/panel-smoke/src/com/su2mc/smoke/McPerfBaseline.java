package com.su2mc.smoke;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.su2mc.SyncBridge;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.block.Blocks;
import net.minecraft.registry.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Phase 2.3 synthetic batch benchmarks.
 * Default CI: S1 Fast Drain (~1k) + PREPARED recheck.
 * {@code SU2MC_MC_PERF=1} adds 10k / material / real undo / nearby unloaded / Real Tick 1k.
 * {@code SU2MC_MC_PERF_LARGE=1} adds 100k / distant / larger undo.
 *
 * <p>{@code blocks_per_second} under {@code mode=fast_drain} is synthetic throughput
 * (tight applyTick loop), not in-game generation speed.
 */
final class McPerfBaseline {
    private McPerfBaseline() {}

    static void run(MinecraftServer server, BlockPos anchor) throws Exception {
        boolean perf = "1".equals(System.getenv("SU2MC_MC_PERF"))
                || "1".equals(System.getenv("SU2MC_MC_PERF_LARGE"));
        boolean large = "1".equals(System.getenv("SU2MC_MC_PERF_LARGE"));
        Map<String, JsonObject> rows = new LinkedHashMap<>();
        UUID playerId = server.getPlayerManager().getPlayerList().getFirst().getUuid();

        rows.put("S1_1k_loaded", drainScene(server, anchor, 1000, "S1", false, true, true));
        assertMetric(rows.get("S1_1k_loaded"));

        runPreparedChunkRecheck(server, anchor);

        if (perf) {
            rows.put("S2_10k_loaded", drainScene(server, anchor.withY(anchor.getY() + 2), 10_000, "S2", false, true, true));
            rows.put("S5_material_replace", materialReplace(server, anchor.withY(anchor.getY() + 4), 1000));
            rows.put("S6_undo_subset", undoScene(server, anchor.withY(anchor.getY() + 6), 512, playerId, "S6"));
            // L21: per-material setBlockState cost (measurement only; no production flag changes).
            rows.putAll(blockTypeMutateCost(server, anchor.add(2200, 10, 0), 64));
            // Cold nearby row-major thrash (K05 stress); primary A/B/D use chunk-major.
            rows.put("S4_nearby_unloaded", drainSceneWithScheduler(
                    server, anchor.add(48, 2, 48), 64, "S4n", false, true, false, -1, -1, false));
            // E12: WAL group size contrast (Fast Drain 1k; production default remains 64).
            int y = anchor.getY() + 16;
            for (int group : new int[]{32, 64, 128, 256}) {
                SyncBridge.setWalGroupForTest(group);
                try {
                    JsonObject g = drainScene(server, anchor.withY(y), 1000, "G" + group, false, true, true);
                    g.addProperty("wal_group", group);
                    rows.put("E12_group_" + group, g);
                    y += 2;
                } finally {
                    SyncBridge.setWalGroupForTest(0);
                }
            }
            // J08 Experiment A: 10k continuous cold chunks (preload=false), Group 64, prefetch 0–3.
            // Fresh X/Z offsets so prior cells do not warm the next cold region.
            SyncBridge.setWalGroupForTest(64);
            try {
                int[][] experimentA = {{1, 0}, {2, 1}, {3, 2}, {4, 3}};
                int ax = 0;
                for (int[] cfg : experimentA) {
                    int maxTickets = cfg[0];
                    int prefetch = cfg[1];
                    BlockPos coldOrigin = anchor.add(256 + ax * 384, 0, 256);
                    JsonObject a = drainSceneWithScheduler(
                            server, coldOrigin, 10_000, "A" + prefetch,
                            false, true, false, maxTickets, prefetch);
                    a.addProperty("wal_group", 64);
                    a.addProperty("max_tickets", maxTickets);
                    a.addProperty("prefetch", prefetch);
                    a.addProperty("cold", true);
                    a.addProperty("layout", "chunk_major");
                    rows.put("J08_A_prefetch_" + prefetch, a);
                    ax++;
                }
            } finally {
                SyncBridge.setWalGroupForTest(0);
            }
            // Fast Drain Group contrast on provisional A2 (cold 10k) — Real Tick 10k is GameTest-thread.
            int bx = 0;
            for (int group : new int[]{64, 128, 256}) {
                SyncBridge.setWalGroupForTest(group);
                try {
                    BlockPos coldOrigin = anchor.add(1800 + bx * 384, 0, 256);
                    JsonObject b = drainSceneWithScheduler(
                            server, coldOrigin, 10_000, "Bfd" + group,
                            false, true, false, 3, 2);
                    b.addProperty("wal_group", group);
                    b.addProperty("max_tickets", 3);
                    b.addProperty("prefetch", 2);
                    b.addProperty("cold", true);
                    b.addProperty("layout", "chunk_major");
                    rows.put("J09_B_fastdrain_group_" + group, b);
                    bx++;
                } finally {
                    SyncBridge.setWalGroupForTest(0);
                }
            }
        }
        if (large) {
            // J10: 100k under provisional production scheduler (A2).
            SyncBridge.setWalGroupForTest(64);
            try {
                JsonObject d = drainSceneWithScheduler(
                        server, anchor.add(3200, 8, 256), 100_000, "D100k",
                        false, true, false, 3, 2);
                d.addProperty("wal_group", 64);
                d.addProperty("max_tickets", 3);
                d.addProperty("prefetch", 2);
                d.addProperty("cold", true);
                d.addProperty("layout", "chunk_major");
                rows.put("J10_D_100k", d);
            } finally {
                SyncBridge.setWalGroupForTest(0);
            }
            rows.put("S3_100k_loaded", drainScene(server, anchor.withY(anchor.getY() + 8), 100_000, "S3", false, true, true));
            rows.put("S4_distant_chunks", drainScene(server, anchor.add(512, 0, 512), 2048, "S4", true, true, false));
            rows.put("S6_undo_large", undoScene(server, anchor.withY(anchor.getY() + 12), 2048, playerId, "S6L"));
        }

        // U12: undo perf matrix (Group 64). Real Tick rows filled from GameTest thread when env set.
        if (perf || large) {
            Map<String, JsonObject> undoRows = new LinkedHashMap<>();
            SyncBridge.setWalGroupForTest(64);
            try {
                undoRows.put("S-U2_10k_fast", annotateUndo(undoScene(
                        server, anchor.add(400, 20, 0), 10_000, playerId, "SU2"), "S-U2", 10_000, "fast_drain"));
                if (large) {
                    undoRows.put("S-U3_100k_fast", annotateUndo(undoScene(
                            server, anchor.add(800, 24, 0), 100_000, playerId, "SU3"), "S-U3", 100_000, "fast_drain"));
                }
                undoRows.put("S-U4_10k_cold", annotateUndo(undoSceneCold(
                        server, anchor.add(1200, 0, 400), 10_000, playerId, "SU4"), "S-U4", 10_000, "fast_drain_cold"));
                undoRows.put("S-U5_player_edit", annotateUndo(undoPlayerEditMix(
                        server, anchor.add(1600, 28, 0), 10_000, playerId, "SU5"), "S-U5", 10_000, "correctness"));
                undoRows.put("S-U6_1k_slow_disk", annotateUndo(undoSlowDisk(
                        server, anchor.add(2000, 30, 0), 1000, playerId, "SU6"), "S-U6", 1000, "fault_inject"));
            } finally {
                SyncBridge.setWalGroupForTest(0);
            }
            writeReport(undoRows, "phase23d2-undo-perf.md");
            rows.putAll(undoRows);
        }

        // JSON always; markdown only when SU2MC_MC_PERF_WRITE_DOCS=1 (do not clobber wave-b narrative).
        writeReport(rows, "phase23c3-wrapup-perf.md");
    }

    /**
     * Real Tick sample: one applyTick per client waitTick. Must run on the GameTest thread
     * (not inside a nested runOnServer Fast Drain loop).
     */
    static JsonObject runRealTickSample(ClientGameTestContext c, TestSingleplayerContext world, BlockPos origin, int count)
            throws Exception {
        return runRealTickSample(c, world, origin, count, "RT_1k_real_tick");
    }

    /**
     * @param reportKey key in {@code mc-baseline-latest.json} / docs; {@code null} skips merge
     *                  (used by group-contrast so it does not clobber {@code RT_1k_real_tick}).
     */
    static JsonObject runRealTickSample(
            ClientGameTestContext c, TestSingleplayerContext world, BlockPos origin, int count, String reportKey)
            throws Exception {
        return runRealTickSample(c, world, origin, count, reportKey, true, -1, -1);
    }

    static JsonObject runRealTickSample(
            ClientGameTestContext c, TestSingleplayerContext world, BlockPos origin, int count, String reportKey,
            boolean preload, int maxTickets, int prefetch)
            throws Exception {
        Path dir = Files.createTempDirectory("su2mc-mcperf-RT-");
        // K05: Real Tick primary layout matches Core chunk-major production order.
        List<BlockPos> positions = gridChunkMajor(origin, count);
        SyncBridge[] bridgeHolder = new SyncBridge[1];
        ServerWorld[] levelHolder = new ServerWorld[1];
        world.getServer().runOnServer(server -> {
            try {
                ServerWorld level = server.getOverworld();
                levelHolder[0] = level;
                SyncBridge bridge = newBridge(server, level, origin, dir);
                if (maxTickets > 0)
                    bridge.replaceChunkImportsForTest(new com.su2mc.ChunkImportScheduler(maxTickets, Math.max(0, prefetch)));
                if (preload) preloadChunks(level, positions);
                bridge.enablePerfStats();
                bridge.resetPerfStats();
                bridge.perfStats().markWallStart();
                bridgeHolder[0] = bridge;
            } catch (Exception e) { throw new RuntimeException(e); }
        });
        SyncBridge bridge = bridgeHolder[0];
        ServerWorld level = levelHolder[0];
        // L13: full server MSPT from END_SERVER_TICK → probe while Real Tick waits.
        SyncBridge.setPerfProbe(bridge);
        try {
        Method accept = SyncBridge.class.getDeclaredMethod("acceptBatch", JsonObject.class);
        accept.setAccessible(true);
        Method applyTick = SyncBridge.class.getDeclaredMethod("applyTick");
        applyTick.setAccessible(true);
        Field ackField = SyncBridge.class.getDeclaredField("ack");
        ackField.setAccessible(true);
        Field userPausedField = SyncBridge.class.getDeclaredField("userPaused");
        userPausedField.setAccessible(true);
        Field persistBlockedField = SyncBridge.class.getDeclaredField("persistenceBlocked");
        persistBlockedField.setAccessible(true);

        int batchSize = 512;
        int batchId = 0;
        int[] realTicks = {0};
        long wallStart = System.nanoTime();
        for (int offset = 0; offset < positions.size(); ) {
            int end = Math.min(positions.size(), offset + batchSize);
            final int acceptId = batchId++;
            final List<BlockPos> slice = positions.subList(offset, end);
            Boolean accepted = world.getServer().computeOnServer(s -> {
                try {
                    return (Boolean) accept.invoke(bridge, syntheticBatch("perf-RT-" + acceptId, slice, "minecraft:white_concrete"));
                } catch (Exception e) { throw new RuntimeException(e); }
            });
            if (!Boolean.TRUE.equals(accepted))
                throw new AssertionError("Real Tick acceptBatch failed");
            for (int guard = 0; guard < 20_000; guard++) {
                Object ack = world.getServer().computeOnServer(s -> {
                    try { return ackField.get(bridge); }
                    catch (Exception e) { throw new RuntimeException(e); }
                });
                if (ack != null) break;
                Boolean blocked = world.getServer().computeOnServer(s -> {
                    try {
                        return !bridge.canGenerate();
                    } catch (Exception e) { throw new RuntimeException(e); }
                });
                if (Boolean.TRUE.equals(blocked))
                    throw new AssertionError("bridge blocked during real-tick drain: status=" + bridge.status()
                            + " userPaused=" + userPausedField.get(bridge)
                            + " persistenceBlocked=" + persistBlockedField.get(bridge)
                            + " reason=" + bridge.persistenceBlockReason());
                world.getServer().runOnServer(s -> {
                    try {
                        bridge.notePerfTick(); // K04: advance wait-tick seq without full SyncBridge.tick()
                        applyTick.invoke(bridge);
                        bridge.perfStats().noteRealTickSample();
                    } catch (Exception e) { throw new RuntimeException(e); }
                });
                c.waitTick();
                realTicks[0]++;
            }
            Boolean hasAck = world.getServer().computeOnServer(s -> {
                try { return ackField.get(bridge) != null; }
                catch (Exception e) { throw new RuntimeException(e); }
            });
            if (!Boolean.TRUE.equals(hasAck))
                throw new AssertionError("Real Tick timed out waiting for ack");
            world.getServer().runOnServer(s -> {
                try { clearAck(bridge); }
                catch (Exception e) { throw new RuntimeException(e); }
            });
            offset = end;
        }
        double wallSec = (System.nanoTime() - wallStart) / 1_000_000_000.0;
        final int tickCount = realTicks[0];
        final double wallSeconds = wallSec;
        JsonObject[] snapHolder = new JsonObject[1];
        world.getServer().runOnServer(s -> {
            try {
                JsonObject snap = bridge.perfSnapshot();
                snap.addProperty("scene", "RT1k");
                snap.addProperty("target_blocks", count);
                snap.addProperty("mode", "real_tick");
                snap.addProperty("real_tick_count", tickCount);
                snap.addProperty("blocks_per_real_second", wallSeconds > 0 ? Math.round(count / wallSeconds * 1000.0) / 1000.0 : 0.0);
                snap.addProperty("ops_per_s", wallSeconds > 0 ? Math.round(count / wallSeconds * 1000.0) / 1000.0 : 0.0);
                snap.addProperty("mutations_per_s",
                        wallSeconds > 0 ? Math.round(bridge.perfStats().worldMutations() / wallSeconds * 1000.0) / 1000.0 : 0.0);
                // E29-P01: surface wait/idle + persist/WAL/chunk fields already collected in McPerfStats.
                snap.addProperty("idle_ticks", bridge.perfStats().idleTicks());
                snap.addProperty("productive_ticks", bridge.perfStats().productiveTicks());
                if (snap.has("idle_tick_ratio")) { /* already from perfSnapshot */ }
                snap.addProperty("note", "server_mspt_ms via L13 perf probe; apply_tick_ms is apply-path only; idle_ticks=zero-mutation real ticks");
                for (BlockPos p : positions) {
                    if (level.isChunkLoaded(p)) level.setBlockState(p, Blocks.AIR.getDefaultState(), 3);
                }
                snapHolder[0] = snap;
            } catch (Exception e) { throw new RuntimeException(e); }
        });
        JsonObject snap = snapHolder[0];
        if (reportKey != null && !reportKey.isBlank()) {
            mergeLatestAndUnique(reportKey, snap);
            if ("1".equals(System.getenv("SU2MC_MC_PERF_WRITE_DOCS"))) {
                Path latest = findRepoRoot().resolve(".su2mc").resolve("mc-baseline-latest.json");
                JsonObject report = Files.isRegularFile(latest)
                        ? com.google.gson.JsonParser.parseString(Files.readString(latest)).getAsJsonObject()
                        : new JsonObject();
                writeDocs(findRepoRoot().resolve("docs").resolve("phase23c3-wrapup-perf.md"), report);
            }
        }
        return snap;
        } finally {
            SyncBridge.clearPerfProbe();
        }
    }

    /**
     * J09: Real Tick Group contrast on provisional prefetch=2 / maxTickets=3.
     * {@code SU2MC_MC_PERF=1} → 1k cold cells; {@code SU2MC_MC_PERF_LARGE=1} → 10k.
     */
    static void runRealTickGroupContrast(ClientGameTestContext c, TestSingleplayerContext world, BlockPos origin)
            throws Exception {
        int count = "1".equals(System.getenv("SU2MC_MC_PERF_LARGE")) ? 10_000 : 1_000;
        runRealTickGroupContrast(c, world, origin, count);
    }

    static void runRealTickGroupContrast(
            ClientGameTestContext c, TestSingleplayerContext world, BlockPos origin, int count)
            throws Exception {
        int[] groups = {64, 128, 256};
        int y = origin.getY();
        int span = Math.max(64, (int) Math.ceil(Math.sqrt(count)) + 16);
        // L22/L30: G64 ×3 full raw rows + summary; G128/G256 once.
        Path latest = findRepoRoot().resolve(".su2mc").resolve("mc-baseline-latest.json");
        JsonObject report = Files.isRegularFile(latest)
                ? com.google.gson.JsonParser.parseString(Files.readString(latest)).getAsJsonObject()
                : new JsonObject();
        for (int group : groups) {
            int repeats = group == 64 ? 3 : 1;
            SyncBridge.setWalGroupForTest(group);
            try {
                List<JsonObject> runs = new ArrayList<>();
                for (int rep = 0; rep < repeats; rep++) {
                    BlockPos cell = origin.add((group - 64) * span + rep * (span + 32), 0, 128 + rep * 8);
                    JsonObject snap = runRealTickSample(c, world, cell.withY(y), count, null, false, 3, 2);
                    snap.addProperty("wal_group", group);
                    snap.addProperty("prefetch", 2);
                    snap.addProperty("max_tickets", 3);
                    snap.addProperty("cold", true);
                    snap.addProperty("scene", "J09_RT_g" + group);
                    snap.addProperty("repeat", rep + 1);
                    runs.add(snap);
                    if (group == 64)
                        report.add("J09_B_group_64_r" + (rep + 1), snap);
                    else
                        report.add("J09_B_group_" + group, snap);
                }
                if (group == 64 && !runs.isEmpty()) {
                    report.add("J09_B_group_64_summary", summarizeRepeats(runs));
                    // Keep last full snap under legacy key for older readers.
                    report.add("J09_B_group_64", runs.get(runs.size() - 1));
                }
            } finally {
                SyncBridge.setWalGroupForTest(0);
            }
            y += 4;
        }
        Files.createDirectories(latest.getParent());
        Files.writeString(latest, new GsonBuilder().setPrettyPrinting().create().toJson(report),
                StandardCharsets.UTF_8);
        if ("1".equals(System.getenv("SU2MC_MC_PERF_WRITE_DOCS"))) {
            writeDocs(findRepoRoot().resolve("docs").resolve("phase23d1-wave-b-perf-notes.md"), report);
        }
    }

    /** L30: median wall / mut/s / mspt p95 and max apply_tick across repeats. */
    private static JsonObject summarizeRepeats(List<JsonObject> runs) {
        JsonObject summary = new JsonObject();
        summary.addProperty("repeats", runs.size());
        double[] walls = new double[runs.size()];
        double[] muts = new double[runs.size()];
        double[] msptP95 = new double[runs.size()];
        double[] applyMax = new double[runs.size()];
        for (int i = 0; i < runs.size(); i++) {
            JsonObject r = runs.get(i);
            walls[i] = r.has("wall_seconds") ? r.get("wall_seconds").getAsDouble() : 0;
            muts[i] = r.has("mutations_per_s") ? r.get("mutations_per_s").getAsDouble()
                    : (r.has("blocks_per_real_second") ? r.get("blocks_per_real_second").getAsDouble() : 0);
            msptP95[i] = metricNumber(r, "server_mspt_ms", "p95");
            applyMax[i] = metricNumber(r, "apply_tick_ms", "max");
        }
        java.util.Arrays.sort(walls);
        java.util.Arrays.sort(muts);
        java.util.Arrays.sort(msptP95);
        java.util.Arrays.sort(applyMax);
        int mid = runs.size() / 2;
        summary.addProperty("wall_seconds_median", walls[mid]);
        summary.addProperty("mutations_per_s_median", muts[mid]);
        summary.addProperty("mspt_p95_median", msptP95[mid]);
        summary.addProperty("mspt_p95_worst", msptP95[runs.size() - 1]);
        summary.addProperty("apply_tick_max_median", applyMax[mid]);
        summary.addProperty("apply_tick_max_of_repeats", applyMax[runs.size() - 1]);
        return summary;
    }

    private static double metricNumber(JsonObject row, String key, String field) {
        if (row == null || !row.has(key) || !row.get(key).isJsonObject()) return 0;
        JsonObject m = row.getAsJsonObject(key);
        return m.has(field) ? m.get(field).getAsDouble() : 0;
    }

    /**
     * U12 S-U1/S-U2: Real Tick undo — build via Fast Drain, then one undoTick per client waitTick.
     */
    static JsonObject runRealTickUndo(
            ClientGameTestContext c, TestSingleplayerContext world, BlockPos origin, int count, String scenarioId)
            throws Exception {
        Path dir = Files.createTempDirectory("su2mc-mcperf-" + scenarioId + "-");
        List<BlockPos> positions = gridChunkMajor(origin, count);
        SyncBridge[] bridgeHolder = new SyncBridge[1];
        UUID[] playerHolder = new UUID[1];
        world.getServer().runOnServer(server -> {
            try {
                ServerWorld level = server.getOverworld();
                SyncBridge bridge = newBridge(server, level, origin, dir);
                preloadChunks(level, positions);
                Method accept = SyncBridge.class.getDeclaredMethod("acceptBatch", JsonObject.class);
                accept.setAccessible(true);
                int batchSize = 512;
                int batchId = 0;
                for (int offset = 0; offset < positions.size(); ) {
                    int end = Math.min(positions.size(), offset + batchSize);
                    if (!(boolean) accept.invoke(bridge, syntheticBatch("rt-undo-build-" + batchId++,
                            positions.subList(offset, end), "minecraft:white_concrete")))
                        throw new AssertionError(scenarioId + " build acceptBatch failed");
                    driveUntilAck(bridge, server, 8_000);
                    clearAck(bridge);
                    offset = end;
                }
                bridge.enablePerfStats();
                bridge.resetPerfStats();
                bridge.perfStats().markWallStart();
                bridgeHolder[0] = bridge;
                playerHolder[0] = server.getPlayerManager().getPlayerList().getFirst().getUuid();
            } catch (Exception e) { throw new RuntimeException(e); }
        });
        SyncBridge bridge = bridgeHolder[0];
        SyncBridge.setPerfProbe(bridge);
        try {
        Method undoTick = SmokeReflect.undoMethod("undoTick");
        undoTick.setAccessible(true);
        Field undoRunning = SmokeReflect.undoField("undoRunning");
        undoRunning.setAccessible(true);
        Field undoRequested = SmokeReflect.undoField("undoRequested");
        undoRequested.setAccessible(true);
        Field execPhase = SmokeReflect.undoField("undoExecPhase");
        execPhase.setAccessible(true);
        Field commitPhase = SmokeReflect.undoField("undoCommitPhase");
        commitPhase.setAccessible(true);
        world.getServer().runOnServer(server -> bridge.undoImport(server, playerHolder[0]));
        int[] ticks = {0};
        boolean[] sawCommitDurable = {false};
        // U53: Production Real Tick — wait for natural Worker callbacks; do not drain every tick.
        for (int i = 0; i < Math.max(5_000, count * 4); i++) {
            world.getServer().runOnServer(server -> {
                try {
                    bridge.notePerfTick();
                    undoTick.invoke(SmokeReflect.undo(bridge));
                    bridge.perfStats().noteRealTickSample();
                    // L32: COMMIT is reset to NOT_WRITTEN after ACK — observe DURABLE while in flight.
                    if ("DURABLE".equals(String.valueOf(commitPhase.get(SmokeReflect.undo(bridge)))))
                        sawCommitDurable[0] = true;
                } catch (Exception e) { throw new RuntimeException(e); }
            });
            c.waitTick();
            ticks[0]++;
            boolean[] done = {false};
            world.getServer().runOnServer(server -> {
                try {
                    boolean running = (boolean) undoRunning.get(SmokeReflect.undo(bridge)) || (boolean) undoRequested.get(SmokeReflect.undo(bridge));
                    String phase = String.valueOf(execPhase.get(SmokeReflect.undo(bridge)));
                    done[0] = !running && !"PREPARE_PENDING".equals(phase) && !"WORLD_REMOVE_READY".equals(phase)
                            && !"RESULT_PENDING".equals(phase) && !"BEGIN_PENDING".equals(phase)
                            && !"COMMIT_PENDING".equals(phase);
                } catch (Exception e) { throw new RuntimeException(e); }
            });
            if (done[0]) break;
        }
        JsonObject[] snapHolder = {null};
        world.getServer().runOnServer(server -> {
            try {
                // Optional end-of-run drain so a late Worker callback can finish before assert.
                bridge.drainPersistenceForTest(server);
                if ((boolean) undoRunning.get(SmokeReflect.undo(bridge)) || (boolean) undoRequested.get(SmokeReflect.undo(bridge)))
                    throw new AssertionError(scenarioId + " real-tick undo timed out; status=" + bridge.status());
                // L32: stronger completion — phase past world work, tickets cleared, targets drained.
                String phase = String.valueOf(execPhase.get(SmokeReflect.undo(bridge)));
                if ("PREPARE_PENDING".equals(phase) || "WORLD_REMOVE_READY".equals(phase)
                        || "RESULT_PENDING".equals(phase) || "BEGIN_PENDING".equals(phase)
                        || "COMMIT_PENDING".equals(phase))
                    throw new AssertionError(scenarioId + " undo left mid-phase=" + phase
                            + " status=" + bridge.status());
                String commit = String.valueOf(commitPhase.get(SmokeReflect.undo(bridge)));
                if ("READY_TO_SEND".equals(phase) && !"DURABLE".equals(commit))
                    throw new AssertionError(scenarioId + " READY_TO_SEND without DURABLE commit=" + commit);
                if (("ACKED".equals(phase) || "IDLE".equals(phase)) && !sawCommitDurable[0] && count > 0)
                    throw new AssertionError(scenarioId + " never observed COMMIT DURABLE before " + phase);
                com.su2mc.ChunkImportScheduler sched = (com.su2mc.ChunkImportScheduler) field(bridge, "chunkImports");
                if (sched.heldCount() != 0)
                    throw new AssertionError(scenarioId + " residual tickets=" + sched.heldCount());
                JsonObject snap = annotateUndo(bridge.perfSnapshot(), scenarioId, count, "production_real_tick");
                snap.addProperty("scene", scenarioId);
                snap.addProperty("real_tick_count", ticks[0]);
                snap.addProperty("idle_ticks", bridge.perfStats().idleTicks());
                snap.addProperty("productive_ticks", bridge.perfStats().productiveTicks());
                snap.addProperty("residual_tickets", sched.heldCount());
                snap.addProperty("undo_exec_phase", phase);
                snap.addProperty("undo_commit_phase", commit);
                snap.addProperty("undo_commit_durable_seen", sawCommitDurable[0]);
                fillUndoOutcomeMetrics(snap, bridge, server.getOverworld(), positions, java.util.Set.of());
                // E15: notice positions must equal successful removals (not merely >0).
                if (snap.has("world_mutations") && snap.get("world_mutations").getAsLong() > 0) {
                    if (!snap.has("undo_notice_positions")
                            || snap.get("undo_notice_positions").getAsInt()
                            != snap.get("world_mutations").getAsInt())
                        throw new AssertionError(scenarioId + " notice positions="
                                + (snap.has("undo_notice_positions")
                                ? snap.get("undo_notice_positions").getAsInt() : -1)
                                + " != world_mutations="
                                + snap.get("world_mutations").getAsLong());
                }
                if (snap.has("undo_remaining") && snap.get("undo_remaining").getAsInt() != 0)
                    throw new AssertionError(scenarioId + " remaining targets="
                            + snap.get("undo_remaining").getAsInt());
                if (sched.heldCount() != 0)
                    throw new AssertionError(scenarioId + " E15 residual tickets=" + sched.heldCount());
                snapHolder[0] = snap;
            } catch (Exception e) { throw new RuntimeException(e); }
        });
        JsonObject snap = snapHolder[0];
        mergeLatestAndUnique(scenarioId, snap);
        if ("1".equals(System.getenv("SU2MC_MC_PERF_WRITE_DOCS"))) {
            Path latest = findRepoRoot().resolve(".su2mc").resolve("mc-baseline-latest.json");
            JsonObject report = Files.isRegularFile(latest)
                    ? com.google.gson.JsonParser.parseString(Files.readString(latest)).getAsJsonObject()
                    : new JsonObject();
            writeUndoDocs(findRepoRoot().resolve("docs").resolve("phase23d2-undo-perf.md"), report);
        }
        return snap;
        } finally {
            SyncBridge.clearPerfProbe();
        }
    }

    private static void writeReport(Map<String, JsonObject> rows, String docName) throws Exception {
        Path repoRoot = findRepoRoot();
        Path outDir = repoRoot.resolve(".su2mc");
        Files.createDirectories(outDir);
        JsonObject report = new JsonObject();
        for (var e : rows.entrySet()) report.add(e.getKey(), e.getValue());
        Files.writeString(outDir.resolve("mc-baseline-latest.json"),
                new GsonBuilder().setPrettyPrinting().create().toJson(report), StandardCharsets.UTF_8);
        if ("1".equals(System.getenv("SU2MC_MC_PERF_WRITE_DOCS"))) {
            Path doc = repoRoot.resolve("docs").resolve(docName);
            if ("phase23d2-undo-perf.md".equals(docName)) writeUndoDocs(doc, report);
            else writeDocs(doc, report);
            // phase23b-mc-baseline.md is maintained as the old/new comparison narrative; do not clobber.
        }
    }

    private static Path findRepoRoot() {
        Path repoRoot = Path.of("").toAbsolutePath();
        while (repoRoot != null && !Files.isRegularFile(repoRoot.resolve("docs").resolve("validation.md"))) {
            repoRoot = repoRoot.getParent();
        }
        return repoRoot != null ? repoRoot : Path.of("").toAbsolutePath();
    }

    /** Resolve git SHA from env, else `git rev-parse`, and whether the worktree is dirty. */
    private static String[] resolveGitIdentity(Path repoRoot) {
        String sha = System.getenv("SU2MC_GIT_SHA");
        if (sha == null || sha.isBlank()) {
            sha = System.getenv("GITHUB_SHA");
        }
        boolean dirty = false;
        if (sha == null || sha.isBlank()) {
            try {
                Process p = new ProcessBuilder("git", "rev-parse", "--short", "HEAD")
                        .directory(repoRoot.toFile())
                        .redirectErrorStream(true)
                        .start();
                String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
                p.waitFor();
                if (!out.isBlank()) {
                    sha = out;
                }
            } catch (Exception ignored) {
                /* fall through */
            }
        }
        if (sha == null || sha.isBlank()) {
            sha = "unknown";
        }
        if (sha.length() > 12) {
            sha = sha.substring(0, 12);
        }
        try {
            Process p = new ProcessBuilder("git", "status", "--porcelain")
                    .directory(repoRoot.toFile())
                    .redirectErrorStream(true)
                    .start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            p.waitFor();
            dirty = !out.isBlank();
        } catch (Exception ignored) {
            dirty = "1".equals(System.getenv("SU2MC_GIT_DIRTY"));
        }
        if ("1".equals(System.getenv("SU2MC_GIT_DIRTY"))) {
            dirty = true;
        }
        return new String[]{sha, dirty ? "1" : "0"};
    }

    /** E29-P01: annotate + write a per-run JSON so versions are not mixed into latest only. */
    private static void writeUniquePerfArtifact(Path outDir, String scenarioId, JsonObject snap) throws Exception {
        Path repoRoot = findRepoRoot();
        String[] identity = resolveGitIdentity(repoRoot);
        String sha = identity[0];
        boolean dirty = "1".equals(identity[1]);
        String runId = System.getenv("SU2MC_PERF_RUN_ID");
        if (runId == null || runId.isBlank()) {
            runId = Long.toString(System.currentTimeMillis());
        }
        snap.addProperty("git_sha", sha);
        snap.addProperty("git_dirty", dirty);
        snap.addProperty("run_id", runId);
        snap.addProperty("jdk", System.getProperty("java.version"));
        snap.addProperty("os_name", System.getProperty("os.name"));
        snap.addProperty("ship", System.getenv().getOrDefault("SU2MC_SHIP", "0.10.49"));
        snap.addProperty("measurement_class",
                System.getenv().getOrDefault("SU2MC_PERF_CLASS", "strict"));
        String safeScenario = scenarioId.replaceAll("[^A-Za-z0-9._-]", "_");
        Path unique = outDir.resolve("mc-rt-" + sha + "-" + runId + "-" + safeScenario + ".json");
        Files.writeString(unique, new GsonBuilder().setPrettyPrinting().create().toJson(snap),
                StandardCharsets.UTF_8);
    }

    private static void mergeLatestAndUnique(String scenarioId, JsonObject snap) throws Exception {
        Path repoRoot = findRepoRoot();
        Path outDir = repoRoot.resolve(".su2mc");
        Files.createDirectories(outDir);
        Path latest = outDir.resolve("mc-baseline-latest.json");
        JsonObject report = Files.isRegularFile(latest)
                ? com.google.gson.JsonParser.parseString(Files.readString(latest)).getAsJsonObject()
                : new JsonObject();
        report.add(scenarioId, snap);
        Files.writeString(latest, new GsonBuilder().setPrettyPrinting().create().toJson(report),
                StandardCharsets.UTF_8);
        writeUniquePerfArtifact(outDir, scenarioId, snap);
    }

    private static void assertMetric(JsonObject sample) {
        if (sample.get("state_write_calls").getAsLong() < 1)
            throw new AssertionError("expected >=1 state writes per scene");
        if (!sample.has("apply_tick_ms"))
            throw new AssertionError("missing apply_tick_ms");
    }

    private static JsonObject drainScene(MinecraftServer server, BlockPos origin, int count, String label,
                                        boolean distant, boolean cleanup, boolean preload) throws Exception {
        return drainSceneWithScheduler(server, origin, count, label, distant, cleanup, preload, -1, -1, false,
                "minecraft:white_concrete");
    }

    private static JsonObject drainScene(MinecraftServer server, BlockPos origin, int count, String label,
                                        boolean distant, boolean cleanup, boolean preload, String blockId)
            throws Exception {
        return drainSceneWithScheduler(server, origin, count, label, distant, cleanup, preload, -1, -1, true, blockId);
    }

    private static JsonObject drainSceneWithScheduler(
            MinecraftServer server, BlockPos origin, int count, String label,
            boolean distant, boolean cleanup, boolean preload,
            int maxTickets, int prefetch) throws Exception {
        return drainSceneWithScheduler(server, origin, count, label, distant, cleanup, preload, maxTickets, prefetch, true,
                "minecraft:white_concrete");
    }

    private static JsonObject drainSceneWithScheduler(
            MinecraftServer server, BlockPos origin, int count, String label,
            boolean distant, boolean cleanup, boolean preload,
            int maxTickets, int prefetch, boolean chunkMajor) throws Exception {
        return drainSceneWithScheduler(server, origin, count, label, distant, cleanup, preload, maxTickets, prefetch,
                chunkMajor, "minecraft:white_concrete");
    }

    private static JsonObject drainSceneWithScheduler(
            MinecraftServer server, BlockPos origin, int count, String label,
            boolean distant, boolean cleanup, boolean preload,
            int maxTickets, int prefetch, boolean chunkMajor, String blockId) throws Exception {
        ServerWorld level = server.getOverworld();
        Path dir = Files.createTempDirectory("su2mc-mcperf-" + label + "-");
        SyncBridge bridge = newBridge(server, level, origin, dir);
        if (maxTickets > 0) {
            bridge.replaceChunkImportsForTest(new com.su2mc.ChunkImportScheduler(maxTickets, Math.max(0, prefetch)));
        }
        bridge.enablePerfStats();
        bridge.resetPerfStats();

        List<BlockPos> positions = chunkMajor ? gridChunkMajor(origin, count) : grid(origin, count);
        if (preload) preloadChunks(level, positions);
        // L31: wall clock starts after preload so material cost is not mixed with chunk load variance.
        bridge.perfStats().markWallStart();
        int batchSize = 512;
        int batchId = 0;
        Method accept = SyncBridge.class.getDeclaredMethod("acceptBatch", JsonObject.class);
        accept.setAccessible(true);
        String placeBlock = blockId == null || blockId.isBlank() ? "minecraft:white_concrete" : blockId;
        for (int offset = 0; offset < positions.size(); ) {
            int end = Math.min(positions.size(), offset + batchSize);
            JsonObject batch = syntheticBatch("perf-" + label + "-" + batchId++, positions.subList(offset, end), placeBlock);
            if (!(boolean) accept.invoke(bridge, batch))
                throw new AssertionError("acceptBatch failed for " + label);
            driveUntilAck(bridge, server, distant ? 20_000 : 8_000);
            clearAck(bridge);
            offset = end;
        }
        JsonObject snap = bridge.perfSnapshot();
        snap.addProperty("scene", label);
        snap.addProperty("target_blocks", count);
        snap.addProperty("distant", distant);
        snap.addProperty("preloaded", preload);
        snap.addProperty("chunk_major", chunkMajor);
        snap.addProperty("mode", "fast_drain");
        long mutations = bridge.perfStats().worldMutations();
        snap.addProperty("world_mutations", mutations);
        snap.addProperty("mutations_match_target", mutations == count);
        // R7-10: surface under-placement instead of silently greening the row.
        if (mutations != count)
            throw new AssertionError(label + " mutations_match_target failed mutations="
                    + mutations + " target=" + count);
        if (maxTickets > 0) {
            snap.addProperty("max_tickets", maxTickets);
            snap.addProperty("prefetch", prefetch);
        }
        if (cleanup) {
            for (BlockPos p : positions) {
                if (level.isChunkLoaded(p)) level.setBlockState(p, Blocks.AIR.getDefaultState(), 3);
            }
        }
        return snap;
    }

    /** Seed then recolor; perf stats cover recolor only. */
    private static JsonObject materialReplace(MinecraftServer server, BlockPos origin, int count) throws Exception {
        ServerWorld level = server.getOverworld();
        Path dir = Files.createTempDirectory("su2mc-mcperf-S5-");
        SyncBridge bridge = newBridge(server, level, origin, dir);
        List<BlockPos> positions = grid(origin, count);
        preloadChunks(level, positions);
        Method accept = SyncBridge.class.getDeclaredMethod("acceptBatch", JsonObject.class);
        accept.setAccessible(true);
        int batchSize = 512;
        int batchId = 0;
        for (int offset = 0; offset < positions.size(); ) {
            int end = Math.min(positions.size(), offset + batchSize);
            List<BlockPos> slice = positions.subList(offset, end);
            if (!(boolean) accept.invoke(bridge, syntheticBatch("perf-S5-seed-" + batchId, slice, "minecraft:white_concrete")))
                throw new AssertionError("S5 seed acceptBatch failed at offset " + offset);
            driveUntilAck(bridge, server, 8_000);
            clearAck(bridge);
            batchId++;
            offset = end;
        }
        bridge.enablePerfStats();
        bridge.resetPerfStats();
        bridge.perfStats().markWallStart();
        batchId = 0;
        for (int offset = 0; offset < positions.size(); ) {
            int end = Math.min(positions.size(), offset + batchSize);
            List<BlockPos> slice = positions.subList(offset, end);
            if (!(boolean) accept.invoke(bridge, syntheticBatch("perf-S5-recolor-" + batchId, slice, "minecraft:orange_concrete")))
                throw new AssertionError("S5 recolor acceptBatch failed at offset " + offset);
            driveUntilAck(bridge, server, 8_000);
            clearAck(bridge);
            batchId++;
            offset = end;
        }
        @SuppressWarnings("unchecked")
        Map<BlockPos, String> owned = (Map<BlockPos, String>) field(bridge, "owned");
        for (BlockPos p : positions) {
            if (!level.getBlockState(p).isOf(Blocks.ORANGE_CONCRETE))
                throw new AssertionError("S5 world block not orange at " + p);
            if (!"minecraft:orange_concrete".equals(owned.get(p)))
                throw new AssertionError("S5 owned not orange at " + p);
        }
        JsonObject snap = bridge.perfSnapshot();
        snap.addProperty("scene", "S5");
        snap.addProperty("target_blocks", count);
        snap.addProperty("mode", "fast_drain");
        snap.addProperty("measured", "material_replace_only");
        for (BlockPos p : positions) {
            if (level.isChunkLoaded(p)) level.setBlockState(p, Blocks.AIR.getDefaultState(), 3);
        }
        return snap;
    }

    private static JsonObject annotateUndo(JsonObject snap, String id, int blocks, String mode) {
        snap.addProperty("scenario_id", id);
        snap.addProperty("target_blocks", blocks);
        snap.addProperty("mode", mode);
        snap.addProperty("wal_group", 64);
        return snap;
    }

    /** Build via production path, reset perf, then real undoImport/undoTick. */
    private static JsonObject undoScene(MinecraftServer server, BlockPos origin, int count, UUID playerId, String label)
            throws Exception {
        return undoSceneInternal(server, origin, count, playerId, label, true, false, false);
    }

    private static JsonObject undoSceneCold(MinecraftServer server, BlockPos origin, int count, UUID playerId, String label)
            throws Exception {
        return undoSceneInternal(server, origin, count, playerId, label, false, false, false);
    }

    /** S-U5: player edits a subset; undo must preserve dirt and clear the rest. */
    private static JsonObject undoPlayerEditMix(MinecraftServer server, BlockPos origin, int count, UUID playerId, String label)
            throws Exception {
        return undoSceneInternal(server, origin, count, playerId, label, true, true, false);
    }

    /** S-U6: delay force once during undo to exercise slow-disk parking. */
    private static JsonObject undoSlowDisk(MinecraftServer server, BlockPos origin, int count, UUID playerId, String label)
            throws Exception {
        return undoSceneInternal(server, origin, count, playerId, label, true, false, true);
    }

    private static JsonObject undoSceneInternal(
            MinecraftServer server,
            BlockPos origin,
            int count,
            UUID playerId,
            String label,
            boolean preload,
            boolean playerEditMix,
            boolean slowDisk
    ) throws Exception {
        ServerWorld level = server.getOverworld();
        Path dir = Files.createTempDirectory("su2mc-mcperf-" + label + "-");
        SyncBridge bridge = newBridge(server, level, origin, dir);
        List<BlockPos> positions = gridChunkMajor(origin, count);
        if (preload) preloadChunks(level, positions);
        Method accept = SyncBridge.class.getDeclaredMethod("acceptBatch", JsonObject.class);
        accept.setAccessible(true);
        int batchSize = 512;
        int batchId = 0;
        for (int offset = 0; offset < positions.size(); ) {
            int end = Math.min(positions.size(), offset + batchSize);
            if (!(boolean) accept.invoke(bridge, syntheticBatch("perf-" + label + "-build-" + batchId++,
                    positions.subList(offset, end), "minecraft:white_concrete")))
                throw new AssertionError(label + " build acceptBatch failed");
            driveUntilAck(bridge, server, 8_000);
            clearAck(bridge);
            offset = end;
        }
        @SuppressWarnings("unchecked")
        Map<BlockPos, String> undoBlocks = (Map<BlockPos, String>) field(bridge, "undoBlocks");
        if (undoBlocks.isEmpty())
            throw new AssertionError(label + " undoBlocks empty after build");

        java.util.HashSet<BlockPos> edited = new java.util.HashSet<>();
        if (playerEditMix) {
            for (int i = 0; i < positions.size(); i += 17) {
                BlockPos p = positions.get(i);
                level.setBlockState(p, Blocks.DIRT.getDefaultState(), 3);
                edited.add(p);
            }
        }

        // U53 S-U4: unload target chunks after build and verify cold before undoImport.
        if (!preload) {
            Method release = SyncBridge.class.getDeclaredMethod("releaseImportChunk");
            release.setAccessible(true);
            release.invoke(bridge);
            unloadTargetChunks(level, positions);
            int stillHot = countLoadedTargetChunks(level, positions);
            if (stillHot != 0)
                throw new AssertionError(label + " cold scene still has " + stillHot + " loaded target chunks");
        }

        bridge.enablePerfStats();
        bridge.resetPerfStats();
        bridge.perfStats().markWallStart();
        if (slowDisk) com.su2mc.persistence.PersistenceIoFault.delayNextForces(1, 40L);
        try {
            bridge.undoImport(server, playerId);
            Method undoTick = SmokeReflect.undoMethod("undoTick");
            undoTick.setAccessible(true);
            Field undoRunning = SmokeReflect.undoField("undoRunning");
            undoRunning.setAccessible(true);
            Field undoRequested = SmokeReflect.undoField("undoRequested");
            undoRequested.setAccessible(true);
            Field execPhase = SmokeReflect.undoField("undoExecPhase");
            execPhase.setAccessible(true);
            for (int i = 0; i < 80_000; i++) {
                bridge.noteSimPerfTick();
                undoTick.invoke(SmokeReflect.undo(bridge));
                bridge.drainPersistenceForTest(server);
                boolean running = (boolean) undoRunning.get(SmokeReflect.undo(bridge)) || (boolean) undoRequested.get(SmokeReflect.undo(bridge));
                String phase = String.valueOf(execPhase.get(SmokeReflect.undo(bridge)));
                if (!running && !"PREPARE_PENDING".equals(phase) && !"WORLD_REMOVE_READY".equals(phase)
                        && !"RESULT_PENDING".equals(phase) && !"BEGIN_PENDING".equals(phase)
                        && !"COMMIT_PENDING".equals(phase))
                    break;
                Object future = field(bridge, "importChunkFuture");
                if (future instanceof java.util.concurrent.CompletableFuture<?> cf && !cf.isDone()) {
                    // U53: cold scenes must not sync-getChunk to warm the region; only tick the loader.
                    if (preload) {
                        Object ticket = field(bridge, "importChunk");
                        if (ticket instanceof net.minecraft.util.math.ChunkPos chunk) level.getChunk(chunk.x, chunk.z);
                    }
                    level.getChunkManager().tick(() -> true, true);
                }
            }
            if ((boolean) undoRunning.get(SmokeReflect.undo(bridge)) || (boolean) undoRequested.get(SmokeReflect.undo(bridge)))
                throw new AssertionError(label + " undo timed out; status=" + bridge.status());
        } finally {
            if (slowDisk) com.su2mc.persistence.PersistenceIoFault.clear();
        }

        for (BlockPos p : edited) {
            if (!level.getBlockState(p).isOf(Blocks.DIRT))
                throw new AssertionError(label + " player edit not preserved at " + p);
        }
        @SuppressWarnings("unchecked")
        Map<BlockPos, String> owned = (Map<BlockPos, String>) field(bridge, "owned");
        int stillOwned = 0;
        for (BlockPos p : positions) {
            if (edited.contains(p)) continue;
            if (owned.containsKey(p)) stillOwned++;
            else if (level.isChunkLoaded(p) && !level.getBlockState(p).isAir()
                    && Registries.BLOCK.getId(level.getBlockState(p).getBlock()).toString().equals("minecraft:white_concrete"))
                throw new AssertionError(label + " white concrete left without owned at " + p);
        }
        if (stillOwned != 0)
            throw new AssertionError(label + " expected all undo targets cleared, remaining_owned=" + stillOwned);
        com.su2mc.ChunkImportScheduler sched = (com.su2mc.ChunkImportScheduler) field(bridge, "chunkImports");
        JsonObject snap = bridge.perfSnapshot();
        snap.addProperty("scene", label);
        snap.addProperty("target_blocks", count);
        snap.addProperty("mode", preload ? "fast_drain" : "fast_drain_cold");
        snap.addProperty("measured", "undo_only");
        snap.addProperty("residual_tickets", sched.heldCount());
        fillUndoOutcomeMetrics(snap, bridge, level, positions, edited);
        // E15: Fast Drain — notice == successful removals; remaining 0; residual tickets 0.
        if (sched.heldCount() != 0)
            throw new AssertionError(label + " E15 residual tickets=" + sched.heldCount());
        if (snap.get("undo_remaining").getAsInt() != 0)
            throw new AssertionError(label + " E15 remaining=" + snap.get("undo_remaining").getAsInt());
        long mutations = snap.get("world_mutations").getAsLong();
        int noticePos = snap.get("undo_notice_positions").getAsInt();
        if (mutations > 0 && noticePos != mutations)
            throw new AssertionError(label + " E15 notice positions=" + noticePos
                    + " != world_mutations=" + mutations);
        return snap;
    }

    /** U53: distinct undo outcome counters (not interchangeable). */
    private static void fillUndoOutcomeMetrics(
            JsonObject snap,
            SyncBridge bridge,
            ServerWorld level,
            List<BlockPos> positions,
            java.util.Set<BlockPos> edited
    ) throws Exception {
        @SuppressWarnings("unchecked")
        Map<BlockPos, String> owned = (Map<BlockPos, String>) field(bridge, "owned");
        int removed = ((Number) field(bridge, "undoRemoved")).intValue();
        int preserved = ((Number) field(bridge, "undoPreserved")).intValue();
        int ownedCleared = 0;
        int remaining = 0;
        int airCount = 0;
        for (BlockPos p : positions) {
            if (edited.contains(p)) continue;
            boolean stillOwned = owned.containsKey(p);
            if (!stillOwned) ownedCleared++;
            else remaining++;
            if (level.isChunkLoaded(p) && level.getBlockState(p).isAir()) airCount++;
        }
        int noticePositions = 0;
        Object noticeObj = field(bridge, "undoNotice");
        if (noticeObj instanceof JsonObject notice && notice.has("positions") && notice.get("positions").isJsonArray())
            noticePositions = notice.getAsJsonArray("positions").size();
        long worldMutations = bridge.perfStats().worldMutations();
        long recoveredAir = bridge.perfStats().recoveredAir();
        long ownershipChanges = bridge.perfStats().ownershipChanges();
        snap.addProperty("undo_removed", removed);
        snap.addProperty("undo_preserved", preserved);
        snap.addProperty("preserved_player_edits", edited.size());
        snap.addProperty("player_preserved", edited.size());
        snap.addProperty("undo_owned_cleared", ownedCleared);
        snap.addProperty("undo_remaining", remaining);
        snap.addProperty("remaining_targets", remaining);
        snap.addProperty("undo_notice_positions", noticePositions);
        snap.addProperty("undo_blocks_cleared", ownedCleared);
        snap.addProperty("undo_world_air", airCount);
        snap.addProperty("world_mutations", worldMutations);
        snap.addProperty("recovered_air", recoveredAir);
        snap.addProperty("ownership_changes", ownershipChanges);
        snap.addProperty("remaining_owned", remaining);
        double wall = snap.has("wall_seconds") ? snap.get("wall_seconds").getAsDouble() : 0;
        // L19: never fall back mutations→owned_cleared; emit separate rates.
        snap.addProperty("mutations_per_s", wall > 0 ? Math.round((worldMutations / wall) * 1000.0) / 1000.0 : 0.0);
        snap.addProperty("ownership_changes_per_s",
                wall > 0 ? Math.round((ownershipChanges / wall) * 1000.0) / 1000.0 : 0.0);
        snap.addProperty("ops_per_s",
                wall > 0 ? Math.round((ownedCleared / wall) * 1000.0) / 1000.0 : 0.0);
        snap.addProperty("undo_blocks_per_second",
                wall > 0 ? Math.round((worldMutations / wall) * 1000.0) / 1000.0 : 0.0);
    }

    /** L19: metric p95 for markdown — missing → N/A (never 0). */
    private static String metricP95OrNa(JsonObject row, String key) {
        if (row == null || !row.has(key) || !row.get(key).isJsonObject()) return "N/A";
        JsonObject m = row.getAsJsonObject(key);
        if (!m.has("p95") || !m.has("count") || m.get("count").getAsLong() <= 0) return "N/A";
        return Double.toString(m.get("p95").getAsDouble());
    }

    private static String metricMaxOrNa(JsonObject row, String key) {
        if (row == null || !row.has(key) || !row.get(key).isJsonObject()) return "N/A";
        JsonObject m = row.getAsJsonObject(key);
        if (!m.has("max") || !m.has("count") || m.get("count").getAsLong() <= 0) return "N/A";
        return Double.toString(m.get("max").getAsDouble());
    }

    /** R7-28: scalar fields missing from a row render as N/A, not 0. */
    private static String numberOrNa(JsonObject row, String key) {
        if (row == null || !row.has(key) || row.get(key).isJsonNull()) return "N/A";
        try {
            return row.get(key).getAsNumber().toString();
        } catch (ClassCastException | IllegalStateException | NumberFormatException ex) {
            return "N/A";
        }
    }

    /** U53: drop forced tickets and tick so target chunks can unload before cold undo. */
    private static void unloadTargetChunks(ServerWorld level, List<BlockPos> positions) {
        java.util.HashSet<Long> seen = new java.util.HashSet<>();
        for (BlockPos p : positions) {
            int cx = net.minecraft.util.math.ChunkSectionPos.getSectionCoord(p.getX());
            int cz = net.minecraft.util.math.ChunkSectionPos.getSectionCoord(p.getZ());
            long key = (((long) cx) << 32) ^ (cz & 0xffffffffL);
            if (!seen.add(key)) continue;
            level.getChunkManager().setChunkForced(new net.minecraft.util.math.ChunkPos(cx, cz), false);
        }
        for (int i = 0; i < 80; i++)
            level.getChunkManager().tick(() -> true, true);
    }

    private static int countLoadedTargetChunks(ServerWorld level, List<BlockPos> positions) {
        java.util.HashSet<Long> seen = new java.util.HashSet<>();
        int loaded = 0;
        for (BlockPos p : positions) {
            int cx = net.minecraft.util.math.ChunkSectionPos.getSectionCoord(p.getX());
            int cz = net.minecraft.util.math.ChunkSectionPos.getSectionCoord(p.getZ());
            long key = (((long) cx) << 32) ^ (cz & 0xffffffffL);
            if (!seen.add(key)) continue;
            if (level.getChunkManager().isChunkLoaded(cx, cz)) loaded++;
        }
        return loaded;
    }

    private static Object field(SyncBridge bridge, String name) throws Exception {
        return SmokeReflect.getField(bridge, name);
    }

    /**
     * L21: place a small grid per material class; report block_set_ms / block_set_max_ms.
     * Measurement only — production setBlockState flags unchanged.
     */
    private static Map<String, JsonObject> blockTypeMutateCost(MinecraftServer server, BlockPos origin, int perClass)
            throws Exception {
        // Safe-block allowlist has no stairs/fence; use full blocks with distinct update profiles.
        String[][] classes = {
                {"solid", "minecraft:white_concrete"},
                {"glass", "minecraft:glass"},
                {"wool", "minecraft:white_wool"},
                {"terracotta", "minecraft:white_terracotta"},
                {"glazed", "minecraft:white_glazed_terracotta"},
        };
        Map<String, JsonObject> out = new LinkedHashMap<>();
        int dx = 0;
        for (String[] cls : classes) {
            String name = cls[0];
            String block = cls[1];
            BlockPos cell = origin.add(dx, 0, 0);
            JsonObject snap = drainScene(server, cell, perClass, "BT_" + name, false, true, true, block);
            snap.addProperty("material_class", name);
            snap.addProperty("block_id", block);
            snap.addProperty("scene", "L21_" + name);
            out.put("L21_" + name, snap);
            dx += 48;
        }
        return out;
    }

    private static void runPreparedChunkRecheck(MinecraftServer server, BlockPos anchor) throws Exception {
        ServerWorld level = server.getOverworld();
        Path dir = Files.createTempDirectory("su2mc-prepared-recheck-");
        BlockPos far = anchor.add(2048, 0, 2048);
        SyncBridge bridge = newBridge(server, level, far, dir);
        Method accept = SyncBridge.class.getDeclaredMethod("acceptBatch", JsonObject.class);
        accept.setAccessible(true);
        Method applyTick = SyncBridge.class.getDeclaredMethod("applyTick");
        applyTick.setAccessible(true);
        accept.invoke(bridge, syntheticBatch("prepared-recheck", List.of(far), "minecraft:white_concrete"));
        // EC-R03: finish acceptBatch BEGIN WAL via production drain — never stomp batchWalDirty.
        // Do not applyTick here (would advance prepare/place and blur the PREPARED-wait edge).
        Field dirty = SyncBridge.class.getDeclaredField("batchWalDirty");
        dirty.setAccessible(true);
        Method forceInFlight = SyncBridge.class.getDeclaredMethod("forceInFlight");
        forceInFlight.setAccessible(true);
        Field workerField = SyncBridge.class.getDeclaredField("persistenceWorker");
        workerField.setAccessible(true);
        Field beginDurable = SyncBridge.class.getDeclaredField("batchBeginDurable");
        beginDurable.setAccessible(true);
        Field persistPhase = SyncBridge.class.getDeclaredField("batchPersistPhase");
        persistPhase.setAccessible(true);
        long drainDeadline = System.nanoTime() + 5_000_000_000L;
        boolean force = true;
        boolean idle = false;
        boolean beginOk = false;
        String phase = "";
        while (System.nanoTime() < drainDeadline) {
            bridge.drainPersistenceForTest(server);
            boolean dirtyNow = dirty.getBoolean(bridge);
            force = (boolean) forceInFlight.invoke(bridge);
            Object worker = workerField.get(bridge);
            idle = worker == null
                    || ((com.su2mc.persistence.PersistenceWorker) worker).isShutdown()
                    || ((com.su2mc.persistence.PersistenceWorker) worker).isIdle();
            beginOk = beginDurable.getBoolean(bridge);
            phase = String.valueOf(persistPhase.get(bridge));
            if (!dirtyNow && !force && idle && beginOk && !"BEGIN_PENDING".equals(phase)) break;
        }
        // EC-R15: re-assert every exit condition after the wait loop (not only dirty/begin).
        if (dirty.getBoolean(bridge))
            throw new AssertionError("EC-R03/R15: batchWalDirty still true after durable drain");
        if (force || (boolean) forceInFlight.invoke(bridge))
            throw new AssertionError("EC-R03/R15: force still in flight after drain");
        Object workerAfter = workerField.get(bridge);
        boolean idleAfter = workerAfter == null
                || ((com.su2mc.persistence.PersistenceWorker) workerAfter).isShutdown()
                || ((com.su2mc.persistence.PersistenceWorker) workerAfter).isIdle();
        if (!idleAfter)
            throw new AssertionError("EC-R03/R15: persistence worker not idle after drain");
        if (!beginDurable.getBoolean(bridge) || !beginOk)
            throw new AssertionError("EC-R03/R15: batch_begin not durable after drain");
        String phaseAfter = String.valueOf(persistPhase.get(bridge));
        if ("BEGIN_PENDING".equals(phaseAfter) || "BEGIN_PENDING".equals(phase))
            throw new AssertionError("EC-R03/R15: persist phase still BEGIN_PENDING after drain");
        Field batchField = SyncBridge.class.getDeclaredField("batch");
        batchField.setAccessible(true);
        JsonObject pending = (JsonObject) batchField.get(bridge);
        if (pending == null)
            throw new AssertionError("EC-R03: batch cleared before PREPARED wait setup");
        // Artificial PREPARED + unloaded wait edge (test-only state construction).
        pending.getAsJsonArray("op_states").set(0, new JsonPrimitive("PREPARED"));
        pending.getAsJsonArray("before_blocks").set(0, new JsonPrimitive("minecraft:air"));
        pending.getAsJsonArray("before_owned").set(0, new JsonPrimitive(false));
        pending.getAsJsonArray("before_air").set(0, new JsonPrimitive(true));
        Method release = SyncBridge.class.getDeclaredMethod("releaseImportChunk");
        release.setAccessible(true);
        release.invoke(bridge);
        Method rebuild = SyncBridge.class.getDeclaredMethod("rebuildBatchChunkIndex");
        rebuild.setAccessible(true);
        rebuild.invoke(bridge);
        Path wal = dir.resolve("su2mc-batch.jsonl");
        long walBefore = Files.exists(wal) ? Files.size(wal) : 0;
        applyTick.invoke(bridge);
        String state = ((JsonObject) batchField.get(bridge)).getAsJsonArray("op_states").get(0).getAsString();
        if (!"PREPARED".equals(state))
            throw new AssertionError("PREPARED unloaded chunk should remain PREPARED, got " + state);
        long walAfter = Files.exists(wal) ? Files.size(wal) : 0;
        if (walAfter > walBefore + 8)
            throw new AssertionError("PREPARED wait should not rewrite prepare WAL");
        release.invoke(bridge);
    }

    private static SyncBridge newBridge(MinecraftServer server, ServerWorld level, BlockPos anchor, Path dir)
            throws Exception {
        SyncBridge bridge = new SyncBridge();
        Path state = dir.resolve("su2mc-state.json");
        for (String name : new String[]{"server", "level", "session", "worldId", "anchor", "stateFile", "worldLoaded", "connected", "userPaused"}) {
            Field f = SyncBridge.class.getDeclaredField(name);
            f.setAccessible(true);
            f.set(bridge, switch (name) {
                case "server" -> server;
                case "level" -> level;
                case "session" -> "mc-perf";
                case "worldId" -> "mc-perf-world";
                case "anchor" -> anchor;
                case "stateFile" -> state;
                case "worldLoaded", "connected" -> true;
                default -> false;
            });
        }
        Field cp = SyncBridge.class.getDeclaredField("ownedCheckpoint");
        cp.setAccessible(true);
        cp.set(bridge, new com.su2mc.OwnedCheckpoint(state));
        return bridge;
    }

    /** Row-major square — chunk thrash stress (K05). */
    private static List<BlockPos> grid(BlockPos origin, int count) {
        List<BlockPos> out = new ArrayList<>(count);
        int side = (int) Math.ceil(Math.sqrt(count));
        int y = origin.getY();
        int half = side / 2;
        for (int i = 0; i < count; i++) {
            out.add(new BlockPos(
                    origin.getX() - half + (i % side),
                    y,
                    origin.getZ() - half + (i / side)));
        }
        return out;
    }

    /**
     * K05 chunk-major: finish one 16×16 chunk before the next (matches Core production order).
     * Chunks traverse in serpentine chunk-XZ; within each chunk, local x then z.
     */
    private static List<BlockPos> gridChunkMajor(BlockPos origin, int count) {
        List<BlockPos> out = new ArrayList<>(count);
        int y = origin.getY();
        int placed = 0;
        int chunkX = net.minecraft.util.math.ChunkSectionPos.getSectionCoord(origin.getX());
        int chunkZ = net.minecraft.util.math.ChunkSectionPos.getSectionCoord(origin.getZ());
        int ring = 0;
        while (placed < count) {
            // Expand in +X then +Z strips of chunks.
            for (int cz = chunkZ; cz <= chunkZ + ring && placed < count; cz++) {
                for (int cx = chunkX; cx <= chunkX + ring && placed < count; cx++) {
                    if (ring > 0 && cx < chunkX + ring && cz < chunkZ + ring) continue; // only new outer L
                    int baseX = cx << 4;
                    int baseZ = cz << 4;
                    for (int lz = 0; lz < 16 && placed < count; lz++) {
                        for (int lx = 0; lx < 16 && placed < count; lx++) {
                            out.add(new BlockPos(baseX + lx, y, baseZ + lz));
                            placed++;
                        }
                    }
                }
            }
            ring++;
            if (ring > 4096) break;
        }
        return out;
    }

    private static void preloadChunks(ServerWorld level, List<BlockPos> positions) {
        java.util.HashSet<Long> seen = new java.util.HashSet<>();
        for (BlockPos p : positions) {
            int cx = net.minecraft.util.math.ChunkSectionPos.getSectionCoord(p.getX());
            int cz = net.minecraft.util.math.ChunkSectionPos.getSectionCoord(p.getZ());
            long key = (((long) cx) << 32) ^ (cz & 0xffffffffL);
            if (!seen.add(key)) continue;
            level.getChunk(cx, cz);
        }
    }

    private static JsonObject syntheticBatch(String id, List<BlockPos> positions, String block) {
        JsonObject batch = new JsonObject();
        batch.addProperty("type", "batch");
        batch.addProperty("session_id", "mc-perf");
        batch.addProperty("batch_id", id);
        batch.addProperty("revision", 1);
        JsonArray ops = new JsonArray();
        for (BlockPos p : positions) {
            JsonObject op = new JsonObject();
            op.addProperty("op", "set");
            op.addProperty("block", block);
            JsonArray pos = new JsonArray();
            pos.add(p.getX()); pos.add(p.getY()); pos.add(p.getZ());
            op.add("pos", pos);
            ops.add(op);
        }
        batch.add("operations", ops);
        return batch;
    }

    private static void driveUntilAck(SyncBridge bridge, MinecraftServer server, int maxTicks) throws Exception {
        Method applyTick = SyncBridge.class.getDeclaredMethod("applyTick");
        applyTick.setAccessible(true);
        Field ackField = SyncBridge.class.getDeclaredField("ack");
        ackField.setAccessible(true);
        Field batchField = SyncBridge.class.getDeclaredField("batch");
        batchField.setAccessible(true);
        Field userPausedField = SyncBridge.class.getDeclaredField("userPaused");
        userPausedField.setAccessible(true);
        Field persistBlockedField = SyncBridge.class.getDeclaredField("persistenceBlocked");
        persistBlockedField.setAccessible(true);
        Field futureField = SyncBridge.class.getDeclaredField("importChunkFuture");
        futureField.setAccessible(true);
        Field importChunkField = SyncBridge.class.getDeclaredField("importChunk");
        importChunkField.setAccessible(true);
        ServerWorld level = server.getOverworld();
        for (int i = 0; i < maxTicks; i++) {
            if (ackField.get(bridge) != null) return;
            if (!bridge.canGenerate())
                throw new AssertionError("bridge blocked during perf drain: status=" + bridge.status()
                        + " userPaused=" + userPausedField.get(bridge)
                        + " persistenceBlocked=" + persistBlockedField.get(bridge)
                        + " reason=" + bridge.persistenceBlockReason());
            Object batchObj = batchField.get(bridge);
            if (batchObj == null)
                throw new AssertionError("batch cleared without ack; status=" + bridge.status());
            bridge.noteSimPerfTick(); // L26: Fast Drain sim tick (not real server tick id)
            applyTick.invoke(bridge);
            // D11: pump Worker callbacks queued via server.execute so async PREPARE/RESULT/COMMIT can finish.
            bridge.drainPersistenceForTest(server);
            Object future = futureField.get(bridge);
            Object ticket = importChunkField.get(bridge);
            // Fast Drain: force-generate the ticketed chunk so GameTest does not wait on async load.
            if (ticket instanceof net.minecraft.util.math.ChunkPos chunk && !level.getChunkManager().isChunkLoaded(chunk.x, chunk.z)) {
                level.getChunk(chunk.x, chunk.z);
            }
            if (future instanceof java.util.concurrent.CompletableFuture<?> cf && !cf.isDone()) {
                level.getChunkManager().tick(() -> true, true);
                try { cf.get(5, java.util.concurrent.TimeUnit.MILLISECONDS); }
                catch (Exception ignored) { /* keep ticking */ }
            } else {
                level.getChunkManager().tick(() -> true, true);
            }
            bridge.drainPersistenceForTest(server);
        }
        String op0 = "?";
        try {
            Object batchObj = batchField.get(bridge);
            if (batchObj instanceof JsonObject bo && bo.has("op_states") && bo.getAsJsonArray("op_states").size() > 0)
                op0 = bo.getAsJsonArray("op_states").get(0).getAsString();
        } catch (Exception ignored) { /* best-effort */ }
        throw new AssertionError("timed out waiting for batch ack; status=" + bridge.status() + " op0=" + op0);
    }

    private static void clearAck(SyncBridge bridge) throws Exception {
        Field ackField = SyncBridge.class.getDeclaredField("ack");
        ackField.setAccessible(true);
        ackField.set(bridge, null);
        Field batchField = SyncBridge.class.getDeclaredField("batch");
        batchField.setAccessible(true);
        batchField.set(bridge, null);
        Field results = SyncBridge.class.getDeclaredField("results");
        results.setAccessible(true);
        results.set(bridge, null);
    }

    private static void writeDocs(Path report, JsonObject rows) throws Exception {
        StringBuilder md = new StringBuilder();
        md.append("# Minecraft client performance baseline (Phase 2.3)\n\n");
        md.append("Fast Drain = tight `applyTick` loop (not in-game blocks/s). ");
        md.append("Real Tick = one `applyTick` per client `waitTick`. ");
        md.append("P95/P99 use the last ≤1024 samples; avg/max cover the full scene.\n\n");
        md.append("| scene | mode | targets | wall_s | blocks/s | state_bytes | total_persist | tick_max | tick_p95 | undo_tick_max | wal_bytes | cp_bytes | chunk_waits |\n");
        md.append("|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|\n");
        for (var e : rows.entrySet()) {
            JsonObject r = e.getValue().getAsJsonObject();
            JsonObject tick = r.has("apply_tick_ms") ? r.getAsJsonObject("apply_tick_ms") : new JsonObject();
            JsonObject undoTick = r.has("undo_tick_ms") ? r.getAsJsonObject("undo_tick_ms") : new JsonObject();
            double blocksPerSec = r.has("undo_blocks_per_second") ? r.get("undo_blocks_per_second").getAsDouble()
                    : (r.has("blocks_per_second") ? r.get("blocks_per_second").getAsDouble() : 0);
            md.append("| ").append(e.getKey())
                    .append(" | ").append(r.has("mode") ? r.get("mode").getAsString() : "fast_drain")
                    .append(" | ").append(numberOrNa(r, "target_blocks"))
                    .append(" | ").append(numberOrNa(r, "wall_seconds"))
                    .append(" | ").append(blocksPerSec > 0 || r.has("undo_blocks_per_second") || r.has("blocks_per_second")
                            ? Double.toString(blocksPerSec) : "N/A")
                    .append(" | ").append(numberOrNa(r, "state_write_bytes"))
                    .append(" | ").append(numberOrNa(r, "total_persist_bytes"))
                    .append(" | ").append(tick.has("max") && tick.has("count") && tick.get("count").getAsLong() > 0
                            ? tick.get("max").getAsDouble() : "N/A")
                    .append(" | ").append(tick.has("p95") && tick.has("count") && tick.get("count").getAsLong() > 0
                            ? tick.get("p95").getAsDouble() : "N/A")
                    .append(" | ").append(undoTick.has("max") && undoTick.has("count") && undoTick.get("count").getAsLong() > 0
                            ? undoTick.get("max").getAsDouble() : "N/A")
                    .append(" | ").append(numberOrNa(r, "batch_wal_bytes"))
                    .append(" | ").append(numberOrNa(r, "owned_checkpoint_bytes"))
                    .append(" | ").append(numberOrNa(r, "chunk_wait_ticks"))
                    .append(" |\n");
        }
        md.append("\nIdeal scheduling upper bound (WAL_GROUP=64 × 20 TPS) ≈ 1280 ops/s if every tick completes a full group.\n\n");
        md.append("`total_persist_bytes` = state + owned checkpoint + batch WAL (+compact) + undo log + undo notice.\n\n");
        md.append("## E12 WAL group contrast\n\n");
        md.append("Rows `E12_group_*` (when `SU2MC_MC_PERF=1`) compare Fast Drain 1k at groups 32/64/128/256 via `SyncBridge.setWalGroupForTest`.\n\n");
        md.append("\n## Notes\n\n");
        md.append("Fast Drain ≠ in-game 20 TPS generation speed or full server MSPT. ");
        md.append("`RT_*` rows (when present) are Real Tick samples under `SU2MC_MC_PERF=1`.\n\n");
        md.append("## Decision\n\n");
        md.append("Phase **2.3d.3** / **0.10.22**: large-model throughput — slow-tick diagnostics, server MSPT, ");
        md.append("WAL group vs world-mutation budget separation. Production defaults remain Group 64 / prefetch 2.\n");
        Files.createDirectories(report.getParent());
        Files.writeString(report, md.toString(), StandardCharsets.UTF_8);
    }

    /** U54: Undo-specific markdown table (not the Batch generation layout). */
    private static void writeUndoDocs(Path report, JsonObject rows) throws Exception {
        StringBuilder md = new StringBuilder();
        md.append("# Phase 2.3d.2 — Undo Performance Matrix (U12 / 0.10.22)\n\n");
        md.append("Defaults: `WAL_GROUP=64`, prefetch=2, maxTickets=3, mutate budget 2 ms. Production defaults unchanged.\n\n");
        md.append("Modes: `fast_drain` = tick + Worker drain; `production_real_tick` = one undoTick per client waitTick ");
        md.append("without per-tick drain; `fast_drain_cold` = unload targets before undo.\n\n");
        md.append("Measured under `SU2MC_MC_PERF=1` (+ `SU2MC_MC_PERF_LARGE=1` for 100k / Real Tick 10k).\n\n");
        md.append("| scene | mode | targets | wall_s | mut/s | world_mutations | recovered_air | owned_cleared | remaining | notice_pos | ");
        md.append("tick_p95 | tick_p99 | tick_max | mspt_p95 | bridge_p95 | notice_bytes | wal_bytes | total_persist | chunk_waits | residual_tickets |\n");
        md.append("|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|\n");
        for (var e : rows.entrySet()) {
            JsonObject r = e.getValue().getAsJsonObject();
            if (!isUndoPerfRow(e.getKey(), r)) continue;
            md.append("| ").append(e.getKey())
                    .append(" | ").append(r.has("mode") ? r.get("mode").getAsString() : "")
                    .append(" | ").append(r.has("target_blocks") ? r.get("target_blocks").getAsInt() : 0)
                    .append(" | ").append(r.has("wall_seconds") ? r.get("wall_seconds").getAsDouble() : 0)
                    .append(" | ").append(r.has("mutations_per_s") ? r.get("mutations_per_s").getAsDouble()
                            : (r.has("undo_blocks_per_second") ? r.get("undo_blocks_per_second").getAsDouble() : 0))
                    .append(" | ").append(r.has("world_mutations") ? r.get("world_mutations").getAsLong() : 0)
                    .append(" | ").append(r.has("recovered_air") ? r.get("recovered_air").getAsLong() : 0)
                    .append(" | ").append(r.has("undo_owned_cleared") ? r.get("undo_owned_cleared").getAsInt() : 0)
                    .append(" | ").append(r.has("undo_remaining") ? r.get("undo_remaining").getAsInt() : 0)
                    .append(" | ").append(r.has("undo_notice_positions") ? r.get("undo_notice_positions").getAsInt() : 0)
                    .append(" | ").append(metricP95OrNa(r, "undo_tick_ms"))
                    .append(" | ").append(r.has("undo_tick_ms") && r.getAsJsonObject("undo_tick_ms").has("p99")
                            && r.getAsJsonObject("undo_tick_ms").has("count")
                            && r.getAsJsonObject("undo_tick_ms").get("count").getAsLong() > 0
                            ? r.getAsJsonObject("undo_tick_ms").get("p99").getAsDouble() : "N/A")
                    .append(" | ").append(metricMaxOrNa(r, "undo_tick_ms"))
                    .append(" | ").append(metricP95OrNa(r, "server_mspt_ms"))
                    .append(" | ").append(metricP95OrNa(r, "bridge_tick_ms"))
                    .append(" | ").append(r.has("undo_notice_bytes") ? r.get("undo_notice_bytes").getAsLong() : 0)
                    .append(" | ").append(r.has("batch_wal_bytes") ? r.get("batch_wal_bytes").getAsLong() : 0)
                    .append(" | ").append(r.has("total_persist_bytes") ? r.get("total_persist_bytes").getAsLong() : 0)
                    .append(" | ").append(r.has("chunk_wait_ticks") ? r.get("chunk_wait_ticks").getAsLong() : 0)
                    .append(" | ").append(r.has("residual_tickets") ? r.get("residual_tickets").getAsInt() : 0)
                    .append(" |\n");
        }
        md.append("\n`world_mutations` = successful setBlockState; `recovered_air` = already-air ownership recoveries; ");
        md.append("`owned_cleared` / `remaining` are ownership outcomes. ");
        md.append("`mutations_per_s` uses world_mutations only (no owned_cleared fallback). ");
        md.append("Missing MSPT/bridge metrics render as `N/A`.\n");
        Files.createDirectories(report.getParent());
        Files.writeString(report, md.toString(), StandardCharsets.UTF_8);
    }

    private static boolean isUndoPerfRow(String key, JsonObject r) {
        if (key != null && (key.startsWith("S-U") || key.startsWith("SU")))
            return true;
        if (r.has("scenario_id")) {
            String id = r.get("scenario_id").getAsString();
            if (id.startsWith("S-U") || id.startsWith("SU")) return true;
        }
        return r.has("undo_removed") || r.has("undo_owned_cleared");
    }
}
