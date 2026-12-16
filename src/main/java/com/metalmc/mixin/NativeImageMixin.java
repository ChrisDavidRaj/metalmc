package com.metalmc.mixin;

import com.metalmc.MetalMCMod;
import com.metalmc.nativebridge.MetalNative;
import com.metalmc.render.MRenderSystem;
import com.metalmc.render.MUploadManager;
import com.metalmc.texture.MTexture;
import com.metalmc.texture.MTextureManager;
import com.metalmc.texture.MTextureSelector;
import com.mojang.blaze3d.platform.NativeImage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(NativeImage.class)
public abstract class NativeImageMixin implements MRenderSystem.PixelsAccess {
    @Shadow private long pixels;

    @Shadow public abstract int getWidth();
    @Shadow public abstract NativeImage.Format format();
    @Shadow public abstract void close();

    @Unique
    @Override
    public long metalmc$getPixels() {
        return this.pixels;
    }

    @Inject(method = "_upload", at = @At("HEAD"), cancellable = true)
    private void metalmc$upload(
        int level, int xOffset, int yOffset, int unpackSkipPixels, int unpackSkipRows,
        int width, int height, boolean blur, boolean clamp, boolean mipmap, boolean autoClose,
        CallbackInfo ci
    ) {
        if (!MetalMCMod.isMacOS()) return;
        long ctx = MRenderSystem.ctx();
        int texId = MTextureSelector.getBoundId(MTextureSelector.getActiveUnit());
        if (ctx != 0L && texId > 0 && this.pixels != 0L) {
            com.metalmc.render.MCommandEncoder.flush(ctx);
            MTexture tex = MTextureManager.get(texId);
            if (tex != null) {
                tex.setSampler(ctx, blur, clamp, mipmap);
            } else {
                MetalNative.setTextureSampler(ctx, texId, blur, clamp, mipmap);
            }
            int components = this.format().components();
            MUploadManager.uploadTexture(
                ctx, texId, level, xOffset, yOffset, width, height,
                this.getWidth(), unpackSkipPixels, unpackSkipRows, this.pixels, components
            );
        }
        if (autoClose) {
            this.close();
        }
        ci.cancel();
    }
}
