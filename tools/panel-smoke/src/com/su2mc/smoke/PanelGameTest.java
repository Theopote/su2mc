package com.su2mc.smoke;
import com.su2mc.client.SyncPanelOverlay;
import com.su2mc.client.SyncScreen;
import com.su2mc.SyncTool;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.client.gui.components.AbstractSliderButton;
import java.nio.file.Files;
import java.nio.file.Path;

public final class PanelGameTest implements FabricClientGameTest {
    private static void check(boolean result,String detail) { if(!result) throw new AssertionError(detail); }
    private static boolean busy(com.su2mc.SyncBridge bridge) {
        try { var f=com.su2mc.SyncBridge.class.getDeclaredField("busy"); f.setAccessible(true); return (boolean)f.get(bridge); }
        catch(ReflectiveOperationException e) { throw new RuntimeException(e); }
    }
    public void runTest(ClientGameTestContext c) {
        try(var world=c.worldBuilder().create()) {
            final com.su2mc.SyncBridge[] distant={null};
            final net.minecraft.core.BlockPos[] far={null};
            world.getServer().runOnServer(server -> {
                try {
                    var level=server.overworld();
                    var bridge=new com.su2mc.SyncBridge();
                    var field=com.su2mc.SyncBridge.class.getDeclaredField("level"); field.setAccessible(true); field.set(bridge,level);
                    var apply=com.su2mc.SyncBridge.class.getDeclaredMethod("apply",com.google.gson.JsonObject.class); apply.setAccessible(true);
                    var pos=server.getPlayerList().getPlayers().getFirst().blockPosition().offset(2,5,2);
                    level.setBlock(pos,net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(),3);
                    var op=new com.google.gson.JsonObject(); var xyz=new com.google.gson.JsonArray(); xyz.add(pos.getX()); xyz.add(pos.getY()); xyz.add(pos.getZ());
                    op.add("pos",xyz); op.addProperty("op","set"); op.addProperty("block","minecraft:stone");
                    check((boolean)apply.invoke(bridge,op),"air position was not filled");
                    op.addProperty("block","minecraft:red_concrete");
                    check(!(boolean)apply.invoke(bridge,op),"previous SU block was overwritten");
                    check(level.getBlockState(pos).is(net.minecraft.world.level.block.Blocks.STONE),"existing stone changed");
                    level.setBlock(pos,net.minecraft.world.level.block.Blocks.DIRT.defaultBlockState(),3);
                    check(!(boolean)apply.invoke(bridge,op),"player block was overwritten");
                    level.setBlock(pos,net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(),3);
                    check((boolean)apply.invoke(bridge,op),"a cleared position could not be filled again");
                    op.addProperty("op","release"); check(!(boolean)apply.invoke(bridge,op),"release deleted a placed block");
                    check(level.getBlockState(pos).is(net.minecraft.core.registries.BuiltInRegistries.BLOCK.getValue(net.minecraft.resources.Identifier.parse("minecraft:red_concrete"))),"placed block disappeared");
                    var edited=pos.offset(1,0,0);
                    xyz.set(0,new com.google.gson.JsonPrimitive(edited.getX())); op.addProperty("op","set"); op.addProperty("block","minecraft:stone");
                    level.setBlock(edited,net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(),3);
                    check((boolean)apply.invoke(bridge,op),"second placement failed");
                    level.setBlock(edited,net.minecraft.world.level.block.Blocks.DIRT.defaultBlockState(),3);
                    for(String name:new String[]{"server","anchor","stateFile","worldId","worldLoaded"}) {
                        var f=com.su2mc.SyncBridge.class.getDeclaredField(name); f.setAccessible(true);
                        f.set(bridge,switch(name) { case "server" -> server; case "anchor" -> pos; case "stateFile" -> Path.of("undo-test.json"); case "worldId" -> "undo-test"; default -> true; });
                    }
                    bridge.undoImport(server,server.getPlayerList().getPlayers().getFirst().getUUID());
                    var undoTick=com.su2mc.SyncBridge.class.getDeclaredMethod("undoTick"); undoTick.setAccessible(true); undoTick.invoke(bridge);
                    check(level.getBlockState(pos).isAir(),"undo did not remove imported block");
                    check(level.getBlockState(edited).is(net.minecraft.world.level.block.Blocks.DIRT),"undo deleted player edit");
                    check(!bridge.canUndo() && bridge.paused(),"undo did not consume history and pause generation");
                    check(Files.readString(Path.of("undo-test.json")).contains("undo-test"),"undo state not saved");
                    level.setBlock(edited,net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(),3);
                    var batchField=com.su2mc.SyncBridge.class.getDeclaredField("batch"); batchField.setAccessible(true);
                    var stamp=new com.google.gson.JsonObject(); stamp.addProperty("session_id","undo-session"); stamp.addProperty("revision",1); batchField.set(bridge,stamp);
                    xyz.set(0,new com.google.gson.JsonPrimitive(pos.getX()));
                    check((boolean)apply.invoke(bridge,op),"older import failed");
                    stamp=new com.google.gson.JsonObject(); stamp.addProperty("session_id","undo-session"); stamp.addProperty("revision",2); batchField.set(bridge,stamp);
                    xyz.set(0,new com.google.gson.JsonPrimitive(edited.getX()));
                    check((boolean)apply.invoke(bridge,op),"latest import failed");
                    batchField.set(bridge,null);
                    var fileField=com.su2mc.SyncBridge.class.getDeclaredField("stateFile"); fileField.setAccessible(true);
                    fileField.set(bridge,server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT).resolve("su2mc-state.json"));
                    var save=com.su2mc.SyncBridge.class.getDeclaredMethod("save",com.google.gson.JsonObject.class); save.setAccessible(true); save.invoke(bridge,(Object)null);
                    var metadata=(Path)fileField.get(bridge);
                    check(Files.size(metadata)<32768,"checkpoint should contain a compact undo-log reference");
                    check(Files.exists(metadata.resolveSibling("su2mc-undo.jsonl")),"append-only undo log missing");
                    var reloaded=new com.su2mc.SyncBridge();
                    var prepare=com.su2mc.SyncBridge.class.getDeclaredMethod("prepareWorld",net.minecraft.server.MinecraftServer.class,java.util.UUID.class); prepare.setAccessible(true);
                    var playerId=server.getPlayerList().getPlayers().getFirst().getUUID(); prepare.invoke(reloaded,server,playerId);
                    check(reloaded.canUndo(),"undo history did not survive reload");
                    reloaded.undoImport(server,playerId); undoTick.invoke(reloaded);
                    check(level.getBlockState(edited).isAir(),"latest import not undone after reload");
                    check(level.getBlockState(pos).is(net.minecraft.world.level.block.Blocks.STONE),"undo removed an older import");
                    reloaded.undoImport(server,playerId); undoTick.invoke(reloaded);
                    check(level.getBlockState(pos).is(net.minecraft.world.level.block.Blocks.STONE),"second undo removed older import");
                    level.setBlock(pos,net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(),3);
                    distant[0]=reloaded; far[0]=pos.offset(512,5,0);
                    var ensure=com.su2mc.SyncBridge.class.getDeclaredMethod("ensureImportChunk",net.minecraft.core.BlockPos.class); ensure.setAccessible(true);
                    check(!(boolean)ensure.invoke(reloaded,far[0]),"distant region was already loaded");
                } catch(Exception e) { throw new RuntimeException(e); }
            });
            world.getServer().waitFor(server->server.overworld().getChunkSource().hasChunk(far[0].getX()>>4,far[0].getZ()>>4),600);
            world.getServer().runOnServer(server->{
                var bridge=distant[0]; var p=far[0];
                var field=com.su2mc.SyncBridge.class.getDeclaredField("session"); field.setAccessible(true); field.set(bridge,"far-test");
                var row=new com.google.gson.JsonObject(); var xyz=new com.google.gson.JsonArray(); xyz.add(p.getX()); xyz.add(p.getY()); xyz.add(p.getZ()); row.add("pos",xyz); row.addProperty("op","set"); row.addProperty("block","minecraft:stone");
                var batch=new com.google.gson.JsonObject(); batch.addProperty("session_id","far-test"); var ops=new com.google.gson.JsonArray(); ops.add(row); batch.add("operations",ops);
                var validate=com.su2mc.SyncBridge.class.getDeclaredMethod("validateBatch",com.google.gson.JsonObject.class); validate.setAccessible(true); validate.invoke(bridge,batch);
                var apply=com.su2mc.SyncBridge.class.getDeclaredMethod("apply",com.google.gson.JsonObject.class); apply.setAccessible(true);
                check((boolean)apply.invoke(bridge,row),"placement beyond 256 blocks failed");
                check(server.overworld().getBlockState(p).is(net.minecraft.world.level.block.Blocks.STONE),"distant block missing");
                server.overworld().setBlock(p,net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(),3);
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
                world.getServer().waitFor(server->heartbeats.get()==1,100);
                world.getServer().waitFor(server->!busy(distant[0]),100);
                world.getServer().runOnServer(server->{
                    var bridge=distant[0];
                    for(String name:new String[]{"reverseScanning","reverseRadius","anchor","nextPoll","nextHeartbeat"}) {
                        var f=com.su2mc.SyncBridge.class.getDeclaredField(name); f.setAccessible(true);
                        f.set(bridge,switch(name) { case "reverseScanning" -> true; case "reverseRadius" -> 64; case "anchor" -> new net.minecraft.core.BlockPos(0,10000,0); default -> 0L; });
                    }
                    bridge.tick(server);
                });
                world.getServer().waitFor(server->heartbeats.get()==2,100);
                world.getServer().waitFor(server->!busy(distant[0]),100);
                world.getServer().runOnServer(server->{distant[0].stop(server);});
            } finally { peer.stop(0); }
            var input=c.getInput();
            input.resizeWindow(1280,720);
            c.waitTicks(5);
            input.setCursorPos(850,300);
            c.runOnClient(mc->mc.options.pauseOnLostFocus=true);
            input.pressKey(InputConstants.KEY_K);
            c.waitTicks(2);
            c.runOnClient(mc->{
                check(SyncPanelOverlay.active(),"sidebar did not open");
                check(mc.gui.screen()==null,"overlay installed a fullscreen Screen");
                check(!mc.mouseHandler.isMouseGrabbed(),"cursor not released");
            });
            c.runOnClient(mc->SyncTool.clientUse.accept(null)); c.waitTicks(2);
            c.runOnClient(mc->SyncTool.clientUse.accept(null)); c.waitTicks(2);
            c.runOnClient(mc->check(SyncPanelOverlay.active(),"repeated tool-use closed sidebar"));
            c.runOnClient(mc->{
                check(!mc.options.pauseOnLostFocus,"focus pause still enabled");
                var focus=mc.getWindow().getClass().getDeclaredMethod("onFocus",boolean.class); focus.setAccessible(true); focus.invoke(mc.getWindow(),false);
            });
            c.waitTicks(8);
            c.runOnClient(mc->{
                check(SyncPanelOverlay.isOpen(),"sidebar closed after focus loss");
                var pause=mc.getClass().getDeclaredMethod("pauseIfInactive"); pause.setAccessible(true); pause.invoke(mc);
                check(mc.gui.screen()==null && !mc.isPaused(),"game paused on focus loss");
                var focus=mc.getWindow().getClass().getDeclaredMethod("onFocus",boolean.class); focus.setAccessible(true); focus.invoke(mc.getWindow(),true);
            });
            c.waitTick();
            double[] collapse=c.computeOnClient(mc->{
                var field=SyncPanelOverlay.class.getDeclaredField("panel"); field.setAccessible(true);
                var panel=field.get(null); var button=SyncScreen.class.getDeclaredField("collapseButton"); button.setAccessible(true);
                var widget=(net.minecraft.client.gui.components.Button)button.get(panel);
                double scale=(double)mc.getWindow().getScreenWidth()/mc.getWindow().getGuiScaledWidth();
                return new double[]{(widget.getX()+8)*scale,(widget.getY()+8)*scale};
            });
            input.setCursorPos(collapse[0],collapse[1]); input.holdMouse(InputConstants.MOUSE_BUTTON_LEFT); input.releaseMouse(InputConstants.MOUSE_BUTTON_LEFT); c.waitTick();
            c.runOnClient(mc->check(SyncPanelOverlay.collapsed(),"collapse button did not collapse panel"));
            input.setCursorPos(8,300); input.holdMouse(InputConstants.MOUSE_BUTTON_LEFT); input.releaseMouse(InputConstants.MOUSE_BUTTON_LEFT); c.waitTick();
            c.runOnClient(mc->{check(!SyncPanelOverlay.collapsed(),"left tab did not expand panel");check(!mc.options.keyAttack.isDown(),"tab click leaked to world attack");});
            input.setCursorPos(850,300);
            float yaw=c.computeOnClient(mc->mc.player.getYRot());
            input.moveCursor(30,0); c.waitTicks(2);
            check(Math.abs(c.computeOnClient(mc->mc.player.getYRot())-yaw)<0.001,"camera moved without middle button");
            input.holdMouse(InputConstants.MOUSE_BUTTON_MIDDLE);
            input.moveCursor(30,0); c.waitTicks(2);
            check(Math.abs(c.computeOnClient(mc->mc.player.getYRot())-yaw)>0.1,"middle drag did not turn camera");
            input.releaseMouse(InputConstants.MOUSE_BUTTON_MIDDLE);
            input.setCursorPos(40,120); c.waitTick();
            input.holdKey(InputConstants.KEY_W); c.waitTicks(2);
            c.runOnClient(mc->check(!mc.options.keyUp.isDown(),"UI keyboard leaked to movement"));
            input.releaseKey(InputConstants.KEY_W);
            input.setCursorPos(850,300); input.holdKey(InputConstants.KEY_W); c.waitTicks(2);
            c.runOnClient(mc->check(mc.options.keyUp.isDown(),"outside keyboard did not reach game"));
            input.setCursorPos(40,120); c.waitTick();
            c.runOnClient(mc->check(!mc.options.keyUp.isDown(),"movement stuck after entering sidebar"));
            input.releaseKey(InputConstants.KEY_W);
            input.scroll(-6); c.waitTick();
            double[] slider=c.computeOnClient(mc->{
                var field=SyncPanelOverlay.class.getDeclaredField("panel"); field.setAccessible(true);
                var panel=(SyncScreen)field.get(null);
                var widget=(AbstractSliderButton)panel.children().stream().filter(w->w instanceof AbstractSliderButton).findFirst().orElseThrow();
                double sx=(double)mc.getWindow().getScreenWidth()/mc.getWindow().getGuiScaledWidth();
                double sy=(double)mc.getWindow().getScreenHeight()/mc.getWindow().getGuiScaledHeight();
                return new double[]{(widget.getX()+8)*sx,(widget.getY()+10)*sy};
            });
            input.setCursorPos(slider[0],slider[1]); input.holdMouse(InputConstants.MOUSE_BUTTON_LEFT);
            input.setCursorPos(850,slider[1]); c.waitTicks(2);
            input.releaseMouse(InputConstants.MOUSE_BUTTON_LEFT);
            c.runOnClient(mc->{
                var field=SyncPanelOverlay.class.getDeclaredField("panel"); field.setAccessible(true);
                var panel=field.get(null); var radius=SyncScreen.class.getDeclaredField("exportRadius"); radius.setAccessible(true);
                check(radius.getInt(panel)==64,"slider did not retain capture outside UI");
                check(!mc.options.keyAttack.isDown(),"slider drag became world attack");
            });
            double[] undoHover=c.computeOnClient(mc->{
                var field=SyncPanelOverlay.class.getDeclaredField("panel"); field.setAccessible(true); var panel=field.get(null);
                var undo=SyncScreen.class.getDeclaredField("undoButton"); undo.setAccessible(true);
                var widget=(net.minecraft.client.gui.components.Button)undo.get(panel);
                double scale=(double)mc.getWindow().getScreenWidth()/mc.getWindow().getGuiScaledWidth();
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
            input.pressKey(InputConstants.KEY_ESCAPE); c.waitTick();
            c.runOnClient(mc->{check(!SyncPanelOverlay.isOpen(),"escape did not close sidebar"); check(mc.options.pauseOnLostFocus,"focus pause setting not restored"); check(mc.mouseHandler.isMouseGrabbed(),"cursor not restored");check(mc.gui.screen()==null,"escape leaked to pause menu");});
            try { Files.writeString(Path.of("panel-gametest-result.json"),"{\"ok\":true,\"checks\":[\"512-block distant chunk load and placement; compact undo-log reload; undo and air-only placement protection\",\"HUD-only sidebar and free cursor\",\"middle-only camera movement\",\"UI/game keyboard routing and held-key release\",\"slider capture outside sidebar without world attack\",\"escape close and cursor restoration\"]}"); } catch(Exception e) { throw new RuntimeException(e); }
        } catch(ReflectiveOperationException e) { throw new RuntimeException(e); }
    }
}
