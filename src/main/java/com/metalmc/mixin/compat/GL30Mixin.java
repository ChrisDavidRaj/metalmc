package com.metalmc.mixin.compat;

import com.metalmc.MetalMCMod;
import org.lwjgl.opengl.GL30;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Defensive LWJGL GL30 compatibility stubs for third-party Forge mods under GLFW_NO_API.
 */
@Mixin(value = GL30.class, remap = false)
public final class GL30Mixin {

    @Inject(method = "glBindFramebuffer(II)V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void metalmc$glBindFramebuffer(int target, int fbo, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) ci.cancel();
    }

    @Inject(method = "glGenFramebuffers()I", at = @At("HEAD"), cancellable = true, require = 0)
    private static void metalmc$glGenFramebuffers(CallbackInfoReturnable<Integer> cir) {
        if (MetalMCMod.isMacOS()) cir.setReturnValue(0);
    }

    @Inject(method = "glDeleteFramebuffers(I)V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void metalmc$glDeleteFramebuffers(int fbo, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) ci.cancel();
    }

    @Inject(method = "glCheckFramebufferStatus(I)I", at = @At("HEAD"), cancellable = true, require = 0)
    private static void metalmc$glCheckFramebufferStatus(int target, CallbackInfoReturnable<Integer> cir) {
        if (MetalMCMod.isMacOS()) cir.setReturnValue(0x8CD5); // GL_FRAMEBUFFER_COMPLETE
    }

    @Inject(method = "glFramebufferTexture2D(IIIII)V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void metalmc$glFramebufferTexture2D(int target, int attachment, int textarget, int texture, int level, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) ci.cancel();
    }

    @Inject(method = "glGenerateMipmap(I)V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void metalmc$glGenerateMipmap(int target, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) ci.cancel();
    }

    @Inject(method = "glBindVertexArray(I)V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void metalmc$glBindVertexArray(int vao, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) ci.cancel();
    }

    @Inject(method = "glGenVertexArrays()I", at = @At("HEAD"), cancellable = true, require = 0)
    private static void metalmc$glGenVertexArrays(CallbackInfoReturnable<Integer> cir) {
        if (MetalMCMod.isMacOS()) cir.setReturnValue(0);
    }

    @Inject(method = "glDeleteVertexArrays(I)V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void metalmc$glDeleteVertexArrays(int vao, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) ci.cancel();
    }
}
