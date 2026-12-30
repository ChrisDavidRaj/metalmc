package com.metalmc.render;

import com.metalmc.nativebridge.MetalNative;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.renderer.ShaderInstance;
import org.joml.Matrix4f;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Clean Metal VBO wrapper backing non-terrain Blaze3D VertexBuffer instances (sky, stars, clouds, world border, entities).
 */
public final class MVBO {
    private final boolean staticUsage;
    private int vboHandle = 0;
    private int iboHandle = 0;
    private VertexFormat format;
    private VertexFormat.Mode mode;
    private VertexFormat.IndexType indexType;
    private int indexCount = 0;
    private int vertexCount = 0;
    private boolean sequentialQuadOrLine = false;
    private boolean closed = false;

    public MVBO(boolean staticUsage) {
        this.staticUsage = staticUsage;
    }

    public boolean isStatic() {
        return this.staticUsage;
    }

    public boolean isInvalid() {
        return this.closed;
    }

    public void upload(BufferBuilder.RenderedBuffer rendered) {
        if (this.closed || rendered == null || rendered.isEmpty()) {
            this.indexCount = 0;
            return;
        }
        long ctx = MRenderSystem.ctx();
        if (ctx == 0L) return;

        BufferBuilder.DrawState ds = rendered.drawState();
        this.format = ds.format();
        this.mode = ds.mode();
        this.indexCount = ds.indexCount();
        this.vertexCount = ds.vertexCount();
        this.indexType = ds.indexType();

        if (!ds.indexOnly()) {
            ByteBuffer vBuf = rendered.vertexBuffer().slice();
            if (vBuf.remaining() > 0) {
                this.vboHandle = MetalNative.createOrUpdateBuffer(ctx, this.vboHandle, vBuf, vBuf.remaining());
            }
        }

        ByteBuffer rawIdx = rendered.indexBuffer();
        boolean hasCustomIdx = !ds.sequentialIndex() && rawIdx != null && rawIdx.remaining() > 0;

        if (ds.sequentialIndex() && (this.mode == VertexFormat.Mode.QUADS || this.mode == VertexFormat.Mode.LINES)) {
            this.sequentialQuadOrLine = true;
            if (this.iboHandle > 0) {
                MetalNative.queueBufferDelete(ctx, this.iboHandle);
                this.iboHandle = 0;
            }
            this.indexType = VertexFormat.IndexType.INT;
        } else if (this.mode == VertexFormat.Mode.TRIANGLE_FAN) {
            this.sequentialQuadOrLine = false;
            if (!hasCustomIdx) {
                int fanIdxCount = Math.max(0, (this.vertexCount - 2) * 3);
                if (fanIdxCount > 0) {
                    boolean useU32 = this.vertexCount > 65535;
                    ByteBuffer fanBuf = useU32
                        ? MDrawer.ensureFanIndicesU32(this.vertexCount)
                        : MDrawer.ensureFanIndicesU16(this.vertexCount);
                    this.iboHandle = MetalNative.createOrUpdateBuffer(ctx, this.iboHandle, fanBuf, fanBuf.remaining());
                    this.indexCount = fanIdxCount;
                    this.indexType = useU32 ? VertexFormat.IndexType.INT : VertexFormat.IndexType.SHORT;
                } else {
                    if (this.iboHandle > 0) {
                        MetalNative.queueBufferDelete(ctx, this.iboHandle);
                        this.iboHandle = 0;
                    }
                    this.indexCount = 0;
                }
            } else {
                ByteBuffer iBuf = rawIdx.slice().order(ByteOrder.nativeOrder());
                int elemBytes = (this.indexType == VertexFormat.IndexType.INT) ? 4 : 2;
                int rawCount = iBuf.remaining() / elemBytes;
                int expectedTriIdx = Math.max(0, (this.vertexCount - 2) * 3);
                if (rawCount >= expectedTriIdx && expectedTriIdx > 0) {
                    this.iboHandle = MetalNative.createOrUpdateBuffer(ctx, this.iboHandle, iBuf, iBuf.remaining());
                    this.indexCount = expectedTriIdx;
                } else if (rawCount >= 3) {
                    int triCount = rawCount - 2;
                    int fanIdxCount = triCount * 3;
                    ByteBuffer expanded = ByteBuffer.allocateDirect(fanIdxCount * 4).order(ByteOrder.nativeOrder());
                    int root = (elemBytes == 4) ? iBuf.getInt(0) : (iBuf.getShort(0) & 0xFFFF);
                    for (int t = 0; t < triCount; t++) {
                        int i1 = (elemBytes == 4) ? iBuf.getInt((t + 1) * 4) : (iBuf.getShort((t + 1) * 2) & 0xFFFF);
                        int i2 = (elemBytes == 4) ? iBuf.getInt((t + 2) * 4) : (iBuf.getShort((t + 2) * 2) & 0xFFFF);
                        expanded.putInt(root);
                        expanded.putInt(i1);
                        expanded.putInt(i2);
                    }
                    expanded.flip();
                    this.iboHandle = MetalNative.createOrUpdateBuffer(ctx, this.iboHandle, expanded, expanded.remaining());
                    this.indexCount = fanIdxCount;
                    this.indexType = VertexFormat.IndexType.INT;
                } else {
                    if (this.iboHandle > 0) {
                        MetalNative.queueBufferDelete(ctx, this.iboHandle);
                        this.iboHandle = 0;
                    }
                    this.indexCount = 0;
                }
            }
        } else if (hasCustomIdx) {
            this.sequentialQuadOrLine = false;
            ByteBuffer iBuf = rawIdx.slice();
            this.iboHandle = MetalNative.createOrUpdateBuffer(ctx, this.iboHandle, iBuf, iBuf.remaining());
        } else {
            this.sequentialQuadOrLine = false;
            if (this.iboHandle > 0) {
                MetalNative.queueBufferDelete(ctx, this.iboHandle);
                this.iboHandle = 0;
            }
        }
    }

    public void draw(ShaderInstance shader) {
        drawWithShader(null, null, shader, true);
    }

    public void drawWithShader(Matrix4f modelView, Matrix4f projection, ShaderInstance shader) {
        drawWithShader(modelView, projection, shader, false);
    }

    private void drawWithShader(Matrix4f modelView, Matrix4f projection, ShaderInstance shader, boolean useShaderMatrices) {
        long ctx = MRenderSystem.ctx();
        if (ctx == 0L || this.closed || this.vboHandle <= 0 || this.indexCount <= 0 || this.format == null) {
            return;
        }

        int formatId = MDrawer.getOrRegisterVertexFormat(ctx, this.format);
        MPipeline pipeline = MPipeline.from(shader, this.format);
        int shaderKind = pipeline.shaderProgramId();
        int slot = MDrawer.ensureActiveSlot(ctx);
        MRenderSystem.diagRecordVboDraw();

        MRenderSystem.syncDrawStateQueued(
            modelView, projection, shader, pipeline, useShaderMatrices,
            MRenderSystem.getScaledWidth(), MRenderSystem.getScaledHeight(),
            MDrawer.ring(), slot
        );
        MRenderSystem.bindPipelineAndStateQueued(shaderKind, formatId);

        boolean useSharedFlag = this.sequentialQuadOrLine && this.indexCount <= MDrawer.MAX_SHARED_QUAD_INDICES;
        int useShared = useSharedFlag ? 1 : 0;
        int ibo = useSharedFlag ? 0 : (this.sequentialQuadOrLine ? MDrawer.getOrCreateSharedQuadIbo(ctx, this.indexCount) : this.iboHandle);
        int idxType = this.sequentialQuadOrLine ? MIndexType.UINT32 : MIndexType.fromMcIndexType(this.indexType);
        int drawCount = (useShared == 0 && ibo <= 0 && this.vertexCount > 0) ? this.vertexCount : this.indexCount;
        int primMode = MPrimitiveMode.fromMcMode(this.mode);
        MCommandEncoder.recordDrawIndexed(
            ctx, this.vboHandle, ibo, useShared, drawCount, idxType, primMode, shaderKind, formatId
        );
    }

    public void close() {
        if (this.closed) return;
        this.closed = true;
        long ctx = MRenderSystem.ctx();
        if (ctx != 0L) {
            if (this.vboHandle > 0) MetalNative.queueBufferDelete(ctx, this.vboHandle);
            if (this.iboHandle > 0) MetalNative.queueBufferDelete(ctx, this.iboHandle);
        }
        this.vboHandle = 0;
        this.iboHandle = 0;
        this.indexCount = 0;
        this.vertexCount = 0;
    }
}
