package com.su2mc.client.mixin;

import com.su2mc.client.SyncPanelOverlay;
import net.minecraft.client.option.KeyBinding;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** KeyBindingMixin: while the cursor is over the sidebar, do not re-poll GLFW into KeyBindings. */
@Mixin(value = KeyBinding.class, priority = 500)
public class KeyBindingMixin {
    @Inject(method="updatePressedStates",at=@At("HEAD"),cancellable=true)
    private static void su2mc$blockWhileOverUi(CallbackInfo ci) {
        if(SyncPanelOverlay.acceptsInput() && SyncPanelOverlay.isMouseInsideUI()) ci.cancel();
    }
}
