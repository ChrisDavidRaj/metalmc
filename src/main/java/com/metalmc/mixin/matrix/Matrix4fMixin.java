package com.metalmc.mixin.matrix;

import com.metalmc.MetalMCMod;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Switches JOML perspective/ortho projection matrices to [0, 1] NDC depth (zZeroToOne = true)
 * for native Apple Metal 2.4 clip space.
 */
@Mixin(value = Matrix4f.class, remap = false)
public abstract class Matrix4fMixin {

    @Inject(method = "setPerspective(FFFF)Lorg/joml/Matrix4f;", at = @At("HEAD"), cancellable = true)
    private void metalmc$setPerspectiveZeroToOne(float fovy, float aspect, float zNear, float zFar, CallbackInfoReturnable<Matrix4f> cir) {
        if (!MetalMCMod.isMacOS()) return;
        cir.setReturnValue(((Matrix4f) (Object) this).setPerspective(fovy, aspect, zNear, zFar, true));
    }

    @Inject(method = "perspective(FFFF)Lorg/joml/Matrix4f;", at = @At("HEAD"), cancellable = true)
    private void metalmc$perspectiveZeroToOne(float fovy, float aspect, float zNear, float zFar, CallbackInfoReturnable<Matrix4f> cir) {
        if (!MetalMCMod.isMacOS()) return;
        cir.setReturnValue(((Matrix4f) (Object) this).perspective(fovy, aspect, zNear, zFar, true));
    }

    @Inject(method = "perspective(FFFFLorg/joml/Matrix4f;)Lorg/joml/Matrix4f;", at = @At("HEAD"), cancellable = true)
    private void metalmc$perspectiveDestZeroToOne(float fovy, float aspect, float zNear, float zFar, Matrix4f dest, CallbackInfoReturnable<Matrix4f> cir) {
        if (!MetalMCMod.isMacOS()) return;
        cir.setReturnValue(((Matrix4f) (Object) this).perspective(fovy, aspect, zNear, zFar, true, dest));
    }

    @Inject(method = "setOrtho(FFFFFF)Lorg/joml/Matrix4f;", at = @At("HEAD"), cancellable = true)
    private void metalmc$setOrthoZeroToOne(float left, float right, float bottom, float top, float zNear, float zFar, CallbackInfoReturnable<Matrix4f> cir) {
        if (!MetalMCMod.isMacOS()) return;
        cir.setReturnValue(((Matrix4f) (Object) this).setOrtho(left, right, bottom, top, zNear, zFar, true));
    }

    @Inject(method = "ortho(FFFFFF)Lorg/joml/Matrix4f;", at = @At("HEAD"), cancellable = true)
    private void metalmc$orthoZeroToOne(float left, float right, float bottom, float top, float zNear, float zFar, CallbackInfoReturnable<Matrix4f> cir) {
        if (!MetalMCMod.isMacOS()) return;
        cir.setReturnValue(((Matrix4f) (Object) this).ortho(left, right, bottom, top, zNear, zFar, true));
    }

    @Inject(method = "ortho(FFFFFFLorg/joml/Matrix4f;)Lorg/joml/Matrix4f;", at = @At("HEAD"), cancellable = true)
    private void metalmc$orthoDestZeroToOne(float left, float right, float bottom, float top, float zNear, float zFar, Matrix4f dest, CallbackInfoReturnable<Matrix4f> cir) {
        if (!MetalMCMod.isMacOS()) return;
        cir.setReturnValue(((Matrix4f) (Object) this).ortho(left, right, bottom, top, zNear, zFar, true, dest));
    }
}
