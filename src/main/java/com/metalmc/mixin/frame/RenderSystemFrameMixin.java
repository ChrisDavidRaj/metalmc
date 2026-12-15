package com.metalmc.mixin.frame;

import com.metalmc.MetalMCMod;
import com.metalmc.render.MRenderSystem;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.Tesselator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Replaces RenderSystem.initRenderer and RenderSystem.flipFrame on macOS so no OpenGL
 * debug/GLX initialization or glfwSwapBuffers calls occur under GLFW_NO_API.
 */
@Mixin(RenderSystem.class)
public final class RenderSystemFrameMixin {

    @Shadow
    private static void pollEvents() {}

    @Inject(method = "initRenderer(IZ)V", at = @At("HEAD"), cancellable = true)
    private static void metalmc$skipGlInitRenderer(int debugVerbosity, boolean synchronous, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            ci.cancel();
        }
    }

    @Inject(method = "flipFrame(J)V", at = @At("HEAD"), cancellable = true)
    private static void metalmc$presentMetalFrame(long window, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        pollEvents();
        RenderSystem.replayQueue();
        Tesselator.getInstance().getBuilder().clear();
        MRenderSystem.presentFrame();
        pollEvents();
        ci.cancel();
    }
}
