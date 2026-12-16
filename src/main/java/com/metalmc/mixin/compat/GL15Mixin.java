package com.metalmc.mixin.compat;

import com.metalmc.MetalMCMod;
import org.lwjgl.opengl.GL15;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.nio.ByteBuffer;

/**
 * Defensive LWJGL GL15 compatibility stubs for third-party Forge mods under GLFW_NO_API.
 */
@Mixin(value = GL15.class, remap = false)
public final class GL15Mixin {

    @Inject(method = "glBindBuffer(II)V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void metalmc$glBindBuffer(int target, int buffer, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) ci.cancel();
    }

    @Inject(method = "glGenBuffers()I", at = @At("HEAD"), cancellable = true, require = 0)
    private static void metalmc$glGenBuffers(CallbackInfoReturnable<Integer> cir) {
        if (MetalMCMod.isMacOS()) cir.setReturnValue(0);
    }

    @Inject(method = "glDeleteBuffers(I)V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void metalmc$glDeleteBuffers(int buffer, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) ci.cancel();
    }

    @Inject(method = "glBufferData(ILjava/nio/ByteBuffer;I)V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void metalmc$glBufferDataByte(int target, ByteBuffer data, int usage, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) ci.cancel();
    }

    @Inject(method = "glBufferData(IJI)V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void metalmc$glBufferDataSize(int target, long size, int usage, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) ci.cancel();
    }

    @Inject(method = "glBufferSubData(IJLjava/nio/ByteBuffer;)V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void metalmc$glBufferSubData(int target, long offset, ByteBuffer data, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) ci.cancel();
    }
}
