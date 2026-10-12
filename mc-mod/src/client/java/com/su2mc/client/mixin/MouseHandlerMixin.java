package com.su2mc.client.mixin;

import com.su2mc.client.SyncPanelOverlay;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;
import net.minecraft.client.input.MouseButtonInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MouseHandler.class)
public abstract class MouseHandlerMixin {
    @Shadow private double accumulatedDX, accumulatedDY;
    @Shadow private boolean isLeftPressed, isMiddlePressed, isRightPressed;
    @Unique private boolean su2mc$currentWindow(long window) { return window!=0 && window==Minecraft.getInstance().getWindow().handle(); }
    @Inject(method="onButton",at=@At("HEAD"),cancellable=true)
    private void routeButton(long window,MouseButtonInfo info,int action,CallbackInfo ci) {
        if(!su2mc$currentWindow(window) || !SyncPanelOverlay.active()) return;
        SyncPanelOverlay.button(info,action);
        isLeftPressed=SyncPanelOverlay.worldButton(InputConstants.MOUSE_BUTTON_LEFT);
        isRightPressed=SyncPanelOverlay.worldButton(InputConstants.MOUSE_BUTTON_RIGHT);
        isMiddlePressed=false; // Reserved for looking, never triggers pick-block.
        ci.cancel();
    }
    @Inject(method="onScroll",at=@At("HEAD"),cancellable=true)
    private void routeScroll(long window,double horizontal,double vertical,CallbackInfo ci) {
        if(su2mc$currentWindow(window) && SyncPanelOverlay.active() && SyncPanelOverlay.scroll(horizontal,vertical)) ci.cancel();
    }
    @Inject(method="onMove",at=@At("RETURN"))
    private void routeMove(long window,double x,double y,double dx,double dy,CallbackInfo ci) {
        if(!su2mc$currentWindow(window) || !SyncPanelOverlay.active()) return;
        var mc=Minecraft.getInstance();
        SyncPanelOverlay.moved(MouseHandler.getScaledXPos(mc.getWindow(),x),MouseHandler.getScaledYPos(mc.getWindow(),y));
    }
    @Inject(method="handleAccumulatedMovement",at=@At("HEAD"))
    private void routeLook(CallbackInfo ci) {
        if(SyncPanelOverlay.consumeMouseReset()) {
            isLeftPressed=false; isMiddlePressed=false; isRightPressed=false;
            accumulatedDX=0; accumulatedDY=0;
        }
        if(!SyncPanelOverlay.active()) return;
        SyncPanelOverlay.look(accumulatedDX,accumulatedDY);
        accumulatedDX=0; accumulatedDY=0;
        isLeftPressed=SyncPanelOverlay.worldButton(InputConstants.MOUSE_BUTTON_LEFT);
        isRightPressed=SyncPanelOverlay.worldButton(InputConstants.MOUSE_BUTTON_RIGHT);
        isMiddlePressed=false;
    }
    @Inject(method="grabMouse",at=@At("HEAD"),cancellable=true)
    private void keepCursorFree(CallbackInfo ci) { if(SyncPanelOverlay.active()) ci.cancel(); }
}
