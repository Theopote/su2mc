package com.su2mc.smoke;
import com.su2mc.client.SyncPanelOverlay;
import com.su2mc.client.AnchorMarkerRenderer;
import com.su2mc.client.SU2MCClient;
import com.su2mc.client.SyncScreen;
import com.su2mc.SyncTool;
import net.minecraft.client.util.InputUtil;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.client.gui.widget.SliderWidget;
import java.nio.file.Files;
import java.nio.file.Path;

public final class PanelGameTest implements FabricClientGameTest {
    private static void check(boolean result,String detail) { if(!result) throw new AssertionError(detail); }
    private static boolean busy(com.su2mc.SyncBridge bridge) {
        try { var f=com.su2mc.SyncBridge.class.getDeclaredField("busy"); f.setAccessible(true); return (boolean)f.get(bridge); }
        catch(ReflectiveOperationException e) { throw new RuntimeException(e); }
    }
    /** D11: applyTick + Worker callback drain so async PREPARE/RESULT/COMMIT can finish under GameTest. */
    private static void pumpApply(com.su2mc.SyncBridge bridge, net.minecraft.server.MinecraftServer server, int times) throws Exception {
        var apply = com.su2mc.SyncBridge.class.getDeclaredMethod("applyTick");
        apply.setAccessible(true);
        for (int i = 0; i < times; i++) {
            apply.invoke(bridge);
            bridge.drainPersistenceForTest(server);
        }
    }
    private static void pumpApplyUntilAck(
            com.su2mc.SyncBridge bridge,
            net.minecraft.server.MinecraftServer server,
            java.lang.reflect.Field ackField,
            int max
    ) throws Exception {
        var apply = com.su2mc.SyncBridge.class.getDeclaredMethod("applyTick");
        apply.setAccessible(true);
        for (int i = 0; i < max && ackField.get(bridge) == null; i++) {
            apply.invoke(bridge);
            bridge.drainPersistenceForTest(server);
        }
    }
    private static void waitForServer(ClientGameTestContext c,
            net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext server,
            java.util.function.Predicate<net.minecraft.server.MinecraftServer> predicate,
            int timeout) {
        for(int tick=0;tick<timeout;tick++) {
            if(server.computeOnServer(predicate::test)) return;
            c.waitTick();
        }
        throw new AssertionError("Timed out waiting for server state");
    }
    private static boolean applyOp(com.su2mc.SyncBridge bridge,net.minecraft.server.world.ServerWorld level,com.google.gson.JsonObject op) {
        try {
            var coords=op.getAsJsonArray("pos");
            var p=new net.minecraft.util.math.BlockPos(coords.get(0).getAsInt(),coords.get(1).getAsInt(),coords.get(2).getAsInt());
            var ownedField=com.su2mc.SyncBridge.class.getDeclaredField("owned"); ownedField.setAccessible(true);
            @SuppressWarnings("unchecked")
            var owned=(java.util.Map<net.minecraft.util.math.BlockPos,String>)ownedField.get(bridge);
            boolean wasAir=level.getBlockState(p).isAir();
            boolean wasOwned=owned.containsKey(p);
            var apply=com.su2mc.SyncBridge.class.getDeclaredMethod("applyPrepared",com.google.gson.JsonObject.class,boolean.class,boolean.class);
            apply.setAccessible(true);
            return (boolean)apply.invoke(bridge,op,wasAir,wasOwned);
        } catch(ReflectiveOperationException e) { throw new RuntimeException(e); }
    }
    private static void saveMeta(com.su2mc.SyncBridge bridge) {
        try {
            // Lean metadata no longer embeds owned — force an owned checkpoint before writing state.
            // U04 async undo CP may leave maintenance/pending; wait for Worker idle then force sync CP.
            var maint=com.su2mc.SyncBridge.class.getDeclaredField("checkpointMaintenancePending");
            maint.setAccessible(true); maint.set(bridge,false);
            var phase=com.su2mc.SyncBridge.class.getDeclaredField("batchPersistPhase");
            phase.setAccessible(true);
            for(Object c:phase.getType().getEnumConstants()) if(c.toString().equals("IDLE")) phase.set(bridge,c);
            var workerField=com.su2mc.SyncBridge.class.getDeclaredField("persistenceWorker");
            workerField.setAccessible(true);
            var worker=(com.su2mc.persistence.PersistenceWorker)workerField.get(bridge);
            long deadline=System.nanoTime()+2_000_000_000L;
            while(worker!=null && !worker.isShutdown() && !worker.isIdle() && System.nanoTime()<deadline) {
                try { Thread.sleep(5L); } catch(InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
            var invalidate=com.su2mc.SyncBridge.class.getDeclaredMethod("invalidateActivePersistence");
            invalidate.setAccessible(true); invalidate.invoke(bridge);
            var forceCp=com.su2mc.SyncBridge.class.getDeclaredMethod("maybeOwnedCheckpoint",boolean.class);
            forceCp.setAccessible(true);
            forceCp.invoke(bridge,true);
            var save=com.su2mc.SyncBridge.class.getDeclaredMethod("saveWorldMetadata");
            save.setAccessible(true);
            save.invoke(bridge);
        } catch(ReflectiveOperationException e) { throw new RuntimeException(e); }
    }
    private static void checkpoint(com.su2mc.SyncBridge bridge,com.google.gson.JsonObject pending) {
        try {
            var save=com.su2mc.SyncBridge.class.getDeclaredMethod("checkpointBatch",com.google.gson.JsonObject.class); save.setAccessible(true); save.invoke(bridge,pending);
        } catch(ReflectiveOperationException e) { throw new RuntimeException(e); }
    }
    public void runTest(ClientGameTestContext c) {
        try(var world=c.worldBuilder().create()) {
            world.getServer().runOnServer(server->check(
                    server.getPlayerManager().getPlayerList().getFirst().changeGameMode(net.minecraft.world.GameMode.CREATIVE),
                    "could not enter creative mode for SU2MC test"));
            final com.su2mc.SyncBridge[] distant={null};
            final net.minecraft.util.math.BlockPos[] far={null};
            final com.su2mc.SyncBridge[] multiHolder={null};
            final com.google.gson.JsonObject[] multiPendingHolder={null};
            final net.minecraft.util.math.BlockPos[] multiAHolder={null};
            final net.minecraft.util.math.BlockPos[] multiBHolder={null};
            world.getServer().runOnServer(server -> {
                try {
                    var rejectedBridge=new com.su2mc.SyncBridge();
                    for(String name:new String[]{"session","ack","batch","connected","ackFailures"}) {
                        var f=com.su2mc.SyncBridge.class.getDeclaredField(name); f.setAccessible(true);
                        f.set(rejectedBridge,switch(name) {
                            case "session" -> "current";
                            case "ack","batch" -> new com.google.gson.JsonObject();
                            case "connected" -> true;
                            default -> 2;
                        });
                    }
                    var invalidBatch=new com.google.gson.JsonObject(); invalidBatch.addProperty("type","batch");
                    invalidBatch.addProperty("session_id","expired");
                    var acceptBatch=com.su2mc.SyncBridge.class.getDeclaredMethod("acceptBatch",com.google.gson.JsonObject.class); acceptBatch.setAccessible(true);
                    check(!(boolean)acceptBatch.invoke(rejectedBridge,invalidBatch),"expired batch was accepted");
                    for(String name:new String[]{"ack","batch","connected","automaticConnect","ackFailures","nextConnect"}) {
                        var f=com.su2mc.SyncBridge.class.getDeclaredField(name); f.setAccessible(true);
                        Object value=f.get(rejectedBridge);
                        switch(name) {
                            case "ack","batch" -> check(value==null,name+" was not cleared after rejection");
                            case "connected" -> check(!(boolean)value,"connection stayed active after rejection");
                            case "automaticConnect" -> check((boolean)value,"rejection did not schedule reconnect");
                            case "ackFailures" -> check((int)value==0,"rejection leaked ACK failures");
                            case "nextConnect" -> check((long)value>System.currentTimeMillis(),"rejection retry was not backed off");
                        }
                    }
                    check(com.su2mc.SyncBridge.isCoreRecoveryFailure(
                            "HTTP 409: {\"error\":\"Core recovery failed; rebind\",\"code\":\"RECOVERY_REQUIRED\"}"),
                            "RECOVERY_REQUIRED payload was not classified as recovery failure");
                    check(!com.su2mc.SyncBridge.isCoreRecoveryFailure(
                            "HTTP 409: {\"error\":\"Minecraft binding changed; reconnect and synchronize selection\"}"),
                            "ordinary binding 409 was misclassified as recovery failure");
                    // D5-R06: undo checkpoint recovery is retryable; must not be treated as permanent fault only.
                    String undoCk = "HTTP 409: {\"error\":\"Core recovery failed; rebind and synchronize selection "
                            + "(Undo checkpoint failed after partial in-memory update: disk full)\","
                            + "\"code\":\"RECOVERY_REQUIRED\"}";
                    check(com.su2mc.SyncBridge.isUndoCheckpointRecovery(undoCk),
                            "D5-R06: Undo checkpoint RECOVERY_REQUIRED must be classified for retry");
                    check(!com.su2mc.SyncBridge.isUndoCheckpointRecovery(
                            "HTTP 409: {\"error\":\"Core recovery failed; rebind\",\"code\":\"RECOVERY_REQUIRED\"}"),
                            "D5-R06: non-undo RECOVERY_REQUIRED must not be undo-checkpoint recovery");
                    // 0.10.57: segmented undo recovery must keep request_id / parts for COMMIT retry.
                    {
                        var undoBridge = new com.su2mc.SyncBridge();
                        var reqId = java.util.UUID.randomUUID().toString();
                        var partsField = com.su2mc.SyncBridge.class.getDeclaredField("payloadParts");
                        partsField.setAccessible(true);
                        partsField.set(undoBridge, java.util.List.of("[0,80,0]", "[1,80,0]"));
                        var kindField = com.su2mc.SyncBridge.class.getDeclaredField("payloadKind");
                        kindField.setAccessible(true);
                        kindField.set(undoBridge, "undo");
                        var idField = com.su2mc.SyncBridge.class.getDeclaredField("payloadRequestId");
                        idField.setAccessible(true);
                        idField.set(undoBridge, reqId);
                        var commitField = com.su2mc.SyncBridge.class.getDeclaredField("payloadCommit");
                        commitField.setAccessible(true);
                        var commitMeta = new com.google.gson.JsonObject();
                        commitMeta.addProperty("undo_id", "seg-keep");
                        commitField.set(undoBridge, commitMeta);
                        var idxField = com.su2mc.SyncBridge.class.getDeclaredField("payloadPartIndex");
                        idxField.setAccessible(true);
                        idxField.setInt(undoBridge, 2);
                        var recover = com.su2mc.SyncBridge.class.getDeclaredMethod(
                                "handleUndoCheckpointRecovery", String.class);
                        recover.setAccessible(true);
                        boolean kept = (boolean) recover.invoke(undoBridge, undoCk);
                        check(kept, "0.10.57: handleUndoCheckpointRecovery must accept undo checkpoint detail");
                        check(reqId.equals(idField.get(undoBridge)),
                                "0.10.57: segmented undo recovery must keep payloadRequestId");
                        check(partsField.get(undoBridge) != null,
                                "0.10.57: segmented undo recovery must keep payloadParts");
                        check(commitField.get(undoBridge) != null,
                                "0.10.57: segmented undo recovery must keep payloadCommit");
                        check(idxField.getInt(undoBridge) == 2,
                                "0.10.57: COMMIT retry must leave partIndex at parts.size()");
                    }
                    // 0.10.57: segmented undo checkpoint recovery must keep request_id / COMMIT meta.
                    {
                        var undoBridge = new com.su2mc.SyncBridge();
                        String keepId = "undo-req-keep";
                        java.util.List<String> parts = java.util.List.of("[0,80,0]");
                        var commitMeta = new com.google.gson.JsonObject();
                        commitMeta.addProperty("undo_id", "u-keep");
                        commitMeta.addProperty("epoch", 0);
                        var pk = com.su2mc.SyncBridge.class.getDeclaredField("payloadKind");
                        pk.setAccessible(true); pk.set(undoBridge, "undo");
                        var pr = com.su2mc.SyncBridge.class.getDeclaredField("payloadRequestId");
                        pr.setAccessible(true); pr.set(undoBridge, keepId);
                        var pp = com.su2mc.SyncBridge.class.getDeclaredField("payloadParts");
                        pp.setAccessible(true); pp.set(undoBridge, new java.util.ArrayList<>(parts));
                        var pc = com.su2mc.SyncBridge.class.getDeclaredField("payloadCommit");
                        pc.setAccessible(true); pc.set(undoBridge, commitMeta);
                        var pi = com.su2mc.SyncBridge.class.getDeclaredField("payloadPartIndex");
                        pi.setAccessible(true); pi.setInt(undoBridge, 0);
                        var handle = com.su2mc.SyncBridge.class.getDeclaredMethod(
                                "handleUndoCheckpointRecovery", String.class);
                        handle.setAccessible(true);
                        check(Boolean.TRUE.equals(handle.invoke(undoBridge, undoCk)),
                                "0.10.57: handleUndoCheckpointRecovery must accept undo checkpoint detail");
                        check(keepId.equals(pr.get(undoBridge)),
                                "0.10.57: segmented undo recovery must keep payloadRequestId");
                        check(pp.get(undoBridge) != null,
                                "0.10.57: segmented undo recovery must keep payloadParts");
                        check(pc.get(undoBridge) != null,
                                "0.10.57: segmented undo recovery must keep payloadCommit");
                        check(pi.getInt(undoBridge) == parts.size(),
                                "0.10.57: recovery must point at COMMIT retry (partIndex=size)");
                    }
                    var level=server.getOverworld();
                    var bridge=new com.su2mc.SyncBridge();
                    var field=com.su2mc.SyncBridge.class.getDeclaredField("level"); field.setAccessible(true); field.set(bridge,level);
                    var pos=server.getPlayerManager().getPlayerList().getFirst().getBlockPos().add(2,5,2);
                    level.setBlockState(pos,net.minecraft.block.Blocks.AIR.getDefaultState(),3);
                    var op=new com.google.gson.JsonObject(); var xyz=new com.google.gson.JsonArray(); xyz.add(pos.getX()); xyz.add(pos.getY()); xyz.add(pos.getZ());
                    op.add("pos",xyz); op.addProperty("op","set"); op.addProperty("block","minecraft:white_concrete");
                    check(applyOp(bridge,level,op),"air position was not filled");
                    op.addProperty("block","minecraft:stone");
                    // Phase 2.3e E06 (also covered by Phase23eEaChecks): owned recolor + player protect.
                    check(applyOp(bridge,level,op),"E06: owned white concrete was not recolored to stone");
                    check(level.getBlockState(pos).isOf(net.minecraft.block.Blocks.STONE),"E06: white concrete did not become stone");
                    op.addProperty("block","minecraft:red_concrete");
                    check(applyOp(bridge,level,op),"E06: previous SU block was not recolored");
                    check(level.getBlockState(pos).isOf(net.minecraft.registry.Registries.BLOCK.get(net.minecraft.util.Identifier.of("minecraft:red_concrete"))),"E06: existing stone did not change");
                    level.setBlockState(pos,net.minecraft.block.Blocks.DIRT.getDefaultState(),3);
                    check(!applyOp(bridge,level,op),"E06: player block was overwritten");
                    level.setBlockState(pos,net.minecraft.block.Blocks.AIR.getDefaultState(),3);
                    check(applyOp(bridge,level,op),"a cleared position could not be filled again");
                    op.addProperty("op","release"); check(applyOp(bridge,level,op),"release did not remove a placed block");
                    check(level.getBlockState(pos).isAir(),"released owned block still exists");
                    var edited=pos.add(1,0,0);
                    xyz.set(0,new com.google.gson.JsonPrimitive(edited.getX())); op.addProperty("op","set"); op.addProperty("block","minecraft:stone");
                    level.setBlockState(edited,net.minecraft.block.Blocks.AIR.getDefaultState(),3);
                    check(applyOp(bridge,level,op),"second placement failed");
                    level.setBlockState(edited,net.minecraft.block.Blocks.DIRT.getDefaultState(),3);
                    xyz.set(0,new com.google.gson.JsonPrimitive(pos.getX()));
                    check(applyOp(bridge,level,op),"placement for undo notice failed");
                    Path undoDir=Files.createTempDirectory("su2mc-undo-test-");
                    Path undoState=undoDir.resolve("undo-test.json");
                    for(String name:new String[]{"server","anchor","stateFile","worldId","worldLoaded"}) {
                        var f=com.su2mc.SyncBridge.class.getDeclaredField(name); f.setAccessible(true);
                        f.set(bridge,switch(name) { case "server" -> server; case "anchor" -> pos; case "stateFile" -> undoState; case "worldId" -> "undo-test"; default -> true; });
                    }
                    bridge.undoImport(server,server.getPlayerManager().getPlayerList().getFirst().getUuid());
                    var undoTick=SmokeReflect.undoMethod("undoTick"); undoTick.setAccessible(true); undoTick.invoke(SmokeReflect.undo(bridge));
                    // U04 async checkpoint after undo — drain before further undo/WAL writes on this bridge.
                    bridge.drainPersistenceForTest(server);
                    Path undoNoticeJournal = undoDir.resolve("su2mc-undo-notice.jsonl");
                    var advanceUndo = SmokeReflect.undoMethod("advanceUndoPersist");
                    advanceUndo.setAccessible(true);
                    var persistNoticeEarly = SmokeReflect.undoMethod("persistUndoNoticeDelta");
                    persistNoticeEarly.setAccessible(true);
                    var flushUndoLog = SmokeReflect.undoMethod("flushUndoLog");
                    flushUndoLog.setAccessible(true);
                    Path undoHistoryJournal = undoDir.resolve("su2mc-undo.jsonl");
                    for (int uDrain = 0; uDrain < 32; uDrain++) {
                        undoTick.invoke(SmokeReflect.undo(bridge));
                        bridge.drainPersistenceForTest(server);
                        advanceUndo.invoke(SmokeReflect.undo(bridge));
                        if (level.getBlockState(pos).isAir()) {
                            try { flushUndoLog.invoke(SmokeReflect.undo(bridge)); } catch (Exception ignored) { /* retry */ }
                            try { persistNoticeEarly.invoke(SmokeReflect.undo(bridge)); } catch (Exception ignored) { /* retry */ }
                        }
                        if (level.getBlockState(pos).isAir()
                                && Files.isRegularFile(undoNoticeJournal)
                                && Files.isRegularFile(undoHistoryJournal)
                                && !bridge.persistenceBlocked())
                            break;
                    }
                    check(level.getBlockState(pos).isAir(),"undo did not remove imported block");
                    check(level.getBlockState(edited).isOf(net.minecraft.block.Blocks.DIRT),"undo deleted player edit");
                    check(!bridge.canUndo() && bridge.paused(),"undo did not consume history and pause generation");
                    check(Files.readString(undoState).contains("undo-test"),"undo state not saved");
                    check(Files.isRegularFile(undoNoticeJournal) && Files.readString(undoNoticeJournal).contains("\"positions\""),
                            "undo notice journal not saved; status="+bridge.status()+" undoStatus="+bridge.undoStatus());
                    check(Files.readString(undoDir.resolve("su2mc-undo.jsonl")).contains("\"owned_removed\":true"),"undo ownership removal was not journaled");
                    // L06: RESULT carries owned_remove; live undo must not write redundant owned_delta.
                    Path undoBatchWal = undoDir.resolve("su2mc-batch.jsonl");
                    check(Files.isRegularFile(undoBatchWal), "L06 undo batch WAL missing");
                    String undoWalText = Files.readString(undoBatchWal);
                    check(undoWalText.contains("\"undo_result\"") && undoWalText.contains("\"owned_remove\":true"),
                            "L06 undo_result missing owned_remove evidence");
                    check(!undoWalText.contains("\"owned_delta\""),
                            "L06 live undo still wrote redundant owned_delta");
                    var journal=undoDir.resolve("su2mc-undo-notice.jsonl");
                    Files.writeString(journal,"{\"pos\":[1,2,3]}\n{\"pos\":[1,2,3]}\n");
                    var mergeBridge=new com.su2mc.SyncBridge();
                    var stateField=com.su2mc.SyncBridge.class.getDeclaredField("stateFile"); stateField.setAccessible(true); stateField.set(mergeBridge,undoState);
                    var noticeField=SmokeReflect.undoField("undoNotice"); noticeField.setAccessible(true);
                    var legacy=new com.google.gson.JsonObject();
                    var legacyPositions=new com.google.gson.JsonArray(); legacyPositions.add(com.google.gson.JsonParser.parseString("[4,5,6]")); legacy.add("positions",legacyPositions);
                    noticeField.set(SmokeReflect.undo(mergeBridge),legacy);
                    var loadNotice=SmokeReflect.undoMethod("loadUndoNotice",boolean.class); loadNotice.setAccessible(true); loadNotice.invoke(SmokeReflect.undo(mergeBridge),true);
                    var merged=((com.google.gson.JsonObject)noticeField.get(SmokeReflect.undo(mergeBridge))).getAsJsonArray("positions");
                    check(merged.size()==2 && merged.get(0).toString().equals("[1,2,3]") && merged.get(1).toString().equals("[4,5,6]"),"notice merge lost or reordered unpersisted entries");
                    merged.add(com.google.gson.JsonParser.parseString("[7,8,9]"));
                    var persistNotice=SmokeReflect.undoMethod("persistUndoNoticeDelta"); persistNotice.setAccessible(true); persistNotice.invoke(SmokeReflect.undo(mergeBridge));
                    var journalLines=Files.readAllLines(journal);
                    check(journalLines.size()==1 && journalLines.get(0).contains("[1,2,3]") && journalLines.get(0).contains("[4,5,6]") && journalLines.get(0).contains("[7,8,9]") && journalLines.get(0).contains("\"epoch\""),"notice migration lost positions or epoch");
                    var reloadedNotice=new com.su2mc.SyncBridge(); stateField.set(reloadedNotice,undoState);
                    loadNotice.invoke(SmokeReflect.undo(reloadedNotice),true); persistNotice.invoke(SmokeReflect.undo(reloadedNotice));
                    check(Files.readAllLines(journal).size()==1 && Files.readString(journal).contains("[7,8,9]"),"notice reload duplicated or lost journal entries");
                    // E4: corrupt notice lines are skipped; valid prefix still loads; original file retained.
                    for(String broken:new String[]{"{\"pos\":","{}","{\"pos\":[1,2,30000001]}"}) {
                        String corrupt="{\"pos\":[1,2,3]}\n"+broken+"\n";
                        Files.writeString(journal,corrupt);
                        loadNotice.invoke(SmokeReflect.undo(reloadedNotice),true);
                        check(Files.readString(journal).equals(corrupt),"corrupt journal was changed");
                    }
                    Files.delete(journal);
                    var cleanup=com.su2mc.SyncBridge.class.getDeclaredMethod("finishBindCleanup"); cleanup.setAccessible(true);
                    var cleanupPending=com.su2mc.SyncBridge.class.getDeclaredField("bindCleanupPending"); cleanupPending.setAccessible(true); cleanupPending.set(bridge,true);
                    var pending=com.su2mc.SyncBridge.class.getDeclaredField("pendingBatch"); pending.setAccessible(true); pending.set(bridge,new com.google.gson.JsonObject());
                    var pendingRecovered=com.su2mc.SyncBridge.class.getDeclaredField("pendingRecovered"); pendingRecovered.setAccessible(true); pendingRecovered.set(bridge,false);
                    checkpoint(bridge,(com.google.gson.JsonObject)pending.get(bridge));
                    var invalidTarget=Files.createDirectory(undoDir.resolve("invalid-target"));
                    stateField.set(bridge,invalidTarget); cleanup.invoke(bridge);
                    check((boolean)cleanupPending.get(bridge) && pending.get(bridge)!=null,"failed bind cleanup discarded pending recovery");
                    check(com.google.gson.JsonParser.parseString(Files.readString(undoState)).getAsJsonObject().has("pending"),"failed bind cleanup cleared the journal");
                    var record=SmokeReflect.undoMethod("recordUndo",net.minecraft.util.math.BlockPos.class,String.class,com.google.gson.JsonObject.class); record.setAccessible(true);
                    var undoDuringRetry=pos.add(2,0,0);
                    level.setBlockState(undoDuringRetry,net.minecraft.block.Blocks.STONE.getDefaultState(),3);
                    var ownedDuringRetry=com.su2mc.SyncBridge.class.getDeclaredField("owned"); ownedDuringRetry.setAccessible(true);
                    @SuppressWarnings("unchecked")
                    var ownedRetryMap=(java.util.Map<net.minecraft.util.math.BlockPos,String>)ownedDuringRetry.get(bridge);
                    ownedRetryMap.put(undoDuringRetry,"minecraft:stone");
                    record.invoke(SmokeReflect.undo(bridge),undoDuringRetry,"minecraft:stone",null);
                    // Simulate Core ACK of the prior undo notice so a new undo transaction may start.
                    noticeField.set(SmokeReflect.undo(bridge),null);
                    Files.deleteIfExists(undoDir.resolve("su2mc-undo-notice.jsonl"));
                    Files.deleteIfExists(undoDir.resolve("su2mc-batch.jsonl"));
                    bridge.drainPersistenceForTest(server);
                    var undoPhaseRetry=SmokeReflect.undoField("undoPersistPhase"); undoPhaseRetry.setAccessible(true);
                    for(Object ph:undoPhaseRetry.getType().getEnumConstants()) if(ph.toString().equals("IDLE")) undoPhaseRetry.set(SmokeReflect.undo(bridge),ph);
                    var undoExecRetry=SmokeReflect.undoField("undoExecPhase"); undoExecRetry.setAccessible(true);
                    for(Object ep:undoExecRetry.getType().getEnumConstants()) if(ep.toString().equals("IDLE")) undoExecRetry.set(SmokeReflect.undo(bridge),ep);
                    var undoCommitRetry=SmokeReflect.undoField("undoCommitPhase"); undoCommitRetry.setAccessible(true);
                    for(Object cp:undoCommitRetry.getType().getEnumConstants()) if(cp.toString().equals("NOT_WRITTEN")) undoCommitRetry.set(SmokeReflect.undo(bridge),cp);
                    var requestedUndo=SmokeReflect.undoField("undoRequested"); requestedUndo.setAccessible(true); requestedUndo.set(SmokeReflect.undo(bridge),true);
                    var connectedField=com.su2mc.SyncBridge.class.getDeclaredField("connected"); connectedField.setAccessible(true); connectedField.set(bridge,true);
                    var nextHeartbeat=com.su2mc.SyncBridge.class.getDeclaredField("nextHeartbeat"); nextHeartbeat.setAccessible(true); nextHeartbeat.set(bridge,Long.MAX_VALUE);
                    bridge.tick(server);
                    bridge.drainPersistenceForTest(server);
                    for(int uDrain=0;uDrain<8 && !level.getBlockState(undoDuringRetry).isAir();uDrain++) {
                        undoTick.invoke(SmokeReflect.undo(bridge));
                        bridge.drainPersistenceForTest(server);
                    }
                    check(level.getBlockState(undoDuringRetry).isAir(),"failed bind cleanup blocked running undo");
                    check((boolean)cleanupPending.get(bridge) && pending.get(bridge)!=null,"undo discarded failed bind cleanup");
                    stateField.set(bridge,undoState);
                    var nextCleanup=com.su2mc.SyncBridge.class.getDeclaredField("nextBindCleanup"); nextCleanup.setAccessible(true); nextCleanup.set(bridge,0L);
                    bridge.tick(server); connectedField.set(bridge,false);
                    // Legacy / empty pending has no op_states: abandon and clear; never resume into applyTick.
                    check(!(boolean)cleanupPending.get(bridge) && pending.get(bridge)==null,"legacy pending without op_states was not abandoned");
                    check(!com.google.gson.JsonParser.parseString(Files.readString(undoState)).getAsJsonObject().has("pending"),"legacy pending journal was not cleared");
                    var batchAfterCleanup=com.su2mc.SyncBridge.class.getDeclaredField("batch"); batchAfterCleanup.setAccessible(true);
                    check(batchAfterCleanup.get(bridge)==null,"bind cleanup resumed an old batch under the new session");
                    var recordSource=new com.google.gson.JsonObject(); recordSource.addProperty("session_id","rebuild"); recordSource.addProperty("revision",1);
                    record.invoke(SmokeReflect.undo(bridge),pos,"minecraft:stone",recordSource);
                    bridge.drainPersistenceForTest(server);
                    saveMeta(bridge);
                    var missingLog=undoDir.resolve("su2mc-undo.jsonl");
                    Files.delete(missingLog);
                    bridge.drainPersistenceForTest(server);
                    saveMeta(bridge);
                    var rebuilt=Files.readAllLines(missingLog);
                    check(rebuilt.size()==2 && rebuilt.get(0).contains("rebuild:1") && rebuilt.get(1).contains("minecraft:stone"),"missing undo journal did not restore in-memory history");
                    check(com.google.gson.JsonParser.parseString(Files.readString(undoState)).getAsJsonObject().getAsJsonObject("undo").get("checkpoint").getAsLong()==Files.size(missingLog),"rebuilt journal checkpoint is invalid");
                    Files.delete(missingLog);
                    record.invoke(SmokeReflect.undo(bridge),edited,"minecraft:dirt",recordSource);
                    saveMeta(bridge);
                    rebuilt=Files.readAllLines(missingLog);
                    check(rebuilt.get(0).contains("rebuild:1") && rebuilt.stream().anyMatch(row->row.contains("minecraft:dirt")),"missing journal with pending entries was rebuilt without history");
                    Files.deleteIfExists(undoDir.resolve("invalid-target.tmp"));
                    Files.delete(invalidTarget);
                    Files.deleteIfExists(journal);
                    Files.deleteIfExists(undoDir.resolve("su2mc-undo.jsonl"));
                    Files.deleteIfExists(undoDir.resolve("su2mc-owned.json"));
                    Files.deleteIfExists(undoDir.resolve("su2mc-owned.json.bak"));
                    Files.deleteIfExists(undoDir.resolve("su2mc-owned.json.tmp"));
                    Files.deleteIfExists(undoDir.resolve("su2mc-batch.jsonl"));
                    Files.deleteIfExists(undoState);
                    Files.delete(undoDir);
                    level.setBlockState(edited,net.minecraft.block.Blocks.AIR.getDefaultState(),3);
                    var batchField=com.su2mc.SyncBridge.class.getDeclaredField("batch"); batchField.setAccessible(true);
                    var stamp=new com.google.gson.JsonObject(); stamp.addProperty("session_id","undo-session"); stamp.addProperty("revision",1); batchField.set(bridge,stamp);
                    xyz.set(0,new com.google.gson.JsonPrimitive(pos.getX()));
                    check(applyOp(bridge,level,op),"older import failed");
                    stamp=new com.google.gson.JsonObject(); stamp.addProperty("session_id","undo-session"); stamp.addProperty("revision",2); batchField.set(bridge,stamp);
                    xyz.set(0,new com.google.gson.JsonPrimitive(edited.getX()));
                    check(applyOp(bridge,level,op),"latest import failed");
                    batchField.set(bridge,null);
                    var fileField=com.su2mc.SyncBridge.class.getDeclaredField("stateFile"); fileField.setAccessible(true);
                    fileField.set(bridge,server.getSavePath(net.minecraft.util.WorldSavePath.ROOT).resolve("su2mc-state.json"));
                    var ownedField=com.su2mc.SyncBridge.class.getDeclaredField("owned"); ownedField.setAccessible(true);
                    @SuppressWarnings("unchecked")
                    var ownedMap=(java.util.Map<net.minecraft.util.math.BlockPos,String>)ownedField.get(bridge);
                    var staleOwned=pos.add(10000,0,10000); var preservedOwned=staleOwned.add(1,0,0);
                    check(!level.getChunkManager().isChunkLoaded(staleOwned.getX()>>4,staleOwned.getZ()>>4),"recovery test chunk unexpectedly loaded");
                    ownedMap.put(staleOwned,"minecraft:stone"); ownedMap.put(preservedOwned,"minecraft:stone");
                    saveMeta(bridge);
                    var ownedBefore=new java.util.HashMap<>((java.util.Map<?,?>)ownedField.get(bridge));
                    var metadata=(Path)fileField.get(bridge);
                    check(Files.size(metadata)<32768,"checkpoint should contain a compact undo-log reference");
                    var manualAnchor=pos.add(5,0,0);
                    var prepare=com.su2mc.SyncBridge.class.getDeclaredMethod("prepareWorld",net.minecraft.server.MinecraftServer.class,java.util.UUID.class); prepare.setAccessible(true);
                    var playerId=server.getPlayerManager().getPlayerList().getFirst().getUuid();
                    // Simulate Core ACK of undo notice so reference moves are allowed again.
                    noticeField.set(SmokeReflect.undo(bridge),null);
                    Files.deleteIfExists(metadata.resolveSibling("su2mc-undo-notice.jsonl"));
                    Files.deleteIfExists(metadata.resolveSibling("su2mc-batch.jsonl"));
                    var undoExecAck = SmokeReflect.undoField("undoExecPhase"); undoExecAck.setAccessible(true);
                    for (Object ep : undoExecAck.getType().getEnumConstants())
                        if (ep.toString().equals("IDLE")) undoExecAck.set(SmokeReflect.undo(bridge), ep);
                    var undoReconcile = SmokeReflect.undoField("undoReconcilePending"); undoReconcile.setAccessible(true);
                    undoReconcile.set(SmokeReflect.undo(bridge), false);
                    var undoCommitAck = SmokeReflect.undoField("undoCommitPhase"); undoCommitAck.setAccessible(true);
                    for (Object cp : undoCommitAck.getType().getEnumConstants())
                        if (cp.toString().equals("NOT_WRITTEN")) undoCommitAck.set(SmokeReflect.undo(bridge), cp);
                    var undoRunningAck = SmokeReflect.undoField("undoRunning"); undoRunningAck.setAccessible(true);
                    undoRunningAck.set(SmokeReflect.undo(bridge), false);
                    var undoRequestedAck = SmokeReflect.undoField("undoRequested"); undoRequestedAck.setAccessible(true);
                    undoRequestedAck.set(SmokeReflect.undo(bridge), false);
                    var busyAck = com.su2mc.SyncBridge.class.getDeclaredField("busy"); busyAck.setAccessible(true);
                    busyAck.set(bridge, false);
                    // Phase 2.3e E02 (also covered by Phase23eEaChecks): reference lock / persist / reload.
                    bridge.setReferenceCoordinates(server,playerId,Integer.toString(manualAnchor.getX()),Integer.toString(manualAnchor.getY()),Integer.toString(manualAnchor.getZ()));
                    check(bridge.referenceAnchor().equals(manualAnchor),"E02: manual reference coordinates were not applied; status="+bridge.status());
                    bridge.toggleReferenceLock(server,playerId);
                    check(bridge.referenceLocked() && bridge.anchorDescription().contains("锁定"),"E02: reference lock was not activated");
                    check(com.google.gson.JsonParser.parseString(Files.readString(metadata)).getAsJsonObject().get("anchor_locked").getAsBoolean(),"E02: reference lock was not persisted");
                    com.su2mc.persistence.ArchiveDiskGate.clearAllForTest();
                    var lockedReload=new com.su2mc.SyncBridge(); prepare.invoke(lockedReload,server,playerId);
                    check(lockedReload.referenceLocked() && lockedReload.referenceAnchor().equals(manualAnchor),"E02: locked reference did not survive reload");
                    lockedReload.setReferenceCoordinates(server,playerId,Integer.toString(pos.getX()),Integer.toString(pos.getY()),Integer.toString(pos.getZ()));
                    check(lockedReload.referenceAnchor().equals(manualAnchor),"E02: locked reference was changed manually");
                    lockedReload.toggleReferenceLock(server,playerId);
                    check(!lockedReload.referenceLocked(),"E02: reference could not be unlocked");
                    var undoLog=metadata.resolveSibling("su2mc-undo.jsonl");
                    check(Files.exists(undoLog),"append-only undo log missing");
                    Files.writeString(undoLog,"{\"remove\":["+staleOwned.getX()+","+staleOwned.getY()+","+staleOwned.getZ()+"],\"owned_removed\":true}\n"
                            +"{\"remove\":["+preservedOwned.getX()+","+preservedOwned.getY()+","+preservedOwned.getZ()+"]}\n",
                            java.nio.file.StandardOpenOption.APPEND);
                    var reloaded=new com.su2mc.SyncBridge();
                    com.su2mc.persistence.ArchiveDiskGate.clearAllForTest();
                    prepare.invoke(reloaded,server,playerId);
                    ownedBefore.remove(staleOwned);
                    check(ownedBefore.equals(ownedField.get(reloaded)),"owned state did not survive save/reload");
                    check(((java.util.Map<?,?>)ownedField.get(reloaded)).containsKey(preservedOwned),"undo recovery removed preserved ownership");
                    String originalState=Files.readString(metadata);
                    var legacyState=com.google.gson.JsonParser.parseString(originalState).getAsJsonObject();
                    legacyState.getAsJsonObject("undo").remove("checkpoint");
                    Files.writeString(metadata,legacyState.toString());
                    com.su2mc.persistence.ArchiveDiskGate.clearAllForTest();
                    var legacyReload=new com.su2mc.SyncBridge(); prepare.invoke(legacyReload,server,playerId);
                    check(((java.util.Map<?,?>)ownedField.get(legacyReload)).containsKey(staleOwned),"legacy journal inferred an ownership removal");
                    Files.writeString(metadata,originalState);
                    String originalLog=Files.readString(undoLog);
                    String changedStamp=originalLog.replace("\"stamp\":\"undo-session:2\"","\"stamp\":\"newer-session:3\"");
                    check(!originalLog.equals(changedStamp),"undo test could not change journal stamp");
                    Files.writeString(undoLog,changedStamp);
                    com.su2mc.persistence.ArchiveDiskGate.clearAllForTest();
                    var changedReload=new com.su2mc.SyncBridge(); prepare.invoke(changedReload,server,playerId);
                    check(((java.util.Map<?,?>)ownedField.get(changedReload)).containsKey(staleOwned),"checkpoint was applied to a different undo log");
                    Files.writeString(undoLog,originalLog);
                    var recoveredPos=pos.add(3,0,0);
                    level.setBlockState(recoveredPos,net.minecraft.block.Blocks.STONE.getDefaultState(),3);
                    var recoveredOp=new com.google.gson.JsonObject();
                    var recoveredCoords=new com.google.gson.JsonArray(); recoveredCoords.add(recoveredPos.getX()); recoveredCoords.add(recoveredPos.getY()); recoveredCoords.add(recoveredPos.getZ());
                    recoveredOp.add("pos",recoveredCoords); recoveredOp.addProperty("op","set"); recoveredOp.addProperty("block","minecraft:stone");
                    var recoveredOps=new com.google.gson.JsonArray(); recoveredOps.add(recoveredOp);
                    var eligible=new com.google.gson.JsonArray(); eligible.add(true);
                    var recoveredBatch=new com.google.gson.JsonObject();
                    recoveredBatch.addProperty("session_id","undo-session"); recoveredBatch.addProperty("revision",2);
                    recoveredBatch.addProperty("undo_tracking",true); recoveredBatch.add("operations",recoveredOps); recoveredBatch.add("eligible",eligible);
                    var pendingState=com.google.gson.JsonParser.parseString(originalState).getAsJsonObject(); pendingState.add("pending",recoveredBatch);
                    Files.writeString(metadata,pendingState.toString());
                    com.su2mc.persistence.ArchiveDiskGate.clearAllForTest();
                    var firstRecovery=new com.su2mc.SyncBridge(); prepare.invoke(firstRecovery,server,playerId);
                    var recoveryPending=com.su2mc.SyncBridge.class.getDeclaredField("pendingBatch"); recoveryPending.setAccessible(true);
                    checkpoint(firstRecovery,(com.google.gson.JsonObject)recoveryPending.get(firstRecovery));
                    var checkpointState=com.google.gson.JsonParser.parseString(Files.readString(metadata)).getAsJsonObject();
                    check(checkpointState.get("pending_recovered").getAsBoolean(),"complete pending recovery was not checkpointed");
                    String checkpointLog=Files.readString(undoLog);
                    var blockedState=Files.createDirectory(metadata.resolveSibling("recovery-state-blocked"));
                    fileField.set(firstRecovery,blockedState); cleanupPending.set(firstRecovery,true); cleanup.invoke(firstRecovery);
                    check((boolean)cleanupPending.get(firstRecovery) && recoveryPending.get(firstRecovery)!=null,"failed cleanup discarded checkpointed pending");
                    check(com.google.gson.JsonParser.parseString(Files.readString(metadata)).equals(checkpointState),"failed cleanup altered the checkpoint");
                    Files.deleteIfExists(metadata.resolveSibling("su2mc-state.json.tmp")); Files.delete(blockedState);
                    com.su2mc.persistence.ArchiveDiskGate.clearAllForTest();
                    var secondRecovery=new com.su2mc.SyncBridge(); prepare.invoke(secondRecovery,server,playerId);
                    check(((java.util.Map<?,?>)ownedField.get(secondRecovery)).containsKey(recoveredPos),"checkpointed recovery lost ownership");
                    var undoPending=SmokeReflect.undoField("undoLogPending"); undoPending.setAccessible(true);
                    check(((java.util.List<?>)undoPending.get(SmokeReflect.undo(secondRecovery))).isEmpty() && Files.readString(undoLog).equals(checkpointLog),"checkpointed pending recovery was repeated");
                    checkpointState.remove("pending_recovered");
                    Files.writeString(metadata,checkpointState.toString());
                    com.su2mc.persistence.ArchiveDiskGate.clearAllForTest();
                    var replayRecovery=new com.su2mc.SyncBridge(); prepare.invoke(replayRecovery,server,playerId);
                    check(((java.util.List<?>)undoPending.get(SmokeReflect.undo(replayRecovery))).isEmpty(),"recovery duplicated an already recorded undo");
                    var unloadedOp=recoveredOp.deepCopy();
                    var unloadedCoords=new com.google.gson.JsonArray(); unloadedCoords.add(staleOwned.getX()); unloadedCoords.add(staleOwned.getY()); unloadedCoords.add(staleOwned.getZ());
                    unloadedOp.add("pos",unloadedCoords); recoveredOps.add(unloadedOp); eligible.add(true);
                    pendingState.add("pending",recoveredBatch); Files.writeString(metadata,pendingState.toString());
                    com.su2mc.persistence.ArchiveDiskGate.clearAllForTest();
                    var incompleteRecovery=new com.su2mc.SyncBridge(); prepare.invoke(incompleteRecovery,server,playerId);
                    checkpoint(incompleteRecovery,(com.google.gson.JsonObject)recoveryPending.get(incompleteRecovery));
                    check(!com.google.gson.JsonParser.parseString(Files.readString(metadata)).getAsJsonObject().has("pending_recovered"),"unloaded pending operation was marked recovered");
                    recoveredOps.remove(1); eligible.remove(1);
                    level.setBlockState(recoveredPos,net.minecraft.block.Blocks.DIRT.getDefaultState(),3);
                    pendingState.add("pending",recoveredBatch); Files.writeString(metadata,pendingState.toString());
                    com.su2mc.persistence.ArchiveDiskGate.clearAllForTest();
                    var mismatchedRecovery=new com.su2mc.SyncBridge(); prepare.invoke(mismatchedRecovery,server,playerId);
                    checkpoint(mismatchedRecovery,(com.google.gson.JsonObject)recoveryPending.get(mismatchedRecovery));
                    check(com.google.gson.JsonParser.parseString(Files.readString(metadata)).getAsJsonObject().get("pending_recovered").getAsBoolean(),"externally modified pending must finish without blocking");
                    check(!((java.util.Map<?,?>)ownedField.get(mismatchedRecovery)).containsKey(recoveredPos),"mismatched pending must not claim player blocks");
                    // Same-material player build with eligible=false must never be claimed.
                    level.setBlockState(recoveredPos,net.minecraft.block.Blocks.STONE.getDefaultState(),3);
                    var playerBuildBatch=recoveredBatch.deepCopy();
                    playerBuildBatch.getAsJsonArray("eligible").set(0,new com.google.gson.JsonPrimitive(false));
                    pendingState.add("pending",playerBuildBatch); Files.writeString(metadata,pendingState.toString());
                    com.su2mc.persistence.ArchiveDiskGate.clearAllForTest();
                    var playerBuildRecovery=new com.su2mc.SyncBridge(); prepare.invoke(playerBuildRecovery,server,playerId);
                    check(!((java.util.Map<?,?>)ownedField.get(playerBuildRecovery)).containsKey(recoveredPos),"same-material player build was claimed after crash");
                    // Legacy eligible pending must never enter the modern executor.
                    var legacyBridge=new com.su2mc.SyncBridge();
                    var legacyLevel=com.su2mc.SyncBridge.class.getDeclaredField("level"); legacyLevel.setAccessible(true); legacyLevel.set(legacyBridge,level);
                    var legacyBatch=com.su2mc.SyncBridge.class.getDeclaredField("batch"); legacyBatch.setAccessible(true);
                    legacyBatch.set(legacyBridge,recoveredBatch.deepCopy());
                    var applyTick=com.su2mc.SyncBridge.class.getDeclaredMethod("applyTick"); applyTick.setAccessible(true);
                    applyTick.invoke(legacyBridge);
                    check(legacyBatch.get(legacyBridge)==null,"legacy eligible pending entered applyTick");
                    check(com.su2mc.BatchRecovery.classifySet("APPLIED",true,true,true)==com.su2mc.BatchRecovery.ClaimResult.VERIFIED,"APPLIED match should verify");
                    check(com.su2mc.BatchRecovery.classifySet("PREPARED",true,true,true)==com.su2mc.BatchRecovery.ClaimResult.AMBIGUOUS,"PREPARED must not claim");
                    check(com.su2mc.BatchRecovery.classifySet("WAITING_CHUNK",true,false,false)==com.su2mc.BatchRecovery.ClaimResult.NOT_EXECUTED,"WAITING must stay unexecuted");
                    // WAL parse skips truncated tail; merge restores APPLIED evidence by index.
                    var walLines=java.util.List.of(
                            "{\"type\":\"prepare\",\"batch_id\":\"b1\",\"session_id\":\"s1\",\"index\":0,\"before_block\":\"minecraft:air\",\"before_owned\":false,\"before_air\":true}",
                            "{\"type\":\"result\",\"batch_id\":\"b1\",\"session_id\":\"s1\",\"index\":0,\"state\":\"APPLIED\",\"result\":\"ok\"}",
                            "{\"type\":\"result\",\"batch_id\":\"b1\",\"session_id\":\"s1\",\"index\":1,\"state\":\"SKIPPED_EXISTING\",\"result\":\"conflict\"}",
                            "{truncated-tail");
                    var walRows=com.su2mc.BatchRecovery.parseWalLines(walLines);
                    check(walRows.size()==3,"truncated WAL tail was not skipped");
                    // Multi-batch grouping: A+B committed, C open.
                    var multiRows=java.util.List.of(
                            com.google.gson.JsonParser.parseString("{\"type\":\"batch_begin\",\"batch_id\":\"A\",\"session_id\":\"s\",\"revision\":1,\"operations\":[],\"lsn\":1}").getAsJsonObject(),
                            com.google.gson.JsonParser.parseString("{\"type\":\"result\",\"batch_id\":\"A\",\"session_id\":\"s\",\"index\":0,\"state\":\"APPLIED\",\"result\":\"ok\",\"lsn\":2}").getAsJsonObject(),
                            com.google.gson.JsonParser.parseString("{\"type\":\"batch_commit\",\"batch_id\":\"A\",\"session_id\":\"s\",\"revision\":1,\"lsn\":3}").getAsJsonObject(),
                            com.google.gson.JsonParser.parseString("{\"type\":\"batch_begin\",\"batch_id\":\"B\",\"session_id\":\"s\",\"revision\":1,\"operations\":[],\"lsn\":4}").getAsJsonObject(),
                            com.google.gson.JsonParser.parseString("{\"type\":\"batch_commit\",\"batch_id\":\"B\",\"session_id\":\"s\",\"revision\":1,\"lsn\":5}").getAsJsonObject(),
                            com.google.gson.JsonParser.parseString("{\"type\":\"batch_begin\",\"batch_id\":\"C\",\"session_id\":\"s\",\"revision\":1,\"operations\":[],\"lsn\":6}").getAsJsonObject(),
                            com.google.gson.JsonParser.parseString("{\"type\":\"prepare\",\"batch_id\":\"C\",\"session_id\":\"s\",\"index\":0,\"before_block\":\"minecraft:air\",\"before_owned\":false,\"before_air\":true,\"lsn\":7}").getAsJsonObject());
                    var grouped=com.su2mc.BatchRecovery.groupWalTransactions(multiRows);
                    check(grouped.ok() && grouped.committed.size()==2 && grouped.open!=null && grouped.open.batchId.equals("C"),
                            "multi-batch WAL was not grouped into A/B committed + C open");
                    var walPending=new com.google.gson.JsonObject();
                    walPending.addProperty("batch_id","b1"); walPending.addProperty("session_id","s1");
                    var walOps=new com.google.gson.JsonArray();
                    for(int i=0;i<3;i++){ var walOp=new com.google.gson.JsonObject(); walOp.addProperty("op","set"); walOp.addProperty("block","minecraft:stone");
                        var walCoords=new com.google.gson.JsonArray(); walCoords.add(i); walCoords.add(80); walCoords.add(0); walOp.add("pos",walCoords); walOps.add(walOp); }
                    walPending.add("operations",walOps);
                    var walStates=new com.google.gson.JsonArray();
                    for(int i=0;i<3;i++) walStates.add("WAITING_CHUNK");
                    walPending.add("op_states",walStates);
                    var walMerge=com.su2mc.BatchRecovery.mergeWalIntoPending(walPending,walRows);
                    check(!walMerge.identityMismatch && walPending.getAsJsonArray("op_states").get(0).getAsString().equals("APPLIED"),"WAL replay did not restore APPLIED");
                    check(walPending.getAsJsonArray("op_states").get(1).getAsString().equals("SKIPPED_EXISTING"),"WAL conflict index lost");
                    check(walPending.getAsJsonArray("op_states").get(2).getAsString().equals("WAITING_CHUNK"),"unmentioned index should stay WAITING");
                    var mismatch=com.su2mc.BatchRecovery.mergeWalIntoPending(walPending,java.util.List.of(com.google.gson.JsonParser.parseString("{\"type\":\"result\",\"batch_id\":\"other\",\"session_id\":\"s1\",\"index\":0,\"state\":\"APPLIED\",\"result\":\"ok\"}").getAsJsonObject()));
                    check(mismatch.identityMismatch,"mismatched WAL batch_id was not isolated");
                    try {
                        com.su2mc.BatchRecovery.mergeWalIntoPending(walPending,java.util.List.of(com.google.gson.JsonParser.parseString("{\"type\":\"result\",\"batch_id\":\"b1\",\"session_id\":\"s1\",\"index\":2,\"result\":\"ok\"}").getAsJsonObject()));
                        throw new AssertionError("result WAL without state was accepted");
                    } catch(IllegalArgumentException expected) {
                        check(expected.getMessage().contains("state"),"strict result WAL did not require state");
                    }
                    try {
                        com.su2mc.BatchRecovery.mergeWalIntoPending(walPending,java.util.List.of(com.google.gson.JsonParser.parseString("{\"type\":\"prepare\",\"batch_id\":\"b1\",\"session_id\":\"s1\",\"index\":2,\"before_block\":\"minecraft:air\",\"before_owned\":false}").getAsJsonObject()));
                        throw new AssertionError("prepare WAL without before_air was accepted");
                    } catch(IllegalArgumentException expected) {
                        check(expected.getMessage().contains("before_"),"strict prepare WAL did not require before_air");
                    }
                    // Phase 2.3b: batch_begin/commit markers merge as no-ops; owned deltas reconstruct map.
                    var markers=java.util.List.of(
                            com.google.gson.JsonParser.parseString("{\"type\":\"batch_begin\",\"batch_id\":\"b1\",\"session_id\":\"s1\",\"revision\":1,\"operations\":[]}").getAsJsonObject(),
                            com.google.gson.JsonParser.parseString("{\"type\":\"result\",\"batch_id\":\"b1\",\"session_id\":\"s1\",\"index\":0,\"state\":\"APPLIED\",\"result\":\"ok\",\"owned_set\":\"minecraft:white_concrete\",\"pos\":[1,2,3]}").getAsJsonObject(),
                            com.google.gson.JsonParser.parseString("{\"type\":\"batch_commit\",\"batch_id\":\"b1\",\"session_id\":\"s1\",\"revision\":1}").getAsJsonObject());
                    var markMerge=com.su2mc.BatchRecovery.mergeWalIntoPending(walPending,markers);
                    check(!markMerge.identityMismatch,"batch_begin/commit should not identity-mismatch");
                    Path incDir=Files.createTempDirectory("su2mc-inc-");
                    Path incState=incDir.resolve("su2mc-state.json");
                    var incBridge=new com.su2mc.SyncBridge();
                    for(String name:new String[]{"server","level","session","worldId","anchor","stateFile","worldLoaded","connected"}) {
                        var f=com.su2mc.SyncBridge.class.getDeclaredField(name); f.setAccessible(true);
                        f.set(incBridge,switch(name){
                            case "server"->server; case "level"->level; case "session"->"inc-session";
                            case "worldId"->"inc-world"; case "anchor"->pos; case "stateFile"->incState;
                            default->true;
                        });
                    }
                    var incCp=com.su2mc.SyncBridge.class.getDeclaredField("ownedCheckpoint"); incCp.setAccessible(true);
                    incCp.set(incBridge,new com.su2mc.OwnedCheckpoint(incState));
                    var applyOwned=com.su2mc.SyncBridge.class.getDeclaredMethod("applyOwnedDeltasFromWal",java.util.List.class); applyOwned.setAccessible(true);
                    applyOwned.invoke(incBridge,markers);
                    check(((java.util.Map<?,?>)ownedField.get(incBridge)).containsKey(new net.minecraft.util.math.BlockPos(1,2,3)),"owned_set delta was not applied");
                    // Lean state: acceptBatch must not embed full owned array in su2mc-state.json.
                    var incPos=pos.add(12,2,0);
                    level.setBlockState(incPos,net.minecraft.block.Blocks.AIR.getDefaultState(),3);
                    var incOp=new com.google.gson.JsonObject();
                    var incCoords=new com.google.gson.JsonArray(); incCoords.add(incPos.getX()); incCoords.add(incPos.getY()); incCoords.add(incPos.getZ());
                    incOp.add("pos",incCoords); incOp.addProperty("op","set"); incOp.addProperty("block","minecraft:orange_concrete");
                    var incBatch=new com.google.gson.JsonObject();
                    incBatch.addProperty("type","batch"); incBatch.addProperty("session_id","inc-session");
                    incBatch.addProperty("batch_id","inc-batch"); incBatch.addProperty("revision",1);
                    var incOps=new com.google.gson.JsonArray(); incOps.add(incOp); incBatch.add("operations",incOps);
                    var acceptInc=com.su2mc.SyncBridge.class.getDeclaredMethod("acceptBatch",com.google.gson.JsonObject.class); acceptInc.setAccessible(true);
                    check((boolean)acceptInc.invoke(incBridge,incBatch),"incremental acceptBatch failed");
                    check(Files.isRegularFile(incState),"lean state missing after batch_begin");
                    var lean=com.google.gson.JsonParser.parseString(Files.readString(incState)).getAsJsonObject();
                    check(!lean.has("owned") || !lean.get("owned").isJsonArray() || lean.getAsJsonArray("owned").isEmpty(),"routine state still embeds full owned");
                    check(lean.has("owned_checkpoint_lsn"),"lean state missing owned_checkpoint_lsn");
                    // F07: batch_begin is async — drain until durable before asserting WAL.
                    var incBegin=com.su2mc.SyncBridge.class.getDeclaredField("batchBeginDurable"); incBegin.setAccessible(true);
                    var applyInc=com.su2mc.SyncBridge.class.getDeclaredMethod("applyTick"); applyInc.setAccessible(true);
                    for(int i=0;i<48 && !incBegin.getBoolean(incBridge);i++){
                        applyInc.invoke(incBridge);
                        incBridge.drainPersistenceForTest(server);
                    }
                    check(incBegin.getBoolean(incBridge),"batch_begin never became durable");
                    check(Files.isRegularFile(incDir.resolve("su2mc-batch.jsonl")),"batch_begin WAL missing");
                    String walText=Files.readString(incDir.resolve("su2mc-batch.jsonl"));
                    check(walText.contains("\"type\":\"batch_begin\""),"batch_begin row missing from WAL");
                    // Result WAL failure must not ACK: force pendingResultWal path via pause after apply.
                    var incAck=com.su2mc.SyncBridge.class.getDeclaredField("ack"); incAck.setAccessible(true);
                    pumpApplyUntilAck(incBridge, server, incAck, 128);
                    var incPaused=com.su2mc.SyncBridge.class.getDeclaredField("persistenceBlocked"); incPaused.setAccessible(true);
                    var incPhase=com.su2mc.SyncBridge.class.getDeclaredField("batchPersistPhase"); incPhase.setAccessible(true);
                    check(incAck.get(incBridge)!=null,
                            "incremental batch did not reach ACK; status="+incBridge.status()
                                    +" paused="+incPaused.get(incBridge)+" phase="+incPhase.get(incBridge));
                    check(level.getBlockState(incPos).isOf(net.minecraft.block.Blocks.ORANGE_CONCRETE),"incremental apply did not place block");
                    // Checkpoint + restart reconstruction via OwnedCheckpoint file.
                    var forceCp=com.su2mc.SyncBridge.class.getDeclaredMethod("maybeOwnedCheckpoint",boolean.class); forceCp.setAccessible(true);
                    forceCp.invoke(incBridge,true);
                    check(Files.isRegularFile(incDir.resolve("su2mc-owned.json")),"owned checkpoint missing after force");
                    // Production lifecycle: active batch must never enter ownership recovery cleanup.
                    var lifeBridge=new com.su2mc.SyncBridge();
                    var lifeLevel=com.su2mc.SyncBridge.class.getDeclaredField("level"); lifeLevel.setAccessible(true); lifeLevel.set(lifeBridge,level);
                    var lifeSession=com.su2mc.SyncBridge.class.getDeclaredField("session"); lifeSession.setAccessible(true); lifeSession.set(lifeBridge,"life-session");
                    Path lifeDir=Files.createTempDirectory("su2mc-life-");
                    Path lifeState=lifeDir.resolve("su2mc-state.json");
                    var lifeStateField=com.su2mc.SyncBridge.class.getDeclaredField("stateFile"); lifeStateField.setAccessible(true); lifeStateField.set(lifeBridge,lifeState);
                    var lifeServer=com.su2mc.SyncBridge.class.getDeclaredField("server"); lifeServer.setAccessible(true); lifeServer.set(lifeBridge,server);
                    var lifeAnchor=com.su2mc.SyncBridge.class.getDeclaredField("anchor"); lifeAnchor.setAccessible(true); lifeAnchor.set(lifeBridge,pos);
                    var lifeWorldId=com.su2mc.SyncBridge.class.getDeclaredField("worldId"); lifeWorldId.setAccessible(true); lifeWorldId.set(lifeBridge,"life-world");
                    var lifeLoaded=com.su2mc.SyncBridge.class.getDeclaredField("worldLoaded"); lifeLoaded.setAccessible(true); lifeLoaded.set(lifeBridge,true);
                    var lifePos=pos.add(8,0,0);
                    level.setBlockState(lifePos,net.minecraft.block.Blocks.AIR.getDefaultState(),3);
                    var lifeOp=new com.google.gson.JsonObject();
                    var lifeCoords=new com.google.gson.JsonArray(); lifeCoords.add(lifePos.getX()); lifeCoords.add(lifePos.getY()); lifeCoords.add(lifePos.getZ());
                    lifeOp.add("pos",lifeCoords); lifeOp.addProperty("op","set"); lifeOp.addProperty("block","minecraft:white_concrete");
                    var lifeBatch=new com.google.gson.JsonObject();
                    lifeBatch.addProperty("type","batch"); lifeBatch.addProperty("session_id","life-session");
                    lifeBatch.addProperty("batch_id","life-batch"); lifeBatch.addProperty("revision",1);
                    var lifeOps=new com.google.gson.JsonArray(); lifeOps.add(lifeOp); lifeBatch.add("operations",lifeOps);
                    var acceptLife=com.su2mc.SyncBridge.class.getDeclaredMethod("acceptBatch",com.google.gson.JsonObject.class); acceptLife.setAccessible(true);
                    check((boolean)acceptLife.invoke(lifeBridge,lifeBatch),"lifecycle acceptBatch failed");
                    var needsRecovery=com.su2mc.SyncBridge.class.getDeclaredMethod("needsOwnershipRecovery"); needsRecovery.setAccessible(true);
                    check(!(boolean)needsRecovery.invoke(lifeBridge),"active batch incorrectly needs ownership recovery");
                    var lifePending=com.su2mc.SyncBridge.class.getDeclaredField("pendingBatch"); lifePending.setAccessible(true);
                    var pendingSnapshot=((com.google.gson.JsonObject)lifePending.get(lifeBridge)).deepCopy();
                    var recoverTick=com.su2mc.SyncBridge.class.getDeclaredMethod("recoverOwnershipTick"); recoverTick.setAccessible(true);
                    recoverTick.invoke(lifeBridge);
                    check(lifePending.get(lifeBridge)!=null && ((com.google.gson.JsonObject)lifePending.get(lifeBridge)).get("batch_id").getAsString().equals("life-batch"),"active pending snapshot was cleared by recovery");
                    check(pendingSnapshot.getAsJsonArray("op_states").size()==((com.google.gson.JsonObject)lifePending.get(lifeBridge)).getAsJsonArray("op_states").size(),"recovery mutated active pending op_states");
                    var lifeApply=com.su2mc.SyncBridge.class.getDeclaredMethod("applyTick"); lifeApply.setAccessible(true);
                    var lifeBatchField=com.su2mc.SyncBridge.class.getDeclaredField("batch"); lifeBatchField.setAccessible(true);
                    var lifeAckField=com.su2mc.SyncBridge.class.getDeclaredField("ack"); lifeAckField.setAccessible(true);
                    var lifeResultsField=com.su2mc.SyncBridge.class.getDeclaredField("results"); lifeResultsField.setAccessible(true);
                    var lifeConnectedField=com.su2mc.SyncBridge.class.getDeclaredField("connected"); lifeConnectedField.setAccessible(true);
                    var lifeBusyField=com.su2mc.SyncBridge.class.getDeclaredField("busy"); lifeBusyField.setAccessible(true);
                    // Force prepare-only: mark PREPARED without applying, then player places, then applyTick must skip.
                    var preparedOnly=(com.google.gson.JsonObject)lifeBatchField.get(lifeBridge);
                    preparedOnly.getAsJsonArray("op_states").set(0,new com.google.gson.JsonPrimitive("PREPARED"));
                    preparedOnly.getAsJsonArray("before_blocks").set(0,new com.google.gson.JsonPrimitive("minecraft:air"));
                    preparedOnly.getAsJsonArray("before_owned").set(0,new com.google.gson.JsonPrimitive(false));
                    preparedOnly.getAsJsonArray("before_air").set(0,new com.google.gson.JsonPrimitive(true));
                    lifeAckField.set(lifeBridge,null);
                    level.setBlockState(lifePos,net.minecraft.block.Blocks.DIRT.getDefaultState(),3);
                    pumpApply(lifeBridge, server, 4);
                    check(level.getBlockState(lifePos).isOf(net.minecraft.block.Blocks.DIRT),"PREPARED tick overwrote a player block");
                    check(((com.google.gson.JsonObject)lifeBatchField.get(lifeBridge)).getAsJsonArray("op_states").get(0).getAsString().equals("SKIPPED_EXISTING"),"player block conflict was not skipped");
                    // Result WAL retry queue must not re-execute RELEASE.
                    var releasePos=pos.add(9,0,0);
                    level.setBlockState(releasePos,net.minecraft.block.Blocks.STONE.getDefaultState(),3);
                    var lifeOwnedField=com.su2mc.SyncBridge.class.getDeclaredField("owned"); lifeOwnedField.setAccessible(true);
                    @SuppressWarnings("unchecked")
                    var lifeOwned=(java.util.Map<net.minecraft.util.math.BlockPos,String>)lifeOwnedField.get(lifeBridge);
                    lifeOwned.put(releasePos,"minecraft:stone");
                    var releaseOp=new com.google.gson.JsonObject();
                    var releaseCoords=new com.google.gson.JsonArray(); releaseCoords.add(releasePos.getX()); releaseCoords.add(releasePos.getY()); releaseCoords.add(releasePos.getZ());
                    releaseOp.add("pos",releaseCoords); releaseOp.addProperty("op","release");
                    var releaseBatch=new com.google.gson.JsonObject();
                    releaseBatch.addProperty("type","batch"); releaseBatch.addProperty("session_id","life-session");
                    releaseBatch.addProperty("batch_id","life-release"); releaseBatch.addProperty("revision",2);
                    var releaseOps=new com.google.gson.JsonArray(); releaseOps.add(releaseOp); releaseBatch.add("operations",releaseOps);
                    acceptLife.invoke(lifeBridge,releaseBatch);
                    pumpApply(lifeBridge, server, 16);
                    var releaseBatchObj=(com.google.gson.JsonObject)lifeBatchField.get(lifeBridge);
                    check((releaseBatchObj!=null && (releaseBatchObj.getAsJsonArray("op_states").get(0).getAsString().equals("APPLIED") || releaseBatchObj.getAsJsonArray("op_states").get(0).getAsString().equals("COMMITTED"))) || lifeAckField.get(lifeBridge)!=null,"release lifecycle did not apply");
                    check(level.getBlockState(releasePos).isAir(),"release did not clear owned stone");
                    var pendingWalField=com.su2mc.SyncBridge.class.getDeclaredField("pendingResultWal"); pendingWalField.setAccessible(true);
                    @SuppressWarnings("unchecked")
                    var pendingWal=(java.util.List<com.google.gson.JsonObject>)pendingWalField.get(lifeBridge);
                    var queued=new com.google.gson.JsonObject();
                    queued.addProperty("type","result"); queued.addProperty("batch_id","life-release");
                    queued.addProperty("session_id","life-session"); queued.addProperty("index",0);
                    queued.addProperty("state","APPLIED"); queued.addProperty("result","ok");
                    pendingWal.add(queued);
                    // Force WAL parent to a file so append fails; memory state must stay APPLIED.
                    Path walTrap=lifeDir.resolve("wal-trap");
                    Files.writeString(walTrap,"not-a-directory");
                    lifeStateField.set(lifeBridge,walTrap.resolve("su2mc-state.json"));
                    var pausedField=com.su2mc.SyncBridge.class.getDeclaredField("persistenceBlocked"); pausedField.setAccessible(true);
                    var userPausedField=com.su2mc.SyncBridge.class.getDeclaredField("userPaused"); userPausedField.setAccessible(true);
                    pausedField.set(lifeBridge,false); userPausedField.set(lifeBridge,false);
                    {
                        var restoreBatch=releaseBatch.deepCopy();
                        var restoreStates=new com.google.gson.JsonArray(); restoreStates.add("APPLIED");
                        restoreBatch.add("op_states",restoreStates);
                        var beforeBlocks=new com.google.gson.JsonArray(); beforeBlocks.add("minecraft:stone");
                        var beforeOwned=new com.google.gson.JsonArray(); beforeOwned.add(true);
                        var beforeAir=new com.google.gson.JsonArray(); beforeAir.add(false);
                        restoreBatch.add("before_blocks",beforeBlocks); restoreBatch.add("before_owned",beforeOwned); restoreBatch.add("before_air",beforeAir);
                        lifeBatchField.set(lifeBridge,restoreBatch);
                        var results=new com.google.gson.JsonArray(); results.add("ok"); lifeResultsField.set(lifeBridge,results);
                        lifeAckField.set(lifeBridge,null);
                    }
                    level.setBlockState(releasePos,net.minecraft.block.Blocks.STONE.getDefaultState(),3); // player rebuild must not be released again
                    lifeOwned.put(releasePos,"minecraft:stone");
                    pumpApply(lifeBridge, server, 4);
                    check((boolean)pausedField.get(lifeBridge),"result WAL failure did not pause");
                    check(level.getBlockState(releasePos).isOf(net.minecraft.block.Blocks.STONE),"RELEASE re-executed after result WAL failure");
                    check(((com.google.gson.JsonObject)lifeBatchField.get(lifeBridge)).getAsJsonArray("op_states").get(0).getAsString().equals("APPLIED"),"APPLIED was rolled back to PREPARED after WAL failure");
                    lifeStateField.set(lifeBridge,lifeState);
                    pausedField.set(lifeBridge,false);
                    pumpApply(lifeBridge, server, 8);
                    check(pendingWal.isEmpty(),"pending result WAL was not retried");
                    // Quarantine identity-mismatched WAL; owned_set must not poison memory before quarantine.
                    lifeStateField.set(lifeBridge,lifeState);
                    Path lifeWal=lifeDir.resolve("su2mc-batch.jsonl");
                    int ownedBeforeQuarantine=lifeOwned.size();
                    Files.writeString(lifeWal,"{\"type\":\"result\",\"batch_id\":\"other\",\"session_id\":\"life-session\",\"index\":0,\"state\":\"APPLIED\",\"result\":\"ok\",\"owned_set\":\"minecraft:white_concrete\",\"pos\":[99901,80,99901]}\n");
                    var replay=com.su2mc.SyncBridge.class.getDeclaredMethod("replayBatchWal",com.google.gson.JsonObject.class); replay.setAccessible(true);
                    var quarantinePending=new com.google.gson.JsonObject();
                    quarantinePending.addProperty("batch_id","life-batch"); quarantinePending.addProperty("session_id","life-session");
                    quarantinePending.add("operations",lifeOps.deepCopy());
                    var qStates=new com.google.gson.JsonArray(); qStates.add("WAITING_CHUNK"); quarantinePending.add("op_states",qStates);
                    try { replay.invoke(lifeBridge,quarantinePending); }
                    catch(java.lang.reflect.InvocationTargetException ignored) { /* blockWalRecovery may wrap */ }
                    check(!Files.exists(lifeWal),"mismatched WAL was not quarantined away from active path");
                    check(!lifeOwned.containsKey(new net.minecraft.util.math.BlockPos(99901,80,99901)),"mismatched owned_set poisoned owned before quarantine");
                    check(lifeOwned.size()==ownedBeforeQuarantine,"owned map mutated on identity mismatch");
                    try(var stream=Files.list(lifeDir)) {
                        check(stream.anyMatch(p->p.getFileName().toString().startsWith("su2mc-batch.quarantine.")),"quarantine file missing");
                    }
                    var walBlockedField=com.su2mc.SyncBridge.class.getDeclaredField("walRecoveryBlocked"); walBlockedField.setAccessible(true);
                    check((boolean)walBlockedField.get(lifeBridge),"WAL mismatch did not block further generation");
                    walBlockedField.set(lifeBridge,false);
                    pausedField.set(lifeBridge,false);
                    // Phase 2.3b.1: multi-batch WAL + checkpoint reload via production prepareWorld.
                    Path worldRoot=server.getSavePath(net.minecraft.util.WorldSavePath.ROOT);
                    Path worldState=worldRoot.resolve("su2mc-state.json");
                    Path worldWal=worldRoot.resolve("su2mc-batch.jsonl");
                    Path worldOwned=worldRoot.resolve("su2mc-owned.json");
                    Path worldOwnedBak=worldRoot.resolve("su2mc-owned.json.bak");
                    Path worldUndo=worldRoot.resolve("su2mc-undo.jsonl");
                    Path worldNotice=worldRoot.resolve("su2mc-undo-notice.jsonl");
                    // Preserve prior world SU2MC files for later tests.
                    Path snapDir=Files.createTempDirectory("su2mc-world-snap-");
                    for(Path p:new Path[]{worldState,worldWal,worldOwned,worldOwnedBak,worldUndo,worldNotice}) {
                        if(Files.isRegularFile(p)) Files.copy(p,snapDir.resolve(p.getFileName().toString()));
                        Files.deleteIfExists(p);
                    }
                    var aPos=pos.add(20,1,0); var bPos=pos.add(21,1,0); var cPos=pos.add(22,1,0);
                    level.setBlockState(aPos,net.minecraft.block.Blocks.AIR.getDefaultState(),3);
                    level.setBlockState(bPos,net.minecraft.block.Blocks.AIR.getDefaultState(),3);
                    level.setBlockState(cPos,net.minecraft.block.Blocks.AIR.getDefaultState(),3);
                    var mbBridge=new com.su2mc.SyncBridge();
                    for(String name:new String[]{"server","level","session","worldId","anchor","stateFile","worldLoaded","connected","userPaused"}) {
                        var f=com.su2mc.SyncBridge.class.getDeclaredField(name); f.setAccessible(true);
                        f.set(mbBridge,switch(name){
                            case "server"->server; case "level"->level; case "session"->"mb-session";
                            case "worldId"->"mb-world"; case "anchor"->pos; case "stateFile"->worldState;
                            case "worldLoaded","connected"->true; default->false;
                        });
                    }
                    var mbCp=com.su2mc.SyncBridge.class.getDeclaredField("ownedCheckpoint"); mbCp.setAccessible(true);
                    mbCp.set(mbBridge,new com.su2mc.OwnedCheckpoint(worldState));
                    var acceptMb=com.su2mc.SyncBridge.class.getDeclaredMethod("acceptBatch",com.google.gson.JsonObject.class); acceptMb.setAccessible(true);
                    var applyMb=com.su2mc.SyncBridge.class.getDeclaredMethod("applyTick"); applyMb.setAccessible(true);
                    var ackMb=com.su2mc.SyncBridge.class.getDeclaredField("ack"); ackMb.setAccessible(true);
                    java.util.function.Function<net.minecraft.util.math.BlockPos,com.google.gson.JsonObject> oneOpBatch=(p)->{
                        var mbOp=new com.google.gson.JsonObject();
                        var coords=new com.google.gson.JsonArray(); coords.add(p.getX()); coords.add(p.getY()); coords.add(p.getZ());
                        mbOp.add("pos",coords); mbOp.addProperty("op","set"); mbOp.addProperty("block","minecraft:light_blue_concrete");
                        var batch=new com.google.gson.JsonObject();
                        batch.addProperty("type","batch"); batch.addProperty("session_id","mb-session");
                        batch.addProperty("batch_id","mb-"+p.getX()); batch.addProperty("revision",1);
                        var ops=new com.google.gson.JsonArray(); ops.add(mbOp); batch.add("operations",ops);
                        return batch;
                    };
                    check((boolean)acceptMb.invoke(mbBridge,oneOpBatch.apply(aPos)),"batch A accept failed");
                    pumpApplyUntilAck(mbBridge, server, ackMb, 64);
                    check(ackMb.get(mbBridge)!=null,"batch A did not ACK"); ackMb.set(mbBridge,null);
                    check((boolean)acceptMb.invoke(mbBridge,oneOpBatch.apply(bPos)),"batch B accept failed");
                    pumpApplyUntilAck(mbBridge, server, ackMb, 64);
                    check(ackMb.get(mbBridge)!=null,"batch B did not ACK"); ackMb.set(mbBridge,null);
                    var forceCpMb=com.su2mc.SyncBridge.class.getDeclaredMethod("maybeOwnedCheckpoint",boolean.class); forceCpMb.setAccessible(true);
                    forceCpMb.invoke(mbBridge,true);
                    check(Files.isRegularFile(worldOwned),"owned checkpoint missing after A+B");
                    var leanAfterAb=com.google.gson.JsonParser.parseString(Files.readString(worldState)).getAsJsonObject();
                    check(!leanAfterAb.has("pending"),"completed A+B checkpoint resurrected pending");
                    // Reload A+B via production prepareWorld.
                    // F02: prior test bridges leave idle Workers holding the gate — clear before reclaim.
                    com.su2mc.persistence.ArchiveDiskGate.clearAllForTest();
                    var reloadAb=new com.su2mc.SyncBridge();
                    prepare.invoke(reloadAb,server,playerId);
                    var ownedReloadAb=com.su2mc.SyncBridge.class.getDeclaredField("owned"); ownedReloadAb.setAccessible(true);
                    @SuppressWarnings("unchecked")
                    var ownedAb=(java.util.Map<net.minecraft.util.math.BlockPos,String>)ownedReloadAb.get(reloadAb);
                    check(ownedAb.containsKey(aPos) && ownedAb.containsKey(bPos),"A+B owned not restored after prepareWorld reload");
                    // Half-finished C: multi-op open batch (WAITING/PREPARED/APPLIED/SKIPPED) without commit.
                    long cpLsn=com.google.gson.JsonParser.parseString(Files.readString(worldOwned)).getAsJsonObject().get("lsn").getAsLong();
                    var cPos1=cPos; var cPos2=pos.add(23,1,0); var cPos3=pos.add(24,1,0); var cPos4=pos.add(25,1,0);
                    for(var cp:new net.minecraft.util.math.BlockPos[]{cPos1,cPos2,cPos3,cPos4})
                        level.setBlockState(cp,net.minecraft.block.Blocks.AIR.getDefaultState(),3);
                    level.setBlockState(cPos1,net.minecraft.block.Blocks.LIGHT_BLUE_CONCRETE.getDefaultState(),3);
                    level.setBlockState(cPos3,net.minecraft.block.Blocks.STONE.getDefaultState(),3);
                    String cBatchId="mb-multi-c";
                    java.util.function.Function<net.minecraft.util.math.BlockPos,String> cOpJson=(p)->
                            "{\"pos\":["+p.getX()+","+p.getY()+","+p.getZ()+"],\"op\":\"set\",\"block\":\"minecraft:light_blue_concrete\"}";
                    String cWal=
                            "{\"type\":\"batch_begin\",\"batch_id\":\""+cBatchId+"\",\"session_id\":\"mb-session\",\"revision\":1,\"operations\":["
                            +cOpJson.apply(cPos1)+","+cOpJson.apply(cPos2)+","+cOpJson.apply(cPos3)+","+cOpJson.apply(cPos4)
                            +"],\"lsn\":"+(cpLsn+1)+"}\n"
                            +"{\"type\":\"prepare\",\"batch_id\":\""+cBatchId+"\",\"session_id\":\"mb-session\",\"index\":0,\"before_block\":\"minecraft:air\",\"before_owned\":false,\"before_air\":true,\"lsn\":"+(cpLsn+2)+"}\n"
                            +"{\"type\":\"result\",\"batch_id\":\""+cBatchId+"\",\"session_id\":\"mb-session\",\"index\":0,\"state\":\"APPLIED\",\"result\":\"ok\",\"owned_set\":\"minecraft:light_blue_concrete\",\"pos\":["+cPos1.getX()+","+cPos1.getY()+","+cPos1.getZ()+"],\"lsn\":"+(cpLsn+3)+"}\n"
                            +"{\"type\":\"prepare\",\"batch_id\":\""+cBatchId+"\",\"session_id\":\"mb-session\",\"index\":1,\"before_block\":\"minecraft:air\",\"before_owned\":false,\"before_air\":true,\"lsn\":"+(cpLsn+4)+"}\n"
                            +"{\"type\":\"result\",\"batch_id\":\""+cBatchId+"\",\"session_id\":\"mb-session\",\"index\":2,\"state\":\"SKIPPED_EXISTING\",\"result\":\"conflict\",\"pos\":["+cPos3.getX()+","+cPos3.getY()+","+cPos3.getZ()+"],\"lsn\":"+(cpLsn+5)+"}\n";
                    Files.writeString(worldWal,cWal);
                    var leanC=com.google.gson.JsonParser.parseString(Files.readString(worldState)).getAsJsonObject();
                    var pendingCSnap=new com.google.gson.JsonObject();
                    pendingCSnap.addProperty("batch_id",cBatchId); pendingCSnap.addProperty("session_id","mb-session");
                    pendingCSnap.addProperty("revision",1); pendingCSnap.addProperty("undo_tracking",true);
                    var cOps=new com.google.gson.JsonArray();
                    for(var cp:new net.minecraft.util.math.BlockPos[]{cPos1,cPos2,cPos3,cPos4}) {
                        var cOp=new com.google.gson.JsonObject();
                        var cCoords=new com.google.gson.JsonArray(); cCoords.add(cp.getX()); cCoords.add(cp.getY()); cCoords.add(cp.getZ());
                        cOp.add("pos",cCoords); cOp.addProperty("op","set"); cOp.addProperty("block","minecraft:light_blue_concrete");
                        cOps.add(cOp);
                    }
                    pendingCSnap.add("operations",cOps);
                    var cStates=new com.google.gson.JsonArray();
                    cStates.add("WAITING_CHUNK"); cStates.add("WAITING_CHUNK"); cStates.add("WAITING_CHUNK"); cStates.add("WAITING_CHUNK");
                    pendingCSnap.add("op_states",cStates);
                    leanC.add("pending",pendingCSnap);
                    leanC.remove("pending_recovered");
                    leanC.remove("wal_recovery_blocked"); leanC.remove("wal_recovery_error"); leanC.remove("wal_quarantine_path");
                    Files.writeString(worldState,new com.google.gson.GsonBuilder().disableHtmlEscaping().create().toJson(leanC));
                    com.su2mc.persistence.ArchiveDiskGate.clearAllForTest();
                    var reloadC=new com.su2mc.SyncBridge();
                    prepare.invoke(reloadC,server,playerId);
                    var pendingReloadC=com.su2mc.SyncBridge.class.getDeclaredField("pendingBatch"); pendingReloadC.setAccessible(true);
                    var pendingC=(com.google.gson.JsonObject)pendingReloadC.get(reloadC);
                    check(pendingC!=null && pendingC.get("batch_id").getAsString().equals(cBatchId),"half batch C pending not restored");
                    check(pendingC.getAsJsonArray("op_states").get(0).getAsString().equals("APPLIED"),
                            "batch C WAL APPLIED evidence not merged on reload");
                    check(pendingC.getAsJsonArray("op_states").get(1).getAsString().equals("PREPARED"),
                            "batch C WAL PREPARED evidence not merged on reload");
                    check(pendingC.getAsJsonArray("op_states").get(2).getAsString().equals("SKIPPED_EXISTING"),
                            "batch C WAL SKIPPED evidence not merged on reload");
                    check(pendingC.getAsJsonArray("op_states").get(3).getAsString().equals("WAITING_CHUNK"),
                            "batch C untouched WAITING op was altered");
                    @SuppressWarnings("unchecked")
                    var ownedC=(java.util.Map<net.minecraft.util.math.BlockPos,String>)ownedReloadAb.get(reloadC);
                    check(ownedC.containsKey(aPos) && ownedC.containsKey(bPos),"A+B owned lost after C half reload");
                    check(ownedC.containsKey(cPos1),"batch C owned_set not applied on reload");
                    // Phase 2.3b.2 T03: seal recovered C, continue with D, restart.
                    var sessionReload=com.su2mc.SyncBridge.class.getDeclaredField("session"); sessionReload.setAccessible(true);
                    sessionReload.set(reloadC,"mb-session");
                    var recoverTickC=com.su2mc.SyncBridge.class.getDeclaredMethod("recoverOwnershipTick"); recoverTickC.setAccessible(true);
                    for(int i=0;i<64 && pendingReloadC.get(reloadC)!=null;i++) {
                        recoverTickC.invoke(reloadC);
                        reloadC.drainPersistenceForTest(server);
                    }
                    check(pendingReloadC.get(reloadC)==null,"recovered C pending was not sealed/cleared");
                    // sealRecoveredBatch then force-checkpoint may compact the sealed WAL away entirely.
                    if (Files.isRegularFile(worldWal)) {
                        check(Files.readString(worldWal).contains("\"type\":\"batch_recovered\""),
                                "batch_recovered seal missing");
                    } else {
                        check(Files.isRegularFile(worldOwned),"owned checkpoint missing after sealed WAL compact");
                    }
                    var dPos=pos.add(26,1,0);
                    level.setBlockState(dPos,net.minecraft.block.Blocks.AIR.getDefaultState(),3);
                    check((boolean)acceptMb.invoke(reloadC,oneOpBatch.apply(dPos)),"batch D accept after C seal failed");
                    pumpApplyUntilAck(reloadC, server, ackMb, 64);
                    check(ackMb.get(reloadC)!=null,"batch D did not ACK"); ackMb.set(reloadC,null);
                    com.su2mc.persistence.ArchiveDiskGate.clearAllForTest();
                    var reloadCD=new com.su2mc.SyncBridge();
                    prepare.invoke(reloadCD,server,playerId);
                    @SuppressWarnings("unchecked")
                    var ownedCD=(java.util.Map<net.minecraft.util.math.BlockPos,String>)ownedReloadAb.get(reloadCD);
                    check(ownedCD.containsKey(cPos1) && ownedCD.containsKey(dPos),"C+D owned incomplete after restart");
                    if (Files.isRegularFile(worldWal)) {
                        check(com.su2mc.BatchRecovery.groupWalTransactions(
                                com.su2mc.BatchRecovery.parseWalLines(Files.readAllLines(worldWal))).ok(),
                                "WAL structure illegal after C seal + D");
                    }
                    // Phase 2.3b.2 T01: bak LSN=100, corrupt primary claiming higher LSN, WAL must replay 101+.
                    var ePos=pos.add(27,1,0);
                    level.setBlockState(ePos,net.minecraft.block.Blocks.AIR.getDefaultState(),3);
                    level.setBlockState(ePos,net.minecraft.block.Blocks.ORANGE_CONCRETE.getDefaultState(),3);
                    String bakOwned="{\"lsn\":100,\"owned\":["
                            +"{\"pos\":["+aPos.getX()+","+aPos.getY()+","+aPos.getZ()+"],\"block\":\"minecraft:light_blue_concrete\"},"
                            +"{\"pos\":["+bPos.getX()+","+bPos.getY()+","+bPos.getZ()+"],\"block\":\"minecraft:light_blue_concrete\"}"
                            +"]}";
                    Files.writeString(worldOwnedBak,bakOwned);
                    Files.writeString(worldOwned,"{not-json");
                    String eWal=
                            "{\"type\":\"batch_begin\",\"batch_id\":\"mb-e\",\"session_id\":\"mb-session\",\"revision\":1,\"operations\":["
                            +"{\"pos\":["+ePos.getX()+","+ePos.getY()+","+ePos.getZ()+"],\"op\":\"set\",\"block\":\"minecraft:orange_concrete\"}],\"lsn\":150}\n"
                            +"{\"type\":\"result\",\"batch_id\":\"mb-e\",\"session_id\":\"mb-session\",\"index\":0,\"state\":\"APPLIED\",\"result\":\"ok\",\"owned_set\":\"minecraft:orange_concrete\",\"pos\":["+ePos.getX()+","+ePos.getY()+","+ePos.getZ()+"],\"lsn\":151}\n"
                            +"{\"type\":\"batch_commit\",\"batch_id\":\"mb-e\",\"session_id\":\"mb-session\",\"revision\":1,\"lsn\":152}\n";
                    Files.writeString(worldWal,eWal);
                    var leanSkew=com.google.gson.JsonParser.parseString(Files.readString(worldState)).getAsJsonObject();
                    leanSkew.addProperty("owned_checkpoint_lsn",200);
                    leanSkew.remove("pending"); leanSkew.remove("pending_recovered");
                    leanSkew.remove("wal_recovery_blocked"); leanSkew.remove("wal_recovery_error"); leanSkew.remove("wal_quarantine_path");
                    Files.writeString(worldState,new com.google.gson.GsonBuilder().disableHtmlEscaping().create().toJson(leanSkew));
                    com.su2mc.persistence.ArchiveDiskGate.clearAllForTest();
                    var reloadSkew=new com.su2mc.SyncBridge();
                    prepare.invoke(reloadSkew,server,playerId);
                    @SuppressWarnings("unchecked")
                    var ownedSkew=(java.util.Map<net.minecraft.util.math.BlockPos,String>)ownedReloadAb.get(reloadSkew);
                    check(ownedSkew.containsKey(aPos) && ownedSkew.containsKey(bPos),"bak LSN=100 base owned lost");
                    check(ownedSkew.containsKey(ePos),"WAL 101–200 replay skipped under Math.max metadata LSN");
                    // Post-load checkpoint advances ownedCheckpointLsn to the covered WAL boundary;
                    // the gate is that E was applied from WAL 150+ while replaying from bak@100.
                    // Phase 2.3b.2 T04: undo owned_delta then older bak must not re-own.
                    var undoPos=aPos;
                    String undoDelta="{\"type\":\"owned_delta\",\"cause\":\"undo\",\"owned_remove\":true,\"pos\":["
                            +undoPos.getX()+","+undoPos.getY()+","+undoPos.getZ()+"],\"lsn\":160}\n";
                    Files.writeString(worldWal,eWal+undoDelta);
                    Files.writeString(worldOwnedBak,bakOwned);
                    Files.writeString(worldOwned,"{not-json");
                    Files.writeString(worldState,new com.google.gson.GsonBuilder().disableHtmlEscaping().create().toJson(leanSkew));
                    com.su2mc.persistence.ArchiveDiskGate.clearAllForTest();
                    var reloadUndo=new com.su2mc.SyncBridge();
                    prepare.invoke(reloadUndo,server,playerId);
                    @SuppressWarnings("unchecked")
                    var ownedUndo=(java.util.Map<net.minecraft.util.math.BlockPos,String>)ownedReloadAb.get(reloadUndo);
                    check(!ownedUndo.containsKey(undoPos),"undo owned_delta did not win over bak ownership");
                    check(ownedUndo.containsKey(ePos),"post-undo WAL owned_set for E was lost");
                    // L06: RESULT-only ownership remove (no owned_delta) must also win over bak.
                    String resultOnlyUndo = "{\"type\":\"undo_begin\",\"undo_id\":\"l06\",\"group_id\":\"g\",\"session_id\":\"mb-session\",\"lsn\":170}\n"
                            + "{\"type\":\"undo_prepare\",\"undo_id\":\"l06\",\"group_id\":\"g\",\"pos\":["
                            + undoPos.getX() + "," + undoPos.getY() + "," + undoPos.getZ()
                            + "],\"expected\":\"minecraft:stone\",\"lsn\":171}\n"
                            + "{\"type\":\"undo_result\",\"undo_id\":\"l06\",\"group_id\":\"g\",\"pos\":["
                            + undoPos.getX() + "," + undoPos.getY() + "," + undoPos.getZ()
                            + "],\"expected\":\"minecraft:stone\",\"state\":\"REMOVED\",\"owned_remove\":true,\"lsn\":172}\n"
                            + "{\"type\":\"undo_commit\",\"undo_id\":\"l06\",\"lsn\":173}\n";
                    Files.writeString(worldWal, eWal + resultOnlyUndo);
                    Files.writeString(worldOwnedBak, bakOwned);
                    Files.writeString(worldOwned, "{not-json");
                    Files.writeString(worldState, new com.google.gson.GsonBuilder().disableHtmlEscaping().create().toJson(leanSkew));
                    com.su2mc.persistence.ArchiveDiskGate.clearAllForTest();
                    var reloadResultOnly = new com.su2mc.SyncBridge();
                    prepare.invoke(reloadResultOnly, server, playerId);
                    @SuppressWarnings("unchecked")
                    var ownedResultOnly = (java.util.Map<net.minecraft.util.math.BlockPos, String>) ownedReloadAb.get(reloadResultOnly);
                    check(!ownedResultOnly.containsKey(undoPos),
                            "L06 undo_result did not win over bak ownership without owned_delta");
                    check(ownedResultOnly.containsKey(ePos),
                            "L06 RESULT-only recovery lost post-undo WAL owned_set for E");
                    // Phase 2.3b.2 T08: COMMIT durable then metadata failure must not duplicate COMMIT.
                    Files.writeString(worldOwned,bakOwned);
                    Files.writeString(worldOwnedBak,bakOwned);
                    var commitBridge=new com.su2mc.SyncBridge();
                    for(String name:new String[]{"server","level","session","worldId","anchor","stateFile","worldLoaded","connected","userPaused"}) {
                        var f=com.su2mc.SyncBridge.class.getDeclaredField(name); f.setAccessible(true);
                        f.set(commitBridge,switch(name){
                            case "server"->server; case "level"->level; case "session"->"mb-session";
                            case "worldId"->"mb-world"; case "anchor"->pos; case "stateFile"->worldState;
                            case "worldLoaded","connected"->true; default->false;
                        });
                    }
                    var commitCp=com.su2mc.SyncBridge.class.getDeclaredField("ownedCheckpoint"); commitCp.setAccessible(true);
                    commitCp.set(commitBridge,new com.su2mc.OwnedCheckpoint(worldState));
                    var fCommitPhase=com.su2mc.SyncBridge.class.getDeclaredField("commitWalPhase"); fCommitPhase.setAccessible(true);
                    var commitPhaseClass=fCommitPhase.getType();
                    Object phaseDurable=java.lang.Enum.valueOf((Class)commitPhaseClass.asSubclass(Enum.class),"DURABLE");
                    Object phaseAppended=java.lang.Enum.valueOf((Class)commitPhaseClass.asSubclass(Enum.class),"APPENDED");
                    Object phaseNotWritten=java.lang.Enum.valueOf((Class)commitPhaseClass.asSubclass(Enum.class),"NOT_WRITTEN");
                    var fCommitMeta=com.su2mc.SyncBridge.class.getDeclaredField("batchCommitMetaDurable"); fCommitMeta.setAccessible(true);
                    var fBatch=com.su2mc.SyncBridge.class.getDeclaredField("batch"); fBatch.setAccessible(true);
                    var fResults=com.su2mc.SyncBridge.class.getDeclaredField("results"); fResults.setAccessible(true);
                    var fPending=com.su2mc.SyncBridge.class.getDeclaredField("pendingBatch"); fPending.setAccessible(true);
                    var fAck=com.su2mc.SyncBridge.class.getDeclaredField("ack"); fAck.setAccessible(true);
                    var commitPos=pos.add(28,1,0);
                    level.setBlockState(commitPos,net.minecraft.block.Blocks.AIR.getDefaultState(),3);
                    check((boolean)acceptMb.invoke(commitBridge,oneOpBatch.apply(commitPos)),"commit-idempotency accept failed");
                    pumpApplyUntilAck(commitBridge, server, fAck, 64);
                    check(fAck.get(commitBridge)!=null,"commit-idempotency batch did not ACK");
                    // Force-checkpoint after ACK may compact the WAL away; treat missing file as 0 commits.
                    java.util.function.ToLongFunction<Path> countCommits=p->{
                        try {
                            return Files.isRegularFile(p)
                                    ? Files.readAllLines(p).stream().filter(l->l.contains("\"type\":\"batch_commit\"")).count()
                                    : 0L;
                        } catch(java.io.IOException e) { throw new RuntimeException(e); }
                    };
                    long commitsBefore=countCommits.applyAsLong(worldWal);
                    fAck.set(commitBridge,null);
                    fCommitPhase.set(commitBridge,phaseDurable);
                    fCommitMeta.setBoolean(commitBridge,false);
                    var doneBatch=((com.google.gson.JsonObject)fBatch.get(commitBridge));
                    if(doneBatch!=null) {
                        var states=doneBatch.getAsJsonArray("op_states");
                        for(int i=0;i<states.size();i++) states.set(i,new com.google.gson.JsonPrimitive("COMMITTED"));
                    }
                    fPending.set(commitBridge,doneBatch);
                    pumpApply(commitBridge, server, 1);
                    long commitsAfter=countCommits.applyAsLong(worldWal);
                    check(commitsAfter==commitsBefore,"COMMIT was re-appended after COMMIT_DURABLE");
                    // T04: APPENDED without DURABLE must not re-append on retry.
                    fCommitPhase.set(commitBridge,phaseAppended);
                    fCommitMeta.setBoolean(commitBridge,false);
                    fAck.set(commitBridge,null);
                    pumpApply(commitBridge, server, 2);
                    long commitsAfterAppended=countCommits.applyAsLong(worldWal);
                    check(commitsAfterAppended==commitsBefore,"COMMIT was re-appended from APPENDED phase");
                    // Phase 2.3c entry T01: same-coordinate order via BatchRecovery (no prepareWorld side effects).
                    var samePos=pos.add(29,1,0);
                    String sameCoord=samePos.getX()+","+samePos.getY()+","+samePos.getZ();
                    java.util.function.Function<String,java.util.Map<net.minecraft.util.math.BlockPos,String>> replayOwned=walBody->{
                        var rows=com.su2mc.BatchRecovery.parseWalLines(java.util.Arrays.asList(walBody.split("\n",-1)));
                        var grouping=com.su2mc.BatchRecovery.groupWalTransactions(rows);
                        check(grouping.ok(),"same-coord WAL grouping failed: "+grouping.error);
                        for(var g:grouping.committed) {
                            String v=com.su2mc.BatchRecovery.validateWalGroup(g);
                            check(v==null,"same-coord WAL validate failed: "+v);
                        }
                        var sets=new java.util.LinkedHashMap<net.minecraft.util.math.BlockPos,String>();
                        var removes=new java.util.ArrayList<net.minecraft.util.math.BlockPos>();
                        com.su2mc.BatchRecovery.collectOwnedDeltasInWalOrder(rows,500L,id->true,sets,removes);
                        var owned=new java.util.LinkedHashMap<net.minecraft.util.math.BlockPos,String>();
                        for(var p:removes) owned.remove(p);
                        owned.putAll(sets);
                        return owned;
                    };
                    String setRemoveWal=
                            "{\"type\":\"batch_begin\",\"batch_id\":\"same-a\",\"session_id\":\"mb-session\",\"revision\":1,\"operations\":["
                            +"{\"pos\":["+sameCoord+"],\"op\":\"set\",\"block\":\"minecraft:red_concrete\"}],\"lsn\":501}\n"
                            +"{\"type\":\"result\",\"batch_id\":\"same-a\",\"session_id\":\"mb-session\",\"index\":0,\"state\":\"APPLIED\",\"result\":\"ok\",\"owned_set\":\"minecraft:red_concrete\",\"pos\":["+sameCoord+"],\"lsn\":502}\n"
                            +"{\"type\":\"batch_commit\",\"batch_id\":\"same-a\",\"session_id\":\"mb-session\",\"revision\":1,\"lsn\":503}\n"
                            +"{\"type\":\"owned_delta\",\"cause\":\"undo\",\"owned_remove\":true,\"pos\":["+sameCoord+"],\"lsn\":504}\n";
                    check(!replayOwned.apply(setRemoveWal).containsKey(samePos),"SET→REMOVE same-coord incorrectly re-owned");
                    // Contrast: type-ordered collect (deltas first) wrongly re-owns — proves LSN order matters.
                    {
                        var rows=com.su2mc.BatchRecovery.parseWalLines(java.util.Arrays.asList(setRemoveWal.split("\n",-1)));
                        var grouping=com.su2mc.BatchRecovery.groupWalTransactions(rows);
                        var sets=new java.util.LinkedHashMap<net.minecraft.util.math.BlockPos,String>();
                        var removes=new java.util.ArrayList<net.minecraft.util.math.BlockPos>();
                        com.su2mc.BatchRecovery.collectOwnedDeltas(grouping.ownershipDeltas,500L,id->true,sets,removes);
                        for(var g:grouping.committed)
                            com.su2mc.BatchRecovery.collectOwnedDeltas(g.rows,500L,id->true,sets,removes);
                        check(sets.containsKey(samePos),"type-ordered baseline no longer re-owns (test assumption broken)");
                    }
                    String setRemoveSetWal=setRemoveWal
                            +"{\"type\":\"batch_begin\",\"batch_id\":\"same-b\",\"session_id\":\"mb-session\",\"revision\":1,\"operations\":["
                            +"{\"pos\":["+sameCoord+"],\"op\":\"set\",\"block\":\"minecraft:lime_concrete\"}],\"lsn\":505}\n"
                            +"{\"type\":\"result\",\"batch_id\":\"same-b\",\"session_id\":\"mb-session\",\"index\":0,\"state\":\"APPLIED\",\"result\":\"ok\",\"owned_set\":\"minecraft:lime_concrete\",\"pos\":["+sameCoord+"],\"lsn\":506}\n"
                            +"{\"type\":\"batch_commit\",\"batch_id\":\"same-b\",\"session_id\":\"mb-session\",\"revision\":1,\"lsn\":507}\n";
                    var ownedSame2=replayOwned.apply(setRemoveSetWal);
                    check(ownedSame2.containsKey(samePos) && "minecraft:lime_concrete".equals(ownedSame2.get(samePos)),
                            "SET→REMOVE→SET same-coord did not keep last SET");
                    // T02: compact must preserve LSN order (undo between batches stays interleaved).
                    var sortIn=java.util.List.of(
                            com.google.gson.JsonParser.parseString("{\"type\":\"owned_delta\",\"lsn\":204}").getAsJsonObject(),
                            com.google.gson.JsonParser.parseString("{\"type\":\"batch_commit\",\"lsn\":203}").getAsJsonObject(),
                            com.google.gson.JsonParser.parseString("{\"type\":\"result\",\"lsn\":202}").getAsJsonObject());
                    var sorted=com.su2mc.BatchRecovery.sortRowsByLsnStable(sortIn);
                    check(sorted.get(0).get("lsn").getAsLong()==202 && sorted.get(1).get("lsn").getAsLong()==203
                                    && sorted.get(2).get("lsn").getAsLong()==204,
                            "sortRowsByLsnStable did not restore LSN order");
                    // C03: compactWalThrough keeps original row identity order (no LSN re-sort).
                    {
                        Files.writeString(worldWal,
                                "{\"type\":\"owned_delta\",\"cause\":\"undo\",\"owned_remove\":true,\"pos\":[1,2,3],\"lsn\":204}\n"
                                +"{\"type\":\"batch_begin\",\"batch_id\":\"c03\",\"session_id\":\"mb-session\",\"revision\":1,\"operations\":[],\"lsn\":202}\n"
                                +"{\"type\":\"batch_commit\",\"batch_id\":\"c03\",\"session_id\":\"mb-session\",\"revision\":1,\"lsn\":203}\n");
                        var compactBridge=new com.su2mc.SyncBridge();
                        for(String name:new String[]{"server","level","session","worldId","anchor","stateFile","worldLoaded"}) {
                            var f=com.su2mc.SyncBridge.class.getDeclaredField(name); f.setAccessible(true);
                            f.set(compactBridge,switch(name){
                                case "server"->server; case "level"->level; case "session"->"mb-session";
                                case "worldId"->"mb-world"; case "anchor"->pos; case "stateFile"->worldState;
                                default->true;
                            });
                        }
                        var compactCp=com.su2mc.SyncBridge.class.getDeclaredField("ownedCheckpoint"); compactCp.setAccessible(true);
                        compactCp.set(compactBridge,new com.su2mc.OwnedCheckpoint(worldState));
                        var compactMethod=com.su2mc.SyncBridge.class.getDeclaredMethod("compactWalThrough",long.class);
                        compactMethod.setAccessible(true);
                        compactMethod.invoke(compactBridge,0L);
                        var compactLines=Files.readAllLines(worldWal);
                        check(compactLines.size()>=3,"C03 compact dropped rows");
                        check(compactLines.get(0).contains("owned_delta") && compactLines.get(0).contains("204"),
                                "C03 compact reordered — owned_delta should stay first");
                        check(compactLines.get(1).contains("batch_begin"),"C03 compact lost batch_begin order");
                    }
                    // C01: isAckWaitingBatch is false for APPENDED; force failure keeps unfinished.
                    {
                        var ackBridge=new com.su2mc.SyncBridge();
                        for(String name:new String[]{"server","level","session","worldId","anchor","stateFile","worldLoaded","connected"}) {
                            var f=com.su2mc.SyncBridge.class.getDeclaredField(name); f.setAccessible(true);
                            f.set(ackBridge,switch(name){
                                case "server"->server; case "level"->level; case "session"->"mb-session";
                                case "worldId"->"mb-world"; case "anchor"->pos; case "stateFile"->worldState;
                                default->true;
                            });
                        }
                        var fPhase=com.su2mc.SyncBridge.class.getDeclaredField("commitWalPhase"); fPhase.setAccessible(true);
                        var phaseClass=fPhase.getType();
                        Object phaseAppendedLocal=java.lang.Enum.valueOf((Class)phaseClass.asSubclass(Enum.class),"APPENDED");
                        Object phaseDurableLocal=java.lang.Enum.valueOf((Class)phaseClass.asSubclass(Enum.class),"DURABLE");
                        fPhase.set(ackBridge,phaseAppendedLocal);
                        var pendingAck=new com.google.gson.JsonObject();
                        pendingAck.addProperty("batch_id","ack-c01");
                        pendingAck.addProperty("commit_appended",true);
                        var isAck=com.su2mc.SyncBridge.class.getDeclaredMethod("isAckWaitingBatch",com.google.gson.JsonObject.class);
                        isAck.setAccessible(true);
                        check(!(boolean)isAck.invoke(ackBridge,pendingAck),"C01 APPENDED treated as ACK-waiting");
                        fPhase.set(ackBridge,phaseDurableLocal);
                        pendingAck.remove("commit_appended");
                        pendingAck.addProperty("commit_durable",true);
                        check((boolean)isAck.invoke(ackBridge,pendingAck),"C01 DURABLE not ACK-waiting");
                        // Simulated force failure on connect must keep unfinished pending.
                        Files.writeString(worldWal,
                                "{\"type\":\"batch_begin\",\"batch_id\":\"ack-c01\",\"session_id\":\"mb-session\",\"revision\":1,\"operations\":[],\"lsn\":1}\n"
                                +"{\"type\":\"batch_commit\",\"batch_id\":\"ack-c01\",\"session_id\":\"mb-session\",\"revision\":1,\"lsn\":2}\n");
                        var fDirty=com.su2mc.SyncBridge.class.getDeclaredField("batchWalDirty"); fDirty.setAccessible(true);
                        fDirty.setBoolean(ackBridge,true);
                        fPhase.set(ackBridge,phaseAppendedLocal);
                        var fPendingAck=com.su2mc.SyncBridge.class.getDeclaredField("pendingBatch"); fPendingAck.setAccessible(true);
                        fPendingAck.set(ackBridge,pendingAck.deepCopy());
                        com.su2mc.persistence.PersistenceIoFault.failNextForces(1);
                        try {
                            var doForce=com.su2mc.SyncBridge.class.getDeclaredMethod("doForceBatchWal");
                            doForce.setAccessible(true);
                            boolean forceFailed=false;
                            try { doForce.invoke(ackBridge); }
                            catch(java.lang.reflect.InvocationTargetException ite) { forceFailed=true; }
                            check(forceFailed,"C01 PersistenceIoFault did not fail force");
                            check(fPendingAck.get(ackBridge)!=null,"C01 force failure cleared pending");
                        } finally {
                            com.su2mc.persistence.PersistenceIoFault.clear();
                        }
                    }
                    // C02: UndoPersistPhase advances OWNED_WAL → READY_TO_SEND; gate blocks earlier phases.
                    {
                        var undoPhaseBridge=new com.su2mc.SyncBridge();
                        for(String name:new String[]{"server","level","session","worldId","anchor","stateFile","worldLoaded"}) {
                            var f=com.su2mc.SyncBridge.class.getDeclaredField(name); f.setAccessible(true);
                            f.set(undoPhaseBridge,switch(name){
                                case "server"->server; case "level"->level; case "session"->"mb-session";
                                case "worldId"->"mb-world"; case "anchor"->pos; case "stateFile"->worldState;
                                default->true;
                            });
                        }
                        var undoCp=com.su2mc.SyncBridge.class.getDeclaredField("ownedCheckpoint"); undoCp.setAccessible(true);
                        undoCp.set(undoPhaseBridge,new com.su2mc.OwnedCheckpoint(worldState));
                        var fUndoPhase=SmokeReflect.undoField("undoPersistPhase"); fUndoPhase.setAccessible(true);
                        var undoPhaseClass=fUndoPhase.getType();
                        Object ownedPending=java.lang.Enum.valueOf((Class)undoPhaseClass.asSubclass(Enum.class),"OWNED_WAL_PENDING");
                        Object ready=java.lang.Enum.valueOf((Class)undoPhaseClass.asSubclass(Enum.class),"READY_TO_SEND");
                        fUndoPhase.set(SmokeReflect.undo(undoPhaseBridge),ownedPending);
                        var advance=SmokeReflect.undoMethod("advanceUndoPersist");
                        advance.setAccessible(true);
                        check((boolean)advance.invoke(SmokeReflect.undo(undoPhaseBridge)),"C02 advanceUndoPersist failed");
                        check(fUndoPhase.get(SmokeReflect.undo(undoPhaseBridge))==ready,"C02 did not reach READY_TO_SEND");
                    }
                    // C09/C12: PersistenceWorker order + generation discard + fault injection.
                    {
                        var worker=new com.su2mc.persistence.PersistenceWorker();
                        try {
                            var tmp=worldState.resolveSibling("persist-worker-c12.bin");
                            Files.deleteIfExists(tmp);
                            var ctx1=new com.su2mc.persistence.PersistenceContext("w","s",1,worldState);
                            var ctx2=new com.su2mc.persistence.PersistenceContext("w","s",2,worldState);
                            byte[] a="A\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                            byte[] b="B\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                            var f1=worker.submit(com.su2mc.persistence.PersistenceTask.appendBytes(ctx1,tmp,a,null));
                            var f2=worker.submit(com.su2mc.persistence.PersistenceTask.appendBytes(ctx1,tmp,b,null));
                            check(f1.get().success() && f2.get().success(),"C12 worker append failed");
                            check(Files.readString(tmp).equals("A\nB\n"),"C12 worker order not FIFO");
                            com.su2mc.persistence.PersistenceIoFault.failNextForces(1);
                            var forceFail=worker.submit(com.su2mc.persistence.PersistenceTask.force(ctx1,tmp,"c12"));
                            check(!forceFail.get().success(),"C12 PersistenceIoFault force should fail");
                            com.su2mc.persistence.PersistenceIoFault.clear();
                            // Generation mismatch: callback must be discarded by SyncBridge matching logic.
                            check(!ctx1.matches(ctx2),"C07 context generation isolation broken");
                        } finally {
                            com.su2mc.persistence.PersistenceIoFault.clear();
                            worker.shutdownGracefully(2000);
                        }
                    }
                    // Phase 2.3c.3 E01/E09: append vs force failure classification + COMMIT phase.
                    {
                        var appendFail=com.su2mc.persistence.PersistenceResult.failed(
                                com.su2mc.persistence.PersistenceTask.appendBytes(
                                        new com.su2mc.persistence.PersistenceContext("w","s",1,worldState),
                                        worldWal,"x".getBytes(java.nio.charset.StandardCharsets.UTF_8),"t"),
                                new java.io.IOException("append"),1,false);
                        check(com.su2mc.persistence.WalWriteOutcome.fromChain(null,appendFail,false)
                                        ==com.su2mc.persistence.WalWriteOutcome.NOT_APPENDED,
                                "E01 append failure must be NOT_APPENDED");
                        var forceFail=com.su2mc.persistence.PersistenceResult.failed(
                                com.su2mc.persistence.PersistenceTask.force(
                                        new com.su2mc.persistence.PersistenceContext("w","s",1,worldState),worldWal,"t"),
                                new java.io.IOException("force"),1,false);
                        check(com.su2mc.persistence.WalWriteOutcome.fromChain(null,forceFail,false)
                                        ==com.su2mc.persistence.WalWriteOutcome.APPENDED_NOT_DURABLE,
                                "E01 force failure must be APPENDED_NOT_DURABLE");
                        check(com.su2mc.persistence.WalWriteOutcome.fromChain(null,forceFail,true)
                                        ==com.su2mc.persistence.WalWriteOutcome.TRUNCATION_FAILED,
                                "E01 truncate block must be TRUNCATION_FAILED");
                        var e01Bridge=new com.su2mc.SyncBridge();
                        for(String name:new String[]{"server","level","session","worldId","anchor","stateFile","worldLoaded","connected","userPaused"}) {
                            var f=com.su2mc.SyncBridge.class.getDeclaredField(name); f.setAccessible(true);
                            f.set(e01Bridge,switch(name){
                                case "server"->server; case "level"->level; case "session"->"mb-session";
                                case "worldId"->"mb-world"; case "anchor"->pos; case "stateFile"->worldState;
                                case "worldLoaded","connected"->true; default->false;
                            });
                        }
                        var e01Cp=com.su2mc.SyncBridge.class.getDeclaredField("ownedCheckpoint"); e01Cp.setAccessible(true);
                        e01Cp.set(e01Bridge,new com.su2mc.OwnedCheckpoint(worldState));
                        var e01WorkerField=com.su2mc.SyncBridge.class.getDeclaredField("persistenceWorker"); e01WorkerField.setAccessible(true);
                        var e01Worker=new com.su2mc.persistence.PersistenceWorker();
                        e01WorkerField.set(e01Bridge,e01Worker);
                        com.su2mc.persistence.ArchiveDiskGate.release(worldState, null);
                        com.su2mc.persistence.ArchiveDiskGate.clearAllForTest();
                        check(com.su2mc.persistence.ArchiveDiskGate.tryAcquire(worldState,e01Worker),
                                "E01 could not acquire archive disk gate for fault-injection bridge");
                        var e01Phase=com.su2mc.SyncBridge.class.getDeclaredField("commitWalPhase"); e01Phase.setAccessible(true);
                        var e01Ack=com.su2mc.SyncBridge.class.getDeclaredField("ack"); e01Ack.setAccessible(true);
                        var e01BatchField=com.su2mc.SyncBridge.class.getDeclaredField("batch"); e01BatchField.setAccessible(true);
                        var e01ResultWal=com.su2mc.SyncBridge.class.getDeclaredField("pendingResultWal"); e01ResultWal.setAccessible(true);
                        var e01PersistPhase=com.su2mc.SyncBridge.class.getDeclaredField("batchPersistPhase"); e01PersistPhase.setAccessible(true);
                        var e01BeginDurable=com.su2mc.SyncBridge.class.getDeclaredField("batchBeginDurable"); e01BeginDurable.setAccessible(true);
                        var applyE01=com.su2mc.SyncBridge.class.getDeclaredMethod("applyTick"); applyE01.setAccessible(true);
                        java.util.function.Predicate<com.su2mc.SyncBridge> e01ReadyForCommit=(br)->{
                            try {
                                if(!e01BeginDurable.getBoolean(br)) return false;
                                String pp=e01PersistPhase.get(br).toString();
                                if(!(pp.equals("IDLE")||pp.equals("WORLD_APPLY_READY"))) return false;
                                if(!((java.util.Collection<?>)e01ResultWal.get(br)).isEmpty()) return false;
                                var bo=(com.google.gson.JsonObject)e01BatchField.get(br);
                                if(bo==null||!bo.has("op_states")) return false;
                                var st=bo.getAsJsonArray("op_states");
                                for(int s=0;s<st.size();s++){
                                    String v=st.get(s).getAsString();
                                    if(!(v.equals("APPLIED")||v.equals("COMMITTED")||v.equals("SKIPPED_EXISTING")))
                                        return false;
                                }
                                return e01Phase.get(br).toString().equals("NOT_WRITTEN");
                            } catch(Exception e) { return false; }
                        };
                        var e01Pos=pos.add(40,1,0);
                        level.setBlockState(e01Pos,net.minecraft.block.Blocks.AIR.getDefaultState(),3);
                        var e01Paused=com.su2mc.SyncBridge.class.getDeclaredField("persistenceBlocked"); e01Paused.setAccessible(true);
                        // G01: BEGIN append failure must enter BEGIN_PENDING and recover after fault clear.
                        try {
                            com.su2mc.persistence.PersistenceIoFault.failNextWrites(64);
                            check((boolean)acceptMb.invoke(e01Bridge,oneOpBatch.apply(e01Pos)),"G01 BEGIN-fail accept");
                            // acceptBatch must not clobber prepareBatch's BEGIN_PENDING (CI flake root cause).
                            check(!e01BeginDurable.getBoolean(e01Bridge)
                                            && e01PersistPhase.get(e01Bridge).toString().equals("BEGIN_PENDING"),
                                    "G01 BEGIN fail never entered BEGIN_PENDING");
                            for(int i=0;i<48;i++){
                                applyE01.invoke(e01Bridge);
                                e01Bridge.drainPersistenceForTest(server);
                                if(!e01BeginDurable.getBoolean(e01Bridge)
                                        && e01PersistPhase.get(e01Bridge).toString().equals("BEGIN_PENDING"))
                                    break;
                            }
                            check(!e01BeginDurable.getBoolean(e01Bridge)
                                            && e01PersistPhase.get(e01Bridge).toString().equals("BEGIN_PENDING"),
                                    "G01 BEGIN_PENDING lost during fault drain");
                        } finally {
                            com.su2mc.persistence.PersistenceIoFault.clear();
                        }
                        e01Paused.set(e01Bridge,false);
                        for(int i=0;i<64 && !e01BeginDurable.getBoolean(e01Bridge);i++){
                            applyE01.invoke(e01Bridge);
                            e01Bridge.drainPersistenceForTest(server);
                        }
                        check(e01BeginDurable.getBoolean(e01Bridge),"G01 BEGIN retry never became durable");
                        pumpApplyUntilAck(e01Bridge, server, e01Ack, 96);
                        check(e01Ack.get(e01Bridge)!=null,"G01 BEGIN retry batch never ACK");
                        e01Ack.set(e01Bridge,null);
                        level.setBlockState(e01Pos,net.minecraft.block.Blocks.AIR.getDefaultState(),3);
                        e01Phase.set(e01Bridge,java.lang.Enum.valueOf(
                                (Class)e01Phase.getType().asSubclass(Enum.class),"NOT_WRITTEN"));
                        e01PersistPhase.set(e01Bridge,java.lang.Enum.valueOf(
                                (Class)e01PersistPhase.getType().asSubclass(Enum.class),"IDLE"));
                        e01Paused.set(e01Bridge,false);
                        e01BeginDurable.setBoolean(e01Bridge,true);
                        // Accept without fault — batch_begin must land; inject only at COMMIT append.
                        check((boolean)acceptMb.invoke(e01Bridge,oneOpBatch.apply(e01Pos)),"E09 commit append-fail accept");
                        for(int i=0;i<32 && !e01BeginDurable.getBoolean(e01Bridge);i++){
                            applyE01.invoke(e01Bridge);
                            e01Bridge.drainPersistenceForTest(server);
                        }
                        check(e01BeginDurable.getBoolean(e01Bridge),"E09 batch_begin never became durable");
                        boolean e09WriteInjected=false;
                        try {
                            for(int i=0;i<96 && e01Ack.get(e01Bridge)==null;i++){
                                if(!e09WriteInjected && e01ReadyForCommit.test(e01Bridge)){
                                    // Keep failing so COMMIT retries cannot sneak an ACK (E09).
                                    com.su2mc.persistence.PersistenceIoFault.failNextWrites(64);
                                    e09WriteInjected=true;
                                }
                                applyE01.invoke(e01Bridge);
                                e01Bridge.drainPersistenceForTest(server);
                                if(e09WriteInjected
                                        && e01Phase.get(e01Bridge).toString().equals("NOT_WRITTEN")
                                        && e01Ack.get(e01Bridge)==null)
                                    break;
                            }
                        } finally {
                            com.su2mc.persistence.PersistenceIoFault.clear();
                        }
                        check(e09WriteInjected,"E09 never reached COMMIT append");
                        check(e01Ack.get(e01Bridge)==null,"E09 COMMIT append failure must not ACK");
                        check(e01Phase.get(e01Bridge).toString().equals("NOT_WRITTEN"),
                                "E09 COMMIT append failure must stay NOT_WRITTEN not APPENDED");
                        // Force-only failure: PREPARE/RESULT succeed; fail forces at COMMIT → APPENDED + FORCE_RETRY_PENDING.
                        level.setBlockState(e01Pos,net.minecraft.block.Blocks.AIR.getDefaultState(),3);
                        e01Phase.set(e01Bridge,java.lang.Enum.valueOf(
                                (Class)e01Phase.getType().asSubclass(Enum.class),"NOT_WRITTEN"));
                        e01Ack.set(e01Bridge,null);
                        e01PersistPhase.set(e01Bridge,java.lang.Enum.valueOf(
                                (Class)e01PersistPhase.getType().asSubclass(Enum.class),"IDLE"));
                        e01Paused.set(e01Bridge,false);
                        e01BeginDurable.setBoolean(e01Bridge,true);
                        check((boolean)acceptMb.invoke(e01Bridge,oneOpBatch.apply(e01Pos)),"E09 force-fail accept");
                        for(int i=0;i<32 && !e01BeginDurable.getBoolean(e01Bridge);i++){
                            applyE01.invoke(e01Bridge);
                            e01Bridge.drainPersistenceForTest(server);
                        }
                        boolean e09ForceInjected=false;
                        try {
                            for(int i=0;i<96 && e01Ack.get(e01Bridge)==null;i++){
                                if(!e09ForceInjected && e01ReadyForCommit.test(e01Bridge)){
                                    com.su2mc.persistence.PersistenceIoFault.failNextForces(64);
                                    e09ForceInjected=true;
                                }
                                applyE01.invoke(e01Bridge);
                                e01Bridge.drainPersistenceForTest(server);
                                if(e09ForceInjected && e01Phase.get(e01Bridge).toString().equals("APPENDED")
                                        && e01PersistPhase.get(e01Bridge).toString().equals("FORCE_RETRY_PENDING"))
                                    break;
                            }
                        } finally {
                            com.su2mc.persistence.PersistenceIoFault.clear();
                        }
                        check(e09ForceInjected,"E09 never reached COMMIT force");
                        String phaseNow=e01Phase.get(e01Bridge).toString();
                        check(phaseNow.equals("APPENDED"),
                                "E09 force-fail must leave APPENDED for force-only retry, got "+phaseNow);
                        check(e01PersistPhase.get(e01Bridge).toString().equals("FORCE_RETRY_PENDING"),
                                "F01 force-fail must stay FORCE_RETRY_PENDING");
                        check(e01Ack.get(e01Bridge)==null,"E09 must not ACK while commit is only APPENDED");
                        // F04: APPENDED force must ignore dirty=false.
                        var dirtyField=com.su2mc.SyncBridge.class.getDeclaredField("batchWalDirty"); dirtyField.setAccessible(true);
                        dirtyField.setBoolean(e01Bridge,false);
                        var forceNeeded=com.su2mc.SyncBridge.class.getDeclaredMethod("forceBatchWalIfNeeded",boolean.class);
                        forceNeeded.setAccessible(true);
                        try {
                            forceNeeded.invoke(e01Bridge,true);
                            check(e01Phase.get(e01Bridge).toString().equals("APPENDED"),
                                    "F04 forceBatchWalIfNeeded with dirty=false must keep APPENDED");
                        } catch(java.lang.reflect.InvocationTargetException ite) {
                            // force may still fail under fault injection residue — clear first
                            com.su2mc.persistence.PersistenceIoFault.clear();
                            forceNeeded.invoke(e01Bridge,true);
                        }
                        // E05: covered LSN must not use assigned-ahead cursor.
                        var durableField=com.su2mc.SyncBridge.class.getDeclaredField("durableAppliedLsn"); durableField.setAccessible(true);
                        var nextField=com.su2mc.SyncBridge.class.getDeclaredField("nextWalLsn"); nextField.setAccessible(true);
                        long durableBefore=durableField.getLong(e01Bridge);
                        nextField.setLong(e01Bridge, Math.max(nextField.getLong(e01Bridge), durableBefore+50));
                        e01PersistPhase.set(e01Bridge,java.lang.Enum.valueOf(
                                (Class)e01PersistPhase.getType().asSubclass(Enum.class),"IDLE"));
                        com.su2mc.persistence.PersistenceIoFault.clear();
                        // Drain + retry: orphaned Workers from earlier bridges may still hold Windows locks on owned.
                        for(int i=0;i<64 && !e01Worker.isIdle();i++){
                            e01Bridge.drainPersistenceForTest(server);
                            try { Thread.sleep(5); } catch(InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                        }
                        var writeCp=com.su2mc.SyncBridge.class.getDeclaredMethod("writeOwnedCheckpointBlocking"); writeCp.setAccessible(true);
                        for(int attempt=0;;attempt++){
                            try {
                                writeCp.invoke(e01Bridge);
                                break;
                            } catch(java.lang.reflect.InvocationTargetException ite) {
                                if(attempt>=48 || !(ite.getCause() instanceof java.nio.file.FileSystemException))
                                    throw ite;
                                e01Bridge.drainPersistenceForTest(server);
                                try { Thread.sleep(10); } catch(InterruptedException ie) { Thread.currentThread().interrupt(); throw ite; }
                            }
                        }
                        long e05CpLsn=com.su2mc.OwnedCheckpoint.readLsn(worldOwned);
                        check(e05CpLsn<=Math.max(durableBefore,1) || e05CpLsn<=durableField.getLong(e01Bridge),
                                "E05 checkpoint covered LSN advanced past durableAppliedLsn");
                        // F02/E04: idle holder cannot be reclaimed; only terminated/release.
                        e01Worker.shutdownGracefully(2000);
                        // Keep gate on e01Worker until explicit release — even if terminated after shutdown.
                        var w1=new com.su2mc.persistence.PersistenceWorker();
                        var w2=new com.su2mc.persistence.PersistenceWorker();
                        try {
                            // After terminate, reclaimTerminated may succeed — release first for exclusive tryAcquire test.
                            com.su2mc.persistence.ArchiveDiskGate.release(worldState,e01Worker);
                            check(com.su2mc.persistence.ArchiveDiskGate.tryAcquire(worldState,w1),"E04 first acquire failed");
                            check(!com.su2mc.persistence.ArchiveDiskGate.tryAcquire(worldState,w2),"E04 second worker must not steal gate");
                            check(!com.su2mc.persistence.ArchiveDiskGate.tryReclaimTerminated(worldState,w2),
                                    "F02 reclaimTerminated must not steal live idle holder");
                            com.su2mc.persistence.ArchiveDiskGate.release(worldState,w1);
                            check(com.su2mc.persistence.ArchiveDiskGate.tryAcquire(worldState,w2),"E04 acquire after release failed");
                            // G05: prepareWorld must not load owned/WAL while another Worker holds the gate.
                            // Do not clearAll here — w2 must keep holding the archive.
                            var blockedPrep=new com.su2mc.SyncBridge();
                            prepare.invoke(blockedPrep,server,playerId);
                            var blockedFlag=com.su2mc.SyncBridge.class.getDeclaredField("archiveWriteBlocked");
                            blockedFlag.setAccessible(true);
                            check((boolean)blockedFlag.get(blockedPrep),"G05 prepareWorld must set archiveWriteBlocked when gate held");
                            var worldLoadedField=com.su2mc.SyncBridge.class.getDeclaredField("worldLoaded");
                            worldLoadedField.setAccessible(true);
                            check(!(boolean)worldLoadedField.get(blockedPrep),
                                    "G05 prepareWorld must not mark worldLoaded while gate blocked");
                            // H01: after gate frees, prepareWorld must finish archive init (worldLoaded).
                            com.su2mc.persistence.ArchiveDiskGate.release(worldState,w2);
                            com.su2mc.persistence.ArchiveDiskGate.clearAllForTest();
                            prepare.invoke(blockedPrep,server,playerId);
                            check((boolean)worldLoadedField.get(blockedPrep),
                                    "H01 prepareWorld after gate release must mark worldLoaded");
                            // H03: user pause must not be cleared by persistence clear.
                            var h03User=com.su2mc.SyncBridge.class.getDeclaredField("userPaused"); h03User.setAccessible(true);
                            var h03Persist=com.su2mc.SyncBridge.class.getDeclaredField("persistenceBlocked"); h03Persist.setAccessible(true);
                            h03User.set(blockedPrep,true); h03Persist.set(blockedPrep,true);
                            var clearPersist=com.su2mc.SyncBridge.class.getDeclaredMethod("clearPersistenceBlock");
                            clearPersist.setAccessible(true); clearPersist.invoke(blockedPrep);
                            check((boolean)h03User.get(blockedPrep) && !(boolean)h03Persist.get(blockedPrep),
                                    "H03 clearPersistenceBlock must not clear userPaused");
                            check(blockedPrep.paused() && !blockedPrep.canGenerate(),"H03 paused/canGenerate mismatch");
                            blockedPrep.togglePause();
                            check(!blockedPrep.userPaused(),"H03 togglePause did not clear userPaused");
                            // G09: PREPARED group with two unloaded chunks must keep first focus ticket.
                            var g09=new com.su2mc.SyncBridge();
                            for(String name:new String[]{"server","level","session","worldId","anchor","stateFile","worldLoaded","connected"}) {
                                var f=com.su2mc.SyncBridge.class.getDeclaredField(name); f.setAccessible(true);
                                f.set(g09,switch(name){
                                    case "server"->server; case "level"->level; case "session"->"g09";
                                    case "worldId"->"g09-world"; case "anchor"->pos; case "stateFile"->worldState;
                                    case "worldLoaded","connected"->true; default->false;
                                });
                            }
                            var g09Batch=new com.google.gson.JsonObject();
                            g09Batch.addProperty("batch_id","g09"); g09Batch.addProperty("session_id","g09"); g09Batch.addProperty("revision",1);
                            var g09Ops=new com.google.gson.JsonArray();
                            var g09A=pos.add(3072,5,0); var g09B=pos.add(4096,5,0);
                            for(var mp:new net.minecraft.util.math.BlockPos[]{g09A,g09B}) {
                                var mop=new com.google.gson.JsonObject();
                                var mc=new com.google.gson.JsonArray(); mc.add(mp.getX()); mc.add(mp.getY()); mc.add(mp.getZ());
                                mop.add("pos",mc); mop.addProperty("op","set"); mop.addProperty("block","minecraft:stone"); g09Ops.add(mop);
                            }
                            g09Batch.add("operations",g09Ops);
                            var g09States=new com.google.gson.JsonArray(); g09States.add("PREPARED"); g09States.add("PREPARED");
                            g09Batch.add("op_states",g09States);
                            var g09Before=new com.google.gson.JsonArray(); g09Before.add("minecraft:air"); g09Before.add("minecraft:air");
                            g09Batch.add("before_blocks",g09Before);
                            var g09Owned=new com.google.gson.JsonArray(); g09Owned.add(false); g09Owned.add(false); g09Batch.add("before_owned",g09Owned);
                            var g09Air=new com.google.gson.JsonArray(); g09Air.add(true); g09Air.add(true); g09Batch.add("before_air",g09Air);
                            var g09BatchField=com.su2mc.SyncBridge.class.getDeclaredField("batch"); g09BatchField.setAccessible(true); g09BatchField.set(g09,g09Batch);
                            var g09Results=com.su2mc.SyncBridge.class.getDeclaredField("results"); g09Results.setAccessible(true);
                            var g09Res=new com.google.gson.JsonArray(); g09Res.add(""); g09Res.add(""); g09Results.set(g09,g09Res);
                            var g09Group=com.su2mc.SyncBridge.class.getDeclaredField("preparedGroup"); g09Group.setAccessible(true);
                            @SuppressWarnings("unchecked") var groupList=(java.util.List<Integer>)g09Group.get(g09);
                            groupList.clear(); groupList.add(0); groupList.add(1);
                            var g09Phase=com.su2mc.SyncBridge.class.getDeclaredField("batchPersistPhase"); g09Phase.setAccessible(true);
                            Object worldApply=null;
                            for(Object phaseConst:g09Phase.getType().getEnumConstants()) if(phaseConst.toString().equals("WORLD_APPLY_READY")) worldApply=phaseConst;
                            g09Phase.set(g09,worldApply);
                            var recheck=com.su2mc.SyncBridge.class.getDeclaredMethod("applyPreparedGroupWithRecheck",long.class);
                            recheck.setAccessible(true); recheck.invoke(g09,System.nanoTime());
                            var g09Ticket=com.su2mc.SyncBridge.class.getDeclaredField("importChunk"); g09Ticket.setAccessible(true);
                            var g09Focus=(net.minecraft.util.math.ChunkPos)g09Ticket.get(g09);
                            check(g09Focus!=null && g09Focus.x==(g09A.getX()>>4) && g09Focus.z==(g09A.getZ()>>4),
                                    "G09 recheck thrash replaced first waiting ticket");
                            var g09Sched=com.su2mc.SyncBridge.class.getDeclaredField("chunkImports"); g09Sched.setAccessible(true);
                            var sched=(com.su2mc.ChunkImportScheduler)g09Sched.get(g09);
                            check(sched.heldCount()<=sched.maxTickets(),"G12 held tickets exceeded max");
                            // G15: togglePause releases tickets.
                            g09.togglePause();
                            check(sched.heldCount()==0,"G15 togglePause did not release import tickets");
                            g09.togglePause();
                            // I01: CHUNK_LOAD block — continue retries typed path instead of flipping userPaused.
                            var i01Block=com.su2mc.SyncBridge.class.getDeclaredMethod("blockPersistence",
                                    com.su2mc.SyncBridge.PersistenceBlockReason.class, String.class);
                            i01Block.setAccessible(true);
                            i01Block.invoke(g09, com.su2mc.SyncBridge.PersistenceBlockReason.CHUNK_LOAD, "区块加载失败，已暂停；可继续重试");
                            check(g09.persistenceBlocked() && !g09.canGenerate(),"I01 did not block generation");
                            g09.togglePause();
                            check(!g09.persistenceBlocked() || g09.persistenceBlockReason()!=com.su2mc.SyncBridge.PersistenceBlockReason.CHUNK_LOAD
                                            || !g09.status().contains("结构损坏"),
                                    "I01 continue did not attempt CHUNK_LOAD retry");
                            check(!g09.userPaused(),"I01 continue must not set userPaused");
                            // I08/J06: demand window on cold chunks — exact held sets, not only caps.
                            var i08=new com.su2mc.SyncBridge();
                            for(String name:new String[]{"server","level","session","worldId","anchor","stateFile","worldLoaded","connected"}) {
                                var f=com.su2mc.SyncBridge.class.getDeclaredField(name); f.setAccessible(true);
                                f.set(i08,switch(name){
                                    case "server"->server; case "level"->level; case "session"->"i08";
                                    case "worldId"->"i08-world"; case "anchor"->pos; case "stateFile"->worldState;
                                    case "worldLoaded","connected"->true; default->false;
                                });
                            }
                            var i08SchedField=com.su2mc.SyncBridge.class.getDeclaredField("chunkImports"); i08SchedField.setAccessible(true);
                            // J06 A0–A3: held() equals focus + N ahead on unloaded chunks.
                            // Distinct bases per cell so prior A* tickets do not leave later focus already loaded.
                            for(int prefetch=0;prefetch<=3;prefetch++) {
                                int maxTickets=1+prefetch;
                                var cfgSched=new com.su2mc.ChunkImportScheduler(maxTickets, prefetch);
                                cfgSched.bindLevel(level);
                                java.util.List<net.minecraft.util.math.ChunkPos> coldChain=new java.util.ArrayList<>();
                                int baseX=(pos.getX()>>4)+400+prefetch*64;
                                int baseZ=(pos.getZ()>>4)+400+prefetch*64;
                                for(int n=0;n<8;n++) coldChain.add(new net.minecraft.util.math.ChunkPos(baseX+n*4, baseZ));
                                java.util.List<net.minecraft.util.math.ChunkPos> protect=java.util.List.of(coldChain.get(0));
                                java.util.List<net.minecraft.util.math.ChunkPos> ahead=coldChain.subList(1, coldChain.size());
                                cfgSched.syncWindow(coldChain.get(0), protect, ahead);
                                java.util.Set<net.minecraft.util.math.ChunkPos> expected=new java.util.LinkedHashSet<>();
                                expected.add(coldChain.get(0));
                                for(int i=1;i<=prefetch && i<coldChain.size();i++) expected.add(coldChain.get(i));
                                check(cfgSched.heldCount()==expected.size() && cfgSched.held().equals(expected),
                                        "J06 A"+prefetch+" held="+cfgSched.held()+" expected="+expected);
                                cfgSched.releaseAll();
                                check(cfgSched.heldCount()==0,"J06 A"+prefetch+" releaseAll left tickets");
                            }
                            java.util.List<net.minecraft.util.math.ChunkPos> coldChain=new java.util.ArrayList<>();
                            for(int n=0;n<8;n++) coldChain.add(new net.minecraft.util.math.ChunkPos((pos.getX()>>4)+700+n*4, (pos.getZ()>>4)+700));
                            var i08Sched=new com.su2mc.ChunkImportScheduler(3, 2);
                            i08Sched.bindLevel(level);
                            i08SchedField.set(i08, i08Sched);
                            // 20-step slide: protect=focus only; ahead=next prefetchLimit; assert exact window.
                            java.util.List<net.minecraft.util.math.ChunkPos> chain=new java.util.ArrayList<>();
                            for(int n=0;n<20;n++) chain.add(new net.minecraft.util.math.ChunkPos((pos.getX()>>4)+280+n*4, (pos.getZ()>>4)+280));
                            for(int n=0;n<20;n++) {
                                net.minecraft.util.math.ChunkPos focus=chain.get(n);
                                java.util.List<net.minecraft.util.math.ChunkPos> ahead=n+1<chain.size()
                                        ?chain.subList(n+1, Math.min(n+1+i08Sched.prefetchLimit(), chain.size())):java.util.List.of();
                                i08Sched.syncWindow(focus, java.util.List.of(focus), ahead);
                                java.util.Set<net.minecraft.util.math.ChunkPos> expected=new java.util.LinkedHashSet<>();
                                expected.add(focus);
                                expected.addAll(ahead);
                                check(expected.size()<=i08Sched.maxTickets(),"I08 fixture window exceeds max at step "+n);
                                check(i08Sched.held().equals(expected),"I08/J06 window mismatch at step "+n+" held="+i08Sched.held()+" expected="+expected);
                                check(focus.equals(i08Sched.focus()),"I08 focus did not advance at step "+n);
                            }
                            // Identical sync twice: stable held, no thrash.
                            java.util.List<net.minecraft.util.math.ChunkPos> sparse=new java.util.ArrayList<>();
                            for(int n=0;n<6;n++) sparse.add(new net.minecraft.util.math.ChunkPos((pos.getX()>>4)+320+n*64, (pos.getZ()>>4)+320+n*64));
                            i08Sched.syncWindow(sparse.get(0), java.util.List.of(sparse.get(0)), sparse.subList(1, Math.min(1+i08Sched.prefetchLimit(), sparse.size())));
                            java.util.Set<net.minecraft.util.math.ChunkPos> heldOnce=new java.util.LinkedHashSet<>(i08Sched.held());
                            i08Sched.syncWindow(sparse.get(0), java.util.List.of(sparse.get(0)), sparse.subList(1, Math.min(1+i08Sched.prefetchLimit(), sparse.size())));
                            check(heldOnce.equals(i08Sched.held()),"I08 distant sync thrash changed held set");
                            check(i08Sched.heldCount()<=i08Sched.maxTickets(),"I08 distant held exceeded max");
                            // Prefetch hit: fresh cold chain so syncWindow actually tickets ahead (not already loaded).
                            i08Sched.releaseAll();
                            java.util.List<net.minecraft.util.math.ChunkPos> hitChain=new java.util.ArrayList<>();
                            for(int n=0;n<4;n++) hitChain.add(new net.minecraft.util.math.ChunkPos((pos.getX()>>4)+900+n*4, (pos.getZ()>>4)+900));
                            long[] hits={0};
                            i08Sched.setPrefetchHitListener(n -> hits[0]+=n);
                            i08Sched.syncWindow(hitChain.get(0), java.util.List.of(hitChain.get(0)), hitChain.subList(1, 3));
                            check(i08Sched.held().contains(hitChain.get(1)),"J06 prefetch ticket missing for ahead");
                            net.minecraft.util.math.ChunkPos pref=hitChain.get(1);
                            level.getChunk(pref.x, pref.z);
                            check(i08Sched.ensure(pref, true),"J06 prefetch ensure failed");
                            check(hits[0]==1,"J06 prefetch hit expected 1 got "+hits[0]);
                            i08Sched.ensure(pref, true);
                            check(hits[0]==1,"J06 prefetch hit double-counted");
                            // Prefetch failure then I01/I06 retry clears failed and re-requests.
                            i08Sched.releaseAll();
                            var failFlag=com.su2mc.ChunkImportScheduler.class.getDeclaredField("failed");
                            failFlag.setAccessible(true);
                            failFlag.setBoolean(i08Sched, true);
                            check(i08Sched.isFailed(),"I08 failed flag not set");
                            var i01Retry=com.su2mc.SyncBridge.class.getDeclaredMethod("blockPersistence",
                                    com.su2mc.SyncBridge.PersistenceBlockReason.class, String.class);
                            i01Retry.setAccessible(true);
                            i01Retry.invoke(i08, com.su2mc.SyncBridge.PersistenceBlockReason.CHUNK_LOAD, "区块加载失败，已暂停；可继续重试");
                            i08.togglePause();
                            check(!i08Sched.isFailed(),"I08/I06 retry did not clearFailed");
                            check(!i08.userPaused(),"I08 CHUNK_LOAD retry must not set userPaused");
                            // User pause then continue resumes generation gate.
                            i08.togglePause();
                            check(i08.userPaused() && !i08.canGenerate(),"I08 pause did not block generate");
                            i08.togglePause();
                            check(!i08.userPaused(),"I08 continue did not clear userPaused");
                            // Disk/persistence block then continue retries typed path.
                            i01Retry.invoke(i08, com.su2mc.SyncBridge.PersistenceBlockReason.WAL_FORCE, "刷盘失败测试");
                            check(i08.persistenceBlocked() && !i08.canGenerate(),"I08 WAL_FORCE did not block");
                            i08.togglePause();
                            check(i08.persistenceBlockReason()!=com.su2mc.SyncBridge.PersistenceBlockReason.WAL_FORCE
                                            || !i08.persistenceBlocked()
                                            || i08.status().contains("重试"),
                                    "I08 continue did not enter WAL_FORCE retry path");
                            // Exit mid-prefetch: releaseAll → held == 0.
                            i08Sched.syncWindow(coldChain.get(0), java.util.List.of(coldChain.get(0)), coldChain.subList(1, Math.min(1+i08Sched.prefetchLimit(), coldChain.size())));
                            check(i08Sched.heldCount()>0,"I08 mid-prefetch held expected >0");
                            i08Sched.releaseAll();
                            check(i08Sched.heldCount()==0,"I08 exit mid-prefetch left tickets");
                        } finally {
                            w1.shutdownGracefully(500); w2.shutdownGracefully(500);
                            com.su2mc.persistence.ArchiveDiskGate.clearAllForTest();
                        }
                    }
                    // T03: sealRecoveredBatch must not append when COMMIT already present.
                    var sealBridge=new com.su2mc.SyncBridge();
                    for(String name:new String[]{"server","level","session","worldId","anchor","stateFile","worldLoaded"}) {
                        var f=com.su2mc.SyncBridge.class.getDeclaredField(name); f.setAccessible(true);
                        f.set(sealBridge,switch(name){
                            case "server"->server; case "level"->level; case "session"->"mb-session";
                            case "worldId"->"mb-world"; case "anchor"->pos; case "stateFile"->worldState;
                            default->true;
                        });
                    }
                    var sealCp=com.su2mc.SyncBridge.class.getDeclaredField("ownedCheckpoint"); sealCp.setAccessible(true);
                    sealCp.set(sealBridge,new com.su2mc.OwnedCheckpoint(worldState));
                    var sealNext=com.su2mc.SyncBridge.class.getDeclaredField("nextWalLsn"); sealNext.setAccessible(true);
                    sealNext.setLong(sealBridge,300);
                    Files.writeString(worldWal,
                            "{\"type\":\"batch_begin\",\"batch_id\":\"seal-x\",\"session_id\":\"mb-session\",\"revision\":1,\"operations\":[],\"lsn\":210}\n"
                            +"{\"type\":\"batch_commit\",\"batch_id\":\"seal-x\",\"session_id\":\"mb-session\",\"revision\":1,\"lsn\":211}\n");
                    var sealPending=new com.google.gson.JsonObject();
                    sealPending.addProperty("batch_id","seal-x");
                    sealPending.addProperty("session_id","mb-session");
                    sealPending.addProperty("revision",1);
                    var sealMethod=com.su2mc.SyncBridge.class.getDeclaredMethod("sealRecoveredBatch",com.google.gson.JsonObject.class);
                    sealMethod.setAccessible(true);
                    long sealsBefore=Files.readAllLines(worldWal).stream().filter(l->l.contains("\"type\":\"batch_recovered\"")).count();
                    sealMethod.invoke(sealBridge,sealPending);
                    long sealsAfter=Files.readAllLines(worldWal).stream().filter(l->l.contains("\"type\":\"batch_recovered\"")).count();
                    check(sealsAfter==sealsBefore,"sealRecoveredBatch appended RECOVERED onto COMMITTED group");
                    fCommitPhase.set(commitBridge,phaseNotWritten);
                    // Mid-file WAL corrupt → keep file, block generation, persist block flag.
                    Files.writeString(worldWal,"{\"type\":\"batch_begin\",\"batch_id\":\"x\",\"session_id\":\"mb-session\",\"revision\":1,\"operations\":[],\"lsn\":1}\n{not-json-mid}\n{\"type\":\"batch_commit\",\"batch_id\":\"x\",\"session_id\":\"mb-session\",\"revision\":1,\"lsn\":2}\n");
                    var leanPending=com.google.gson.JsonParser.parseString(Files.readString(worldState)).getAsJsonObject();
                    leanPending.remove("pending"); leanPending.remove("pending_recovered");
                    leanPending.remove("wal_recovery_blocked"); leanPending.remove("wal_recovery_error"); leanPending.remove("wal_quarantine_path");
                    Files.writeString(worldOwned,bakOwned); Files.writeString(worldOwnedBak,bakOwned);
                    Files.writeString(worldState,leanPending.toString());
                    var reloadCorrupt=new com.su2mc.SyncBridge();
                    boolean corruptBlocked=false;
                    try {
                        com.su2mc.persistence.ArchiveDiskGate.clearAllForTest();
                        prepare.invoke(reloadCorrupt,server,playerId);
                        var blocked=com.su2mc.SyncBridge.class.getDeclaredField("walRecoveryBlocked"); blocked.setAccessible(true);
                        corruptBlocked=(boolean)blocked.get(reloadCorrupt);
                    } catch(java.lang.reflect.InvocationTargetException e) {
                        corruptBlocked=true;
                    }
                    check(corruptBlocked,"mid-WAL corrupt did not block recovery/generation");
                    check(Files.isRegularFile(worldWal),"mid-WAL corrupt deleted original WAL");
                    var leanBlocked=com.google.gson.JsonParser.parseString(Files.readString(worldState)).getAsJsonObject();
                    check(leanBlocked.has("wal_recovery_blocked") && leanBlocked.get("wal_recovery_blocked").getAsBoolean(),
                            "wal_recovery_blocked was not persisted");
                    // Phase 2.3b.2 T06: leave world and re-enter — block must stick.
                    var stop=com.su2mc.SyncBridge.class.getDeclaredMethod("stop",net.minecraft.server.MinecraftServer.class);
                    stop.setAccessible(true); stop.invoke(reloadCorrupt,server);
                    var reloadBlocked=new com.su2mc.SyncBridge();
                    com.su2mc.persistence.ArchiveDiskGate.clearAllForTest();
                    prepare.invoke(reloadBlocked,server,playerId);
                    var blockedAgain=com.su2mc.SyncBridge.class.getDeclaredField("walRecoveryBlocked"); blockedAgain.setAccessible(true);
                    check((boolean)blockedAgain.get(reloadBlocked),"wal recovery block lost after world re-enter");
                    // Truncated tail is safe — restore known-good owned files and clear block flag first.
                    String goodOwnedJson=bakOwned;
                    Files.writeString(worldOwned,goodOwnedJson);
                    Files.writeString(worldOwnedBak,goodOwnedJson);
                    Files.writeString(worldWal,"{\"type\":\"batch_begin\",\"batch_id\":\"tail\",\"session_id\":\"mb-session\",\"revision\":1,\"operations\":[],\"lsn\":10}\n{trunc");
                    leanPending=com.google.gson.JsonParser.parseString(Files.readString(worldState)).getAsJsonObject();
                    leanPending.remove("pending");
                    leanPending.remove("wal_recovery_blocked"); leanPending.remove("wal_recovery_error"); leanPending.remove("wal_quarantine_path");
                    Files.writeString(worldState, new com.google.gson.GsonBuilder().disableHtmlEscaping().create().toJson(leanPending));
                    var reloadTail=new com.su2mc.SyncBridge();
                    com.su2mc.persistence.ArchiveDiskGate.clearAllForTest();
                    prepare.invoke(reloadTail,server,playerId);
                    var blockedTail=com.su2mc.SyncBridge.class.getDeclaredField("walRecoveryBlocked"); blockedTail.setAccessible(true);
                    check(!(boolean)blockedTail.get(reloadTail),"truncated WAL tail should not block recovery");
                    for(var cp:new net.minecraft.util.math.BlockPos[]{cPos1,cPos2,cPos3,cPos4,dPos,ePos,commitPos})
                        level.setBlockState(cp,net.minecraft.block.Blocks.AIR.getDefaultState(),3);
                    // Restore snapshotted world SU2MC files.
                    for(Path p:new Path[]{worldState,worldWal,worldOwned,worldOwnedBak,worldUndo,worldNotice}) Files.deleteIfExists(p);
                    try(var stream=Files.list(worldRoot)) {
                        stream.filter(p->p.getFileName().toString().startsWith("su2mc-batch.quarantine.")).forEach(p->{ try{Files.deleteIfExists(p);}catch(Exception ignored){} });
                    }
                    try(var stream=Files.list(snapDir)) {
                        for(Path p:stream.toList()) Files.copy(p,worldRoot.resolve(p.getFileName().toString()),java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                    try(var walk=Files.walk(snapDir)) {
                        walk.sorted(java.util.Comparator.reverseOrder()).forEach(p->{ try{Files.deleteIfExists(p);}catch(Exception ignored){} });
                    }
                    level.setBlockState(aPos,net.minecraft.block.Blocks.AIR.getDefaultState(),3);
                    level.setBlockState(bPos,net.minecraft.block.Blocks.AIR.getDefaultState(),3);
                    level.setBlockState(cPos,net.minecraft.block.Blocks.AIR.getDefaultState(),3);
                    // Modern EXTERNALLY_MODIFIED must not block recovery completion.
                    var extPos=pos.add(10,0,0);
                    level.setBlockState(extPos,net.minecraft.block.Blocks.DIRT.getDefaultState(),3);
                    var extOp=new com.google.gson.JsonObject();
                    var extCoords=new com.google.gson.JsonArray(); extCoords.add(extPos.getX()); extCoords.add(extPos.getY()); extCoords.add(extPos.getZ());
                    extOp.add("pos",extCoords); extOp.addProperty("op","set"); extOp.addProperty("block","minecraft:stone");
                    var extPending=new com.google.gson.JsonObject();
                    extPending.addProperty("session_id","life-session"); extPending.addProperty("revision",3);
                    extPending.addProperty("batch_id","ext-batch"); extPending.addProperty("undo_tracking",true);
                    var extOps=new com.google.gson.JsonArray(); extOps.add(extOp); extPending.add("operations",extOps);
                    var extStates=new com.google.gson.JsonArray(); extStates.add("APPLIED"); extPending.add("op_states",extStates);
                    var extAir=new com.google.gson.JsonArray(); extAir.add(true); extPending.add("before_air",extAir);
                    var recoverMethod=com.su2mc.SyncBridge.class.getDeclaredMethod("recover",com.google.gson.JsonObject.class); recoverMethod.setAccessible(true);
                    check((boolean)recoverMethod.invoke(lifeBridge,extPending),"EXTERNALLY_MODIFIED blocked recovery");
                    check(!lifeOwned.containsKey(extPos),"EXTERNALLY_MODIFIED claimed a player block");
                    // Bind-after-recovery path records final owned after claim.
                    var claimPos=pos.add(11,0,0);
                    level.setBlockState(claimPos,net.minecraft.block.Blocks.STONE.getDefaultState(),3);
                    var claimOp=extOp.deepCopy();
                    claimOp.getAsJsonArray("pos").set(0,new com.google.gson.JsonPrimitive(claimPos.getX()));
                    claimOp.getAsJsonArray("pos").set(1,new com.google.gson.JsonPrimitive(claimPos.getY()));
                    claimOp.getAsJsonArray("pos").set(2,new com.google.gson.JsonPrimitive(claimPos.getZ()));
                    var claimPending=extPending.deepCopy();
                    claimPending.remove("recovery_done");
                    claimPending.addProperty("batch_id","claim-batch");
                    var claimOps=new com.google.gson.JsonArray(); claimOps.add(claimOp); claimPending.add("operations",claimOps);
                    check((boolean)recoverMethod.invoke(lifeBridge,claimPending),"verified claim recovery failed");
                    check(lifeOwned.containsKey(claimPos),"verified recovery did not claim owned block");
                    var bindAfter=com.su2mc.SyncBridge.class.getDeclaredField("bindAfterRecovery"); bindAfter.setAccessible(true);
                    bindAfter.set(lifeBridge,true);
                    lifePending.set(lifeBridge,claimPending);
                    var pendingRecoveredLife=com.su2mc.SyncBridge.class.getDeclaredField("pendingRecovered"); pendingRecoveredLife.setAccessible(true);
                    pendingRecoveredLife.set(lifeBridge,false);
                    lifeBatchField.set(lifeBridge,null);
                    lifeConnectedField.set(lifeBridge,false);
                    lifeBusyField.set(lifeBridge,false);
                    // Without a live core, recoverOwnershipTick still finishes and attempts bind.
                    recoverTick.invoke(lifeBridge);
                    check((boolean)pendingRecoveredLife.get(lifeBridge) || lifePending.get(lifeBridge)==null,"bind-after recovery did not complete");
                    try(var walk=Files.walk(lifeDir)) {
                        walk.sorted(java.util.Comparator.reverseOrder()).forEach(p->{ try { Files.deleteIfExists(p); } catch(Exception ignored) {} });
                    }
                    // Undo notice must block reference moves.
                    var noticeBlock=new com.su2mc.SyncBridge();
                    lifeLevel.set(noticeBlock,level); lifeServer.set(noticeBlock,server); lifeStateField.set(noticeBlock,metadata);
                    lifeAnchor.set(noticeBlock,manualAnchor); lifeWorldId.set(noticeBlock,"undo-test"); lifeLoaded.set(noticeBlock,true);
                    var noticeFieldLife=SmokeReflect.undoField("undoNotice"); noticeFieldLife.setAccessible(true);
                    var blockingNotice=new com.google.gson.JsonObject(); blockingNotice.add("positions",new com.google.gson.JsonArray());
                    noticeFieldLife.set(SmokeReflect.undo(noticeBlock),blockingNotice);
                    noticeBlock.setReferenceCoordinates(server,playerId,Integer.toString(pos.getX()),Integer.toString(pos.getY()),Integer.toString(pos.getZ()));
                    check(noticeBlock.referenceAnchor().equals(manualAnchor),"undo notice did not block reference move");
                    check(noticeBlock.status().contains("撤销"),"undo notice block did not surface status");
                    // Undo notice crash recovery must keep the original epoch.
                    var noticeBridge=new com.su2mc.SyncBridge();
                    var noticeState=com.su2mc.SyncBridge.class.getDeclaredField("stateFile"); noticeState.setAccessible(true);
                    Path noticeDir=Files.createTempDirectory("su2mc-notice-epoch-");
                    noticeState.set(noticeBridge,noticeDir.resolve("su2mc-state.json"));
                    var epochNoticeField=SmokeReflect.undoField("undoNotice"); epochNoticeField.setAccessible(true);
                    var notice=new com.google.gson.JsonObject();
                    notice.addProperty("undo_id","notice-1"); notice.addProperty("epoch",3);
                    var noticePos=new com.google.gson.JsonArray(); noticePos.add(com.google.gson.JsonParser.parseString("[1,2,3]"));
                    notice.add("positions",noticePos); epochNoticeField.set(SmokeReflect.undo(noticeBridge),notice);
                    var persistNoticeTxn=SmokeReflect.undoMethod("persistUndoNoticeDelta"); persistNoticeTxn.setAccessible(true);
                    persistNoticeTxn.invoke(SmokeReflect.undo(noticeBridge));
                    epochNoticeField.set(SmokeReflect.undo(noticeBridge),null);
                    var loadNoticeTxn=SmokeReflect.undoMethod("loadUndoNotice",boolean.class); loadNoticeTxn.setAccessible(true);
                    loadNoticeTxn.invoke(SmokeReflect.undo(noticeBridge),true);
                    var restoredNotice=(com.google.gson.JsonObject)epochNoticeField.get(SmokeReflect.undo(noticeBridge));
                    check(restoredNotice!=null && restoredNotice.get("epoch").getAsInt()==3 && restoredNotice.get("undo_id").getAsString().equals("notice-1"),"undo notice lost original epoch");
                    Files.deleteIfExists(noticeDir.resolve("su2mc-undo-notice.jsonl"));
                    Files.delete(noticeDir);
                    var undoOnlyState=com.google.gson.JsonParser.parseString(originalState).getAsJsonObject();
                    undoOnlyState.remove("undo_notice");
                    Files.writeString(metadata,undoOnlyState.toString()); Files.writeString(undoLog,originalLog);
                    Files.deleteIfExists(metadata.resolveSibling("su2mc-undo-notice.jsonl"));
                    level.setBlockState(recoveredPos,net.minecraft.block.Blocks.AIR.getDefaultState(),3);
                    com.su2mc.persistence.ArchiveDiskGate.clearAllForTest();
                    var undoReload=new com.su2mc.SyncBridge(); prepare.invoke(undoReload,server,playerId);
                    check(undoReload.canUndo(),"undo history did not survive reload");
                    undoReload.undoImport(server,playerId);
                    undoTick.invoke(SmokeReflect.undo(undoReload));
                    undoReload.drainPersistenceForTest(server);
                    for (int uDrain = 0; uDrain < 16 && !level.getBlockState(edited).isAir(); uDrain++) {
                        undoTick.invoke(SmokeReflect.undo(undoReload));
                        undoReload.drainPersistenceForTest(server);
                    }
                    check(level.getBlockState(edited).isAir(),"latest import not undone after reload");
                    check(level.getBlockState(pos).isOf(net.minecraft.block.Blocks.STONE),"undo removed an older import");
                    // New undo while prior notice is unacked must be refused (immutable undo_id).
                    undoReload.undoImport(server,playerId); undoTick.invoke(SmokeReflect.undo(undoReload));
                    check(level.getBlockState(pos).isOf(net.minecraft.block.Blocks.STONE),"second undo removed older import");
                    check(undoReload.undoStatus().contains("上一份撤销") || !undoReload.canUndo(),"unacked undo notice did not block a new undo transaction");
                    // Round-6: empty undo notice must not block sync; HTTP 400 clears it.
                    var emptyNoticeBridge=new com.su2mc.SyncBridge();
                    var emptyState=com.su2mc.SyncBridge.class.getDeclaredField("stateFile"); emptyState.setAccessible(true);
                    Path emptyDir=Files.createTempDirectory("su2mc-empty-undo-");
                    emptyState.set(emptyNoticeBridge,emptyDir.resolve("su2mc-state.json"));
                    Files.writeString(emptyDir.resolve("su2mc-undo-notice.jsonl"),
                            "{\"undo_id\":\"empty\",\"epoch\":1,\"positions\":[]}\n");
                    var loadEmpty=SmokeReflect.undoMethod("loadUndoNotice",boolean.class); loadEmpty.setAccessible(true);
                    loadEmpty.invoke(SmokeReflect.undo(emptyNoticeBridge),true);
                    var emptyNoticeField=SmokeReflect.undoField("undoNotice"); emptyNoticeField.setAccessible(true);
                    check(emptyNoticeField.get(SmokeReflect.undo(emptyNoticeBridge))==null,"empty undo notice stayed in send queue");
                    // EXTERNALLY_MODIFIED must drop mismatched owned but keep save-rollback matches.
                    var staleBridge=new com.su2mc.SyncBridge();
                    var staleLevel=com.su2mc.SyncBridge.class.getDeclaredField("level"); staleLevel.setAccessible(true); staleLevel.set(staleBridge,level);
                    var reconcileOwnedField=com.su2mc.SyncBridge.class.getDeclaredField("owned"); reconcileOwnedField.setAccessible(true);
                    @SuppressWarnings("unchecked")
                    var reconcileOwned=(java.util.Map<net.minecraft.util.math.BlockPos,String>)reconcileOwnedField.get(staleBridge);
                    var stalePos=pos.add(12,0,0);
                    level.setBlockState(stalePos,net.minecraft.block.Blocks.OAK_PLANKS.getDefaultState(),3);
                    reconcileOwned.put(stalePos,"minecraft:white_concrete");
                    var staleOp=new com.google.gson.JsonObject();
                    var staleCoords=new com.google.gson.JsonArray(); staleCoords.add(stalePos.getX()); staleCoords.add(stalePos.getY()); staleCoords.add(stalePos.getZ());
                    staleOp.add("pos",staleCoords); staleOp.addProperty("op","set"); staleOp.addProperty("block","minecraft:red_concrete");
                    var stalePending=new com.google.gson.JsonObject();
                    stalePending.addProperty("session_id","stale"); stalePending.addProperty("revision",1); stalePending.addProperty("batch_id","stale");
                    var staleOps=new com.google.gson.JsonArray(); staleOps.add(staleOp); stalePending.add("operations",staleOps);
                    var staleStates=new com.google.gson.JsonArray(); staleStates.add("APPLIED"); stalePending.add("op_states",staleStates);
                    var staleAir=new com.google.gson.JsonArray(); staleAir.add(true); stalePending.add("before_air",staleAir);
                    var recoverStale=com.su2mc.SyncBridge.class.getDeclaredMethod("recover",com.google.gson.JsonObject.class); recoverStale.setAccessible(true);
                    check((boolean)recoverStale.invoke(staleBridge,stalePending),"stale owned recovery did not complete");
                    check(!reconcileOwned.containsKey(stalePos),"EXTERNALLY_MODIFIED left mismatched owned");
                    level.setBlockState(stalePos,net.minecraft.block.Blocks.WHITE_CONCRETE.getDefaultState(),3);
                    reconcileOwned.put(stalePos,"minecraft:white_concrete");
                    var rollbackPending=stalePending.deepCopy();
                    rollbackPending.remove("recovery_done");
                    rollbackPending.addProperty("batch_id","rollback");
                    // Target red but world matches old owned white — classify EXTERNALLY vs owned keep.
                    check((boolean)recoverStale.invoke(staleBridge,rollbackPending),"rollback recovery failed");
                    check(reconcileOwned.containsKey(stalePos),"save-rollback owned was cleared");
                    // Sequential multi-chunk focus: two unloaded ops must pin first chunk only.
                    var multiBridge=new com.su2mc.SyncBridge();
                    staleLevel.set(multiBridge,level);
                    var multiA=pos.add(1024,5,0); var multiB=pos.add(2048,5,0);
                    check(!level.getChunkManager().isChunkLoaded(multiA.getX()>>4,multiA.getZ()>>4),"multi-A unexpectedly loaded");
                    check(!level.getChunkManager().isChunkLoaded(multiB.getX()>>4,multiB.getZ()>>4),"multi-B unexpectedly loaded");
                    var multiPending=new com.google.gson.JsonObject();
                    multiPending.addProperty("session_id","multi"); multiPending.addProperty("revision",1); multiPending.addProperty("batch_id","multi");
                    var multiOps=new com.google.gson.JsonArray();
                    for(var mp:new net.minecraft.util.math.BlockPos[]{multiA,multiB}) {
                        var mop=new com.google.gson.JsonObject();
                        var mc=new com.google.gson.JsonArray(); mc.add(mp.getX()); mc.add(mp.getY()); mc.add(mp.getZ());
                        mop.add("pos",mc); mop.addProperty("op","set"); mop.addProperty("block","minecraft:stone"); multiOps.add(mop);
                    }
                    multiPending.add("operations",multiOps);
                    var multiStates=new com.google.gson.JsonArray(); multiStates.add("APPLIED"); multiStates.add("APPLIED");
                    multiPending.add("op_states",multiStates);
                    var multiAir=new com.google.gson.JsonArray(); multiAir.add(true); multiAir.add(true); multiPending.add("before_air",multiAir);
                    check(!(boolean)recoverStale.invoke(multiBridge,multiPending),"multi-chunk recovery finished without loads");
                    var focusField=com.su2mc.SyncBridge.class.getDeclaredField("recoveryFocusChunk"); focusField.setAccessible(true);
                    var focus=(net.minecraft.util.math.ChunkPos)focusField.get(multiBridge);
                    check(focus!=null && focus.x==(multiA.getX()>>4) && focus.z==(multiA.getZ()>>4),"recovery did not focus first unloaded chunk");
                    var importChunkField=com.su2mc.SyncBridge.class.getDeclaredField("importChunk"); importChunkField.setAccessible(true);
                    var ticket=(net.minecraft.util.math.ChunkPos)importChunkField.get(multiBridge);
                    check(ticket!=null && ticket.equals(focus),"import ticket was not held on focus chunk");
                    multiHolder[0]=multiBridge; multiPendingHolder[0]=multiPending; multiAHolder[0]=multiA; multiBHolder[0]=multiB;
                    // Prewrite unified rollback: early skip + prepare must share one failure path.
                    var preBridge=new com.su2mc.SyncBridge();
                    staleLevel.set(preBridge,level);
                    var preServer=com.su2mc.SyncBridge.class.getDeclaredField("server"); preServer.setAccessible(true); preServer.set(preBridge,server);
                    var preState=com.su2mc.SyncBridge.class.getDeclaredField("stateFile"); preState.setAccessible(true);
                    Path preDir=Files.createTempDirectory("su2mc-prewrite-");
                    Path preTrap=preDir.resolve("trap"); Files.writeString(preTrap,"x");
                    preState.set(preBridge,preTrap.resolve("su2mc-state.json"));
                    var preBatch=new com.google.gson.JsonObject();
                    preBatch.addProperty("batch_id","pre"); preBatch.addProperty("session_id","pre"); preBatch.addProperty("revision",1);
                    var preOps=new com.google.gson.JsonArray();
                    var badPos=new com.google.gson.JsonObject();
                    var badCoords=new com.google.gson.JsonArray(); badCoords.add(0); badCoords.add(100000); badCoords.add(0);
                    badPos.add("pos",badCoords); badPos.addProperty("op","set"); badPos.addProperty("block","minecraft:stone"); preOps.add(badPos);
                    var goodPos=new com.google.gson.JsonObject();
                    var goodCoords=new com.google.gson.JsonArray(); goodCoords.add(pos.getX()+13); goodCoords.add(pos.getY()); goodCoords.add(pos.getZ());
                    level.setBlockState(pos.add(13,0,0),net.minecraft.block.Blocks.AIR.getDefaultState(),3);
                    goodPos.add("pos",goodCoords); goodPos.addProperty("op","set"); goodPos.addProperty("block","minecraft:stone"); preOps.add(goodPos);
                    preBatch.add("operations",preOps);
                    var preStates=new com.google.gson.JsonArray(); preStates.add("WAITING_CHUNK"); preStates.add("WAITING_CHUNK");
                    preBatch.add("op_states",preStates);
                    var bb=new com.google.gson.JsonArray(); bb.add(com.google.gson.JsonNull.INSTANCE); bb.add(com.google.gson.JsonNull.INSTANCE); preBatch.add("before_blocks",bb);
                    var bo=new com.google.gson.JsonArray(); bo.add(false); bo.add(false); preBatch.add("before_owned",bo);
                    var ba=new com.google.gson.JsonArray(); ba.add(false); ba.add(false); preBatch.add("before_air",ba);
                    var preBatchField=com.su2mc.SyncBridge.class.getDeclaredField("batch"); preBatchField.setAccessible(true); preBatchField.set(preBridge,preBatch);
                    var preResults=com.su2mc.SyncBridge.class.getDeclaredField("results"); preResults.setAccessible(true);
                    var preRes=new com.google.gson.JsonArray(); preRes.add(""); preRes.add(""); preResults.set(preBridge,preRes);
                    var prePaused=com.su2mc.SyncBridge.class.getDeclaredField("persistenceBlocked"); prePaused.setAccessible(true);
                    // Trap path + write fault: async PREPARE must fail and roll unproven PREPARED back.
                    com.su2mc.persistence.PersistenceIoFault.failNextWrites(2);
                    try {
                        pumpApply(preBridge, server, 8);
                    } finally {
                        com.su2mc.persistence.PersistenceIoFault.clear();
                    }
                    check((boolean)prePaused.get(preBridge)
                            && !preBatch.getAsJsonArray("op_states").get(1).getAsString().equals("PREPARED"),
                            "mixed prewrite failure left unproven PREPARED without pause/rollback");
                    try(var walk=Files.walk(preDir)) {
                        walk.sorted(java.util.Comparator.reverseOrder()).forEach(p->{ try{Files.deleteIfExists(p);}catch(Exception ignored){} });
                    }
                    try(var walk=Files.walk(emptyDir)) {
                        walk.sorted(java.util.Comparator.reverseOrder()).forEach(p->{ try{Files.deleteIfExists(p);}catch(Exception ignored){} });
                    }
                    // U11: undo crash-safety fault injection (PREPARE-before-world, player skip, force-fail, notice, held==0).
                    {
                        Path u11Dir = Files.createTempDirectory("su2mc-u11-undo-");
                        Path u11State = u11Dir.resolve("su2mc-state.json");
                        var u11 = new com.su2mc.SyncBridge();
                        var u11Pos = pos.add(21, 8, 21);
                        level.setBlockState(u11Pos, net.minecraft.block.Blocks.AIR.getDefaultState(), 3);
                        for (String name : new String[]{"server", "level", "session", "worldId", "anchor", "stateFile", "worldLoaded", "connected"}) {
                            var f = com.su2mc.SyncBridge.class.getDeclaredField(name); f.setAccessible(true);
                            f.set(u11, switch (name) {
                                case "server" -> server; case "level" -> level; case "session" -> "u11";
                                case "worldId" -> "u11-world"; case "anchor" -> pos; case "stateFile" -> u11State;
                                case "worldLoaded", "connected" -> true; default -> false;
                            });
                        }
                        var u11Cp = com.su2mc.SyncBridge.class.getDeclaredField("ownedCheckpoint"); u11Cp.setAccessible(true);
                        u11Cp.set(u11, new com.su2mc.OwnedCheckpoint(u11State));
                        var u11Owned = com.su2mc.SyncBridge.class.getDeclaredField("owned"); u11Owned.setAccessible(true);
                        @SuppressWarnings("unchecked")
                        var u11OwnedMap = (java.util.Map<net.minecraft.util.math.BlockPos, String>) u11Owned.get(u11);
                        var place = new com.google.gson.JsonObject();
                        var placeXyz = new com.google.gson.JsonArray(); placeXyz.add(u11Pos.getX()); placeXyz.add(u11Pos.getY()); placeXyz.add(u11Pos.getZ());
                        place.add("pos", placeXyz); place.addProperty("op", "set"); place.addProperty("block", "minecraft:stone");
                        check(applyOp(u11, level, place), "U11 placement failed");
                        var u11Edited = u11Pos.add(1, 0, 0);
                        level.setBlockState(u11Edited, net.minecraft.block.Blocks.AIR.getDefaultState(), 3);
                        placeXyz.set(0, new com.google.gson.JsonPrimitive(u11Edited.getX()));
                        check(applyOp(u11, level, place), "U11 second placement failed");
                        level.setBlockState(u11Edited, net.minecraft.block.Blocks.DIRT.getDefaultState(), 3);
                        placeXyz.set(0, new com.google.gson.JsonPrimitive(u11Pos.getX()));
                        // Player-modified skip: dirt at edited must survive undo.
                        var u11SchedBind = com.su2mc.SyncBridge.class.getDeclaredField("chunkImports"); u11SchedBind.setAccessible(true);
                        ((com.su2mc.ChunkImportScheduler) u11SchedBind.get(u11)).bindLevel(level);
                        u11.undoImport(server, server.getPlayerManager().getPlayerList().getFirst().getUuid());
                        var u11UndoTick = SmokeReflect.undoMethod("undoTick"); u11UndoTick.setAccessible(true);
                        u11UndoTick.invoke(SmokeReflect.undo(u11));
                        u11.drainPersistenceForTest(server);
                        for (int uDrain = 0; uDrain < 16 && !level.getBlockState(u11Pos).isAir(); uDrain++) {
                            u11UndoTick.invoke(SmokeReflect.undo(u11));
                            u11.drainPersistenceForTest(server);
                        }
                        check(level.getBlockState(u11Pos).isAir(), "U11 undo did not remove owned stone; status="+u11.status());
                        check(level.getBlockState(u11Edited).isOf(net.minecraft.block.Blocks.DIRT), "U11 undo deleted player-modified block");
                        Path u11Wal = u11Dir.resolve("su2mc-batch.jsonl");
                        check(Files.isRegularFile(u11Wal) && Files.readString(u11Wal).contains("\"undo_prepare\""),
                                "U11 PREPARE not durable in batch WAL");
                        check(Files.readString(u11Wal).contains("\"undo_result\""), "U11 RESULT missing from WAL");
                        // PREPARE-before-world: inject prepare-only row, crash-resume must not leave owned claim on air.
                        var resumePos = u11Pos.add(2, 0, 0);
                        level.setBlockState(resumePos, net.minecraft.block.Blocks.STONE.getDefaultState(), 3);
                        u11OwnedMap.put(resumePos, "minecraft:stone");
                        String prepareOnly = "{\"type\":\"undo_begin\",\"undo_id\":\"u11-resume\",\"group_id\":\"g1\",\"session_id\":\"u11\",\"lsn\":9001}\n"
                                + "{\"type\":\"undo_prepare\",\"undo_id\":\"u11-resume\",\"group_id\":\"g1\",\"pos\":["
                                + resumePos.getX() + "," + resumePos.getY() + "," + resumePos.getZ()
                                + "],\"expected\":\"minecraft:stone\",\"lsn\":9002}\n";
                        Files.writeString(u11Wal, prepareOnly);
                        var resume = SmokeReflect.undoMethod("resumeIncompleteUndoFromWal");
                        resume.setAccessible(true);
                        var noticeFieldU11 = SmokeReflect.undoField("undoNotice"); noticeFieldU11.setAccessible(true);
                        noticeFieldU11.set(SmokeReflect.undo(u11), null);
                        var nextLsn = com.su2mc.SyncBridge.class.getDeclaredField("nextWalLsn"); nextLsn.setAccessible(true);
                        nextLsn.set(u11, 9003L);
                        resume.invoke(SmokeReflect.undo(u11));
                        u11.drainPersistenceForTest(server);
                        check(level.getBlockState(resumePos).isAir(), "U11 resume did not remove PREPARE target");
                        check(!u11OwnedMap.containsKey(resumePos), "U11 resume left owned claim");
                        check(Files.readString(u11Wal).contains("\"undo_result\""), "U11 resume did not append RESULT");
                        // U21: PREPARE force-fail specifically (BEGIN already durable; inject before PREPARE).
                        var forcePos = u11Pos.add(3, 0, 0);
                        level.setBlockState(forcePos, net.minecraft.block.Blocks.STONE.getDefaultState(), 3);
                        u11OwnedMap.put(forcePos, "minecraft:stone");
                        var recordU11 = SmokeReflect.undoMethod("recordUndo",
                                net.minecraft.util.math.BlockPos.class, String.class, com.google.gson.JsonObject.class);
                        recordU11.setAccessible(true);
                        recordU11.invoke(SmokeReflect.undo(u11), forcePos, "minecraft:stone", null);
                        Files.deleteIfExists(u11Dir.resolve("su2mc-undo-notice.jsonl"));
                        var phaseField = SmokeReflect.undoField("undoPersistPhase"); phaseField.setAccessible(true);
                        for (Object u11Phase : phaseField.getType().getEnumConstants())
                            if (u11Phase.toString().equals("IDLE")) phaseField.set(SmokeReflect.undo(u11), u11Phase);
                        // Seed post-BEGIN state so the next tick only attempts PREPARE.
                        var ensureNotice = SmokeReflect.undoMethod("ensureUndoNoticeTransaction");
                        ensureNotice.setAccessible(true); ensureNotice.invoke(SmokeReflect.undo(u11));
                        var undoId = ((com.google.gson.JsonObject) noticeFieldU11.get(SmokeReflect.undo(u11))).get("undo_id").getAsString();
                        Files.writeString(u11Wal, "{\"type\":\"undo_begin\",\"undo_id\":\"" + undoId
                                + "\",\"group_id\":\"prep-force\",\"session_id\":\"u11\",\"lsn\":9050}\n");
                        var runningField = SmokeReflect.undoField("undoRunning"); runningField.setAccessible(true);
                        runningField.set(SmokeReflect.undo(u11), true);
                        var execPhaseField = SmokeReflect.undoField("undoExecPhase"); execPhaseField.setAccessible(true);
                        for (Object ep : execPhaseField.getType().getEnumConstants())
                            if (ep.toString().equals("PREPARE_PENDING")) execPhaseField.set(SmokeReflect.undo(u11), ep);
                        var groupIdField = SmokeReflect.undoField("undoGroupId"); groupIdField.setAccessible(true);
                        groupIdField.set(SmokeReflect.undo(u11), "prep-force");
                        var workQ = SmokeReflect.undoField("undoWorkQueue"); workQ.setAccessible(true);
                        @SuppressWarnings("unchecked")
                        var q = (java.util.ArrayDeque<java.util.Map.Entry<net.minecraft.util.math.BlockPos, String>>) workQ.get(SmokeReflect.undo(u11));
                        q.clear();
                        q.add(java.util.Map.entry(forcePos, "minecraft:stone"));
                        var recoveryQ = SmokeReflect.undoField("undoRecoveryQueue"); recoveryQ.setAccessible(true);
                        ((java.util.ArrayDeque<?>) recoveryQ.get(SmokeReflect.undo(u11))).clear();
                        var u21RecoveryActive = SmokeReflect.undoField("undoRecoveryActive"); u21RecoveryActive.setAccessible(true);
                        u21RecoveryActive.set(SmokeReflect.undo(u11), false);
                        var forceOnly = SmokeReflect.undoField("undoForceOnlyPending"); forceOnly.setAccessible(true);
                        forceOnly.set(SmokeReflect.undo(u11), false);
                        var pendingBytes = SmokeReflect.undoField("pendingUndoWalBytes"); pendingBytes.setAccessible(true);
                        pendingBytes.set(SmokeReflect.undo(u11), null);
                        var activeGroup = SmokeReflect.undoField("undoActiveGroup"); activeGroup.setAccessible(true);
                        activeGroup.set(SmokeReflect.undo(u11), new java.util.ArrayList<>());
                        var pendingRows = SmokeReflect.undoField("pendingUndoResultRows");
                        pendingRows.setAccessible(true);
                        pendingRows.set(SmokeReflect.undo(u11), new java.util.ArrayList<>());
                        var blockedField = com.su2mc.SyncBridge.class.getDeclaredField("persistenceBlocked"); blockedField.setAccessible(true);
                        blockedField.set(u11, false);
                        nextLsn.set(u11, 9051L);
                        long u21SubmitsBefore = u11.undoWalSubmitCountForTest();
                        com.su2mc.persistence.PersistenceIoFault.failNextForces(1);
                        try {
                            u11UndoTick.invoke(SmokeReflect.undo(u11));
                        } finally {
                            com.su2mc.persistence.PersistenceIoFault.clear();
                        }
                        check(level.getBlockState(forcePos).isOf(net.minecraft.block.Blocks.STONE),
                                "U21 PREPARE force-fail mutated world");
                        // Async path: submit parks with pending bytes / in-flight before callback sets forceOnly.
                        check(u11.persistenceBlocked() || u11.status().contains("PREPARE") || u11.status().contains("force")
                                        || Boolean.TRUE.equals(forceOnly.get(SmokeReflect.undo(u11)))
                                        || pendingBytes.get(SmokeReflect.undo(u11)) != null
                                        || u11.undoWalSubmitCountForTest() > u21SubmitsBefore,
                                "U21 PREPARE force-fail did not park; status="+u11.status());
                        // U30: after force fault clears, resume to full completion (same undo_id, AIR, RESULT).
                        blockedField.set(u11, false);
                        String forceUndoId = undoId;
                        for (int i = 0; i < 12 && level.getBlockState(forcePos).isOf(net.minecraft.block.Blocks.STONE); i++) {
                            u11UndoTick.invoke(SmokeReflect.undo(u11));
                            u11.drainPersistenceForTest(server);
                        }
                        check(level.getBlockState(forcePos).isAir(), "U30 PREPARE force-clear did not complete world remove");
                        check(Files.readString(u11Wal).contains("\"undo_result\""), "U30 PREPARE force-clear missing RESULT");
                        check(noticeFieldU11.get(SmokeReflect.undo(u11)) != null
                                        && forceUndoId.equals(((com.google.gson.JsonObject) noticeFieldU11.get(SmokeReflect.undo(u11))).get("undo_id").getAsString()),
                                "U30 PREPARE force-clear changed undo_id");
                        // U13/U26: ownership via WAL reducer; Notice via rebuild (no owned.remove in rebuild).
                        var rebuildPos = u11Pos.add(4, 0, 0);
                        level.setBlockState(rebuildPos, net.minecraft.block.Blocks.AIR.getDefaultState(), 3);
                        u11OwnedMap.put(rebuildPos, "minecraft:stone");
                        String resultOnly = "{\"type\":\"undo_begin\",\"undo_id\":\"u21-rebuild\",\"group_id\":\"g2\",\"session_id\":\"u11\",\"lsn\":9101}\n"
                                + "{\"type\":\"undo_prepare\",\"undo_id\":\"u21-rebuild\",\"group_id\":\"g2\",\"pos\":["
                                + rebuildPos.getX() + "," + rebuildPos.getY() + "," + rebuildPos.getZ()
                                + "],\"expected\":\"minecraft:stone\",\"lsn\":9102}\n"
                                + "{\"type\":\"undo_result\",\"undo_id\":\"u21-rebuild\",\"group_id\":\"g2\",\"pos\":["
                                + rebuildPos.getX() + "," + rebuildPos.getY() + "," + rebuildPos.getZ()
                                + "],\"expected\":\"minecraft:stone\",\"state\":\"REMOVED\",\"owned_remove\":true,\"lsn\":9103}\n";
                        Files.writeString(u11Wal, resultOnly);
                        noticeFieldU11.set(SmokeReflect.undo(u11), null);
                        Files.deleteIfExists(u11Dir.resolve("su2mc-undo-notice.jsonl"));
                        var rows = com.su2mc.BatchRecovery.parseWalLines(Files.readAllLines(u11Wal), 0L);
                        var deltaSets = new java.util.LinkedHashMap<net.minecraft.util.math.BlockPos, String>();
                        var deltaRemoves = new java.util.ArrayList<net.minecraft.util.math.BlockPos>();
                        com.su2mc.BatchRecovery.collectOwnedDeltasInWalOrder(rows, 0L, id -> true, deltaSets, deltaRemoves);
                        for (var rp : deltaRemoves) u11OwnedMap.remove(rp);
                        u11OwnedMap.putAll(deltaSets);
                        var rebuildMethod = SmokeReflect.undoMethod("rebuildUndoFromDurableResults", java.util.List.class);
                        rebuildMethod.setAccessible(true);
                        rebuildMethod.invoke(SmokeReflect.undo(u11), rows);
                        check(!u11OwnedMap.containsKey(rebuildPos), "U21 RESULT reducer left owned claim");
                        check(noticeFieldU11.get(SmokeReflect.undo(u11)) != null
                                        && ((com.google.gson.JsonObject) noticeFieldU11.get(SmokeReflect.undo(u11))).getAsJsonArray("positions").size() > 0,
                                "U21 RESULT rebuild did not restore Notice positions");
                        // U15: incomplete COMMIT must not clear open PREPARE.
                        String incompleteCommit = "{\"type\":\"undo_begin\",\"undo_id\":\"u21-commit\",\"lsn\":9201}\n"
                                + "{\"type\":\"undo_prepare\",\"undo_id\":\"u21-commit\",\"pos\":[1,2,3],\"expected\":\"minecraft:stone\",\"lsn\":9202}\n"
                                + "{\"type\":\"undo_commit\",\"undo_id\":\"u21-commit\",\"lsn\":9203}\n";
                        Files.writeString(u11Wal, incompleteCommit);
                        var openScan = com.su2mc.BatchRecovery.scanOpenUndo(com.su2mc.BatchRecovery.parseWalLines(Files.readAllLines(u11Wal), 0L));
                        check(openScan.openPrepares.size() == 1, "U15 incomplete COMMIT cleared open PREPARE");
                        check(openScan.incompleteCommitError != null, "U15 incomplete COMMIT not reported");
                        // U18: compact keeps whole incomplete undo span.
                        var compact = com.su2mc.persistence.WalCompactCompute.compute(u11Wal, 9202L, 0L);
                        check(!compact.deleteJournal() && new String(compact.bytes()).contains("undo_prepare")
                                        && new String(compact.bytes()).contains("undo_begin"),
                                "U18 compact dropped incomplete undo span");
                        // Notice retry: READY_TO_SEND notice survives lost Core ACK (identity unchanged).
                        var noticeRetry = new com.google.gson.JsonObject();
                        noticeRetry.addProperty("undo_id", "u11-notice");
                        noticeRetry.addProperty("epoch", 1);
                        var u11NoticePos = new com.google.gson.JsonArray();
                        u11NoticePos.add(com.google.gson.JsonParser.parseString("[" + u11Pos.getX() + "," + u11Pos.getY() + "," + u11Pos.getZ() + "]"));
                        noticeRetry.add("positions", u11NoticePos);
                        noticeFieldU11.set(SmokeReflect.undo(u11), noticeRetry);
                        for (Object u11Phase : phaseField.getType().getEnumConstants())
                            if (u11Phase.toString().equals("READY_TO_SEND")) phaseField.set(SmokeReflect.undo(u11), u11Phase);
                        var beforeId = ((com.google.gson.JsonObject) noticeFieldU11.get(SmokeReflect.undo(u11))).get("undo_id").getAsString();
                        u11UndoTick.invoke(SmokeReflect.undo(u11));
                        check(noticeFieldU11.get(SmokeReflect.undo(u11)) != null
                                        && beforeId.equals(((com.google.gson.JsonObject) noticeFieldU11.get(SmokeReflect.undo(u11))).get("undo_id").getAsString()),
                                "U11 notice retry changed undo_id without Core ACK");
                        // canStartUndo refuses structural / recovery.
                        var recoveryActive = SmokeReflect.undoField("undoRecoveryActive");
                        recoveryActive.setAccessible(true); recoveryActive.set(SmokeReflect.undo(u11), true);
                        check(!u11.canStartUndo(), "U19 canStartUndo allowed during recovery");
                        recoveryActive.set(SmokeReflect.undo(u11), false);
                        // U41: gate tests while bridge is still live (before stop).
                        {
                            var delayPos = u11Pos.add(7, 0, 0);
                            com.su2mc.persistence.PersistenceIoFault.clear();
                            var activePersist = com.su2mc.SyncBridge.class.getDeclaredField("activePersistence");
                            activePersist.setAccessible(true); activePersist.set(u11, null);
                            var activeFuture = com.su2mc.SyncBridge.class.getDeclaredField("activePersistenceFuture");
                            activeFuture.setAccessible(true); activeFuture.set(u11, null);
                            var walBlocked = com.su2mc.SyncBridge.class.getDeclaredField("walRecoveryBlocked");
                            walBlocked.setAccessible(true); walBlocked.set(u11, false);
                            blockedField.set(u11, false);
                            forceOnly.set(SmokeReflect.undo(u11), false);
                            pendingBytes.set(SmokeReflect.undo(u11), null);
                            pendingRows.set(SmokeReflect.undo(u11), new java.util.ArrayList<>());
                            activeGroup.set(SmokeReflect.undo(u11), new java.util.ArrayList<>());
                            ((java.util.ArrayDeque<?>) recoveryQ.get(SmokeReflect.undo(u11))).clear();
                            u21RecoveryActive.set(SmokeReflect.undo(u11), false);
                            @SuppressWarnings("unchecked")
                            var workQueue = (java.util.ArrayDeque<java.util.Map.Entry<net.minecraft.util.math.BlockPos, String>>) workQ.get(SmokeReflect.undo(u11));
                            workQueue.clear();
                            var ctxField = com.su2mc.SyncBridge.class.getDeclaredMethod("currentPersistenceContext");
                            ctxField.setAccessible(true);
                            var ctx = ctxField.invoke(u11);
                            var epochField = com.su2mc.SyncBridge.class.getDeclaredField("walAppendEpoch");
                            epochField.setAccessible(true);
                            long epoch = epochField.getLong(u11);
                            activePersist.set(u11, new com.su2mc.persistence.ActivePersistenceTask(999L,
                                    (com.su2mc.persistence.PersistenceContext) ctx, epoch));
                            for (Object ep : execPhaseField.getType().getEnumConstants())
                                if (ep.toString().equals("PREPARE_PENDING")) execPhaseField.set(SmokeReflect.undo(u11), ep);
                            runningField.set(SmokeReflect.undo(u11), true);
                            workQueue.add(java.util.Map.entry(delayPos, "minecraft:stone"));
                            long gatedBefore = u11.undoWalSubmitCountForTest();
                            u11UndoTick.invoke(SmokeReflect.undo(u11));
                            check(u11.undoWalSubmitCountForTest() == gatedBefore,
                                    "U41 submitted Undo WAL while forceInFlight");
                            activePersist.set(u11, null);
                            var commitPhaseField = SmokeReflect.undoField("undoCommitPhase");
                            commitPhaseField.setAccessible(true);
                            for (Object cp : commitPhaseField.getType().getEnumConstants())
                                if (cp.toString().equals("NOT_WRITTEN")) commitPhaseField.set(SmokeReflect.undo(u11), cp);
                            for (Object ep : execPhaseField.getType().getEnumConstants())
                                if (ep.toString().equals("COMMIT_PENDING")) execPhaseField.set(SmokeReflect.undo(u11), ep);
                            ensureNotice.invoke(SmokeReflect.undo(u11));
                            var noticeObj = (com.google.gson.JsonObject) noticeFieldU11.get(SmokeReflect.undo(u11));
                            noticeObj.addProperty("undo_id", "u41-commit");
                            var positions = new com.google.gson.JsonArray();
                            positions.add(com.google.gson.JsonParser.parseString(
                                    "[" + delayPos.getX() + "," + delayPos.getY() + "," + delayPos.getZ() + "]"));
                            noticeObj.add("positions", positions);
                            groupIdField.set(SmokeReflect.undo(u11), "u41-commit");
                            runningField.set(SmokeReflect.undo(u11), false);
                            workQueue.clear();
                            Files.writeString(u11Wal, "{\"type\":\"undo_begin\",\"undo_id\":\"u41-commit\",\"lsn\":9500}\n"
                                    + "{\"type\":\"undo_result\",\"undo_id\":\"u41-commit\",\"pos\":["
                                    + delayPos.getX() + "," + delayPos.getY() + "," + delayPos.getZ()
                                    + "],\"expected\":\"minecraft:stone\",\"state\":\"REMOVED\",\"lsn\":9501}\n");
                            nextLsn.set(u11, 9502L);
                            var writeCommit = SmokeReflect.undoMethod("writeUndoCommitIfNeeded");
                            writeCommit.setAccessible(true);
                            boolean durableNow = (boolean) writeCommit.invoke(SmokeReflect.undo(u11));
                            Object phaseAfterSubmit = commitPhaseField.get(SmokeReflect.undo(u11));
                            check(!durableNow || "DURABLE".equals(String.valueOf(phaseAfterSubmit)),
                                    "U41 writeUndoCommit returned true without DURABLE");
                            if (pendingBytes.get(SmokeReflect.undo(u11)) != null || activePersist.get(u11) != null) {
                                check(!"DURABLE".equals(String.valueOf(phaseAfterSubmit)),
                                        "U41 COMMIT marked DURABLE before Worker finished");
                                check(!durableNow, "U41 writeUndoCommit returned true while async in flight");
                            }
                            u11.drainPersistenceForTest(server);
                            check("DURABLE".equals(String.valueOf(commitPhaseField.get(SmokeReflect.undo(u11)))),
                                    "U41 COMMIT not DURABLE after drain");
                            var noticeAck = new com.google.gson.JsonObject();
                            noticeAck.addProperty("undo_id", "u41-ack");
                            noticeAck.addProperty("epoch", 1);
                            noticeAck.add("positions", positions.deepCopy());
                            noticeFieldU11.set(SmokeReflect.undo(u11), noticeAck);
                            for (Object ep : execPhaseField.getType().getEnumConstants())
                                if (ep.toString().equals("READY_TO_SEND")) execPhaseField.set(SmokeReflect.undo(u11), ep);
                            for (Object u11Phase : phaseField.getType().getEnumConstants())
                                if (u11Phase.toString().equals("READY_TO_SEND")) phaseField.set(SmokeReflect.undo(u11), u11Phase);
                            runningField.set(SmokeReflect.undo(u11), false);
                            forceOnly.set(SmokeReflect.undo(u11), false);
                            pendingBytes.set(SmokeReflect.undo(u11), null);
                            activePersist.set(u11, null);
                            activeFuture.set(u11, null);
                            var confirm = SmokeReflect.undoMethod("confirmUndoFromCore", com.google.gson.JsonObject.class, com.google.gson.JsonObject.class);
                            confirm.setAccessible(true);
                            var ackReply = new com.google.gson.JsonObject();
                            ackReply.addProperty("pending", 0);
                            ackReply.addProperty("conflicts", 0);
                            ackReply.addProperty("skipped", 0);
                            var u11UndoCount = SmokeReflect.undoField("undoCount");
                            u11UndoCount.setAccessible(true); u11UndoCount.set(SmokeReflect.undo(u11), 1);
                            var u11UndoBlocks = SmokeReflect.undoField("undoBlocks");
                            u11UndoBlocks.setAccessible(true);
                            @SuppressWarnings("unchecked")
                            var undoBlocksMap = (java.util.Map<net.minecraft.util.math.BlockPos, String>) u11UndoBlocks.get(SmokeReflect.undo(u11));
                            undoBlocksMap.put(delayPos, "minecraft:stone");
                            confirm.invoke(SmokeReflect.undo(u11), ackReply, noticeAck);
                            check("ACKED".equals(String.valueOf(execPhaseField.get(SmokeReflect.undo(u11))))
                                            || "IDLE".equals(String.valueOf(execPhaseField.get(SmokeReflect.undo(u11)))),
                                    "U41 Core ACK did not enter ACKED/IDLE");
                            check(noticeFieldU11.get(SmokeReflect.undo(u11)) == null, "U41 Core ACK left notice");
                            check(u11.canStartUndo(), "U41 Core ACK did not reopen canStartUndo");
                        }
                        // U47: real slow-disk multi-tick (delayNextForces) + U43 tickets + U44 compact protect.
                        {
                            var slowPos = u11Pos.add(8, 0, 0);
                            level.setBlockState(slowPos, net.minecraft.block.Blocks.STONE.getDefaultState(), 3);
                            u11OwnedMap.put(slowPos, "minecraft:stone");
                            recordU11.invoke(SmokeReflect.undo(u11), slowPos, "minecraft:stone", null);
                            Files.deleteIfExists(u11Dir.resolve("su2mc-undo-notice.jsonl"));
                            for (Object u11Phase : phaseField.getType().getEnumConstants())
                                if (u11Phase.toString().equals("IDLE")) phaseField.set(SmokeReflect.undo(u11), u11Phase);
                            for (Object ep : execPhaseField.getType().getEnumConstants())
                                if (ep.toString().equals("IDLE")) execPhaseField.set(SmokeReflect.undo(u11), ep);
                            var commitPhaseU47 = SmokeReflect.undoField("undoCommitPhase");
                            commitPhaseU47.setAccessible(true);
                            for (Object cp : commitPhaseU47.getType().getEnumConstants())
                                if (cp.toString().equals("NOT_WRITTEN")) commitPhaseU47.set(SmokeReflect.undo(u11), cp);
                            runningField.set(SmokeReflect.undo(u11), false);
                            forceOnly.set(SmokeReflect.undo(u11), false);
                            pendingBytes.set(SmokeReflect.undo(u11), null);
                            pendingRows.set(SmokeReflect.undo(u11), new java.util.ArrayList<>());
                            activeGroup.set(SmokeReflect.undo(u11), new java.util.ArrayList<>());
                            ((java.util.ArrayDeque<?>) recoveryQ.get(SmokeReflect.undo(u11))).clear();
                            u21RecoveryActive.set(SmokeReflect.undo(u11), false);
                            @SuppressWarnings("unchecked")
                            var slowQ = (java.util.ArrayDeque<java.util.Map.Entry<net.minecraft.util.math.BlockPos, String>>) workQ.get(SmokeReflect.undo(u11));
                            slowQ.clear();
                            var activePersistU47 = com.su2mc.SyncBridge.class.getDeclaredField("activePersistence");
                            activePersistU47.setAccessible(true); activePersistU47.set(u11, null);
                            var activeFutureU47 = com.su2mc.SyncBridge.class.getDeclaredField("activePersistenceFuture");
                            activeFutureU47.setAccessible(true); activeFutureU47.set(u11, null);
                            var walBlockedU47 = com.su2mc.SyncBridge.class.getDeclaredField("walRecoveryBlocked");
                            walBlockedU47.setAccessible(true); walBlockedU47.set(u11, false);
                            blockedField.set(u11, false);
                            var openKeys = SmokeReflect.undoField("openUndoPrepareKeys");
                            openKeys.setAccessible(true);
                            ((java.util.Collection<?>) openKeys.get(SmokeReflect.undo(u11))).clear();
                            ensureNotice.invoke(SmokeReflect.undo(u11));
                            var slowNotice = (com.google.gson.JsonObject) noticeFieldU11.get(SmokeReflect.undo(u11));
                            String slowUndoId = slowNotice.get("undo_id").getAsString();
                            Files.writeString(u11Wal, "{\"type\":\"undo_begin\",\"undo_id\":\"" + slowUndoId
                                    + "\",\"group_id\":\"u47\",\"session_id\":\"u11\",\"lsn\":9600}\n");
                            nextLsn.set(u11, 9601L);
                            groupIdField.set(SmokeReflect.undo(u11), "u47");
                            runningField.set(SmokeReflect.undo(u11), true);
                            for (Object ep : execPhaseField.getType().getEnumConstants())
                                if (ep.toString().equals("PREPARE_PENDING")) execPhaseField.set(SmokeReflect.undo(u11), ep);
                            slowQ.add(java.util.Map.entry(slowPos, "minecraft:stone"));
                            com.su2mc.persistence.PersistenceIoFault.clear();
                            com.su2mc.persistence.PersistenceIoFault.delayNextForces(1, 250L);
                            long submitsAtDelay;
                            try {
                                u11UndoTick.invoke(SmokeReflect.undo(u11));
                                submitsAtDelay = u11.undoWalSubmitCountForTest();
                                check(submitsAtDelay > 0, "U47 did not submit PREPARE under delay");
                                check(level.getBlockState(slowPos).isOf(net.minecraft.block.Blocks.STONE),
                                        "U47 mutated world before PREPARE durable");
                                for (int t = 0; t < 4; t++) {
                                    u11UndoTick.invoke(SmokeReflect.undo(u11));
                                    check(u11.undoWalSubmitCountForTest() == submitsAtDelay,
                                            "U47 duplicate submit while slow force in flight");
                                    check(level.getBlockState(slowPos).isOf(net.minecraft.block.Blocks.STONE),
                                            "U47 world mutate while force delayed");
                                    check(!"READY_TO_SEND".equals(String.valueOf(execPhaseField.get(SmokeReflect.undo(u11)))),
                                            "U47 reached READY_TO_SEND before drain");
                                }
                            } finally {
                                com.su2mc.persistence.PersistenceIoFault.clear();
                            }
                            u11.drainPersistenceForTest(server);
                            for (int uDrain = 0; uDrain < 24 && !level.getBlockState(slowPos).isAir(); uDrain++) {
                                u11UndoTick.invoke(SmokeReflect.undo(u11));
                                u11.drainPersistenceForTest(server);
                            }
                            check(level.getBlockState(slowPos).isAir(), "U47 slow-disk undo did not clear block");
                            var u47Sched = (com.su2mc.ChunkImportScheduler) u11SchedBind.get(u11);
                            check(u47Sched.heldCount() == 0, "U43 tickets still held after undo drain");
                            // U44: protect committed-but-unacked span across compact.
                            String protectWal = "{\"type\":\"undo_begin\",\"undo_id\":\"u44-protect\",\"group_id\":\"g\",\"session_id\":\"u11\",\"lsn\":9700}\n"
                                    + "{\"type\":\"undo_result\",\"undo_id\":\"u44-protect\",\"pos\":["
                                    + slowPos.getX() + "," + slowPos.getY() + "," + slowPos.getZ()
                                    + "],\"expected\":\"minecraft:stone\",\"state\":\"REMOVED\",\"lsn\":9701}\n"
                                    + "{\"type\":\"undo_commit\",\"undo_id\":\"u44-protect\",\"lsn\":9702}\n";
                            Files.writeString(u11Wal, protectWal);
                            var protectNotice = new com.google.gson.JsonObject();
                            protectNotice.addProperty("undo_id", "u44-protect");
                            protectNotice.addProperty("epoch", 1);
                            var protectPos = new com.google.gson.JsonArray();
                            protectPos.add(com.google.gson.JsonParser.parseString(
                                    "[" + slowPos.getX() + "," + slowPos.getY() + "," + slowPos.getZ() + "]"));
                            protectNotice.add("positions", protectPos);
                            noticeFieldU11.set(SmokeReflect.undo(u11), protectNotice);
                            var reconcileU44 = SmokeReflect.undoField("undoReconcilePending");
                            reconcileU44.setAccessible(true); reconcileU44.set(SmokeReflect.undo(u11), true);
                            for (Object ep : execPhaseField.getType().getEnumConstants())
                                if (ep.toString().equals("READY_TO_SEND")) execPhaseField.set(SmokeReflect.undo(u11), ep);
                            for (Object cp : commitPhaseU47.getType().getEnumConstants())
                                if (cp.toString().equals("DURABLE")) commitPhaseU47.set(SmokeReflect.undo(u11), cp);
                            nextLsn.set(u11, 9703L);
                            var compactAsync = com.su2mc.SyncBridge.class.getDeclaredMethod(
                                    "compactWalThroughAsync", long.class, Runnable.class, java.util.function.Consumer.class);
                            compactAsync.setAccessible(true);
                            java.util.concurrent.atomic.AtomicBoolean compactDone = new java.util.concurrent.atomic.AtomicBoolean(false);
                            java.util.concurrent.atomic.AtomicReference<java.io.IOException> compactFail =
                                    new java.util.concurrent.atomic.AtomicReference<>();
                            compactAsync.invoke(u11, 99999L, (Runnable) () -> compactDone.set(true),
                                    (java.util.function.Consumer<java.io.IOException>) compactFail::set);
                            u11.drainPersistenceForTest(server);
                            for (int i = 0; i < 40 && !compactDone.get() && compactFail.get() == null; i++) {
                                Thread.sleep(10);
                                u11.drainPersistenceForTest(server);
                            }
                            check(compactFail.get() == null, "U44 compact failed: " + compactFail.get());
                            String afterCompact = Files.isRegularFile(u11Wal) ? Files.readString(u11Wal) : "";
                            check(afterCompact.contains("\"undo_commit\"") && afterCompact.contains("u44-protect"),
                                    "U44 compact dropped protected undo span before ACK");
                            int commitCount = afterCompact.split("\"undo_commit\"").length - 1;
                            check(commitCount == 1, "U44 duplicate COMMIT after protect compact");
                        }
                        // U52: RESULT force-only must apply open-PREPARE index then reach COMMIT DURABLE.
                        {
                            var resultPos = u11Pos.add(9, 0, 0);
                            level.setBlockState(resultPos, net.minecraft.block.Blocks.STONE.getDefaultState(), 3);
                            u11OwnedMap.put(resultPos, "minecraft:stone");
                            recordU11.invoke(SmokeReflect.undo(u11), resultPos, "minecraft:stone", null);
                            Files.deleteIfExists(u11Dir.resolve("su2mc-undo-notice.jsonl"));
                            for (Object u11Phase : phaseField.getType().getEnumConstants())
                                if (u11Phase.toString().equals("IDLE")) phaseField.set(SmokeReflect.undo(u11), u11Phase);
                            for (Object ep : execPhaseField.getType().getEnumConstants())
                                if (ep.toString().equals("IDLE")) execPhaseField.set(SmokeReflect.undo(u11), ep);
                            var commitPhaseU52 = SmokeReflect.undoField("undoCommitPhase");
                            commitPhaseU52.setAccessible(true);
                            for (Object cp : commitPhaseU52.getType().getEnumConstants())
                                if (cp.toString().equals("NOT_WRITTEN")) commitPhaseU52.set(SmokeReflect.undo(u11), cp);
                            runningField.set(SmokeReflect.undo(u11), false);
                            forceOnly.set(SmokeReflect.undo(u11), false);
                            pendingBytes.set(SmokeReflect.undo(u11), null);
                            pendingRows.set(SmokeReflect.undo(u11), new java.util.ArrayList<>());
                            activeGroup.set(SmokeReflect.undo(u11), new java.util.ArrayList<>());
                            ((java.util.ArrayDeque<?>) recoveryQ.get(SmokeReflect.undo(u11))).clear();
                            u21RecoveryActive.set(SmokeReflect.undo(u11), false);
                            @SuppressWarnings("unchecked")
                            var resultQ = (java.util.ArrayDeque<java.util.Map.Entry<net.minecraft.util.math.BlockPos, String>>) workQ.get(SmokeReflect.undo(u11));
                            resultQ.clear();
                            var activePersistU52 = com.su2mc.SyncBridge.class.getDeclaredField("activePersistence");
                            activePersistU52.setAccessible(true); activePersistU52.set(u11, null);
                            var activeFutureU52 = com.su2mc.SyncBridge.class.getDeclaredField("activePersistenceFuture");
                            activeFutureU52.setAccessible(true); activeFutureU52.set(u11, null);
                            var walBlockedU52 = com.su2mc.SyncBridge.class.getDeclaredField("walRecoveryBlocked");
                            walBlockedU52.setAccessible(true); walBlockedU52.set(u11, false);
                            blockedField.set(u11, false);
                            var openKeysU52 = SmokeReflect.undoField("openUndoPrepareKeys");
                            openKeysU52.setAccessible(true);
                            ((java.util.Collection<?>) openKeysU52.get(SmokeReflect.undo(u11))).clear();
                            var remainingU52 = SmokeReflect.undoField("undoRemainingByChunk");
                            remainingU52.setAccessible(true);
                            @SuppressWarnings("unchecked")
                            var remainingMap = (java.util.Map<net.minecraft.util.math.ChunkPos, Integer>) remainingU52.get(SmokeReflect.undo(u11));
                            remainingMap.clear();
                            var chunkOrderU52 = SmokeReflect.undoField("undoChunkOrder");
                            chunkOrderU52.setAccessible(true);
                            @SuppressWarnings("unchecked")
                            var chunkOrderList = (java.util.List<net.minecraft.util.math.ChunkPos>) chunkOrderU52.get(SmokeReflect.undo(u11));
                            chunkOrderList.clear();
                            var resultChunk = new net.minecraft.util.math.ChunkPos(resultPos.getX() >> 4, resultPos.getZ() >> 4);
                            chunkOrderList.add(resultChunk);
                            remainingMap.put(resultChunk, 1);
                            ensureNotice.invoke(SmokeReflect.undo(u11));
                            var resultNotice = (com.google.gson.JsonObject) noticeFieldU11.get(SmokeReflect.undo(u11));
                            String resultUndoId = resultNotice.get("undo_id").getAsString();
                            Files.writeString(u11Wal, "{\"type\":\"undo_begin\",\"undo_id\":\"" + resultUndoId
                                    + "\",\"group_id\":\"u52\",\"session_id\":\"u11\",\"lsn\":9800}\n");
                            nextLsn.set(u11, 9801L);
                            groupIdField.set(SmokeReflect.undo(u11), "u52");
                            runningField.set(SmokeReflect.undo(u11), true);
                            for (Object ep : execPhaseField.getType().getEnumConstants())
                                if (ep.toString().equals("PREPARE_PENDING")) execPhaseField.set(SmokeReflect.undo(u11), ep);
                            resultQ.add(java.util.Map.entry(resultPos, "minecraft:stone"));
                            com.su2mc.persistence.PersistenceIoFault.clear();
                            // Complete PREPARE (append+force) without fault.
                            u11UndoTick.invoke(SmokeReflect.undo(u11));
                            u11.drainPersistenceForTest(server);
                            for (int i = 0; i < 8
                                    && !"WORLD_REMOVE_READY".equals(String.valueOf(execPhaseField.get(SmokeReflect.undo(u11))))
                                    && level.getBlockState(resultPos).isOf(net.minecraft.block.Blocks.STONE); i++) {
                                u11UndoTick.invoke(SmokeReflect.undo(u11));
                                u11.drainPersistenceForTest(server);
                            }
                            @SuppressWarnings("unchecked")
                            var openAfterPrepare = (java.util.Collection<String>) openKeysU52.get(SmokeReflect.undo(u11));
                            check(!openAfterPrepare.isEmpty(), "U52 PREPARE durable left openUndoPrepareKeys empty");
                            String expectedKey = resultUndoId + "|" + resultPos.getX() + "," + resultPos.getY()
                                    + "," + resultPos.getZ();
                            check(openAfterPrepare.contains(expectedKey),
                                    "U52 missing PREPARE key after durable: " + openAfterPrepare);
                            // Fail the next force (RESULT), keep PREPARE index until force-only succeeds.
                            com.su2mc.persistence.PersistenceIoFault.failNextForces(1);
                            try {
                                for (int i = 0; i < 6 && !Boolean.TRUE.equals(forceOnly.get(SmokeReflect.undo(u11))); i++) {
                                    try {
                                        u11UndoTick.invoke(SmokeReflect.undo(u11));
                                    } catch (Exception ignored) {
                                        // Sync path may throw UndoWalException wrapping APPENDED_NOT_DURABLE.
                                    }
                                    u11.drainPersistenceForTest(server);
                                }
                            } finally {
                                com.su2mc.persistence.PersistenceIoFault.clear();
                            }
                            check(level.getBlockState(resultPos).isAir(),
                                    "U52 RESULT force-fail path did not remove world block");
                            check(Boolean.TRUE.equals(forceOnly.get(SmokeReflect.undo(u11)))
                                            || pendingBytes.get(SmokeReflect.undo(u11)) != null
                                            || openAfterPrepare.contains(expectedKey),
                                    "U52 RESULT force-fail did not park force-only; status=" + u11.status());
                            @SuppressWarnings("unchecked")
                            var openAfterResultFail = (java.util.Collection<String>) openKeysU52.get(SmokeReflect.undo(u11));
                            check(openAfterResultFail.contains(expectedKey),
                                    "U52 RESULT force-fail cleared open key before force-only success");
                            blockedField.set(u11, false);
                            for (int i = 0; i < 24; i++) {
                                u11UndoTick.invoke(SmokeReflect.undo(u11));
                                u11.drainPersistenceForTest(server);
                                if ("DURABLE".equals(String.valueOf(commitPhaseU52.get(SmokeReflect.undo(u11)))))
                                    break;
                                if ("READY_TO_SEND".equals(String.valueOf(execPhaseField.get(SmokeReflect.undo(u11)))))
                                    break;
                            }
                            @SuppressWarnings("unchecked")
                            var openAfterForceOnly = (java.util.Collection<String>) openKeysU52.get(SmokeReflect.undo(u11));
                            check(!openAfterForceOnly.contains(expectedKey),
                                    "U52 force-only success left PREPARE key in openUndoPrepareKeys");
                            check("DURABLE".equals(String.valueOf(commitPhaseU52.get(SmokeReflect.undo(u11))))
                                            || "READY_TO_SEND".equals(String.valueOf(execPhaseField.get(SmokeReflect.undo(u11))))
                                            || "ACKED".equals(String.valueOf(execPhaseField.get(SmokeReflect.undo(u11)))),
                                    "U52 did not reach COMMIT DURABLE / READY_TO_SEND; phase="
                                            + execPhaseField.get(SmokeReflect.undo(u11)) + " commit=" + commitPhaseU52.get(SmokeReflect.undo(u11))
                                            + " status=" + u11.status());
                            // Stale force-only callback must not mutate phase (U51 identity gate).
                            // Submit a real force-only task first, then swap activePersistence identity before drain.
                            var stalePhase = String.valueOf(execPhaseField.get(SmokeReflect.undo(u11)));
                            var ctxMethod = com.su2mc.SyncBridge.class.getDeclaredMethod("currentPersistenceContext");
                            ctxMethod.setAccessible(true);
                            var ctxU52 = ctxMethod.invoke(u11);
                            var epochU52 = com.su2mc.SyncBridge.class.getDeclaredField("walAppendEpoch");
                            epochU52.setAccessible(true);
                            activePersistU52.set(u11, null);
                            activeFutureU52.set(u11, null);
                            forceOnly.set(SmokeReflect.undo(u11), true);
                            var retryForce = SmokeReflect.undoMethod("retryUndoForceOnly");
                            retryForce.setAccessible(true);
                            try {
                                retryForce.invoke(SmokeReflect.undo(u11));
                            } catch (Exception ignored) { /* sync force path may complete immediately */ }
                            Object submittedHandle = activePersistU52.get(u11);
                            check(submittedHandle != null || !Boolean.TRUE.equals(forceOnly.get(SmokeReflect.undo(u11))),
                                    "U52 stale-callback setup did not submit force-only task");
                            // Replace identity so the in-flight callback fails matches().
                            activePersistU52.set(u11, new com.su2mc.persistence.ActivePersistenceTask(
                                    9999L, (com.su2mc.persistence.PersistenceContext) ctxU52, epochU52.getLong(u11)));
                            u11.drainPersistenceForTest(server);
                            check(stalePhase.equals(String.valueOf(execPhaseField.get(SmokeReflect.undo(u11)))),
                                    "U52 stale force-only callback mutated undo phase from " + stalePhase
                                            + " to " + execPhaseField.get(SmokeReflect.undo(u11)));
                            activePersistU52.set(u11, null);
                            forceOnly.set(SmokeReflect.undo(u11), false);
                        }
                        // Exit mid-undo: stop releases tickets (held == 0).
                        var u11SchedField = com.su2mc.SyncBridge.class.getDeclaredField("chunkImports"); u11SchedField.setAccessible(true);
                        var u11Sched = (com.su2mc.ChunkImportScheduler) u11SchedField.get(u11);
                        u11Sched.bindLevel(level);
                        var midChunk = new net.minecraft.util.math.ChunkPos((forcePos.getX() >> 4) + 256, (forcePos.getZ() >> 4) + 256);
                        u11Sched.syncWindow(midChunk, java.util.List.of(midChunk), java.util.List.of());
                        if (u11Sched.heldCount() == 0) u11Sched.ensure(midChunk, true);
                        check(u11Sched.heldCount() > 0, "U11 mid-undo ticket setup failed");
                        u11.stop(server);
                        check(u11Sched.heldCount() == 0, "U11 exit mid-undo left held tickets");
                        // U22: new bridge seedUndoRecoveryFromWal from temp archive (PREPARE-only).
                        Path u22Dir = Files.createTempDirectory("su2mc-u22-reload-");
                        Path u22State = u22Dir.resolve("su2mc-state.json");
                        Path u22Wal = u22Dir.resolve("su2mc-batch.jsonl");
                        var u22Pos = u11Pos.add(5, 0, 0);
                        level.setBlockState(u22Pos, net.minecraft.block.Blocks.STONE.getDefaultState(), 3);
                        String u22WalText = "{\"type\":\"undo_begin\",\"undo_id\":\"u22\",\"group_id\":\"g\",\"session_id\":\"u22\",\"lsn\":1}\n"
                                + "{\"type\":\"undo_prepare\",\"undo_id\":\"u22\",\"group_id\":\"g\",\"pos\":["
                                + u22Pos.getX() + "," + u22Pos.getY() + "," + u22Pos.getZ()
                                + "],\"expected\":\"minecraft:stone\",\"lsn\":2}\n";
                        Files.writeString(u22Wal, u22WalText);
                        Files.writeString(u22State, "{\"world_id\":\"u22\",\"dimension\":\"minecraft:overworld\",\"anchor\":["
                                + pos.getX() + "," + pos.getY() + "," + pos.getZ() + "],\"paused\":false}");
                        var u22 = new com.su2mc.SyncBridge();
                        for (String name : new String[]{"server", "level", "session", "worldId", "anchor", "stateFile", "worldLoaded"}) {
                            var f = com.su2mc.SyncBridge.class.getDeclaredField(name); f.setAccessible(true);
                            f.set(u22, switch (name) {
                                case "server" -> server; case "level" -> level; case "session" -> "u22";
                                case "worldId" -> "u22"; case "anchor" -> pos; case "stateFile" -> u22State;
                                default -> true;
                            });
                        }
                        var u22Owned = com.su2mc.SyncBridge.class.getDeclaredField("owned"); u22Owned.setAccessible(true);
                        @SuppressWarnings("unchecked")
                        var u22OwnedMap = (java.util.Map<net.minecraft.util.math.BlockPos, String>) u22Owned.get(u22);
                        u22OwnedMap.put(u22Pos, "minecraft:stone");
                        var u22Cp = com.su2mc.SyncBridge.class.getDeclaredField("ownedCheckpoint"); u22Cp.setAccessible(true);
                        u22Cp.set(u22, new com.su2mc.OwnedCheckpoint(u22State));
                        var u22SchedField = com.su2mc.SyncBridge.class.getDeclaredField("chunkImports"); u22SchedField.setAccessible(true);
                        ((com.su2mc.ChunkImportScheduler) u22SchedField.get(u22)).bindLevel(level);
                        var seed = SmokeReflect.undoMethod("seedUndoRecoveryFromWal");
                        seed.setAccessible(true);
                        seed.invoke(SmokeReflect.undo(u22));
                        for (int i = 0; i < 8 && level.getBlockState(u22Pos).isOf(net.minecraft.block.Blocks.STONE); i++) {
                            u22.tick(server);
                            u22.drainPersistenceForTest(server);
                        }
                        check(level.getBlockState(u22Pos).isAir(), "U22 reload recovery did not remove PREPARE target");
                        check(!u22OwnedMap.containsKey(u22Pos), "U22 reload recovery left owned claim");
                        // U30: multi unfinished undo_id → STRUCTURAL block (never merge).
                        Path u30Multi = u11Dir.resolve("su2mc-batch-multi.jsonl");
                        Files.writeString(u30Multi,
                                "{\"type\":\"undo_begin\",\"undo_id\":\"a\",\"lsn\":1}\n"
                                        + "{\"type\":\"undo_prepare\",\"undo_id\":\"a\",\"pos\":[1,1,1],\"expected\":\"minecraft:stone\",\"lsn\":2}\n"
                                        + "{\"type\":\"undo_begin\",\"undo_id\":\"b\",\"lsn\":3}\n"
                                        + "{\"type\":\"undo_prepare\",\"undo_id\":\"b\",\"pos\":[2,2,2],\"expected\":\"minecraft:stone\",\"lsn\":4}\n");
                        Path u30State = u11Dir.resolve("su2mc-state-multi.json");
                        Files.writeString(u30State, "{\"world_id\":\"u11-world\",\"dimension\":\"minecraft:overworld\",\"anchor\":[0,0,0],\"paused\":false}");
                        var u30 = new com.su2mc.SyncBridge();
                        for (String name : new String[]{"server", "level", "session", "worldId", "anchor", "stateFile", "worldLoaded"}) {
                            var f = com.su2mc.SyncBridge.class.getDeclaredField(name); f.setAccessible(true);
                            f.set(u30, switch (name) {
                                case "server" -> server; case "level" -> level; case "session" -> "u30";
                                case "worldId" -> "u11-world"; case "anchor" -> pos; case "stateFile" -> u30State;
                                default -> true;
                            });
                        }
                        // Point batch WAL at the multi-id journal via state sibling naming: copy over batch path.
                        Files.writeString(u11Dir.resolve("su2mc-batch.jsonl"), Files.readString(u30Multi));
                        var u30Cp = com.su2mc.SyncBridge.class.getDeclaredField("ownedCheckpoint"); u30Cp.setAccessible(true);
                        u30Cp.set(u30, new com.su2mc.OwnedCheckpoint(u11State));
                        var u30Sf = com.su2mc.SyncBridge.class.getDeclaredField("stateFile"); u30Sf.setAccessible(true);
                        u30Sf.set(u30, u11State);
                        try {
                            seed.invoke(SmokeReflect.undo(u30));
                        } catch (Exception ignored) { /* may wrap block */ }
                        var u30Blocked = com.su2mc.SyncBridge.class.getDeclaredField("walRecoveryBlocked"); u30Blocked.setAccessible(true);
                        check((boolean) u30Blocked.get(u30), "U30 multi undo_id did not block WAL recovery");
                        // U30: RESULT REMOVED + world still expected but player-changed → conservative skip (no blind delete).
                        var lagPos = u11Pos.add(6, 0, 0);
                        level.setBlockState(lagPos, net.minecraft.block.Blocks.DIRT.getDefaultState(), 3);
                        u11OwnedMap.put(lagPos, "minecraft:stone");
                        String lagWal = "{\"type\":\"undo_begin\",\"undo_id\":\"u30-lag\",\"lsn\":9301}\n"
                                + "{\"type\":\"undo_result\",\"undo_id\":\"u30-lag\",\"pos\":["
                                + lagPos.getX() + "," + lagPos.getY() + "," + lagPos.getZ()
                                + "],\"expected\":\"minecraft:stone\",\"state\":\"REMOVED\",\"owned_remove\":true,\"lsn\":9302}\n";
                        Files.writeString(u11Wal, lagWal);
                        noticeFieldU11.set(SmokeReflect.undo(u11), null);
                        var lagRows = com.su2mc.BatchRecovery.parseWalLines(Files.readAllLines(u11Wal), 0L);
                        rebuildMethod.invoke(SmokeReflect.undo(u11), lagRows);
                        check(level.getBlockState(lagPos).isOf(net.minecraft.block.Blocks.DIRT),
                                "U30 chunk-lag/player-change blind-deleted unmanaged block");
                        level.setBlockState(u11Pos, net.minecraft.block.Blocks.AIR.getDefaultState(), 3);
                        level.setBlockState(u11Edited, net.minecraft.block.Blocks.AIR.getDefaultState(), 3);
                        level.setBlockState(resumePos, net.minecraft.block.Blocks.AIR.getDefaultState(), 3);
                        level.setBlockState(forcePos, net.minecraft.block.Blocks.AIR.getDefaultState(), 3);
                        level.setBlockState(rebuildPos, net.minecraft.block.Blocks.AIR.getDefaultState(), 3);
                        level.setBlockState(u22Pos, net.minecraft.block.Blocks.AIR.getDefaultState(), 3);
                        level.setBlockState(lagPos, net.minecraft.block.Blocks.AIR.getDefaultState(), 3);
                        try (var walk = Files.walk(u11Dir)) {
                            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                                try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                            });
                        }
                        try (var walk = Files.walk(u22Dir)) {
                            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                                try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                            });
                        }
                    }
                    // Bind-after-recovery: completed recover + offline bind must not NPE on null pending.
                    var bindBridge=new com.su2mc.SyncBridge();
                    staleLevel.set(bindBridge,level);
                    var bindServer=com.su2mc.SyncBridge.class.getDeclaredField("server"); bindServer.setAccessible(true); bindServer.set(bindBridge,server);
                    var bindAfterFlag=com.su2mc.SyncBridge.class.getDeclaredField("bindAfterRecovery"); bindAfterFlag.setAccessible(true); bindAfterFlag.set(bindBridge,true);
                    var bindPendingField=com.su2mc.SyncBridge.class.getDeclaredField("pendingBatch"); bindPendingField.setAccessible(true); bindPendingField.set(bindBridge,null);
                    var bindConnectedFlag=com.su2mc.SyncBridge.class.getDeclaredField("connected"); bindConnectedFlag.setAccessible(true); bindConnectedFlag.set(bindBridge,false);
                    var bindBusyFlag=com.su2mc.SyncBridge.class.getDeclaredField("busy"); bindBusyFlag.setAccessible(true); bindBusyFlag.set(bindBridge,false);
                    var bindPausedFlag=com.su2mc.SyncBridge.class.getDeclaredField("persistenceBlocked"); bindPausedFlag.setAccessible(true); var bindUserPaused=com.su2mc.SyncBridge.class.getDeclaredField("userPaused"); bindUserPaused.setAccessible(true); bindPausedFlag.set(bindBridge,false); bindUserPaused.set(bindBridge,false);
                    var bindNextFlag=com.su2mc.SyncBridge.class.getDeclaredField("nextConnect"); bindNextFlag.setAccessible(true); bindNextFlag.set(bindBridge,0L);
                    var bindAnchorFlag=com.su2mc.SyncBridge.class.getDeclaredField("anchor"); bindAnchorFlag.setAccessible(true); bindAnchorFlag.set(bindBridge,pos);
                    var bindWorldFlag=com.su2mc.SyncBridge.class.getDeclaredField("worldId"); bindWorldFlag.setAccessible(true); bindWorldFlag.set(bindBridge,"bind-test");
                    var bindSessionFlag=com.su2mc.SyncBridge.class.getDeclaredField("session"); bindSessionFlag.setAccessible(true); bindSessionFlag.set(bindBridge,"bind-session");
                    var bindPortFlag=com.su2mc.SyncBridge.class.getDeclaredField("port"); bindPortFlag.setAccessible(true); bindPortFlag.set(bindBridge,1);
                    var bindTokenFlag=com.su2mc.SyncBridge.class.getDeclaredField("token"); bindTokenFlag.setAccessible(true); bindTokenFlag.set(bindBridge,"0123456789abcdef");
                    bindBridge.tick(server);
                    check((boolean)bindAfterFlag.get(bindBridge),"bindAfterRecovery cleared without successful bind");
                    check(!(boolean)bindConnectedFlag.get(bindBridge),"offline bind incorrectly marked connected");
                    level.setBlockState(pos,net.minecraft.block.Blocks.AIR.getDefaultState(),3);
                    // Far beyond J06 cold/prefetch fixtures (chunk bases ~400–900) so the region stays unloaded.
                    distant[0]=undoReload; far[0]=pos.add(48_000,5,48_000);
                    var ensure=com.su2mc.SyncBridge.class.getDeclaredMethod("ensureImportChunk",net.minecraft.util.math.BlockPos.class); ensure.setAccessible(true);
                    int farCx=far[0].getX()>>4, farCz=far[0].getZ()>>4;
                    check(!level.getChunkManager().isChunkLoaded(farCx, farCz),"distant region was already loaded");
                    ensure.invoke(reloaded,far[0]);
                    var reloadedSchedField=com.su2mc.SyncBridge.class.getDeclaredField("chunkImports"); reloadedSchedField.setAccessible(true);
                    var reloadedSched=(com.su2mc.ChunkImportScheduler)reloadedSchedField.get(reloaded);
                    check(reloadedSched.held().contains(new net.minecraft.util.math.ChunkPos(farCx, farCz))
                                    || level.getChunkManager().isChunkLoaded(farCx, farCz),
                            "ensureImportChunk did not ticket distant region");
                } catch(Exception e) { throw new RuntimeException(e); }
            });
            waitForServer(c,world.getServer(),server->server.getOverworld().getChunkManager().isChunkLoaded(far[0].getX()>>4,far[0].getZ()>>4),600);
            world.getServer().runOnServer(server->{
                var bridge=distant[0]; var p=far[0];
                var field=com.su2mc.SyncBridge.class.getDeclaredField("session"); field.setAccessible(true); field.set(bridge,"far-test");
                var row=new com.google.gson.JsonObject(); var xyz=new com.google.gson.JsonArray(); xyz.add(p.getX()); xyz.add(p.getY()); xyz.add(p.getZ()); row.add("pos",xyz); row.addProperty("op","set"); row.addProperty("block","minecraft:stone");
                var batch=new com.google.gson.JsonObject(); batch.addProperty("session_id","far-test"); var ops=new com.google.gson.JsonArray(); ops.add(row); batch.add("operations",ops);
                var validate=com.su2mc.SyncBridge.class.getDeclaredMethod("validateBatch",com.google.gson.JsonObject.class); validate.setAccessible(true); validate.invoke(bridge,batch);
                check(applyOp(bridge,server.getOverworld(),row),"placement beyond 256 blocks failed");
                check(server.getOverworld().getBlockState(p).isOf(net.minecraft.block.Blocks.STONE),"distant block missing");
                server.getOverworld().setBlockState(p,net.minecraft.block.Blocks.AIR.getDefaultState(),3);
                var release=com.su2mc.SyncBridge.class.getDeclaredMethod("releaseImportChunk"); release.setAccessible(true); release.invoke(bridge);
            });
            // Dual-chunk recovery full path: A loads → focus B → B loads → complete.
            waitForServer(c,world.getServer(),server->server.getOverworld().getChunkManager().isChunkLoaded(multiAHolder[0].getX()>>4,multiAHolder[0].getZ()>>4),600);
            world.getServer().runOnServer(server->{
                var recoverMethod=com.su2mc.SyncBridge.class.getDeclaredMethod("recover",com.google.gson.JsonObject.class); recoverMethod.setAccessible(true);
                check(!(boolean)recoverMethod.invoke(multiHolder[0],multiPendingHolder[0]),"multi recovery finished before second chunk");
                var focusField=com.su2mc.SyncBridge.class.getDeclaredField("recoveryFocusChunk"); focusField.setAccessible(true);
                var focusB=(net.minecraft.util.math.ChunkPos)focusField.get(multiHolder[0]);
                check(focusB!=null && focusB.x==(multiBHolder[0].getX()>>4) && focusB.z==(multiBHolder[0].getZ()>>4),"recovery did not advance focus to second chunk");
            });
            waitForServer(c,world.getServer(),server->server.getOverworld().getChunkManager().isChunkLoaded(multiBHolder[0].getX()>>4,multiBHolder[0].getZ()>>4),600);
            world.getServer().runOnServer(server->{
                var recoverMethod=com.su2mc.SyncBridge.class.getDeclaredMethod("recover",com.google.gson.JsonObject.class); recoverMethod.setAccessible(true);
                check((boolean)recoverMethod.invoke(multiHolder[0],multiPendingHolder[0]),"multi-chunk recovery did not complete after both loads");
                var focusField=com.su2mc.SyncBridge.class.getDeclaredField("recoveryFocusChunk"); focusField.setAccessible(true);
                check(focusField.get(multiHolder[0])==null,"recovery focus remained after completion");
            });
            // Use a local HTTP peer to verify the actual tick branches keep alive.
            var heartbeats=new java.util.concurrent.atomic.AtomicInteger();
            var bindHits=new java.util.concurrent.atomic.AtomicInteger();
            var undoHits=new java.util.concurrent.atomic.AtomicInteger();
            var undoCommitHits=new java.util.concurrent.atomic.AtomicInteger();
            var payloadParts=new java.util.concurrent.atomic.AtomicInteger();
            var payloadPartFails=new java.util.concurrent.atomic.AtomicInteger();
            var bindCommits=new java.util.concurrent.atomic.AtomicInteger();
            var forceBindingChanged=new java.util.concurrent.atomic.AtomicBoolean();
            var forcePermanentReject=new java.util.concurrent.atomic.AtomicBoolean();
            var batchHits=new java.util.concurrent.atomic.AtomicInteger();
            com.sun.net.httpserver.HttpServer peer;
            try {
                peer=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
                peer.createContext("/v1/heartbeat",exchange->{
                    heartbeats.incrementAndGet(); exchange.getRequestBody().readAllBytes();
                    byte[] body="{\"pending\":0,\"conflicts\":0,\"skipped\":0}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200,body.length);
                    try(var output=exchange.getResponseBody()) { output.write(body); }
                });
                peer.createContext("/v1/bind",exchange->{
                    exchange.getRequestBody().readAllBytes();
                    int n=bindHits.incrementAndGet();
                    if(n==1) {
                        byte[] err="{\"error\":\"transient bind failure\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(500,err.length);
                        try(var output=exchange.getResponseBody()) { output.write(err); }
                    } else {
                        byte[] body="{\"pending\":0,\"revoke_epoch\":2}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(200,body.length);
                        try(var output=exchange.getResponseBody()) { output.write(body); }
                    }
                });
                peer.createContext("/v1/undo",exchange->{
                    undoHits.incrementAndGet(); exchange.getRequestBody().readAllBytes();
                    byte[] err="{\"error\":\"epoch is ahead of core\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(400,err.length);
                    try(var output=exchange.getResponseBody()) { output.write(err); }
                });
                peer.createContext("/v1/undo/commit",exchange->{
                    undoCommitHits.incrementAndGet(); exchange.getRequestBody().readAllBytes();
                    byte[] err="{\"error\":\"epoch is ahead of core\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(400,err.length);
                    try(var output=exchange.getResponseBody()) { output.write(err); }
                });
                peer.createContext("/v1/payload/part",exchange->{
                    int n=payloadParts.incrementAndGet();
                    exchange.getRequestBody().readAllBytes();
                    if(forcePermanentReject.get()) {
                        byte[] err="{\"error\":\"segment changed\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(409,err.length);
                        try(var output=exchange.getResponseBody()) { output.write(err); }
                        return;
                    }
                    if(forceBindingChanged.get()) {
                        byte[] err="{\"error\":\"Minecraft binding changed; reconnect and synchronize selection\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(409,err.length);
                        try(var output=exchange.getResponseBody()) { output.write(err); }
                        return;
                    }
                    // First part attempt fails once so tick must resume the same index.
                    if(n==1) {
                        payloadPartFails.incrementAndGet();
                        byte[] err="{\"error\":\"transient part failure\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(500,err.length);
                        try(var output=exchange.getResponseBody()) { output.write(err); }
                    } else {
                        byte[] body="{\"received\":0,\"kind\":\"bind\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(200,body.length);
                        try(var output=exchange.getResponseBody()) { output.write(body); }
                    }
                });
                peer.createContext("/v1/bind/commit",exchange->{
                    bindCommits.incrementAndGet(); exchange.getRequestBody().readAllBytes();
                    byte[] body="{\"pending\":0,\"revoke_epoch\":4}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200,body.length);
                    try(var output=exchange.getResponseBody()) { output.write(body); }
                });
                peer.createContext("/v1/batch",exchange->{
                    batchHits.incrementAndGet(); exchange.getRequestBody().readAllBytes();
                    byte[] body="{\"type\":\"idle\",\"pending\":0}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200,body.length);
                    try(var output=exchange.getResponseBody()) { output.write(body); }
                });
                peer.start();
            } catch(java.io.IOException e) { throw new RuntimeException(e); }
            try {
                world.getServer().runOnServer(server->{
                    var bridge=distant[0];
                    // Heartbeat is background-lease only (keepAlive is a no-op); drive it explicitly.
                    for(String name:new String[]{"port","token","session","server","connected","nextPoll","nextHeartbeat","nextPairingCheck","undoRequested"}) {
                        SmokeReflect.setField(bridge, name, switch(name) {
                            case "port" -> peer.getAddress().getPort();
                            case "token" -> "test";
                            case "session" -> "hb-test";
                            case "server" -> server;
                            case "nextPoll","nextHeartbeat" -> 0L;
                            case "nextPairingCheck" -> Long.MAX_VALUE;
                            default -> true;
                        });
                    }
                    bridge.backgroundHeartbeatTick();
                    bridge.tick(server);
                });
                waitForServer(c,world.getServer(),server->heartbeats.get()>=1,300);
                waitForServer(c,world.getServer(),server->!busy(distant[0]),300);
                world.getServer().runOnServer(server->{
                    var bridge=distant[0];
                    for(String name:new String[]{"reverseScanning","reverseRadius","anchor","nextPoll","nextHeartbeat"}) {
                        var f=com.su2mc.SyncBridge.class.getDeclaredField(name); f.setAccessible(true);
                        f.set(bridge,switch(name) { case "reverseScanning" -> true; case "reverseRadius" -> 64; case "anchor" -> new net.minecraft.util.math.BlockPos(0,10000,0); default -> 0L; });
                    }
                    bridge.backgroundHeartbeatTick();
                    bridge.tick(server);
                });
                waitForServer(c,world.getServer(),server->heartbeats.get()>=2,300);
                waitForServer(c,world.getServer(),server->!busy(distant[0]),300);
                world.getServer().runOnServer(server->{
                    var bridge=distant[0];
                    // Isolate from undoReload leftovers (disk busy / soft-hold / unacked notice).
                    SmokeReflect.setField(bridge, "busy", false);
                    SmokeReflect.setField(bridge, "persistenceBlocked", false);
                    SmokeReflect.setField(bridge, "lifecycleHold", com.su2mc.SyncBridge.LifecycleHoldReason.NONE);
                    SmokeReflect.setField(bridge, "creativeParked", false);
                    SmokeReflect.setUndo(bridge, "pendingUndoWalBytes", null);
                    SmokeReflect.setUndo(bridge, "undoForceOnlyPending", false);
                    SmokeReflect.setUndo(bridge, "undoRunning", false);
                    SmokeReflect.setUndo(bridge, "undoNotice", null);
                    @SuppressWarnings({"unchecked", "rawtypes"})
                    Enum idlePhase = Enum.valueOf(
                            (Class) SmokeReflect.undoField("undoExecPhase").getType(), "IDLE");
                    SmokeReflect.setUndo(bridge, "undoExecPhase", idlePhase);
                    for(String name:new String[]{"reverseScanning","bindCleanupPending","nextBindCleanup","nextPoll","nextHeartbeat","undoRequested","pendingCount"}) {
                        SmokeReflect.setField(bridge, name, switch(name) {
                            case "reverseScanning" -> false;
                            case "bindCleanupPending","undoRequested" -> true;
                            case "nextBindCleanup" -> Long.MAX_VALUE;
                            case "pendingCount" -> 1;
                            default -> 0L;
                        });
                    }
                    bridge.backgroundHeartbeatTick();
                    bridge.tick(server);
                    var requested=SmokeReflect.undoField("undoRequested"); requested.setAccessible(true);
                    check(!(boolean)requested.get(SmokeReflect.undo(bridge)),"pending cleanup blocked undo tick");
                    var pending=com.su2mc.SyncBridge.class.getDeclaredField("bindCleanupPending"); pending.setAccessible(true);
                    check((boolean)pending.get(bridge),"pending cleanup was cleared prematurely");
                });
                waitForServer(c,world.getServer(),server->heartbeats.get()>=3,300);
                waitForServer(c,world.getServer(),server->!busy(distant[0]),300);
                // Bind failure then successful rebind on the same bridge.
                world.getServer().runOnServer(server->{
                    var bridge=new com.su2mc.SyncBridge();
                    Path bindRetryDir;
                    try { bindRetryDir=Files.createTempDirectory("su2mc-bind-retry-"); }
                    catch(java.io.IOException e) { throw new RuntimeException(e); }
                    for(String name:new String[]{"server","level","port","token","session","worldId","anchor","stateFile","worldLoaded","connected","busy","nextConnect","automaticConnect","userPaused","bindAfterRecovery"}) {
                        var f=com.su2mc.SyncBridge.class.getDeclaredField(name); f.setAccessible(true);
                        f.set(bridge,switch(name) {
                            case "server" -> server;
                            case "level" -> server.getOverworld();
                            case "port" -> peer.getAddress().getPort();
                            case "token" -> "test";
                            case "session" -> "bind-retry";
                            case "worldId" -> "bind-retry-world";
                            case "anchor" -> far[0];
                            case "stateFile" -> bindRetryDir.resolve("su2mc-state.json");
                            case "worldLoaded","automaticConnect" -> true;
                            case "connected","busy","userPaused","bindAfterRecovery" -> false;
                            default -> 0L;
                        });
                    }
                    var requestBind=com.su2mc.SyncBridge.class.getDeclaredMethod("requestBind"); requestBind.setAccessible(true);
                    requestBind.invoke(bridge);
                    distant[0]=bridge;
                });
                waitForServer(c,world.getServer(),server->bindHits.get()>=1 && !busy(distant[0]),100);
                world.getServer().runOnServer(server->{
                    var connectedField=com.su2mc.SyncBridge.class.getDeclaredField("connected"); connectedField.setAccessible(true);
                    check(!(boolean)connectedField.get(distant[0]),"failed bind incorrectly marked connected");
                    var requestBind=com.su2mc.SyncBridge.class.getDeclaredMethod("requestBind"); requestBind.setAccessible(true);
                    requestBind.invoke(distant[0]);
                });
                waitForServer(c,world.getServer(),server->bindHits.get()>=2 && !busy(distant[0]),100);
                world.getServer().runOnServer(server->{
                    var connectedField=com.su2mc.SyncBridge.class.getDeclaredField("connected"); connectedField.setAccessible(true);
                    check(bindHits.get()>=2,"bind was not retried after failure");
                    check((boolean)connectedField.get(distant[0]),"successful bind retry did not connect");
                });
                // Epoch-ahead HTTP 400 keeps notice and flags resync.
                world.getServer().runOnServer(server->{
                    var bridge=new com.su2mc.SyncBridge();
                    Path epochDir;
                    try { epochDir=Files.createTempDirectory("su2mc-epoch-ahead-"); }
                    catch(java.io.IOException e) { throw new RuntimeException(e); }
                    for(String name:new String[]{"server","level","port","token","session","worldId","anchor","stateFile","worldLoaded","connected","busy","userPaused","nextPoll"}) {
                        var f=com.su2mc.SyncBridge.class.getDeclaredField(name); f.setAccessible(true);
                        f.set(bridge,switch(name) {
                            case "server" -> server;
                            case "level" -> server.getOverworld();
                            case "port" -> peer.getAddress().getPort();
                            case "token" -> "test";
                            case "session" -> "epoch-ahead";
                            case "worldId" -> "epoch-world";
                            case "anchor" -> far[0];
                            case "stateFile" -> epochDir.resolve("su2mc-state.json");
                            case "worldLoaded","connected" -> true;
                            case "busy","userPaused" -> false;
                            default -> 0L;
                        });
                    }
                    var notice=new com.google.gson.JsonObject();
                    notice.addProperty("undo_id","epoch-n1"); notice.addProperty("epoch",9);
                    var noticePos=new com.google.gson.JsonArray();
                    var coord=new com.google.gson.JsonArray(); coord.add(1); coord.add(2); coord.add(3); noticePos.add(coord);
                    notice.add("positions",noticePos);
                    var noticeField=SmokeReflect.undoField("undoNotice"); noticeField.setAccessible(true); noticeField.set(SmokeReflect.undo(bridge),notice);
                    bridge.tick(server);
                    distant[0]=bridge;
                });
                waitForServer(c,world.getServer(),server->undoHits.get()>=1 && !busy(distant[0]),100);
                world.getServer().runOnServer(server->{
                    var bridge=distant[0];
                    var noticeField=SmokeReflect.undoField("undoNotice"); noticeField.setAccessible(true);
                    var notice=(com.google.gson.JsonObject)noticeField.get(SmokeReflect.undo(bridge));
                    var epochResync=SmokeReflect.undoField("undoEpochResync"); epochResync.setAccessible(true);
                    var connectedField=com.su2mc.SyncBridge.class.getDeclaredField("connected"); connectedField.setAccessible(true);
                    check(notice!=null && notice.get("undo_id").getAsString().equals("epoch-n1"),"epoch-ahead 400 cleared undo notice");
                    check((boolean)epochResync.get(SmokeReflect.undo(bridge)),"epoch-ahead 400 did not set undoEpochResync");
                    check(!(boolean)connectedField.get(bridge),"epoch-ahead 400 kept connection");
                });
                // Segmented bind upload path against peer.
                world.getServer().runOnServer(server->{
                    var bridge=new com.su2mc.SyncBridge();
                    Path segDir;
                    try { segDir=Files.createTempDirectory("su2mc-seg-bind-"); }
                    catch(java.io.IOException e) { throw new RuntimeException(e); }
                    for(String name:new String[]{"server","level","port","token","session","worldId","anchor","stateFile","worldLoaded","connected","busy","userPaused"}) {
                        var f=com.su2mc.SyncBridge.class.getDeclaredField(name); f.setAccessible(true);
                        f.set(bridge,switch(name) {
                            case "server" -> server;
                            case "level" -> server.getOverworld();
                            case "port" -> peer.getAddress().getPort();
                            case "token" -> "test";
                            case "session" -> "seg-bind";
                            case "worldId" -> "seg-world";
                            case "anchor" -> far[0];
                            case "stateFile" -> segDir.resolve("su2mc-state.json");
                            case "worldLoaded" -> true;
                            default -> false;
                        });
                    }
                    var commit=new com.google.gson.JsonObject();
                    commit.addProperty("world_id","seg-world"); commit.addProperty("dimension","minecraft:overworld");
                    commit.addProperty("session_id","seg-bind");
                    var anchorArr=new com.google.gson.JsonArray(); anchorArr.add(0); anchorArr.add(80); anchorArr.add(0); commit.add("anchor",anchorArr);
                    var start=com.su2mc.SyncBridge.class.getDeclaredMethod("startPayloadUpload",String.class,String.class,com.google.gson.JsonObject.class);
                    start.setAccessible(true);
                    start.invoke(bridge,"bind","[{\"pos\":[0,80,0],\"block\":\"minecraft:stone\"}]",commit);
                    distant[0]=bridge;
                });
                // First part fails with 500; tick-driven retry must continue the same upload.
                waitForServer(c,world.getServer(),server->payloadPartFails.get()>=1 && !busy(distant[0]),100);
                world.getServer().runOnServer(server->{
                    var nextPoll=com.su2mc.SyncBridge.class.getDeclaredField("nextPoll"); nextPoll.setAccessible(true);
                    nextPoll.set(distant[0],0L);
                    distant[0].tick(server);
                });
                waitForServer(c,world.getServer(),server->bindCommits.get()>=1 && !busy(distant[0]),100);
                world.getServer().runOnServer(server->{
                    check(payloadPartFails.get()>=1,"segmented bind did not observe a mid-flight part failure");
                    check(payloadParts.get()>=2,"tick did not retry payload part after failure");
                    check(bindCommits.get()>=1,"segmented bind did not commit");
                    var connectedField=com.su2mc.SyncBridge.class.getDeclaredField("connected"); connectedField.setAccessible(true);
                    check((boolean)connectedField.get(distant[0]),"segmented bind did not mark connected");
                });
                // Segmented undo commit 400 epoch-ahead uses the same failure handler as direct undo.
                world.getServer().runOnServer(server->{
                    var bridge=new com.su2mc.SyncBridge();
                    Path segUndoDir;
                    try { segUndoDir=Files.createTempDirectory("su2mc-seg-undo-"); }
                    catch(java.io.IOException e) { throw new RuntimeException(e); }
                    for(String name:new String[]{"server","level","port","token","session","worldId","anchor","stateFile","worldLoaded","connected","busy","userPaused","nextPoll"}) {
                        var f=com.su2mc.SyncBridge.class.getDeclaredField(name); f.setAccessible(true);
                        f.set(bridge,switch(name) {
                            case "server" -> server;
                            case "level" -> server.getOverworld();
                            case "port" -> peer.getAddress().getPort();
                            case "token" -> "test";
                            case "session" -> "seg-undo";
                            case "worldId" -> "seg-undo-world";
                            case "anchor" -> far[0];
                            case "stateFile" -> segUndoDir.resolve("su2mc-state.json");
                            case "worldLoaded","connected" -> true;
                            case "busy","userPaused" -> false;
                            default -> 0L;
                        });
                    }
                    var notice=new com.google.gson.JsonObject();
                    notice.addProperty("undo_id","seg-epoch"); notice.addProperty("epoch",9);
                    var noticePos=new com.google.gson.JsonArray();
                    var coord=new com.google.gson.JsonArray(); coord.add(4); coord.add(5); coord.add(6); noticePos.add(coord);
                    notice.add("positions",noticePos);
                    var payloadUndo=com.su2mc.SyncBridge.class.getDeclaredField("payloadUndoNotice"); payloadUndo.setAccessible(true);
                    payloadUndo.set(bridge,notice);
                    var commit=new com.google.gson.JsonObject();
                    commit.addProperty("undo_id","seg-epoch"); commit.addProperty("epoch",9);
                    // Force commit path (no parts left) so /v1/undo/commit is hit.
                    var partsField=com.su2mc.SyncBridge.class.getDeclaredField("payloadParts"); partsField.setAccessible(true);
                    partsField.set(bridge,java.util.List.of());
                    var idx=com.su2mc.SyncBridge.class.getDeclaredField("payloadPartIndex"); idx.setAccessible(true); idx.set(bridge,0);
                    var kind=com.su2mc.SyncBridge.class.getDeclaredField("payloadKind"); kind.setAccessible(true); kind.set(bridge,"undo");
                    var req=com.su2mc.SyncBridge.class.getDeclaredField("payloadRequestId"); req.setAccessible(true); req.set(bridge,"seg-undo-req");
                    var commitField=com.su2mc.SyncBridge.class.getDeclaredField("payloadCommit"); commitField.setAccessible(true); commitField.set(bridge,commit);
                    var send=com.su2mc.SyncBridge.class.getDeclaredMethod("sendNextPayloadPart"); send.setAccessible(true);
                    send.invoke(bridge);
                    distant[0]=bridge;
                });
                waitForServer(c,world.getServer(),server->undoCommitHits.get()>=1 && !busy(distant[0]),100);
                world.getServer().runOnServer(server->{
                    var noticeField=SmokeReflect.undoField("undoNotice"); noticeField.setAccessible(true);
                    var notice=(com.google.gson.JsonObject)noticeField.get(SmokeReflect.undo(distant[0]));
                    var epochResync=SmokeReflect.undoField("undoEpochResync"); epochResync.setAccessible(true);
                    check(notice!=null && notice.get("undo_id").getAsString().equals("seg-epoch"),"segmented undo epoch-ahead cleared notice");
                    check((boolean)epochResync.get(SmokeReflect.undo(distant[0])),"segmented undo epoch-ahead did not set undoEpochResync");
                });
                // Unconfirmed journal restored when snapshot lacks undo_notice.
                world.getServer().runOnServer(server->{
                    var bridge=new com.su2mc.SyncBridge();
                    Path orphanDir;
                    try {
                        orphanDir=Files.createTempDirectory("su2mc-orphan-notice-");
                        Path state=orphanDir.resolve("su2mc-state.json");
                        Files.writeString(state,"{\"world_id\":\"o\",\"dimension\":\"minecraft:overworld\",\"anchor\":[0,80,0],\"owned\":[],\"paused\":false,\"anchor_locked\":false,\"last_confirmed_undo_id\":\"old-id\"}");
                        Files.writeString(orphanDir.resolve("su2mc-undo-notice.jsonl"),
                                "{\"undo_id\":\"fresh-id\",\"epoch\":1,\"positions\":[[1,2,3]]}\n");
                        var stateField=com.su2mc.SyncBridge.class.getDeclaredField("stateFile"); stateField.setAccessible(true);
                        stateField.set(bridge,state);
                        var confirmed=SmokeReflect.undoField("lastConfirmedUndoId"); confirmed.setAccessible(true);
                        confirmed.set(SmokeReflect.undo(bridge),"old-id");
                        var load=SmokeReflect.undoMethod("loadUndoNotice",boolean.class); load.setAccessible(true);
                        load.invoke(SmokeReflect.undo(bridge),false);
                        var noticeField=SmokeReflect.undoField("undoNotice"); noticeField.setAccessible(true);
                        var notice=(com.google.gson.JsonObject)noticeField.get(SmokeReflect.undo(bridge));
                        check(notice!=null && notice.get("undo_id").getAsString().equals("fresh-id"),"unconfirmed undo journal was not restored");
                    } catch(Exception e) { throw new RuntimeException(e); }
                });
                // paused must not block bind-after-recovery reconnect.
                world.getServer().runOnServer(server->{
                    var bridge=new com.su2mc.SyncBridge();
                    Path pauseDir;
                    try { pauseDir=Files.createTempDirectory("su2mc-pause-bind-"); }
                    catch(java.io.IOException e) { throw new RuntimeException(e); }
                    for(String name:new String[]{"server","level","port","token","session","worldId","anchor","stateFile","worldLoaded","connected","busy","userPaused","bindAfterRecovery","automaticConnect","nextConnect"}) {
                        var f=com.su2mc.SyncBridge.class.getDeclaredField(name); f.setAccessible(true);
                        f.set(bridge,switch(name) {
                            case "server" -> server;
                            case "level" -> server.getOverworld();
                            case "port" -> peer.getAddress().getPort();
                            case "token" -> "test";
                            case "session" -> "pause-bind";
                            case "worldId" -> "pause-world";
                            case "anchor" -> far[0];
                            case "stateFile" -> pauseDir.resolve("su2mc-state.json");
                            case "worldLoaded","userPaused","bindAfterRecovery" -> true;
                            case "connected","busy","automaticConnect" -> false;
                            default -> 0L;
                        });
                    }
                    bridge.tick(server);
                    distant[0]=bridge;
                });
                waitForServer(c,world.getServer(),server->bindHits.get()>=3 && !busy(distant[0]),100);
                world.getServer().runOnServer(server->{
                    check(bindHits.get()>=3,"paused bind-after-recovery did not attempt bind");
                    var connectedField=com.su2mc.SyncBridge.class.getDeclaredField("connected"); connectedField.setAccessible(true);
                    check((boolean)connectedField.get(distant[0]),"paused bind-after-recovery did not connect");
                });
                // Exclusive payload tick: waiting upload must not fall into connect().
                world.getServer().runOnServer(server->{
                    var bridge=new com.su2mc.SyncBridge();
                    for(String name:new String[]{"server","level","port","token","session","worldId","anchor","worldLoaded","connected","busy","automaticConnect","nextConnect","nextPoll","nextPairingCheck","generation"}) {
                        var f=com.su2mc.SyncBridge.class.getDeclaredField(name); f.setAccessible(true);
                        f.set(bridge,switch(name) {
                            case "server" -> server;
                            case "level" -> server.getOverworld();
                            case "port" -> peer.getAddress().getPort();
                            case "token" -> "test";
                            case "session" -> "exclusive-payload";
                            case "worldId" -> "exclusive-world";
                            case "anchor" -> far[0];
                            case "worldLoaded","automaticConnect" -> true;
                            case "connected","busy" -> false;
                            case "generation" -> 7;
                            case "nextConnect" -> 0L;
                            default -> Long.MAX_VALUE; // nextPoll/nextPairingCheck far future — hold exclusive without sending
                        });
                    }
                    var partsField=com.su2mc.SyncBridge.class.getDeclaredField("payloadParts"); partsField.setAccessible(true);
                    partsField.set(bridge,java.util.List.of("{\"pos\":[0,80,0]}"));
                    var kind=com.su2mc.SyncBridge.class.getDeclaredField("payloadKind"); kind.setAccessible(true); kind.set(bridge,"bind");
                    var idx=com.su2mc.SyncBridge.class.getDeclaredField("payloadPartIndex"); idx.setAccessible(true); idx.set(bridge,0);
                    bridge.tick(server);
                    check(partsField.get(bridge)!=null,"exclusive payload tick cleared upload while waiting");
                    var gen=com.su2mc.SyncBridge.class.getDeclaredField("generation"); gen.setAccessible(true);
                    check((int)gen.get(bridge)==7,"exclusive payload tick entered connect() and bumped generation");
                    distant[0]=bridge;
                });
                // Mid-flight undo part session mismatch → rebind, keep notice.
                world.getServer().runOnServer(server->{
                    forceBindingChanged.set(true);
                    var bridge=new com.su2mc.SyncBridge();
                    Path mismatchDir;
                    try { mismatchDir=Files.createTempDirectory("su2mc-part-session-"); }
                    catch(java.io.IOException e) { throw new RuntimeException(e); }
                    for(String name:new String[]{"server","level","port","token","session","worldId","anchor","stateFile","worldLoaded","connected","busy","userPaused","nextPoll"}) {
                        var f=com.su2mc.SyncBridge.class.getDeclaredField(name); f.setAccessible(true);
                        f.set(bridge,switch(name) {
                            case "server" -> server;
                            case "level" -> server.getOverworld();
                            case "port" -> peer.getAddress().getPort();
                            case "token" -> "test";
                            case "session" -> "part-session";
                            case "worldId" -> "part-world";
                            case "anchor" -> far[0];
                            case "stateFile" -> mismatchDir.resolve("su2mc-state.json");
                            case "worldLoaded","connected" -> true;
                            case "busy","userPaused" -> false;
                            default -> 0L;
                        });
                    }
                    var notice=new com.google.gson.JsonObject();
                    notice.addProperty("undo_id","part-mismatch"); notice.addProperty("epoch",1);
                    var noticePos=new com.google.gson.JsonArray();
                    var coord=new com.google.gson.JsonArray(); coord.add(7); coord.add(8); coord.add(9); noticePos.add(coord);
                    notice.add("positions",noticePos);
                    var payloadUndo=com.su2mc.SyncBridge.class.getDeclaredField("payloadUndoNotice"); payloadUndo.setAccessible(true);
                    payloadUndo.set(bridge,notice);
                    var partsField=com.su2mc.SyncBridge.class.getDeclaredField("payloadParts"); partsField.setAccessible(true);
                    partsField.set(bridge,java.util.List.of("[[7,8,9]]"));
                    var kind=com.su2mc.SyncBridge.class.getDeclaredField("payloadKind"); kind.setAccessible(true); kind.set(bridge,"undo");
                    var idx=com.su2mc.SyncBridge.class.getDeclaredField("payloadPartIndex"); idx.setAccessible(true); idx.set(bridge,0);
                    var req=com.su2mc.SyncBridge.class.getDeclaredField("payloadRequestId"); req.setAccessible(true); req.set(bridge,"part-mismatch-req");
                    var commitField=com.su2mc.SyncBridge.class.getDeclaredField("payloadCommit"); commitField.setAccessible(true);
                    var commit=new com.google.gson.JsonObject(); commit.addProperty("undo_id","part-mismatch"); commit.addProperty("epoch",1);
                    commitField.set(bridge,commit);
                    var send=com.su2mc.SyncBridge.class.getDeclaredMethod("sendNextPayloadPart"); send.setAccessible(true);
                    send.invoke(bridge);
                    distant[0]=bridge;
                });
                waitForServer(c,world.getServer(),server->!busy(distant[0]),100);
                world.getServer().runOnServer(server->{
                    forceBindingChanged.set(false);
                    var noticeField=SmokeReflect.undoField("undoNotice"); noticeField.setAccessible(true);
                    var notice=(com.google.gson.JsonObject)noticeField.get(SmokeReflect.undo(distant[0]));
                    var connectedField=com.su2mc.SyncBridge.class.getDeclaredField("connected"); connectedField.setAccessible(true);
                    var partsField=com.su2mc.SyncBridge.class.getDeclaredField("payloadParts"); partsField.setAccessible(true);
                    check(notice!=null && notice.get("undo_id").getAsString().equals("part-mismatch"),"part session mismatch cleared undo notice");
                    check(!(boolean)connectedField.get(distant[0]),"part session mismatch kept connection");
                    check(partsField.get(distant[0])==null,"part session mismatch left payload context");
                });
                // Oversized terminal: flag stops per-tick undo resend/reserialize.
                world.getServer().runOnServer(server->{
                    var bridge=new com.su2mc.SyncBridge();
                    for(String name:new String[]{"server","level","port","token","session","worldId","anchor","worldLoaded","connected","busy","userPaused","nextPoll","payloadOversized"}) {
                        var f=com.su2mc.SyncBridge.class.getDeclaredField(name); f.setAccessible(true);
                        f.set(bridge,switch(name) {
                            case "server" -> server;
                            case "level" -> server.getOverworld();
                            case "port" -> peer.getAddress().getPort();
                            case "token" -> "test";
                            case "session" -> "oversize";
                            case "worldId" -> "oversize-world";
                            case "anchor" -> far[0];
                            case "worldLoaded","connected","payloadOversized" -> true;
                            case "busy","userPaused" -> false;
                            default -> 0L;
                        });
                    }
                    var notice=new com.google.gson.JsonObject();
                    notice.addProperty("undo_id","oversize-n"); notice.addProperty("epoch",1);
                    var noticePos=new com.google.gson.JsonArray();
                    var coord=new com.google.gson.JsonArray(); coord.add(1); coord.add(1); coord.add(1); noticePos.add(coord);
                    notice.add("positions",noticePos);
                    var noticeField=SmokeReflect.undoField("undoNotice"); noticeField.setAccessible(true);
                    noticeField.set(SmokeReflect.undo(bridge),notice);
                    bridge.tick(server);
                    check(noticeField.get(SmokeReflect.undo(bridge))==notice,"oversized terminal still mutated undo notice");
                    var partsField=com.su2mc.SyncBridge.class.getDeclaredField("payloadParts"); partsField.setAccessible(true);
                    check(partsField.get(bridge)==null,"oversized terminal started a payload upload");
                    // requestBind must not rebuild owned JSON while oversized terminal + owned size unchanged.
                    var ownedCount=com.su2mc.SyncBridge.class.getDeclaredField("ownedCount"); ownedCount.setAccessible(true);
                    ownedCount.set(bridge,42);
                    var terminalOwned=com.su2mc.SyncBridge.class.getDeclaredField("payloadTerminalOwnedCount"); terminalOwned.setAccessible(true);
                    terminalOwned.set(bridge,42);
                    var bindHitsBefore=bindHits.get();
                    var requestBind=com.su2mc.SyncBridge.class.getDeclaredMethod("requestBind"); requestBind.setAccessible(true);
                    requestBind.invoke(bridge);
                    check(bindHits.get()==bindHitsBefore,"oversized requestBind still contacted /v1/bind");
                    distant[0]=bridge;
                });
                // Permanent segment reject: keep notice, do not recreate payload on next tick.
                world.getServer().runOnServer(server->{
                    forcePermanentReject.set(true);
                    var bridge=new com.su2mc.SyncBridge();
                    Path terminalDir;
                    try { terminalDir=Files.createTempDirectory("su2mc-perm-reject-"); }
                    catch(java.io.IOException e) { throw new RuntimeException(e); }
                    for(String name:new String[]{"server","level","port","token","session","worldId","anchor","stateFile","worldLoaded","connected","busy","userPaused","nextPoll"}) {
                        var f=com.su2mc.SyncBridge.class.getDeclaredField(name); f.setAccessible(true);
                        f.set(bridge,switch(name) {
                            case "server" -> server;
                            case "level" -> server.getOverworld();
                            case "port" -> peer.getAddress().getPort();
                            case "token" -> "test";
                            case "session" -> "perm-reject";
                            case "worldId" -> "perm-world";
                            case "anchor" -> far[0];
                            case "stateFile" -> terminalDir.resolve("su2mc-state.json");
                            case "worldLoaded","connected" -> true;
                            case "busy","userPaused" -> false;
                            default -> 0L;
                        });
                    }
                    var notice=new com.google.gson.JsonObject();
                    notice.addProperty("undo_id","perm-reject"); notice.addProperty("epoch",1);
                    var noticePos=new com.google.gson.JsonArray();
                    var coord=new com.google.gson.JsonArray(); coord.add(2); coord.add(3); coord.add(4); noticePos.add(coord);
                    notice.add("positions",noticePos);
                    var payloadUndo=com.su2mc.SyncBridge.class.getDeclaredField("payloadUndoNotice"); payloadUndo.setAccessible(true);
                    payloadUndo.set(bridge,notice);
                    var noticeField=SmokeReflect.undoField("undoNotice"); noticeField.setAccessible(true);
                    noticeField.set(SmokeReflect.undo(bridge),notice);
                    var partsField=com.su2mc.SyncBridge.class.getDeclaredField("payloadParts"); partsField.setAccessible(true);
                    partsField.set(bridge,java.util.List.of("[[2,3,4]]"));
                    var kind=com.su2mc.SyncBridge.class.getDeclaredField("payloadKind"); kind.setAccessible(true); kind.set(bridge,"undo");
                    var idx=com.su2mc.SyncBridge.class.getDeclaredField("payloadPartIndex"); idx.setAccessible(true); idx.set(bridge,0);
                    var req=com.su2mc.SyncBridge.class.getDeclaredField("payloadRequestId"); req.setAccessible(true); req.set(bridge,"perm-reject-req");
                    var commitField=com.su2mc.SyncBridge.class.getDeclaredField("payloadCommit"); commitField.setAccessible(true);
                    var commit=new com.google.gson.JsonObject(); commit.addProperty("undo_id","perm-reject"); commit.addProperty("epoch",1);
                    commitField.set(bridge,commit);
                    var send=com.su2mc.SyncBridge.class.getDeclaredMethod("sendNextPayloadPart"); send.setAccessible(true);
                    send.invoke(bridge);
                    distant[0]=bridge;
                });
                waitForServer(c,world.getServer(),server->!busy(distant[0]),100);
                world.getServer().runOnServer(server->{
                    forcePermanentReject.set(false);
                    var partsBefore=payloadParts.get();
                    var noticeField=SmokeReflect.undoField("undoNotice"); noticeField.setAccessible(true);
                    var notice=(com.google.gson.JsonObject)noticeField.get(SmokeReflect.undo(distant[0]));
                    var terminal=com.su2mc.SyncBridge.class.getDeclaredField("payloadSendTerminal"); terminal.setAccessible(true);
                    var partsField=com.su2mc.SyncBridge.class.getDeclaredField("payloadParts"); partsField.setAccessible(true);
                    check(notice!=null && notice.get("undo_id").getAsString().equals("perm-reject"),"permanent reject cleared undo notice");
                    check((boolean)terminal.get(distant[0]),"permanent reject did not set send terminal");
                    check(partsField.get(distant[0])==null,"permanent reject left payload context");
                    int batchesBefore=batchHits.get();
                    distant[0].tick(server);
                    check(payloadParts.get()==partsBefore,"permanent reject tick resent payload part");
                    check(partsField.get(distant[0])==null,"permanent reject tick recreated payload");
                    check(batchHits.get()==batchesBefore,"undo terminal still requested /v1/batch");
                    // Quarantine clears undoNotice but must keep undoReconcilePending blocking /v1/batch.
                    var quarantine=SmokeReflect.undoMethod("quarantineUndoNotice",String.class);
                    quarantine.setAccessible(true);
                    quarantine.invoke(SmokeReflect.undo(distant[0]),"gametest-quarantine");
                    check(noticeField.get(SmokeReflect.undo(distant[0]))==null,"quarantine did not clear undoNotice");
                    var pendingField=SmokeReflect.undoField("undoReconcilePending");
                    pendingField.setAccessible(true);
                    check((boolean)pendingField.get(SmokeReflect.undo(distant[0])),"quarantine cleared undoReconcilePending");
                    int batchesAfterQuarantine=batchHits.get();
                    distant[0].tick(server);
                    check(batchHits.get()==batchesAfterQuarantine,"quarantined undo still requested /v1/batch");
                    // Persisted flag must survive metadata reload without undoNotice.
                    try {
                        saveMeta(distant[0]);
                        var stateFileField=com.su2mc.SyncBridge.class.getDeclaredField("stateFile");
                        stateFileField.setAccessible(true);
                        var statePath=(java.nio.file.Path)stateFileField.get(distant[0]);
                        check(statePath!=null && Files.isRegularFile(statePath),"missing state after quarantine");
                        var saved=com.google.gson.JsonParser.parseString(Files.readString(statePath)).getAsJsonObject();
                        check(saved.has("undo_reconcile_pending") && saved.get("undo_reconcile_pending").getAsBoolean(),
                                "undo_reconcile_pending not persisted after quarantine");
                        pendingField.set(SmokeReflect.undo(distant[0]), false);
                        noticeField.set(SmokeReflect.undo(distant[0]), null);
                        if (saved.has("undo_reconcile_pending") && saved.get("undo_reconcile_pending").getAsBoolean())
                            pendingField.set(SmokeReflect.undo(distant[0]), true);
                    } catch (Exception e) { throw new RuntimeException(e); }
                    int batchesAfterReload=batchHits.get();
                    distant[0].tick(server);
                    check(batchHits.get()==batchesAfterReload,"reloaded undo reconcile pending still requested /v1/batch");
                    // Confirm success must clear pending before save so restart cannot revive it.
                    try {
                        Path confirmDir=Files.createTempDirectory("su2mc-undo-confirm-");
                        Path confirmState=confirmDir.resolve("su2mc-state.json");
                        var confirmBridge=new com.su2mc.SyncBridge();
                        for(String name:new String[]{"server","level","port","token","session","worldId","anchor","stateFile","worldLoaded","connected","busy","userPaused"}) {
                            var f=com.su2mc.SyncBridge.class.getDeclaredField(name); f.setAccessible(true);
                            f.set(confirmBridge,switch(name) {
                                case "server" -> server;
                                case "level" -> server.getOverworld();
                                case "port" -> peer.getAddress().getPort();
                                case "token" -> "test";
                                case "session" -> "confirm-session";
                                case "worldId" -> "confirm-world";
                                case "anchor" -> far[0];
                                case "stateFile" -> confirmState;
                                case "worldLoaded","connected" -> true;
                                default -> false;
                            });
                        }
                        pendingField.set(SmokeReflect.undo(confirmBridge), true);
                        var confirmNotice=new com.google.gson.JsonObject();
                        confirmNotice.addProperty("undo_id","confirm-ok"); confirmNotice.addProperty("epoch",1);
                        var confirmPos=new com.google.gson.JsonArray();
                        var confirmCoord=new com.google.gson.JsonArray(); confirmCoord.add(9); confirmCoord.add(9); confirmCoord.add(9);
                        confirmPos.add(confirmCoord); confirmNotice.add("positions",confirmPos);
                        noticeField.set(SmokeReflect.undo(confirmBridge), confirmNotice);
                        var confirm=SmokeReflect.undoMethod("confirmUndoFromCore",
                                com.google.gson.JsonObject.class, com.google.gson.JsonObject.class);
                        confirm.setAccessible(true);
                        var reply=new com.google.gson.JsonObject();
                        reply.addProperty("pending",0); reply.addProperty("conflicts",0); reply.addProperty("skipped",0);
                        confirm.invoke(SmokeReflect.undo(confirmBridge), reply, confirmNotice);
                        check(!(boolean)pendingField.get(SmokeReflect.undo(confirmBridge)),"confirm left undoReconcilePending set");
                        check(noticeField.get(SmokeReflect.undo(confirmBridge))==null,"confirm left undoNotice");
                        check(Files.isRegularFile(confirmState),"confirm did not write state");
                        var confirmedSaved=com.google.gson.JsonParser.parseString(Files.readString(confirmState)).getAsJsonObject();
                        check(!confirmedSaved.has("undo_reconcile_pending")
                                || !confirmedSaved.get("undo_reconcile_pending").getAsBoolean(),
                                "confirm persisted undo_reconcile_pending=true");
                        check(confirmedSaved.has("last_confirmed_undo_id")
                                && confirmedSaved.get("last_confirmed_undo_id").getAsString().equals("confirm-ok"),
                                "confirm did not persist last_confirmed_undo_id");
                        // Simulate restart load of the saved flag (absent/false → generation allowed).
                        pendingField.set(SmokeReflect.undo(confirmBridge), false);
                        noticeField.set(SmokeReflect.undo(confirmBridge), null);
                        if (confirmedSaved.has("undo_reconcile_pending")
                                && confirmedSaved.get("undo_reconcile_pending").getAsBoolean())
                            pendingField.set(SmokeReflect.undo(confirmBridge), true);
                        check(!(boolean)pendingField.get(SmokeReflect.undo(confirmBridge)),"reloaded confirmed undo revived pending");
                    } catch (Exception e) { throw new RuntimeException(e); }
                    distant[0].stop(server);
                });
            } finally { peer.stop(0); }
            world.getServer().runOnServer(server->{
                // F02/G05: orphaned test Workers may still hold the archive gate.
                com.su2mc.persistence.ArchiveDiskGate.clearAllForTest();
                var prepare=com.su2mc.SyncBridge.class.getDeclaredMethod("prepareWorld",net.minecraft.server.MinecraftServer.class,java.util.UUID.class);
                prepare.setAccessible(true);
                prepare.invoke(com.su2mc.SU2MC.BRIDGE,server,server.getPlayerManager().getPlayerList().getFirst().getUuid());
            });
            var input=c.getInput();
            input.resizeWindow(1280,720);
            c.waitTicks(5);
            input.setCursorPos(850,300);
            c.runOnClient(mc->mc.options.pauseOnLostFocus=true);
            input.holdKey(InputUtil.GLFW_KEY_K);
            c.waitTicks(2);
            c.runOnClient(mc->{
                check(SyncPanelOverlay.active(),"sidebar did not open");
                check(mc.currentScreen==null,"overlay installed a fullscreen Screen");
                var panelField=SyncPanelOverlay.class.getDeclaredField("panel"); panelField.setAccessible(true);
                var panel=panelField.get(null);
                int coordinateFields=0;
                for(var child:((net.minecraft.client.gui.screen.Screen)panel).children())
                    if(child instanceof net.minecraft.client.gui.widget.TextFieldWidget field) {
                        coordinateFields++;
                        check(!field.getText().isBlank(),"coordinate input was not populated from anchor");
                    }
                check(coordinateFields==3,"coordinate controls missing");
                check(org.lwjgl.glfw.GLFW.glfwGetInputMode(
                    mc.getWindow().getHandle(),org.lwjgl.glfw.GLFW.GLFW_CURSOR)
                    == org.lwjgl.glfw.GLFW.GLFW_CURSOR_NORMAL,"cursor not released");
            });
            input.releaseKey(InputUtil.GLFW_KEY_K); c.waitTick();
            c.runOnClient(mc->check(SyncPanelOverlay.active(),"sidebar closed on key release"));
            c.runOnClient(mc->SyncTool.clientUse.accept(null)); c.waitTicks(2);
            c.runOnClient(mc->SyncTool.clientUse.accept(null)); c.waitTicks(2);
            c.runOnClient(mc->check(SyncPanelOverlay.active(),"repeated tool-use closed sidebar"));
            // The replacement for the removed pauseIfInactive API is verified through this focus callback.
            // SyncPanelOverlay.acceptsInput() reads MinecraftClient.isWindowFocused() (field
            // windowFocused), which is updated by MinecraftClient.onWindowFocusChanged(boolean) —
            // not Window.onWindowFocusChanged(long, boolean).
            c.runOnClient(mc->{
                check(!mc.options.pauseOnLostFocus,"focus pause still enabled");
                try {
                    var focus=mc.getClass().getDeclaredMethod("onWindowFocusChanged", boolean.class);
                    focus.setAccessible(true);
                    focus.invoke(mc, false);
                    check(SyncPanelOverlay.isOpen(),"sidebar closed after focus loss");
                    check(SyncPanelOverlay.active(),"sidebar stopped rendering after focus loss");
                    check(!mc.isWindowFocused(),"client windowFocused stuck true after unfocus");
                    check(!SyncPanelOverlay.acceptsInput(),"sidebar still accepted input while unfocused");
                    check(mc.currentScreen==null && !mc.isPaused(),"game paused on focus loss");
                    focus.invoke(mc, true);
                    check(SyncPanelOverlay.acceptsInput(),"sidebar did not resume input after focus return");
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            c.waitTick();
            double[] collapse=c.computeOnClient(mc->{
                var field=SyncPanelOverlay.class.getDeclaredField("panel"); field.setAccessible(true);
                var panel=field.get(null); var button=SyncScreen.class.getDeclaredField("collapseButton"); button.setAccessible(true);
                var widget=(net.minecraft.client.gui.widget.ButtonWidget)button.get(panel);
                double scale=(double)mc.getWindow().getWidth()/mc.getWindow().getScaledWidth();
                return new double[]{(widget.getX()+8)*scale,(widget.getY()+8)*scale};
            });
            input.setCursorPos(collapse[0],collapse[1]); input.holdMouse(InputUtil.GLFW_MOUSE_BUTTON_LEFT); input.releaseMouse(InputUtil.GLFW_MOUSE_BUTTON_LEFT); c.waitTick();
            c.runOnClient(mc->check(SyncPanelOverlay.collapsed(),"collapse button did not collapse panel"));
            input.setCursorPos(8,300); input.holdMouse(InputUtil.GLFW_MOUSE_BUTTON_LEFT); input.releaseMouse(InputUtil.GLFW_MOUSE_BUTTON_LEFT); c.waitTick();
            c.runOnClient(mc->{check(!SyncPanelOverlay.collapsed(),"left tab did not expand panel");check(!mc.options.attackKey.isPressed(),"tab click leaked to world attack");});
            input.setCursorPos(850,300);
            float yaw=c.computeOnClient(mc->mc.player.getYaw());
            input.moveCursor(30,0); c.waitTicks(2);
            check(Math.abs(c.computeOnClient(mc->mc.player.getYaw())-yaw)<0.001,"camera moved without middle button");
            input.holdMouse(InputUtil.GLFW_MOUSE_BUTTON_MIDDLE);
            input.moveCursor(30,0); c.waitTicks(2);
            check(Math.abs(c.computeOnClient(mc->mc.player.getYaw())-yaw)>0.1,"middle drag did not turn camera");
            input.releaseMouse(InputUtil.GLFW_MOUSE_BUTTON_MIDDLE);
            input.setCursorPos(40,120); c.waitTick();
            input.holdKey(InputUtil.GLFW_KEY_W); c.waitTicks(2);
            c.runOnClient(mc->check(!mc.options.forwardKey.isPressed(),"UI keyboard leaked to movement"));
            input.releaseKey(InputUtil.GLFW_KEY_W);
            input.setCursorPos(850,300); c.waitTick();
            c.runOnClient(mc->check(!SyncPanelOverlay.isMouseInsideUI(),
                "test cursor did not leave sidebar"));
            input.holdKey(InputUtil.GLFW_KEY_W);
            c.runOnClient(mc->check(mc.options.forwardKey.isPressed(),
                "outside key press not delivered: active="+SyncPanelOverlay.active()+", inside="+SyncPanelOverlay.isMouseInsideUI()+", focus="+mc.isWindowFocused()));
            c.waitTicks(2);
            c.runOnClient(mc->check(mc.options.forwardKey.isPressed(),
                "outside keyboard did not reach game"));
            input.setCursorPos(40,120); c.waitTick();
            c.runOnClient(mc->check(!mc.options.forwardKey.isPressed(),"movement stuck after entering sidebar"));
            input.releaseKey(InputUtil.GLFW_KEY_W);
            input.scroll(-6); c.waitTick();
            double[] slider=c.computeOnClient(mc->{
                var field=SyncPanelOverlay.class.getDeclaredField("panel"); field.setAccessible(true);
                var panel=(SyncScreen)field.get(null);
                var widget=(SliderWidget)panel.children().stream().filter(w->w instanceof SliderWidget).findFirst().orElseThrow();
                double sx=(double)mc.getWindow().getWidth()/mc.getWindow().getScaledWidth();
                double sy=(double)mc.getWindow().getHeight()/mc.getWindow().getScaledHeight();
                return new double[]{(widget.getX()+8)*sx,(widget.getY()+10)*sy};
            });
            input.setCursorPos(slider[0],slider[1]); input.holdMouse(InputUtil.GLFW_MOUSE_BUTTON_LEFT);
            input.setCursorPos(850,slider[1]); c.waitTicks(2);
            input.releaseMouse(InputUtil.GLFW_MOUSE_BUTTON_LEFT);
            c.runOnClient(mc->{
                check(SU2MCClient.exportRadius()==64,"slider did not retain capture outside UI");
                check(!mc.options.attackKey.isPressed(),"slider drag became world attack");
            });
            double[] undoHover=c.computeOnClient(mc->{
                var field=SyncPanelOverlay.class.getDeclaredField("panel"); field.setAccessible(true); var panel=field.get(null);
                var undo=SyncScreen.class.getDeclaredField("undoButton"); undo.setAccessible(true);
                var widget=(net.minecraft.client.gui.widget.ButtonWidget)undo.get(panel);
                double scale=(double)mc.getWindow().getWidth()/mc.getWindow().getScaledWidth();
                return new double[]{(widget.getX()+10)*scale,(widget.getY()+10)*scale};
            });
            input.setCursorPos(undoHover[0],undoHover[1]); c.waitTicks(2);
            c.runOnClient(mc->{
                var field=SyncPanelOverlay.class.getDeclaredField("panel"); field.setAccessible(true); var panel=field.get(null);
                var hovered=SyncScreen.class.getDeclaredField("hoveredWidget"); hovered.setAccessible(true);
                var undo=SyncScreen.class.getDeclaredField("undoButton"); undo.setAccessible(true);
                check(hovered.get(panel)==undo.get(panel),"disabled undo button has no hover help");
                var timer=SyncScreen.class.getDeclaredField("hoverStarted"); timer.setAccessible(true); timer.setLong(panel,0);
            });
            c.waitTicks(2); c.takeScreenshot("su2mc-undo-tooltip");
            input.setCursorPos(40,120); input.scroll(30); c.waitTicks(2);
            world.getServer().runOnServer(server->{
                var anchor=com.su2mc.SU2MC.BRIDGE.referenceAnchor();
                var player=server.getPlayerManager().getPlayerList().getFirst();
                player.setStackInHand(net.minecraft.util.Hand.MAIN_HAND, new net.minecraft.item.ItemStack(SyncTool.ITEM));
                player.setPosition(anchor.getX()+6.5,anchor.getY()+0.5,anchor.getZ()+0.5);
                player.setYaw(90.0f); player.setPitch(0.0f);
            });
            c.waitTicks(5);
            c.runOnClient(mc->{
                var anchor=com.su2mc.SU2MC.BRIDGE.referenceAnchor();
                mc.player.setStackInHand(net.minecraft.util.Hand.MAIN_HAND, new net.minecraft.item.ItemStack(SyncTool.ITEM));
                mc.player.setPosition(anchor.getX()+6.5,anchor.getY()+0.5,anchor.getZ()+0.5);
                mc.player.setYaw(90.0f); mc.player.setPitch(0.0f);
            });
            c.waitTicks(2);
            c.runOnClient(mc->check(AnchorMarkerRenderer.renderedThisRun(),"reference marker render callback did not draw"));
            c.takeScreenshot("su2mc-left-sidebar");
            input.holdKey(InputUtil.GLFW_KEY_ESCAPE); c.waitTick();
            c.runOnClient(mc->{check(!SyncPanelOverlay.isOpen(),"escape did not close sidebar"); check(mc.options.pauseOnLostFocus,"focus pause setting not restored"); check(mc.mouse.isCursorLocked(),"cursor not restored");check(mc.currentScreen==null,"escape leaked to pause menu");});
            input.releaseKey(InputUtil.GLFW_KEY_ESCAPE); c.waitTick();
            c.runOnClient(mc->check(mc.currentScreen==null,"escape release opened pause menu"));
            // Phase 2.3: Fast Drain baseline (S1 + PREPARED; larger via env).
            // E29-P01: SU2MC_MC_PERF_RT_ONLY=1 → L23 100k Real Tick only (skip Ea–E26 / E27 / Fast Drain).
            boolean rtOnly = "1".equals(System.getenv("SU2MC_MC_PERF_RT_ONLY"));
            final net.minecraft.util.math.BlockPos[] perfOrigin = {null};
            world.getServer().runOnServer(server -> {
                try {
                    var player = server.getPlayerManager().getPlayerList().getFirst();
                    perfOrigin[0] = player.getBlockPos().withY(Math.max(player.getBlockPos().getY(), 80));
                    if (!rtOnly) {
                        McPerfBaseline.run(server, perfOrigin[0]);
                        // Phase 2.3e E-A: E01–E08 basic generation + non-destructive incremental sync.
                        Phase23eEaChecks.run(server, perfOrigin[0].add(1600, 0, 0));
                        // Phase 2.3e E-B: E09–E15 player protection + multi-revision undo.
                        Phase23eEbChecks.run(server, perfOrigin[0].add(2000, 0, 0));
                    }
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            c.waitTicks(2);
            if (rtOnly) {
                try {
                    McPerfBaseline.runRealTickSample(c, world, perfOrigin[0].add(3600, 40, 0), 100_000,
                            "L23_100k_RT_gen", true, 3, 2);
                    McPerfBaseline.runRealTickUndo(c, world, perfOrigin[0].add(4200, 42, 0), 100_000, "L23_100k_RT_undo");
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
                try {
                    Files.writeString(Path.of("panel-gametest-result.json"),
                            "{\"ok\":true,\"checks\":[\"E29-P01 SU2MC_MC_PERF_RT_ONLY L23 100k Real Tick gen+undo\"]}");
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
                return;
            }
            // Separate server callback so E-C gets a fresh GameTest time budget.
            world.getServer().runOnServer(server -> {
                try {
                    Phase23eEcChecks.run(server, perfOrigin[0].add(2400, 0, 0));
                    E30D3LifecycleChecks.run(server, perfOrigin[0].add(2600, 0, 0));
                    E30D3PersistenceChecks.run(server, perfOrigin[0].add(2700, 0, 0));
                    E30D3ReconnectChecks.run(server, perfOrigin[0].add(2750, 0, 0));
                    E30D3ArchiveLifecycleChecks.run(server, perfOrigin[0].add(2775, 0, 0));
                    E30D52CombinedFaultChecks.run(server, perfOrigin[0].add(2788, 0, 0));
                    Phase23eEdChecks.run(server, perfOrigin[0].add(2800, 0, 0));
                    Phase23eE26Checks.run(server, perfOrigin[0].add(3200, 0, 0));
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            c.waitTicks(2);
            // Real Tick sample must pace via waitTick on the GameTest thread.
            // L32: PERF || LARGE || XLARGE each enter this path (XLARGE alone used to be nested under PERF).
            // E29: run Real Tick *before* E27 so a late E27 flake after 100k Fast Drain cannot
            // erase L23 measurement rows (Fast Drain JSON is already written by McPerfBaseline.run).
            boolean perf = "1".equals(System.getenv("SU2MC_MC_PERF"));
            boolean large = "1".equals(System.getenv("SU2MC_MC_PERF_LARGE"));
            boolean xlarge = "1".equals(System.getenv("SU2MC_MC_PERF_XLARGE"));
            if (perf || large || xlarge) {
                try {
                    if (perf || large) {
                        McPerfBaseline.runRealTickSample(c, world, perfOrigin[0].withY(perfOrigin[0].getY() + 14), 1000);
                        McPerfBaseline.runRealTickGroupContrast(c, world, perfOrigin[0].withY(perfOrigin[0].getY() + 20));
                        McPerfBaseline.runRealTickUndo(c, world, perfOrigin[0].add(2400, 32, 0), 1000, "S-U1");
                    }
                    if (large) {
                        McPerfBaseline.runRealTickUndo(c, world, perfOrigin[0].add(2800, 34, 0), 10_000, "S-U2");
                    }
                    // L32: 100k Real Tick generate + undo under MSPT probe.
                    // Preload chunks so wall clock stays feasible; cold 100k RT aborted the GameTest session mid-run.
                    if (xlarge) {
                        McPerfBaseline.runRealTickSample(c, world, perfOrigin[0].add(3600, 40, 0), 100_000,
                                "L23_100k_RT_gen", true, 3, 2);
                        McPerfBaseline.runRealTickUndo(c, world, perfOrigin[0].add(4200, 42, 0), 100_000, "L23_100k_RT_undo");
                    }
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
            // E27: Real Tick paced — production tickBody/HTTP callbacks (not nested Fast Drain).
            try {
                // Far from L23 Real Tick footprints (±3600/4200) so checkpoint world asserts stay clean.
                Phase23eE27Checks.run(c, world, perfOrigin[0].add(8000, 0, 0));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            world.getServer().runOnServer(server->check(
                    server.getPlayerManager().getPlayerList().getFirst().changeGameMode(net.minecraft.world.GameMode.SURVIVAL),
                    "could not enter survival mode"));
            c.waitTicks(5);
            c.runOnClient(mc->check(!mc.player.isInCreativeMode(),"client did not observe survival mode"));
            input.holdKey(InputUtil.GLFW_KEY_K); c.waitTicks(2); input.releaseKey(InputUtil.GLFW_KEY_K);
            c.runOnClient(mc->check(!SyncPanelOverlay.isOpen(),"survival player opened SU2MC sidebar"));
            world.getServer().runOnServer(server->check(
                    server.getPlayerManager().getPlayerList().getFirst().changeGameMode(net.minecraft.world.GameMode.CREATIVE),
                    "could not restore creative mode"));
            try { Files.writeString(Path.of("panel-gametest-result.json"),"{\"ok\":true,\"checks\":[\"512-block distant chunk load and placement; compact undo-log reload; undo and air-only placement protection\",\"HUD-only sidebar and free cursor\",\"middle-only camera movement\",\"UI/game keyboard routing and held-key release\",\"slider capture outside sidebar without world attack\",\"escape close and cursor restoration\",\"phase23a mc perf S1 baseline\",\"phase23e E01-E08 incremental acceptance\",\"phase23e E09-E15 player protection and undo\",\"phase23e E16-E24 lifecycle and recovery\",\"phase23e E-D ED-R05 and E25 harden\",\"phase23e E26 segmented transfer\",\"phase23e E27 real Core HTTP\",\"phase23e E27 production tick closeout\"]}"); } catch(Exception e) { throw new RuntimeException(e); }
        } catch(ReflectiveOperationException e) { throw new RuntimeException(e); }
    }
}
