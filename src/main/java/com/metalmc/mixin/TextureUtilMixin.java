package com.metalmc.mixin;

import com.metalmc.MetalMCMod;
import com.metalmc.nativebridge.MetalNative;
import com.metalmc.render.MRenderSystem;
import com.metalmc.texture.MTexture;
import com.metalmc.texture.MTextureManager;
import com.metalmc.texture.MTextureSelector;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.platform.TextureUtil;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(TextureUtil.class)
public final class TextureUtilMixin {
    @Inject(method = "generateTextureId", at = @At("HEAD"), cancellable = true)
    private static void metalmc$generateTextureId(CallbackInfoReturnable<Integer> cir) {
        if (!MetalMCMod.isMacOS()) return;
        long ctx = MRenderSystem.ctx();
        if (ctx != 0L) {
            int id = MetalNative.createTexture2D(ctx, 1, 1, 1, MTexture.FORMAT_RGBA8);
            if (id > 0) MTextureManager.getOrCreate(id);
            cir.setReturnValue(id);
        }
    }

    @Inject(method = "releaseTextureId", at = @At("HEAD"), cancellable = true)
    private static void metalmc$releaseTextureId(int texId, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        if (texId > 0) {
            MTextureManager.unregister(texId);
            long ctx = MRenderSystem.ctx();
            if (ctx != 0L) {
                com.metalmc.render.MCommandEncoder.flush(ctx);
                MetalNative.destroyTexture(ctx, texId);
            }
        }
        ci.cancel();
    }

    @Inject(
        method = "prepareImage(Lcom/mojang/blaze3d/platform/NativeImage$InternalGlFormat;IIII)V",
        at = @At("HEAD"),
        cancellable = true
    )
    private static void metalmc$prepareImage(
        NativeImage.InternalGlFormat pixelFormat, int id, int maxLevel, int width, int height, CallbackInfo ci
    ) {
        if (!MetalMCMod.isMacOS()) return;
        long ctx = MRenderSystem.ctx();
        if (ctx != 0L && id > 0) {
            com.metalmc.render.MCommandEncoder.flush(ctx);
            int fmt = (pixelFormat == NativeImage.InternalGlFormat.RED)
                ? MTexture.FORMAT_R8_SWIZZLE
                : MTexture.FORMAT_RGBA8;
            int storageMode = MTextureManager.getStorageMode(id);
            MTexture tex = MTextureManager.getOrCreate(id);
            if (tex != null) {
                tex.prepare(ctx, width, height, maxLevel + 1, fmt, storageMode);
            } else {
                MetalNative.prepareTexture2D(ctx, id, width, height, maxLevel + 1, fmt, storageMode);
            }
            MTextureSelector.bindId(MTextureSelector.getActiveUnit(), id);
        }
        ci.cancel();
    }
}
