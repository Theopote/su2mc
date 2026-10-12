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
    public void runTest(ClientGameTestContext c) {
        try(var world=c.worldBuilder().create()) {
            var input=c.getInput();
            input.resizeWindow(1280,720);
            c.waitTicks(5);
            input.setCursorPos(850,300);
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
                check(radius.getInt(panel)==16,"slider did not retain capture outside UI");
                check(!mc.options.keyAttack.isDown(),"slider drag became world attack");
            });
            input.setCursorPos(40,120); input.scroll(30); c.waitTicks(2);
            c.takeScreenshot("su2mc-left-sidebar");
            input.pressKey(InputConstants.KEY_ESCAPE); c.waitTick();
            c.runOnClient(mc->{check(!SyncPanelOverlay.isOpen(),"escape did not close sidebar"); check(mc.mouseHandler.isMouseGrabbed(),"cursor not restored");check(mc.gui.screen()==null,"escape leaked to pause menu");});
            try { Files.writeString(Path.of("panel-gametest-result.json"),"{\"ok\":true,\"checks\":[\"HUD-only sidebar and free cursor\",\"middle-only camera movement\",\"UI/game keyboard routing and held-key release\",\"slider capture outside sidebar without world attack\",\"escape close and cursor restoration\"]}"); } catch(Exception e) { throw new RuntimeException(e); }
        } catch(ReflectiveOperationException e) { throw new RuntimeException(e); }
    }
}
