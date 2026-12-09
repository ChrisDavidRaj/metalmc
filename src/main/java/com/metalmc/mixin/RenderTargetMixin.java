package com.metalmc.mixin;

import com.metalmc.MetalMCMod;
import com.metalmc.backend.MetalBackend;
import com.metalmc.backend.MetalState;
import com.metalmc.nativebridge.MetalNative;
import com.mojang.blaze3d.pipeline.RenderTarget;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(RenderTarget.class)
public abstract class RenderTargetMixin {
    @Shadow public int width;
    @Shadow public int height;
    @Shadow public int viewWidth;
    @Shadow public int viewHeight;
    @Shadow @Final public boolean useDepth;
    @Shadow public int frameBufferId;
    @Shadow protected int colorTextureId;
    @Shadow protected int depthBufferId;
    @Shadow @Final private float[] clearChannels;

    @Inject(method = "createBuffers", at = @At("HEAD"), cancellable = true)
    private void metalmc$createBuffers(int w, int h, boolean clearError, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        long ctx = MetalBackend.getContext();
        this.width = w;
        this.height = h;
        this.viewWidth = w;
        this.viewHeight = h;
        if (ctx != 0L) {
            this.frameBufferId = MetalNative.createRenderTarget(ctx, w, h, this.useDepth);
            this.colorTextureId = MetalNative.getRenderTargetColorTexId(ctx, this.frameBufferId);
            this.depthBufferId = this.useDepth ? this.frameBufferId : -1;
        }
        ci.cancel();
    }

    @Inject(method = "destroyBuffers", at = @At("HEAD"), cancellable = true)
    private void metalmc$destroyBuffers(CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        long ctx = MetalBackend.getContext();
        if (ctx != 0L && this.frameBufferId > 0) {
            MetalNative.deleteRenderTarget(ctx, this.frameBufferId);
        }
        this.frameBufferId = -1;
        this.colorTextureId = -1;
        this.depthBufferId = -1;
        ci.cancel();
    }

    @Inject(method = "_bindWrite", at = @At("HEAD"), cancellable = true)
    private void metalmc$bindWrite(boolean setViewport, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        long ctx = MetalBackend.getContext();
        if (ctx != 0L && this.frameBufferId > 0) {
            MetalState.setBoundFboId(this.frameBufferId);
            MetalNative.bindRenderTarget(ctx, this.frameBufferId);
            if (setViewport) {
                MetalNative.setViewport(ctx, 0, 0, this.viewWidth, this.viewHeight);
            }
        }
        ci.cancel();
    }

    @Inject(method = "unbindWrite", at = @At("HEAD"), cancellable = true)
    private void metalmc$unbindWrite(CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        long ctx = MetalBackend.getContext();
        if (ctx != 0L) {
            MetalState.setBoundFboId(0);
            MetalNative.bindRenderTarget(ctx, 0);
        }
        ci.cancel();
    }

    @Inject(method = "bindRead", at = @At("HEAD"), cancellable = true)
    private void metalmc$bindRead(CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        long ctx = MetalBackend.getContext();
        if (ctx != 0L && this.colorTextureId > 0) {
            MetalState.bindTexture(this.colorTextureId);
            MetalNative.bindTexture(ctx, MetalState.getActiveTextureUnit(), this.colorTextureId);
        }
        ci.cancel();
    }

    @Inject(method = "unbindRead", at = @At("HEAD"), cancellable = true)
    private void metalmc$unbindRead(CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        long ctx = MetalBackend.getContext();
        if (ctx != 0L) {
            MetalState.bindTexture(0);
            MetalNative.bindTexture(ctx, MetalState.getActiveTextureUnit(), 0);
        }
        ci.cancel();
    }

    @Inject(method = "clear", at = @At("HEAD"), cancellable = true)
    private void metalmc$clear(boolean clearError, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        MetalState.setClearColor(this.clearChannels[0], this.clearChannels[1], this.clearChannels[2], this.clearChannels[3]);
        long ctx = MetalBackend.getContext();
        if (ctx != 0L && this.frameBufferId > 0) {
            MetalNative.clearRenderTarget(ctx, this.frameBufferId, this.clearChannels[0], this.clearChannels[1], this.clearChannels[2], this.clearChannels[3], 1.0f, 0x4100);
        }
        ci.cancel();
    }

    @Inject(method = "_blitToScreen", at = @At("HEAD"), cancellable = true)
    private void metalmc$blitToScreen(int w, int h, boolean disableBlend, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        long ctx = MetalBackend.getContext();
        if (ctx != 0L && this.frameBufferId > 0) {
            MetalNative.blitRenderTargetToScreen(ctx, this.frameBufferId, w, h);
            MetalState.setBoundFboId(0);
        }
        ci.cancel();
    }

    @Inject(method = "setFilterMode", at = @At("HEAD"), cancellable = true)
    private void metalmc$setFilterMode(int mode, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        long ctx = MetalBackend.getContext();
        if (ctx != 0L && this.colorTextureId > 0) {
            MetalNative.setTextureParam(ctx, this.colorTextureId, 10241, mode);
            MetalNative.setTextureParam(ctx, this.colorTextureId, 10240, mode);
        }
        ci.cancel();
    }

    @Inject(method = "checkStatus", at = @At("HEAD"), cancellable = true)
    private void metalmc$checkStatus(CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) ci.cancel();
    }

    @Inject(method = "copyDepthFrom", at = @At("HEAD"), cancellable = true)
    private void metalmc$copyDepth(RenderTarget other, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        long ctx = MetalBackend.getContext();
        if (ctx != 0L && other != null && other.frameBufferId > 0 && this.frameBufferId > 0) {
            MetalNative.blitFramebuffer(ctx, other.frameBufferId, this.frameBufferId, 0, 0, other.width, other.height, 0, 0, this.width, this.height, 0x0100, false);
        }
        ci.cancel();
    }
}
