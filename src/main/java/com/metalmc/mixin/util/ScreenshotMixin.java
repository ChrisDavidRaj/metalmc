package com.metalmc.mixin.util;

import com.metalmc.MetalMCMod;
import com.metalmc.nativebridge.MetalNative;
import com.metalmc.render.MCommandEncoder;
import com.metalmc.render.MRenderSystem;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Screenshot;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.io.File;
import java.util.function.Consumer;

/**
 * Replaces Screenshot glReadPixels with synchronous Metal texture readback, deferring
 * swapchain F2 captures by 1 frame when CAMetalLayer.framebufferOnly == YES.
 */
@Mixin(Screenshot.class)
public final class ScreenshotMixin {
    @Shadow
    private static void _grab(File gameDirectory, String screenshotName, RenderTarget target, Consumer<Component> messageConsumer) {}

    @Inject(
        method = "_grab(Ljava/io/File;Ljava/lang/String;Lcom/mojang/blaze3d/pipeline/RenderTarget;Ljava/util/function/Consumer;)V",
        at = @At("HEAD"),
        cancellable = true
    )
    private static void metalmc$deferReadbackIfNeeded(
        File gameDirectory, String screenshotName, RenderTarget target, Consumer<Component> messageConsumer, CallbackInfo ci
    ) {
        if (!MetalMCMod.isMacOS() || target == null) return;
        if (target.frameBufferId == 0 && MRenderSystem.ctx() != 0L && !MRenderSystem.hasReadableDrawable()) {
            MRenderSystem.scheduleNextFrameScreenshot(() -> _grab(gameDirectory, screenshotName, target, messageConsumer));
            ci.cancel();
        }
    }

    @Inject(
        method = "takeScreenshot(Lcom/mojang/blaze3d/pipeline/RenderTarget;)Lcom/mojang/blaze3d/platform/NativeImage;",
        at = @At("HEAD"),
        cancellable = true
    )
    private static void metalmc$takeScreenshot(RenderTarget target, CallbackInfoReturnable<NativeImage> cir) {
        if (!MetalMCMod.isMacOS() || target == null) return;
        long ctx = MRenderSystem.ctx();
        int w = Math.max(1, target.width);
        int h = Math.max(1, target.height);
        NativeImage image = new NativeImage(w, h, false);
        if (ctx != 0L && (Object) image instanceof MRenderSystem.PixelsAccess access) {
            MCommandEncoder.flush(ctx);
            long dstPtr = access.metalmc$getPixels();
            if (dstPtr != 0L) {
                MetalNative.readTargetPixels(ctx, target.frameBufferId, dstPtr, w, h);
            }
        }
        cir.setReturnValue(image);
    }
}
