package com.metalmc.mixin;

import com.metalmc.MetalMCMod;
import com.metalmc.backend.MetalBackend;
import com.mojang.blaze3d.systems.RenderSystem;
import org.lwjgl.glfw.GLFW;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(RenderSystem.class)
public final class RenderSystemMixin {
    @Redirect(
        method = "flipFrame",
        at = @At(value = "INVOKE", target = "Lorg/lwjgl/glfw/GLFW;glfwSwapBuffers(J)V"),
        remap = false
    )
    private static void metalmc$swapBuffers(long window) {
        if (MetalMCMod.isMacOS()) {
            MetalBackend.endFrameAndBeginNext();
        } else {
            GLFW.glfwSwapBuffers(window);
        }
    }

    @Inject(method = "getBackendDescription", at = @At("HEAD"), cancellable = true)
    private static void metalmc$backendDescription(CallbackInfoReturnable<String> cir) {
        if (MetalMCMod.isMacOS()) {
            cir.setReturnValue("Apple Metal (MetalMC 1.0.0)");
        }
    }

    @Inject(method = "maxSupportedTextureSize", at = @At("HEAD"), cancellable = true)
    private static void metalmc$maxTexSize(CallbackInfoReturnable<Integer> cir) {
        if (MetalMCMod.isMacOS()) {
            cir.setReturnValue(16384);
        }
    }
}
