package com.su2mc.smoke.mixin;

import net.fabricmc.fabric.impl.client.gametest.util.ClientGameTestImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.slf4j.Logger;

@Mixin(value = ClientGameTestImpl.class, remap = false)
public abstract class WorldLoadTimeoutMixin {
    @ModifyConstant(method = "waitForWorldLoad", constant = @Constant(intValue = 1200), require = 1)
    private static int allowSlowWorldStartup(int original) {
        // Keep a generous CI budget, but silence per-tick INFO spam below so the wait
        // itself does not stall world generation on Ubuntu/Xvfb runners.
        return 6000;
    }

    @Redirect(
            method = "isWorldLoadingFinished",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/slf4j/Logger;info(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;)V"
            ),
            require = 1
    )
    private static void silencePerTickWorldLoadLog(Logger logger, String format, Object level, Object screen) {
        // Fabric logs on every wait tick; thousands of INFO lines slow CI enough to hit
        // "Timeout loading world" before the flat test world finishes.
        if (logger.isDebugEnabled()) logger.debug(format, level, screen);
    }
}
