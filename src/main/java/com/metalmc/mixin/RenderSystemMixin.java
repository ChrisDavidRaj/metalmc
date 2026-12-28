package com.metalmc.mixin;

import com.metalmc.MetalMCMod;
import com.metalmc.render.MRenderSystem;
import com.metalmc.texture.MTextureSelector;
import com.mojang.blaze3d.shaders.FogShape;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexSorting;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(RenderSystem.class)
public final class RenderSystemMixin {
    @Shadow private static Matrix4f modelViewMatrix;
    @Shadow private static Matrix4f projectionMatrix;
    @Shadow private static Matrix4f textureMatrix;
    @Shadow private static Matrix3f inverseViewRotationMatrix;
    @Shadow private static float[] shaderColor;
    @Shadow private static float[] shaderFogColor;
    @Shadow private static float shaderFogStart;
    @Shadow private static float shaderFogEnd;
    @Shadow private static FogShape shaderFogShape;
    @Shadow private static float shaderGameTime;
    @Shadow private static float shaderGlintAlpha;
    @Shadow private static float shaderLineWidth;
    @Shadow private static Vector3f[] shaderLightDirections;
    @Shadow private static int[] shaderTextures;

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

    @Inject(method = "applyModelViewMatrix", at = @At("RETURN"))
    private static void metalmc$onApplyModelViewMatrix(CallbackInfo ci) {
        if (MetalMCMod.isMacOS() && RenderSystem.isOnRenderThreadOrInit()) {
            MRenderSystem.setModelViewMatrix(modelViewMatrix);
        }
    }

    @Inject(method = "setProjectionMatrix", at = @At("RETURN"))
    private static void metalmc$onSetProjectionMatrix(Matrix4f proj, VertexSorting sorting, CallbackInfo ci) {
        if (MetalMCMod.isMacOS() && RenderSystem.isOnRenderThreadOrInit()) {
            MRenderSystem.setProjectionMatrix(projectionMatrix);
        }
    }

    @Inject(method = "restoreProjectionMatrix", at = @At("RETURN"))
    private static void metalmc$onRestoreProjectionMatrix(CallbackInfo ci) {
        if (MetalMCMod.isMacOS() && RenderSystem.isOnRenderThreadOrInit()) {
            MRenderSystem.setProjectionMatrix(projectionMatrix);
        }
    }

    @Inject(method = "setTextureMatrix", at = @At("RETURN"))
    private static void metalmc$onSetTextureMatrix(Matrix4f texMat, CallbackInfo ci) {
        if (MetalMCMod.isMacOS() && RenderSystem.isOnRenderThreadOrInit()) {
            MRenderSystem.setTextureMatrix(textureMatrix);
        }
    }

    @Inject(method = "resetTextureMatrix", at = @At("RETURN"))
    private static void metalmc$onResetTextureMatrix(CallbackInfo ci) {
        if (MetalMCMod.isMacOS() && RenderSystem.isOnRenderThreadOrInit()) {
            MRenderSystem.setTextureMatrix(textureMatrix);
        }
    }

    @Inject(method = "setInverseViewRotationMatrix", at = @At("RETURN"))
    private static void metalmc$onSetInverseViewRot(Matrix3f mat, CallbackInfo ci) {
        if (MetalMCMod.isMacOS() && RenderSystem.isOnRenderThreadOrInit()) {
            MRenderSystem.setInverseViewRotationMatrix(inverseViewRotationMatrix);
        }
    }

    @Inject(method = "setShaderColor", at = @At("RETURN"))
    private static void metalmc$onSetShaderColor(float r, float g, float b, float a, CallbackInfo ci) {
        if (MetalMCMod.isMacOS() && RenderSystem.isOnRenderThreadOrInit()) {
            MRenderSystem.setShaderColor(shaderColor[0], shaderColor[1], shaderColor[2], shaderColor[3]);
        }
    }

    @Inject(method = "setShaderFogColor(FFFF)V", at = @At("RETURN"))
    private static void metalmc$onSetShaderFogColor(float r, float g, float b, float a, CallbackInfo ci) {
        if (MetalMCMod.isMacOS() && RenderSystem.isOnRenderThreadOrInit()) {
            MRenderSystem.setShaderFogColor(shaderFogColor[0], shaderFogColor[1], shaderFogColor[2], shaderFogColor[3]);
        }
    }

    @Inject(method = "setShaderFogStart", at = @At("RETURN"))
    private static void metalmc$onSetShaderFogStart(float start, CallbackInfo ci) {
        if (MetalMCMod.isMacOS() && RenderSystem.isOnRenderThreadOrInit()) {
            MRenderSystem.setShaderFogStart(shaderFogStart);
        }
    }

    @Inject(method = "setShaderFogEnd", at = @At("RETURN"))
    private static void metalmc$onSetShaderFogEnd(float end, CallbackInfo ci) {
        if (MetalMCMod.isMacOS() && RenderSystem.isOnRenderThreadOrInit()) {
            MRenderSystem.setShaderFogEnd(shaderFogEnd);
        }
    }

    @Inject(method = "setShaderFogShape", at = @At("RETURN"))
    private static void metalmc$onSetShaderFogShape(FogShape shape, CallbackInfo ci) {
        if (MetalMCMod.isMacOS() && RenderSystem.isOnRenderThreadOrInit() && shaderFogShape != null) {
            MRenderSystem.setShaderFogShape(shaderFogShape.getIndex());
        }
    }

    @Inject(method = "_setShaderLights", at = @At("RETURN"))
    private static void metalmc$onSetShaderLights(Vector3f l0, Vector3f l1, CallbackInfo ci) {
        if (MetalMCMod.isMacOS() && shaderLightDirections != null && shaderLightDirections.length >= 2) {
            MRenderSystem.setShaderLights(shaderLightDirections[0], shaderLightDirections[1]);
        }
    }

    @Inject(method = "setShaderGameTime", at = @At("RETURN"))
    private static void metalmc$onSetShaderGameTime(long ticks, float partialTick, CallbackInfo ci) {
        if (MetalMCMod.isMacOS() && RenderSystem.isOnRenderThreadOrInit()) {
            MRenderSystem.setShaderGameTime(shaderGameTime);
        }
    }

    @Inject(method = "setShaderGlintAlpha(F)V", at = @At("RETURN"))
    private static void metalmc$onSetShaderGlintAlpha(float alpha, CallbackInfo ci) {
        if (MetalMCMod.isMacOS() && RenderSystem.isOnRenderThreadOrInit()) {
            MRenderSystem.setShaderGlintAlpha(shaderGlintAlpha);
        }
    }

    @Inject(method = "lineWidth", at = @At("RETURN"))
    private static void metalmc$onLineWidth(float width, CallbackInfo ci) {
        if (MetalMCMod.isMacOS() && RenderSystem.isOnRenderThreadOrInit()) {
            MRenderSystem.setShaderLineWidth(shaderLineWidth);
        }
    }

    @Inject(method = "_setShaderTexture(II)V", at = @At("RETURN"))
    private static void metalmc$onSetShaderTexture(int unit, int texId, CallbackInfo ci) {
        if (MetalMCMod.isMacOS() && unit >= 0) {
            int id = Math.max(0, texId);
            if (unit < 3) MTextureSelector.bindId(unit, id);
            com.metalmc.integration.opengl.GlMetalBackend.setBoundTexture2D(unit, id);
        }
    }

    @Inject(method = "_setShaderTexture(ILnet/minecraft/resources/ResourceLocation;)V", at = @At("RETURN"))
    private static void metalmc$onSetShaderTextureLoc(int unit, net.minecraft.resources.ResourceLocation loc, CallbackInfo ci) {
        if (MetalMCMod.isMacOS() && unit >= 0 && shaderTextures != null && unit < shaderTextures.length) {
            int texId = Math.max(0, shaderTextures[unit]);
            if (unit < 3) MTextureSelector.bindId(unit, texId);
            com.metalmc.integration.opengl.GlMetalBackend.setBoundTexture2D(unit, texId);
        }
    }
}
