package com.metalmc.mixin.target;

import com.metalmc.MetalMCMod;
import com.mojang.blaze3d.pipeline.MainTarget;
import com.mojang.blaze3d.pipeline.RenderTarget;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Prevents MainTarget from allocating an offscreen GL/Metal FBO; binds it directly
 * to the Metal swapchain (fboId = 0).
 */
@Mixin(MainTarget.class)
public abstract class MainTargetMixin extends RenderTarget {

    private MainTargetMixin() {
        super(true);
    }

    @Inject(method = "createFrameBuffer(II)V", at = @At("HEAD"), cancellable = true)
    private void metalmc$bindMainTargetToSwapchain(int width, int height, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        this.width = width;
        this.height = height;
        this.viewWidth = width;
        this.viewHeight = height;
        this.frameBufferId = 0;
        this.colorTextureId = 0;
        this.depthBufferId = 0;
        com.metalmc.render.MRenderSystem.registerFboDepth(0, true);
        ci.cancel();
    }
}
