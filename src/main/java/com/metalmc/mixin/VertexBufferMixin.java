package com.metalmc.mixin;

import com.metalmc.MetalMCMod;
import com.metalmc.nativebridge.MetalNative;
import com.metalmc.render.MDrawer;
import com.metalmc.render.MPipeline;
import com.metalmc.render.MRenderSystem;
import com.metalmc.world.MWorldRenderer;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.core.BlockPos;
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
public abstract class VertexBufferMixin implements MWorldRenderer.SectionBufferAccess {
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
    @Unique private boolean metalmc$isChunkSection = false;
    @Unique private BlockPos metalmc$sectionOrigin = BlockPos.ZERO;
    @Unique private int metalmc$sectionLayer = 0;
    @Unique private MWorldRenderer.SectionSlot metalmc$sectionSlot = null;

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
                if (this.metalmc$isChunkSection) {
                    MWorldRenderer.uploadSection((VertexBuffer) (Object) this, null);
                }
                return;
            }
            long ctx = MRenderSystem.ctx();
            if (ctx == 0L) return;

            BufferBuilder.DrawState ds = rendered.drawState();
            this.format = ds.format();
            this.indexCount = ds.indexCount();
            this.indexType = ds.indexType();
            this.mode = ds.mode();

            if (this.metalmc$isChunkSection && MWorldRenderer.uploadSection((VertexBuffer) (Object) this, rendered)) {
                return;
            }

            if (!ds.indexOnly()) {
                ByteBuffer vBuf = rendered.vertexBuffer().slice();
                if (vBuf.remaining() > 0) {
                    this.metalmc$vboId = MetalNative.createOrUpdateBuffer(ctx, this.metalmc$vboId, vBuf, vBuf.remaining());
                }
            }
            if (ds.sequentialIndex() && (this.mode == VertexFormat.Mode.QUADS || this.mode == VertexFormat.Mode.LINES)) {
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
            ci.cancel();
        }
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
        metalmc$doDraw(null, null, RenderSystem.getShader(), true);
        ci.cancel();
    }

    @Inject(method = "_drawWithShader", at = @At("HEAD"), cancellable = true)
    private void metalmc$drawWithShader(Matrix4f modelView, Matrix4f projection, ShaderInstance shader, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        metalmc$doDraw(modelView, projection, shader, false);
        ci.cancel();
    }

    @Unique
    private void metalmc$doDraw(Matrix4f modelView, Matrix4f projection, ShaderInstance shader, boolean useShaderUniformMatrices) {
        long ctx = MRenderSystem.ctx();
        if (ctx == 0L || this.metalmc$vboId <= 0 || this.indexCount <= 0 || this.format == null) return;
        int formatId = MDrawer.getOrRegisterVertexFormat(ctx, this.format);
        MPipeline pipeline = MPipeline.from(shader, this.format);
        int shaderKind = pipeline.shaderProgramId();
        int slot = MDrawer.ensureActiveSlot(ctx);
        MRenderSystem.syncDrawStateQueued(
            modelView, projection, shader, pipeline, useShaderUniformMatrices,
            MRenderSystem.getScaledWidth(), MRenderSystem.getScaledHeight(),
            MDrawer.ring(), slot
        );
        MRenderSystem.bindPipelineAndStateQueued(shaderKind, formatId);

        int useShared = this.metalmc$seqQuad ? 1 : 0;
        int ibo = this.metalmc$seqQuad ? 0 : this.metalmc$iboId;
        int idxType = this.metalmc$seqQuad ? com.metalmc.render.MIndexType.UINT32 : com.metalmc.render.MIndexType.fromMcIndexType(this.indexType);
        int primMode = com.metalmc.render.MPrimitiveMode.fromMcMode(this.mode);
        com.metalmc.render.MCommandEncoder.recordDrawIndexed(
            ctx, this.metalmc$vboId, ibo, useShared, this.indexCount, idxType, primMode, shaderKind, formatId
        );
    }

    @Inject(method = "close", at = @At("HEAD"), cancellable = true)
    private void metalmc$close(CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        long ctx = MRenderSystem.ctx();
        if (this.metalmc$sectionSlot != null) {
            MWorldRenderer.freeSectionSlot(ctx, this.metalmc$sectionSlot);
            this.metalmc$sectionSlot = null;
        }
        if (ctx != 0L) {
            if (this.metalmc$vboId > 0) MetalNative.queueBufferDelete(ctx, this.metalmc$vboId);
            if (this.metalmc$iboId > 0) MetalNative.queueBufferDelete(ctx, this.metalmc$iboId);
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

    @Override public void metalmc$markChunkSection(BlockPos origin, int layer) {
        this.metalmc$isChunkSection = true;
        this.metalmc$sectionOrigin = (origin != null) ? origin.immutable() : BlockPos.ZERO;
        this.metalmc$sectionLayer = layer;
    }
    @Override public boolean metalmc$isChunkSection() { return this.metalmc$isChunkSection; }
    @Override public MWorldRenderer.SectionSlot metalmc$getSectionSlot() { return this.metalmc$sectionSlot; }
    @Override public void metalmc$setSectionSlot(MWorldRenderer.SectionSlot slot) { this.metalmc$sectionSlot = slot; }
    @Override public BlockPos metalmc$getSectionOrigin() { return this.metalmc$sectionOrigin; }
    @Override public int metalmc$getSectionLayer() { return this.metalmc$sectionLayer; }
}
