package com.metalmc.mixin.compat;

import com.metalmc.MetalMCMod;
import org.lwjgl.opengl.GL14;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Defensive LWJGL GL14 compatibility stubs for third-party Forge mods under GLFW_NO_API.
 */
@Mixin(value = GL14.class, remap = false)
public final class GL14Mixin {

    @Inject(method = "glBlendFuncSeparate(IIII)V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void metalmc$glBlendFuncSeparate(int sRgb, int dRgb, int sAlpha, int dAlpha, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) ci.cancel();
    }

    @Inject(method = "glBlendEquation(I)V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void metalmc$glBlendEquation(int mode, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) ci.cancel();
    }
}
