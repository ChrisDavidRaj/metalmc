package com.metalmc.mixin;

import com.metalmc.MetalMCMod;
import com.metalmc.nativebridge.MetalNative;
import com.metalmc.render.MRenderSystem;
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
        this.width = w;
        this.height = h;
        this.viewWidth = w;
        this.viewHeight = h;
        if ((Object) this instanceof com.mojang.blaze3d.pipeline.MainTarget) {
            this.frameBufferId = 0;
            this.colorTextureId = 0;
            this.depthBufferId = 0;
            MRenderSystem.registerFboDepth(0, true);
            ci.cancel();
            return;
        }
        long ctx = MRenderSystem.ctx();
        if (ctx != 0L) {
            this.frameBufferId = MetalNative.createRenderTarget(ctx, w, h, this.useDepth);
            MRenderSystem.registerFboDepth(this.frameBufferId, this.useDepth);
            this.colorTextureId = MetalNative.getRenderTargetColorTexId(ctx, this.frameBufferId);
            this.depthBufferId = this.useDepth ? this.frameBufferId : -1;
        }
        ci.cancel();
    }

    @Inject(method = "destroyBuffers", at = @At("HEAD"), cancellable = true)
    private void metalmc$destroyBuffers(CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        if ((Object) this instanceof com.mojang.blaze3d.pipeline.MainTarget) {
            this.frameBufferId = 0;
            this.colorTextureId = 0;
            this.depthBufferId = 0;
            ci.cancel();
            return;
        }
        long ctx = MRenderSystem.ctx();
        if (ctx != 0L && this.frameBufferId > 0) {
            MRenderSystem.unregisterFbo(this.frameBufferId);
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
        long ctx = MRenderSystem.ctx();
        if (ctx != 0L && this.frameBufferId >= 0) {
            com.metalmc.render.MCommandEncoder.flush(ctx);
            MRenderSystem.setBoundFboId(this.frameBufferId);
            MetalNative.bindRenderTarget(ctx, this.frameBufferId);
            if (setViewport) {
                int vw = (this.frameBufferId == 0) ? MRenderSystem.getScaledWidth() : this.viewWidth;
                int vh = (this.frameBufferId == 0) ? MRenderSystem.getScaledHeight() : this.viewHeight;
                MRenderSystem.diagRecordViewport(0, 0, vw, vh);
                com.metalmc.integration.opengl.GlMetalBackend.viewport(0, 0, vw, vh);
                MetalNative.setViewport(ctx, 0, 0, vw, vh);
            }
        }
        ci.cancel();
    }

    @Inject(method = "unbindWrite", at = @At("HEAD"), cancellable = true)
    private void metalmc$unbindWrite(CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        long ctx = MRenderSystem.ctx();
        if (ctx != 0L) {
            com.metalmc.render.MCommandEncoder.flush(ctx);
            MRenderSystem.setBoundFboId(0);
            MetalNative.bindRenderTarget(ctx, 0);
        }
        ci.cancel();
    }

    @Inject(method = "bindRead", at = @At("HEAD"), cancellable = true)
    private void metalmc$bindRead(CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        if (this.colorTextureId > 0) {
            int unit = com.metalmc.texture.MTextureSelector.getActiveUnit();
            com.metalmc.texture.MTextureSelector.bindId(unit, this.colorTextureId);
            com.metalmc.integration.opengl.GlMetalBackend.setBoundTexture2D(unit, this.colorTextureId);
        }
        ci.cancel();
    }

    @Inject(method = "unbindRead", at = @At("HEAD"), cancellable = true)
    private void metalmc$unbindRead(CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        int unit = com.metalmc.texture.MTextureSelector.getActiveUnit();
        com.metalmc.texture.MTextureSelector.bindId(unit, 0);
        com.metalmc.integration.opengl.GlMetalBackend.setBoundTexture2D(unit, 0);
        ci.cancel();
    }

    @Inject(method = "clear", at = @At("HEAD"), cancellable = true)
    private void metalmc$clear(boolean clearError, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        MRenderSystem.setClearColor(this.clearChannels[0], this.clearChannels[1], this.clearChannels[2], this.clearChannels[3]);
        long ctx = MRenderSystem.ctx();
        if (ctx != 0L && this.frameBufferId >= 0) {
            com.metalmc.render.MCommandEncoder.flush(ctx);
            int mask = com.metalmc.render.MClearMask.COLOR | com.metalmc.render.MClearMask.DEPTH;
            MRenderSystem.diagLogClear("RT", this.frameBufferId, mask,
                this.clearChannels[0], this.clearChannels[1], this.clearChannels[2], this.clearChannels[3], 1.0f);
            MetalNative.clearRenderTarget(
                ctx, this.frameBufferId,
                this.clearChannels[0], this.clearChannels[1], this.clearChannels[2], this.clearChannels[3],
                1.0f, mask
            );
        }
        ci.cancel();
    }

    @Inject(method = "_blitToScreen", at = @At("HEAD"), cancellable = true)
    private void metalmc$blitToScreen(int w, int h, boolean disableBlend, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        long ctx = MRenderSystem.ctx();
        if (ctx != 0L) {
            if (this.frameBufferId > 0) {
                com.metalmc.render.MCommandEncoder.flush(ctx);
                MRenderSystem.diagLogOffscreenBlit(this.frameBufferId, w, h, disableBlend);
                MetalNative.blitRenderTargetToScreen(
                    ctx, this.frameBufferId,
                    MRenderSystem.getScaledWidth(), MRenderSystem.getScaledHeight(),
                    disableBlend
                );
            } else if (MRenderSystem.getBoundFboId() != 0) {
                com.metalmc.render.MCommandEncoder.flush(ctx);
                MetalNative.bindRenderTarget(ctx, 0);
            }
        }
        MRenderSystem.setBoundFboId(0);
        ci.cancel();
    }

    @Inject(method = "setFilterMode", at = @At("HEAD"), cancellable = true)
    private void metalmc$setFilterMode(int mode, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        long ctx = MRenderSystem.ctx();
        if (ctx != 0L && this.colorTextureId > 0) {
            com.metalmc.render.MCommandEncoder.flush(ctx);
            MetalNative.setTextureSampler(ctx, this.colorTextureId, mode == 9729, true, false);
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
        long ctx = MRenderSystem.ctx();
        if (ctx != 0L && other != null && other.frameBufferId > 0 && this.frameBufferId > 0) {
            com.metalmc.render.MCommandEncoder.flush(ctx);
            MetalNative.blitFramebuffer(
                ctx, other.frameBufferId, this.frameBufferId,
                0, 0, other.width, other.height, 0, 0, this.width, this.height,
                com.metalmc.render.MClearMask.DEPTH, false
            );
        }
        ci.cancel();
    }
}
