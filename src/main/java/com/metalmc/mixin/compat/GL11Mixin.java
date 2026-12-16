package com.metalmc.mixin.compat;

import com.metalmc.MetalMCMod;
import org.lwjgl.opengl.GL11;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Defensive LWJGL GL11 compatibility stubs for third-party Forge mods under GLFW_NO_API.
 */
@Mixin(value = GL11.class, remap = false)
public final class GL11Mixin {

    @Inject(method = "glGetInteger(I)I", at = @At("HEAD"), cancellable = true, require = 0)
    private static void metalmc$glGetInteger(int pname, CallbackInfoReturnable<Integer> cir) {
        if (!MetalMCMod.isMacOS()) return;
        int val = switch (pname) {
            case 0x0D33 -> 16384; // GL_MAX_TEXTURE_SIZE
            case 0x80E8 -> 65536; // GL_MAX_ELEMENTS_VERTICES
            case 0x80E9 -> 65536; // GL_MAX_ELEMENTS_INDICES
            case 0x8869 -> 16;    // GL_MAX_VERTEX_ATTRIBS
            case 0x84E2 -> 16;    // GL_MAX_TEXTURE_IMAGE_UNITS
            default -> 0;
        };
        cir.setReturnValue(val);
    }

    @Inject(method = "glGetString(I)Ljava/lang/String;", at = @At("HEAD"), cancellable = true, require = 0)
    private static void metalmc$glGetString(int name, CallbackInfoReturnable<String> cir) {
        if (!MetalMCMod.isMacOS()) return;
        String val = switch (name) {
            case 0x1F00 -> "Apple";                                              // GL_VENDOR
            case 0x1F01 -> "Intel(R) Iris(TM) Plus Graphics 640 (MetalMC)";      // GL_RENDERER
            case 0x1F02 -> "4.1 Metal - MetalMC 1.0.0";                          // GL_VERSION
            case 0x8B8C -> "4.10";                                               // GL_SHADING_LANGUAGE_VERSION
            default -> "";
        };
        cir.setReturnValue(val);
    }

    @Inject(method = "glGetError()I", at = @At("HEAD"), cancellable = true, require = 0)
    private static void metalmc$glGetError(CallbackInfoReturnable<Integer> cir) {
        if (MetalMCMod.isMacOS()) cir.setReturnValue(0);
    }

    @Inject(method = "glEnable(I)V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void metalmc$glEnable(int target, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) ci.cancel();
    }

    @Inject(method = "glDisable(I)V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void metalmc$glDisable(int target, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) ci.cancel();
    }

    @Inject(method = "glViewport(IIII)V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void metalmc$glViewport(int x, int y, int w, int h, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) ci.cancel();
    }

    @Inject(method = "glScissor(IIII)V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void metalmc$glScissor(int x, int y, int w, int h, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) ci.cancel();
    }

    @Inject(method = "glClear(I)V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void metalmc$glClear(int mask, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) ci.cancel();
    }

    @Inject(method = "glClearColor(FFFF)V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void metalmc$glClearColor(float r, float g, float b, float a, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) ci.cancel();
    }

    @Inject(method = "glBlendFunc(II)V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void metalmc$glBlendFunc(int sfactor, int dfactor, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) ci.cancel();
    }

    @Inject(method = "glDepthMask(Z)V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void metalmc$glDepthMask(boolean flag, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) ci.cancel();
    }

    @Inject(method = "glDepthFunc(I)V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void metalmc$glDepthFunc(int func, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) ci.cancel();
    }

    @Inject(method = "glColorMask(ZZZZ)V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void metalmc$glColorMask(boolean r, boolean g, boolean b, boolean a, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) ci.cancel();
    }

    @Inject(method = "glDrawArrays(III)V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void metalmc$glDrawArrays(int mode, int first, int count, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) ci.cancel();
    }

    @Inject(method = "glDrawElements(IIIJ)V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void metalmc$glDrawElements(int mode, int count, int type, long indices, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) ci.cancel();
    }
}
