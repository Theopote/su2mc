package com.su2mc.client.mixin;

import com.su2mc.client.SyncPanelOverlay;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.Mouse;
import net.minecraft.client.input.MouseInput;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Port of FormaCraft {@code MouseMixin} for the SU2MC sidebar.
 * Look gating and button cancel rules match that project line-for-line.
 */
@Mixin(Mouse.class)
public class MouseHandlerMixin {

    @Shadow @Final private MinecraftClient client;
    @Shadow private double cursorDeltaX;
    @Shadow private double cursorDeltaY;

    @Unique private boolean su2mc$middleDown;
    @Unique private boolean su2mc$leftDown;

    @Inject(method="onCursorPos",at=@At("HEAD"))
    private void su2mc$onCursorPosHead(long window,double x,double y,CallbackInfo ci) {
        if(!SyncPanelOverlay.acceptsInput()) return;
        // Use the same scaleX/Y math as vanilla Screens / widget hit tests.
        SyncPanelOverlay.updateMouse(Mouse.scaleX(client.getWindow(),x),Mouse.scaleY(client.getWindow(),y));
    }

    @Inject(method="onCursorPos",at=@At("RETURN"))
    private void su2mc$onCursorPosReturn(long window,double x,double y,CallbackInfo ci) {
        // FormaCraft: after vanilla filled cursorDelta*, decide look vs block.
        // UI closed / inactive / unfocused → do not touch deltas (other mods keep full look control).
        if(!SyncPanelOverlay.acceptsInput()) return;

        double sx=Mouse.scaleX(client.getWindow(),x);
        double sy=Mouse.scaleY(client.getWindow(),y);
        boolean inside=SyncPanelOverlay.isMouseInsideUI(sx,sy);

        // Slider drag: keep UI ownership even if cursor leaves the panel.
        if(su2mc$leftDown) {
            if(SyncPanelOverlay.onMouseDragged(sx,sy)) {
                cursorDeltaX=0;
                cursorDeltaY=0;
                return;
            }
        }

        if(inside) {
            cursorDeltaX=0;
            cursorDeltaY=0;
        } else if(su2mc$middleDown) {
            double sens=client.options.getMouseSensitivity().getValue()*0.6+0.2;
            sens*=sens*sens*8.0;
            if(client.player!=null)
                client.player.changeLookDirection(cursorDeltaX*sens,cursorDeltaY*sens);
            cursorDeltaX=0;
            cursorDeltaY=0;
        } else {
            cursorDeltaX=0;
            cursorDeltaY=0;
        }
    }

    @Inject(method="onMouseButton",at=@At("HEAD"),cancellable=true)
    private void su2mc$onMouseButton(long window,MouseInput mouseInput,int action,CallbackInfo ci) {
        if(!SyncPanelOverlay.acceptsInput()) {
            su2mc$middleDown=false;
            su2mc$leftDown=false;
            return;
        }

        int button=mouseInput.button();
        double mouseX=client.mouse.getScaledX(client.getWindow());
        double mouseY=client.mouse.getScaledY(client.getWindow());
        SyncPanelOverlay.updateMouse(mouseX,mouseY);

        // Track buttons before UI routing (FormaCraft).
        if(button==2) su2mc$middleDown=action==1;
        else if(button==0) su2mc$leftDown=action==1;

        boolean uiHandled=SyncPanelOverlay.onMouseClick(mouseX,mouseY,button,action);
        if(uiHandled) {
            if(action==0 && button==0) SyncPanelOverlay.onMouseReleased(mouseX,mouseY,button);
            ci.cancel();
            return;
        }

        // Middle press: look only, never pick-block. Release is left to vanilla.
        if(button==2 && action==1) {
            ci.cancel();
            return;
        }

        // Outside UI: do not cancel — vanilla handles attack/use (FormaCraft).
        if(action==0 && button==0) SyncPanelOverlay.onMouseReleased(mouseX,mouseY,button);
    }

    @Inject(method="onMouseScroll",at=@At("HEAD"),cancellable=true)
    private void su2mc$onMouseScroll(long window,double horizontalAmount,double verticalAmount,CallbackInfo ci) {
        if(!SyncPanelOverlay.acceptsInput()) return;

        double mouseX=SyncPanelOverlay.getMouseX();
        double mouseY=SyncPanelOverlay.getMouseY();
        if(!SyncPanelOverlay.isMouseInsideUI(mouseX,mouseY)) return; // outside → vanilla

        SyncPanelOverlay.onMouseScroll(mouseX,mouseY,horizontalAmount,verticalAmount);
        ci.cancel();
    }
}
