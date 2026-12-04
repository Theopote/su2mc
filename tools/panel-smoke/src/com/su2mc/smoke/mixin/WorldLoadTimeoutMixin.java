package com.su2mc.smoke.mixin;

import net.fabricmc.fabric.impl.client.gametest.util.ClientGameTestImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.slf4j.Logger;

@Mixin(value = ClientGameTestImpl.class, remap = false)
public abstract class WorldLoadTimeoutMixin {
    @Unique
    private static int su2mc$worldLoadTicks;

    // sipush 1200 is inside the wait loop; this runs every iteration — never reset state here.
    @ModifyConstant(method = "waitForWorldLoad", constant = @Constant(intValue = 1200), require = 1)
    private static int allowSlowWorldStartup(int original) {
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
    private static void throttleWorldLoadLog(Logger logger, String format, Object level, Object screen) {
        // Fabric logs on every wait tick; spam stalls Ubuntu/Xvfb runners into
        // "Timeout loading world". Keep a sparse heartbeat for CI diagnosis.
        int tick = ++su2mc$worldLoadTicks;
        if (tick == 1 || tick % 100 == 0) {
            logger.info("SU2MC world-load wait tick={} level={} screen={}", tick, level, screen);
        } else if (logger.isDebugEnabled()) {
            logger.debug(format, level, screen);
        }
    }
}
