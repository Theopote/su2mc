package com.su2mc.client.mixin;

import com.su2mc.client.SyncPanelOverlay;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.Mouse;
import net.minecraft.client.input.MouseInput;
import net.minecraft.client.util.InputUtil;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Mouse.class)
public abstract class MouseHandlerMixin {
    @Shadow private double cursorDeltaX, cursorDeltaY;
    @Shadow private boolean leftButtonClicked, middleButtonClicked, rightButtonClicked;
    @Unique private boolean su2mc$currentWindow(long window) { return window!=0 && window==MinecraftClient.getInstance().getWindow().getHandle(); }
    @Inject(method="onMouseButton",at=@At("HEAD"),cancellable=true)
    private void routeButton(long window,MouseInput info,int action,CallbackInfo ci) {
        if(!su2mc$currentWindow(window) || !SyncPanelOverlay.active()) return;
        SyncPanelOverlay.button(info,action);
        leftButtonClicked=SyncPanelOverlay.worldButton(InputUtil.GLFW_MOUSE_BUTTON_LEFT);
        rightButtonClicked=SyncPanelOverlay.worldButton(InputUtil.GLFW_MOUSE_BUTTON_RIGHT);
        middleButtonClicked=false; // Reserved for looking, never triggers pick-block.
        ci.cancel();
    }
    @Inject(method="onMouseScroll",at=@At("HEAD"),cancellable=true)
    private void routeScroll(long window,double horizontal,double vertical,CallbackInfo ci) {
        if(su2mc$currentWindow(window) && SyncPanelOverlay.active() && SyncPanelOverlay.scroll(horizontal,vertical)) ci.cancel();
    }
    @Inject(method="onCursorPos",at=@At("RETURN"))
    private void routeMove(long window,double x,double y,CallbackInfo ci) {
        if(!su2mc$currentWindow(window) || !SyncPanelOverlay.active()) return;
        var mc=MinecraftClient.getInstance();
        SyncPanelOverlay.moved(Mouse.scaleX(mc.getWindow(),x),Mouse.scaleY(mc.getWindow(),y));
    }
    @Inject(method="tick",at=@At("HEAD"))
    private void routeLook(CallbackInfo ci) {
        if(SyncPanelOverlay.consumeMouseReset()) {
            leftButtonClicked=false; middleButtonClicked=false; rightButtonClicked=false;
            cursorDeltaX=0; cursorDeltaY=0;
        }
        if(!SyncPanelOverlay.active()) return;
        SyncPanelOverlay.look(cursorDeltaX,cursorDeltaY);
        cursorDeltaX=0; cursorDeltaY=0;
        leftButtonClicked=SyncPanelOverlay.worldButton(InputUtil.GLFW_MOUSE_BUTTON_LEFT);
        rightButtonClicked=SyncPanelOverlay.worldButton(InputUtil.GLFW_MOUSE_BUTTON_RIGHT);
        middleButtonClicked=false;
    }
    @Inject(method="lockCursor",at=@At("HEAD"),cancellable=true)
    private void keepCursorFree(CallbackInfo ci) { if(SyncPanelOverlay.active()) ci.cancel(); }
}
