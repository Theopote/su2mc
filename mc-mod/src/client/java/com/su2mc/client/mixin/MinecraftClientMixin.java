package com.su2mc.client.mixin;

import com.su2mc.client.SyncPanelOverlay;
import net.minecraft.client.MinecraftClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * MinecraftClientMixin: when the cursor is over the sidebar, skip
 * {@code handleInputEvents} so residual KeyBinding presses cannot keep moving/attacking.
 */
@Mixin(value = MinecraftClient.class, priority = 500)
public class MinecraftClientMixin {
    @Inject(method="handleInputEvents",at=@At("HEAD"),cancellable=true)
    private void su2mc$blockWhileOverUi(CallbackInfo ci) {
        if(!SyncPanelOverlay.acceptsInput()) return;
        MinecraftClient client=(MinecraftClient)(Object)this;
        if(client.currentScreen!=null) return;
        SyncPanelOverlay.syncMouseFromClient();
        if(SyncPanelOverlay.isMouseInsideUI()) ci.cancel();
    }
}
