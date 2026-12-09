package com.metalmc.mixin;

import com.metalmc.MetalMCMod;
import com.mojang.blaze3d.platform.GLX;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(GLX.class)
public final class GLXMixin {
    @Inject(method = "getOpenGLVersionString", at = @At("HEAD"), cancellable = true)
    private static void metalmc$versionString(CallbackInfoReturnable<String> cir) {
        if (MetalMCMod.isMacOS()) {
            cir.setReturnValue("Apple Metal (MetalMC 1.0.0)");
        }
    }

    @Inject(method = "_init", at = @At("HEAD"), cancellable = true)
    private static void metalmc$skipGlxInit(int debugVerbosity, boolean synchronous, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            ci.cancel();
        }
    }

    @Inject(method = "_renderCrosshair", at = @At("HEAD"), cancellable = true)
    private static void metalmc$skipGlxCrosshair(int size, boolean renderX, boolean renderY, boolean renderZ, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            ci.cancel();
        }
    }
}
