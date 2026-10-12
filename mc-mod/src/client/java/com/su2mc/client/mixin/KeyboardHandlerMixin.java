package com.su2mc.client.mixin;

import com.su2mc.client.SyncPanelOverlay;
import net.minecraft.client.Minecraft;
import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.CharacterEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(KeyboardHandler.class)
public abstract class KeyboardHandlerMixin {
    @Inject(method="keyPress",at=@At("HEAD"),cancellable=true)
    private void routeKey(long window,int action,KeyEvent event,CallbackInfo ci) {
        if(window!=0 && window==Minecraft.getInstance().getWindow().handle() && SyncPanelOverlay.key(event,action)) ci.cancel();
    }
    @Inject(method="charTyped",at=@At("HEAD"),cancellable=true)
    private void routeCharacter(long window,CharacterEvent event,CallbackInfo ci) {
        if(window!=0 && window==Minecraft.getInstance().getWindow().handle() && SyncPanelOverlay.character(event)) ci.cancel();
    }
}
