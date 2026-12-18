package com.su2mc.client.mixin;

import com.su2mc.client.SyncPanelOverlay;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.Keyboard;
import net.minecraft.client.input.KeyInput;
import net.minecraft.client.input.CharInput;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = Keyboard.class, priority = 500)
public abstract class KeyboardHandlerMixin {
    @Inject(method="onKey",at=@At("HEAD"),cancellable=true)
    private void routeKey(long window,int action,KeyInput event,CallbackInfo ci) {
        if(window!=0 && window==MinecraftClient.getInstance().getWindow().getHandle() && SyncPanelOverlay.key(event,action)) ci.cancel();
    }
    @Inject(method="onChar",at=@At("HEAD"),cancellable=true)
    private void routeCharacter(long window,CharInput event,CallbackInfo ci) {
        if(window!=0 && window==MinecraftClient.getInstance().getWindow().getHandle() && SyncPanelOverlay.character(event)) ci.cancel();
    }
}
