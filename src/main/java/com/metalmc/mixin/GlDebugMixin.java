package com.metalmc.mixin;

import com.metalmc.MetalMCMod;
import com.metalmc.MetalStrictGuard;
import com.mojang.blaze3d.platform.GlDebug;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Prevents GlDebug.enableDebugCallback from calling GL.getCapabilities()
 * and GL11.glEnable when running on the Metal backend.
 */
@Mixin(GlDebug.class)
public final class GlDebugMixin {
    @Inject(method = "enableDebugCallback", at = @At("HEAD"), cancellable = true)
    private static void metalmc$skipEnableDebugCallback(int verbosity, boolean synchronous, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            MetalStrictGuard.warnOnce("GlDebug.enableDebugCallback", "GL debug callback skipped on Metal");
            ci.cancel();
        }
    }
}
