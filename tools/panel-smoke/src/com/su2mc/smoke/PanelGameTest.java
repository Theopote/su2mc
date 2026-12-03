package com.su2mc.smoke;
import com.su2mc.client.SyncPanelOverlay;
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
    public void runTest(ClientGameTestContext c) {
        try(var world=c.worldBuilder().create()) {
            final com.su2mc.SyncBridge[] distant={null};
            final net.minecraft.util.math.BlockPos[] far={null};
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
                    var level=server.getOverworld();
                    var bridge=new com.su2mc.SyncBridge();
                    var field=com.su2mc.SyncBridge.class.getDeclaredField("level"); field.setAccessible(true); field.set(bridge,level);
                    var apply=com.su2mc.SyncBridge.class.getDeclaredMethod("apply",com.google.gson.JsonObject.class); apply.setAccessible(true);
                    var pos=server.getPlayerManager().getPlayerList().getFirst().getBlockPos().add(2,5,2);
                    level.setBlockState(pos,net.minecraft.block.Blocks.AIR.getDefaultState(),3);
                    var op=new com.google.gson.JsonObject(); var xyz=new com.google.gson.JsonArray(); xyz.add(pos.getX()); xyz.add(pos.getY()); xyz.add(pos.getZ());
                    op.add("pos",xyz); op.addProperty("op","set"); op.addProperty("block","minecraft:white_concrete");
                    check((boolean)apply.invoke(bridge,op),"air position was not filled");
                    op.addProperty("block","minecraft:stone");
                    check((boolean)apply.invoke(bridge,op),"owned white concrete was not recolored to stone");
                    check(level.getBlockState(pos).isOf(net.minecraft.block.Blocks.STONE),"white concrete did not become stone");
                    op.addProperty("block","minecraft:red_concrete");
                    check((boolean)apply.invoke(bridge,op),"previous SU block was not recolored");
                    check(level.getBlockState(pos).isOf(net.minecraft.registry.Registries.BLOCK.get(net.minecraft.util.Identifier.of("minecraft:red_concrete"))),"existing stone did not change");
                    level.setBlockState(pos,net.minecraft.block.Blocks.DIRT.getDefaultState(),3);
                    check(!(boolean)apply.invoke(bridge,op),"player block was overwritten");
                    level.setBlockState(pos,net.minecraft.block.Blocks.AIR.getDefaultState(),3);
                    check((boolean)apply.invoke(bridge,op),"a cleared position could not be filled again");
                    op.addProperty("op","release"); check((boolean)apply.invoke(bridge,op),"release did not remove a placed block");
                    check(level.getBlockState(pos).isAir(),"released owned block still exists");
                    var edited=pos.add(1,0,0);
                    xyz.set(0,new com.google.gson.JsonPrimitive(edited.getX())); op.addProperty("op","set"); op.addProperty("block","minecraft:stone");
                    level.setBlockState(edited,net.minecraft.block.Blocks.AIR.getDefaultState(),3);
                    check((boolean)apply.invoke(bridge,op),"second placement failed");
                    level.setBlockState(edited,net.minecraft.block.Blocks.DIRT.getDefaultState(),3);
                    xyz.set(0,new com.google.gson.JsonPrimitive(pos.getX()));
                    check((boolean)apply.invoke(bridge,op),"placement for undo notice failed");
                    Path undoDir=Files.createTempDirectory("su2mc-undo-test-");
                    Path undoState=undoDir.resolve("undo-test.json");
                    for(String name:new String[]{"server","anchor","stateFile","worldId","worldLoaded"}) {
                        var f=com.su2mc.SyncBridge.class.getDeclaredField(name); f.setAccessible(true);
                        f.set(bridge,switch(name) { case "server" -> server; case "anchor" -> pos; case "stateFile" -> undoState; case "worldId" -> "undo-test"; default -> true; });
                    }
                    bridge.undoImport(server,server.getPlayerManager().getPlayerList().getFirst().getUuid());
                    var undoTick=com.su2mc.SyncBridge.class.getDeclaredMethod("undoTick"); undoTick.setAccessible(true); undoTick.invoke(bridge);
                    check(level.getBlockState(pos).isAir(),"undo did not remove imported block");
                    check(level.getBlockState(edited).isOf(net.minecraft.block.Blocks.DIRT),"undo deleted player edit");
                    check(!bridge.canUndo() && bridge.paused(),"undo did not consume history and pause generation");
                    check(Files.readString(undoState).contains("undo-test"),"undo state not saved");
                    check(Files.readString(undoDir.resolve("su2mc-undo-notice.jsonl")).contains("\"pos\""),"undo notice journal not saved");
                    check(Files.readString(undoDir.resolve("su2mc-undo.jsonl")).contains("\"owned_removed\":true"),"undo ownership removal was not journaled");
                    var journal=undoDir.resolve("su2mc-undo-notice.jsonl");
                    Files.writeString(journal,"{\"pos\":[1,2,3]}\n{\"pos\":[1,2,3]}\n");
                    var mergeBridge=new com.su2mc.SyncBridge();
                    var stateField=com.su2mc.SyncBridge.class.getDeclaredField("stateFile"); stateField.setAccessible(true); stateField.set(mergeBridge,undoState);
                    var noticeField=com.su2mc.SyncBridge.class.getDeclaredField("undoNotice"); noticeField.setAccessible(true);
                    var legacy=new com.google.gson.JsonObject();
                    var legacyPositions=new com.google.gson.JsonArray(); legacyPositions.add(com.google.gson.JsonParser.parseString("[4,5,6]")); legacy.add("positions",legacyPositions);
                    noticeField.set(mergeBridge,legacy);
                    var loadNotice=com.su2mc.SyncBridge.class.getDeclaredMethod("loadUndoNotice"); loadNotice.setAccessible(true); loadNotice.invoke(mergeBridge);
                    var merged=((com.google.gson.JsonObject)noticeField.get(mergeBridge)).getAsJsonArray("positions");
                    check(merged.size()==2 && merged.get(0).toString().equals("[1,2,3]") && merged.get(1).toString().equals("[4,5,6]"),"notice merge lost or reordered unpersisted entries");
                    merged.add(com.google.gson.JsonParser.parseString("[7,8,9]"));
                    var persistNotice=com.su2mc.SyncBridge.class.getDeclaredMethod("persistUndoNoticeDelta"); persistNotice.setAccessible(true); persistNotice.invoke(mergeBridge);
                    var journalLines=Files.readAllLines(journal);
                    check(journalLines.size()==4 && journalLines.get(2).contains("[4,5,6]") && journalLines.get(3).contains("[7,8,9]"),"notice migration duplicated persisted positions or lost legacy entries");
                    var reloadedNotice=new com.su2mc.SyncBridge(); stateField.set(reloadedNotice,undoState);
                    loadNotice.invoke(reloadedNotice); persistNotice.invoke(reloadedNotice);
                    check(Files.readAllLines(journal).equals(journalLines),"notice reload duplicated journal entries");
                    for(String broken:new String[]{"{\"pos\":","{}","{\"pos\":[1,2,30000001]}"}) {
                        String corrupt="{\"pos\":[1,2,3]}\n"+broken;
                        Files.writeString(journal,corrupt);
                        try {
                            loadNotice.invoke(reloadedNotice);
                            throw new AssertionError("corrupt notice journal was accepted");
                        } catch(java.lang.reflect.InvocationTargetException e) {
                            check(e.getCause() instanceof java.io.IOException && e.getCause().getMessage().contains("第 2 行"),"corrupt journal did not report its line");
                        }
                        check(Files.readString(journal).equals(corrupt),"corrupt journal was changed");
                    }
                    Files.delete(journal);
                    var cleanup=com.su2mc.SyncBridge.class.getDeclaredMethod("finishBindCleanup"); cleanup.setAccessible(true);
                    var cleanupPending=com.su2mc.SyncBridge.class.getDeclaredField("bindCleanupPending"); cleanupPending.setAccessible(true); cleanupPending.set(bridge,true);
                    var pending=com.su2mc.SyncBridge.class.getDeclaredField("pendingBatch"); pending.setAccessible(true); pending.set(bridge,new com.google.gson.JsonObject());
                    var saveRecovery=com.su2mc.SyncBridge.class.getDeclaredMethod("save",com.google.gson.JsonObject.class); saveRecovery.setAccessible(true); saveRecovery.invoke(bridge,pending.get(bridge));
                    var invalidTarget=Files.createDirectory(undoDir.resolve("invalid-target"));
                    stateField.set(bridge,invalidTarget); cleanup.invoke(bridge);
                    check((boolean)cleanupPending.get(bridge) && pending.get(bridge)!=null,"failed bind cleanup discarded pending recovery");
                    check(com.google.gson.JsonParser.parseString(Files.readString(undoState)).getAsJsonObject().has("pending"),"failed bind cleanup cleared the journal");
                    stateField.set(bridge,undoState);
                    var connectedField=com.su2mc.SyncBridge.class.getDeclaredField("connected"); connectedField.setAccessible(true); connectedField.set(bridge,true);
                    var nextPoll=com.su2mc.SyncBridge.class.getDeclaredField("nextPoll"); nextPoll.setAccessible(true); nextPoll.set(bridge,0L);
                    bridge.tick(server); connectedField.set(bridge,false);
                    check(!(boolean)cleanupPending.get(bridge) && pending.get(bridge)==null,"bind cleanup did not retry successfully");
                    check(!com.google.gson.JsonParser.parseString(Files.readString(undoState)).getAsJsonObject().has("pending"),"bind cleanup left pending on disk");
                    Files.deleteIfExists(undoDir.resolve("invalid-target.tmp"));
                    Files.delete(invalidTarget);
                    Files.deleteIfExists(undoDir.resolve("su2mc-undo.jsonl"));
                    Files.deleteIfExists(undoState);
                    Files.delete(undoDir);
                    level.setBlockState(edited,net.minecraft.block.Blocks.AIR.getDefaultState(),3);
                    var batchField=com.su2mc.SyncBridge.class.getDeclaredField("batch"); batchField.setAccessible(true);
                    var stamp=new com.google.gson.JsonObject(); stamp.addProperty("session_id","undo-session"); stamp.addProperty("revision",1); batchField.set(bridge,stamp);
                    xyz.set(0,new com.google.gson.JsonPrimitive(pos.getX()));
                    check((boolean)apply.invoke(bridge,op),"older import failed");
                    stamp=new com.google.gson.JsonObject(); stamp.addProperty("session_id","undo-session"); stamp.addProperty("revision",2); batchField.set(bridge,stamp);
                    xyz.set(0,new com.google.gson.JsonPrimitive(edited.getX()));
                    check((boolean)apply.invoke(bridge,op),"latest import failed");
                    batchField.set(bridge,null);
                    var fileField=com.su2mc.SyncBridge.class.getDeclaredField("stateFile"); fileField.setAccessible(true);
                    fileField.set(bridge,server.getSavePath(net.minecraft.util.WorldSavePath.ROOT).resolve("su2mc-state.json"));
                    var ownedField=com.su2mc.SyncBridge.class.getDeclaredField("owned"); ownedField.setAccessible(true);
                    @SuppressWarnings("unchecked")
                    var ownedMap=(java.util.Map<net.minecraft.util.math.BlockPos,String>)ownedField.get(bridge);
                    var staleOwned=pos.add(10000,0,10000); var preservedOwned=staleOwned.add(1,0,0);
                    check(!level.getChunkManager().isChunkLoaded(staleOwned.getX()>>4,staleOwned.getZ()>>4),"recovery test chunk unexpectedly loaded");
                    ownedMap.put(staleOwned,"minecraft:stone"); ownedMap.put(preservedOwned,"minecraft:stone");
                    var save=com.su2mc.SyncBridge.class.getDeclaredMethod("save",com.google.gson.JsonObject.class); save.setAccessible(true); save.invoke(bridge,(Object)null);
                    var ownedBefore=new java.util.HashMap<>((java.util.Map<?,?>)ownedField.get(bridge));
                    var metadata=(Path)fileField.get(bridge);
                    check(Files.size(metadata)<32768,"checkpoint should contain a compact undo-log reference");
                    var undoLog=metadata.resolveSibling("su2mc-undo.jsonl");
                    check(Files.exists(undoLog),"append-only undo log missing");
                    Files.writeString(undoLog,"{\"remove\":["+staleOwned.getX()+","+staleOwned.getY()+","+staleOwned.getZ()+"],\"owned_removed\":true}\n"
                            +"{\"remove\":["+preservedOwned.getX()+","+preservedOwned.getY()+","+preservedOwned.getZ()+"]}\n",
                            java.nio.file.StandardOpenOption.APPEND);
                    var reloaded=new com.su2mc.SyncBridge();
                    var prepare=com.su2mc.SyncBridge.class.getDeclaredMethod("prepareWorld",net.minecraft.server.MinecraftServer.class,java.util.UUID.class); prepare.setAccessible(true);
                    var playerId=server.getPlayerManager().getPlayerList().getFirst().getUuid(); prepare.invoke(reloaded,server,playerId);
                    ownedBefore.remove(staleOwned);
                    check(ownedBefore.equals(ownedField.get(reloaded)),"owned state did not survive save/reload");
                    check(((java.util.Map<?,?>)ownedField.get(reloaded)).containsKey(preservedOwned),"undo recovery removed preserved ownership");
                    String originalState=Files.readString(metadata);
                    var legacyState=com.google.gson.JsonParser.parseString(originalState).getAsJsonObject();
                    legacyState.getAsJsonObject("undo").remove("checkpoint");
                    Files.writeString(metadata,legacyState.toString());
                    var legacyReload=new com.su2mc.SyncBridge(); prepare.invoke(legacyReload,server,playerId);
                    check(((java.util.Map<?,?>)ownedField.get(legacyReload)).containsKey(staleOwned),"legacy journal inferred an ownership removal");
                    Files.writeString(metadata,originalState);
                    String originalLog=Files.readString(undoLog);
                    String changedStamp=originalLog.replace("\"stamp\":\"undo-session:2\"","\"stamp\":\"newer-session:3\"");
                    check(!originalLog.equals(changedStamp),"undo test could not change journal stamp");
                    Files.writeString(undoLog,changedStamp);
                    var changedReload=new com.su2mc.SyncBridge(); prepare.invoke(changedReload,server,playerId);
                    check(((java.util.Map<?,?>)ownedField.get(changedReload)).containsKey(staleOwned),"checkpoint was applied to a different undo log");
                    Files.writeString(undoLog,originalLog);
                    check(reloaded.canUndo(),"undo history did not survive reload");
                    reloaded.undoImport(server,playerId); undoTick.invoke(reloaded);
                    check(level.getBlockState(edited).isAir(),"latest import not undone after reload");
                    check(level.getBlockState(pos).isOf(net.minecraft.block.Blocks.STONE),"undo removed an older import");
                    reloaded.undoImport(server,playerId); undoTick.invoke(reloaded);
                    check(level.getBlockState(pos).isOf(net.minecraft.block.Blocks.STONE),"second undo removed older import");
                    level.setBlockState(pos,net.minecraft.block.Blocks.AIR.getDefaultState(),3);
                    distant[0]=reloaded; far[0]=pos.add(512,5,0);
                    var ensure=com.su2mc.SyncBridge.class.getDeclaredMethod("ensureImportChunk",net.minecraft.util.math.BlockPos.class); ensure.setAccessible(true);
                    check(!(boolean)ensure.invoke(reloaded,far[0]),"distant region was already loaded");
                } catch(Exception e) { throw new RuntimeException(e); }
            });
            waitForServer(c,world.getServer(),server->server.getOverworld().getChunkManager().isChunkLoaded(far[0].getX()>>4,far[0].getZ()>>4),600);
            world.getServer().runOnServer(server->{
                var bridge=distant[0]; var p=far[0];
                var field=com.su2mc.SyncBridge.class.getDeclaredField("session"); field.setAccessible(true); field.set(bridge,"far-test");
                var row=new com.google.gson.JsonObject(); var xyz=new com.google.gson.JsonArray(); xyz.add(p.getX()); xyz.add(p.getY()); xyz.add(p.getZ()); row.add("pos",xyz); row.addProperty("op","set"); row.addProperty("block","minecraft:stone");
                var batch=new com.google.gson.JsonObject(); batch.addProperty("session_id","far-test"); var ops=new com.google.gson.JsonArray(); ops.add(row); batch.add("operations",ops);
                var validate=com.su2mc.SyncBridge.class.getDeclaredMethod("validateBatch",com.google.gson.JsonObject.class); validate.setAccessible(true); validate.invoke(bridge,batch);
                var apply=com.su2mc.SyncBridge.class.getDeclaredMethod("apply",com.google.gson.JsonObject.class); apply.setAccessible(true);
                check((boolean)apply.invoke(bridge,row),"placement beyond 256 blocks failed");
                check(server.getOverworld().getBlockState(p).isOf(net.minecraft.block.Blocks.STONE),"distant block missing");
                server.getOverworld().setBlockState(p,net.minecraft.block.Blocks.AIR.getDefaultState(),3);
                var release=com.su2mc.SyncBridge.class.getDeclaredMethod("releaseImportChunk"); release.setAccessible(true); release.invoke(bridge);
            });
            // Use a local HTTP peer to verify the actual tick branches keep alive.
            var heartbeats=new java.util.concurrent.atomic.AtomicInteger();
            com.sun.net.httpserver.HttpServer peer;
            try {
                peer=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
                peer.createContext("/v1/heartbeat",exchange->{
                    heartbeats.incrementAndGet(); exchange.getRequestBody().readAllBytes();
                    byte[] body="{\"pending\":0,\"conflicts\":0,\"skipped\":0}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200,body.length);
                    try(var output=exchange.getResponseBody()) { output.write(body); }
                });
                peer.start();
            } catch(java.io.IOException e) { throw new RuntimeException(e); }
            try {
                world.getServer().runOnServer(server->{
                    var bridge=distant[0];
                    for(String name:new String[]{"port","token","connected","nextPoll","nextHeartbeat","nextPairingCheck","undoRequested"}) {
                        var f=com.su2mc.SyncBridge.class.getDeclaredField(name); f.setAccessible(true);
                        f.set(bridge,switch(name) { case "port" -> peer.getAddress().getPort(); case "token" -> "test"; case "nextPoll","nextHeartbeat" -> 0L; case "nextPairingCheck" -> Long.MAX_VALUE; default -> true; });
                    }
                    bridge.tick(server);
                });
                waitForServer(c,world.getServer(),server->heartbeats.get()==1,100);
                waitForServer(c,world.getServer(),server->!busy(distant[0]),100);
                world.getServer().runOnServer(server->{
                    var bridge=distant[0];
                    for(String name:new String[]{"reverseScanning","reverseRadius","anchor","nextPoll","nextHeartbeat"}) {
                        var f=com.su2mc.SyncBridge.class.getDeclaredField(name); f.setAccessible(true);
                        f.set(bridge,switch(name) { case "reverseScanning" -> true; case "reverseRadius" -> 64; case "anchor" -> new net.minecraft.util.math.BlockPos(0,10000,0); default -> 0L; });
                    }
                    bridge.tick(server);
                });
                waitForServer(c,world.getServer(),server->heartbeats.get()==2,100);
                waitForServer(c,world.getServer(),server->!busy(distant[0]),100);
                world.getServer().runOnServer(server->{distant[0].stop(server);});
            } finally { peer.stop(0); }
            var input=c.getInput();
            input.resizeWindow(1280,720);
            c.waitTicks(5);
            input.setCursorPos(850,300);
            c.runOnClient(mc->mc.options.pauseOnLostFocus=true);
            input.pressKey(InputUtil.GLFW_KEY_K);
            c.waitTicks(2);
            c.runOnClient(mc->{
                check(SyncPanelOverlay.active(),"sidebar did not open");
                check(mc.currentScreen==null,"overlay installed a fullscreen Screen");
                check(org.lwjgl.glfw.GLFW.glfwGetInputMode(
                    mc.getWindow().getHandle(),org.lwjgl.glfw.GLFW.GLFW_CURSOR)
                    == org.lwjgl.glfw.GLFW.GLFW_CURSOR_NORMAL,"cursor not released");
            });
            c.runOnClient(mc->SyncTool.clientUse.accept(null)); c.waitTicks(2);
            c.runOnClient(mc->SyncTool.clientUse.accept(null)); c.waitTicks(2);
            c.runOnClient(mc->check(SyncPanelOverlay.active(),"repeated tool-use closed sidebar"));
            // The replacement for the removed pauseIfInactive API is verified through this focus callback.
            c.runOnClient(mc->{
                check(!mc.options.pauseOnLostFocus,"focus pause still enabled");
                var focus=mc.getWindow().getClass().getDeclaredMethod("onWindowFocusChanged",long.class,boolean.class); focus.setAccessible(true); focus.invoke(mc.getWindow(),mc.getWindow().getHandle(),false);
            });
            c.waitTicks(8);
            c.runOnClient(mc->{
                check(SyncPanelOverlay.isOpen(),"sidebar closed after focus loss");
                check(mc.currentScreen==null && !mc.isPaused(),"game paused on focus loss");
                var focus=mc.getWindow().getClass().getDeclaredMethod("onWindowFocusChanged",long.class,boolean.class); focus.setAccessible(true); focus.invoke(mc.getWindow(),mc.getWindow().getHandle(),true);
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
            c.runOnClient(mc->{
                var event=new net.minecraft.client.input.KeyInput(InputUtil.GLFW_KEY_W,0,0);
                check(!SyncPanelOverlay.key(event,InputUtil.GLFW_PRESS),
                    "outside keyboard was consumed");
                check(mc.options.forwardKey.isPressed(),
                    "outside keyboard did not reach game");
            });
            input.setCursorPos(40,120); c.waitTick();
            c.runOnClient(mc->check(!mc.options.forwardKey.isPressed(),"movement stuck after entering sidebar"));
            c.runOnClient(mc->SyncPanelOverlay.key(
                new net.minecraft.client.input.KeyInput(InputUtil.GLFW_KEY_W,0,0),
                InputUtil.GLFW_RELEASE));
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
                var field=SyncPanelOverlay.class.getDeclaredField("panel"); field.setAccessible(true);
                var panel=field.get(null); var radius=SyncScreen.class.getDeclaredField("exportRadius"); radius.setAccessible(true);
                check(radius.getInt(panel)==64,"slider did not retain capture outside UI");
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
            c.takeScreenshot("su2mc-left-sidebar");
            input.pressKey(InputUtil.GLFW_KEY_ESCAPE); c.waitTick();
            c.runOnClient(mc->{check(!SyncPanelOverlay.isOpen(),"escape did not close sidebar"); check(mc.options.pauseOnLostFocus,"focus pause setting not restored"); check(mc.mouse.isCursorLocked(),"cursor not restored");check(mc.currentScreen==null,"escape leaked to pause menu");});
            try { Files.writeString(Path.of("panel-gametest-result.json"),"{\"ok\":true,\"checks\":[\"512-block distant chunk load and placement; compact undo-log reload; undo and air-only placement protection\",\"HUD-only sidebar and free cursor\",\"middle-only camera movement\",\"UI/game keyboard routing and held-key release\",\"slider capture outside sidebar without world attack\",\"escape close and cursor restoration\"]}"); } catch(Exception e) { throw new RuntimeException(e); }
        } catch(ReflectiveOperationException e) { throw new RuntimeException(e); }
    }
}
