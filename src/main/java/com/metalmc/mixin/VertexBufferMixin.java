package com.metalmc.mixin;

import com.metalmc.MetalMCMod;
import com.metalmc.backend.MetalBackend;
import com.metalmc.nativebridge.MetalNative;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.renderer.ShaderInstance;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.nio.ByteBuffer;

@Mixin(VertexBuffer.class)
public abstract class VertexBufferMixin {
    @Shadow private int vertexBufferId;
    @Shadow private int indexBufferId;
    @Shadow private int arrayObjectId;
    @Shadow private VertexFormat format;
    @Shadow private VertexFormat.IndexType indexType;
    @Shadow private int indexCount;
    @Shadow private VertexFormat.Mode mode;

    @Shadow public abstract boolean isInvalid();

    @Unique private int metalmc$vboId = 0;
    @Unique private int metalmc$iboId = 0;
    @Unique private boolean metalmc$seqQuad = false;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void metalmc$initIds(VertexBuffer.Usage usage, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            this.vertexBufferId = 1;
            this.indexBufferId = 1;
            this.arrayObjectId = 1;
        }
    }

    @Inject(method = "upload", at = @At("HEAD"), cancellable = true)
    private void metalmc$upload(BufferBuilder.RenderedBuffer rendered, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        try {
            if (this.isInvalid() || rendered == null || rendered.isEmpty()) {
                this.indexCount = 0;
                return;
            }
            long ctx = MetalBackend.getContext();
            if (ctx == 0L) return;

            BufferBuilder.DrawState ds = rendered.drawState();
            this.format = ds.format();
            this.indexCount = ds.indexCount();
            this.indexType = ds.indexType();
            this.mode = ds.mode();

            if (!ds.indexOnly()) {
                ByteBuffer vBuf = rendered.vertexBuffer().slice();
                if (vBuf.remaining() > 0) {
                    this.metalmc$vboId = MetalNative.createOrUpdateBuffer(ctx, this.metalmc$vboId, vBuf, vBuf.remaining());
                }
            }
            if (ds.sequentialIndex() && this.mode == VertexFormat.Mode.QUADS) {
                this.metalmc$seqQuad = true;
                this.metalmc$iboId = 0;
                this.indexType = VertexFormat.IndexType.SHORT;
            } else if (!ds.sequentialIndex()) {
                this.metalmc$seqQuad = false;
                ByteBuffer iBuf = rendered.indexBuffer().slice();
                if (iBuf.remaining() > 0) {
                    this.metalmc$iboId = MetalNative.createOrUpdateBuffer(ctx, this.metalmc$iboId, iBuf, iBuf.remaining());
                }
            } else {
                this.metalmc$seqQuad = false;
                this.metalmc$iboId = 0;
            }
        } finally {
            if (rendered != null) rendered.release();
        }
        ci.cancel();
    }

    @Inject(method = "bind", at = @At("HEAD"), cancellable = true)
    private void metalmc$bind(CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) ci.cancel();
    }

    @Inject(method = "unbind", at = @At("HEAD"), cancellable = true)
    private static void metalmc$unbind(CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) ci.cancel();
    }

    @Inject(method = "draw", at = @At("HEAD"), cancellable = true)
    private void metalmc$draw(CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        metalmc$doDraw(null, null, RenderSystem.getShader());
        ci.cancel();
    }

    @Inject(method = "_drawWithShader", at = @At("HEAD"), cancellable = true)
    private void metalmc$drawWithShader(Matrix4f modelView, Matrix4f projection, ShaderInstance shader, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        metalmc$doDraw(modelView, projection, shader);
        ci.cancel();
    }

    @Unique
    private void metalmc$doDraw(Matrix4f modelView, Matrix4f projection, ShaderInstance shader) {
        long ctx = MetalBackend.getContext();
        if (ctx == 0L || this.metalmc$vboId <= 0 || this.indexCount <= 0 || this.format == null) return;
        int formatId = MetalBackend.getOrRegisterVertexFormat(this.format);
        int shaderKind = MetalBackend.resolveShaderKind(shader, this.format);
        MetalBackend.syncUniformsAndState(modelView, projection, shader, shaderKind);

        int ibo = this.metalmc$seqQuad ? MetalBackend.getOrCreateSharedQuadIbo(this.indexCount) : this.metalmc$iboId;
        int idxBytes = (this.metalmc$seqQuad && this.indexCount > 98304) ? 4 : ((this.indexType != null) ? this.indexType.bytes : 2);
        int glMode = (this.mode != null) ? this.mode.asGLMode : 4;
        MetalNative.drawIndexed(ctx, this.metalmc$vboId, ibo, this.indexCount, idxBytes, glMode, shaderKind, formatId);
    }

    @Inject(method = "close", at = @At("HEAD"), cancellable = true)
    private void metalmc$close(CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        long ctx = MetalBackend.getContext();
        if (ctx != 0L) {
            if (this.metalmc$vboId > 0) MetalNative.deleteBuffer(ctx, this.metalmc$vboId);
            if (this.metalmc$iboId > 0) MetalNative.deleteBuffer(ctx, this.metalmc$iboId);
        }
        this.metalmc$vboId = 0;
        this.metalmc$iboId = 0;
        this.vertexBufferId = -1;
        this.indexBufferId = -1;
        this.arrayObjectId = -1;
        ci.cancel();
    }

    @Inject(method = "isInvalid", at = @At("HEAD"), cancellable = true)
    private void metalmc$isInvalid(CallbackInfoReturnable<Boolean> cir) {
        if (MetalMCMod.isMacOS()) {
            cir.setReturnValue(this.vertexBufferId < 0);
        }
    }
}
