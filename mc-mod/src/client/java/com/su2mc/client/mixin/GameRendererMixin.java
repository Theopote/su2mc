package com.su2mc.client.mixin;

import com.su2mc.client.SyncPanelOverlay;
import net.minecraft.client.render.GameRenderer;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GameRenderer.class)
public abstract class GameRendererMixin {
    /** Hide first-person arms/held item while the sync sidebar is open. */
    @Inject(method="renderHand",at=@At("HEAD"),cancellable=true)
    private void su2mc$hideHands(float tickProgress, boolean sleeping, Matrix4f positionMatrix, CallbackInfo ci) {
        if(SyncPanelOverlay.hidesVanillaHud()) ci.cancel();
    }
}
