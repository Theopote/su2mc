package com.su2mc.smoke.mixin;

import net.fabricmc.fabric.impl.client.gametest.util.ClientGameTestImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.ModifyConstant;

@Mixin(value = ClientGameTestImpl.class, remap = false)
public abstract class WorldLoadTimeoutMixin {
    @ModifyConstant(method = "waitForWorldLoad", constant = @Constant(intValue = 1200), require = 1)
    private static int allowSlowWorldStartup(int original) {
        return 6000;
    }
}
