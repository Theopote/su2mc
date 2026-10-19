package com.su2mc.client.mixin;

import com.su2mc.client.SyncPanelOverlay;
import net.minecraft.client.MinecraftClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * FormaCraft MinecraftClientMixin: when the cursor is over the sidebar, skip
 * {@code handleInputEvents} so residual KeyBinding presses cannot keep moving/attacking.
 */
@Mixin(MinecraftClient.class)
public class MinecraftClientMixin {
    @Inject(method="handleInputEvents",at=@At("HEAD"),cancellable=true)
    private void su2mc$blockWhileOverUi(CallbackInfo ci) {
        if(!SyncPanelOverlay.isOpen()) return;
        MinecraftClient client=(MinecraftClient)(Object)this;
        if(client.currentScreen!=null) return;
        double scale=client.getWindow().getScaleFactor();
        SyncPanelOverlay.updateMouse(client.mouse.getX()/scale,client.mouse.getY()/scale);
        if(SyncPanelOverlay.isMouseInsideUI()) ci.cancel();
    }
}
