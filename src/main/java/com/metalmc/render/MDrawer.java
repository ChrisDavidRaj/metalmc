package com.metalmc.render;

import com.metalmc.memory.MBuffer;
import com.metalmc.memory.MRingBuffer;
import com.metalmc.nativebridge.MetalNative;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import net.minecraft.client.renderer.ShaderInstance;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;

/**
 * Direct Metal immediate drawer backed by zero-copy MRingBuffer.
 */
public final class MDrawer {
    public interface FormatIdAccess {
        int metalmc$getFormatId();
        void metalmc$setFormatId(int id);
    }

    public static final int MAX_SHARED_QUAD_INDICES = 262144 * 6;

    private static final MRingBuffer RING = new MRingBuffer();
    private static int lastSlot = -1;

    private static ByteBuffer quadIndexU16 = null;
    private static int quadIndexCapacity = 0;
    private static ByteBuffer quadIndexU32 = null;
    private static int quadIndex32Capacity = 0;
    private static ByteBuffer fanIndexU16 = null;
    private static int fanIndexCapacity = 0;
    private static ByteBuffer fanIndexU32 = null;
    private static int fanIndex32Capacity = 0;
    private static int sharedQuadIboU16 = 0;
    private static int sharedQuadIboU16Capacity = 0;
    private static int sharedQuadIboU32 = 0;
    private static int sharedQuadIboU32Capacity = 0;

    private MDrawer() {}

    public static MRingBuffer ring() { return RING; }

    public static int getOrRegisterVertexFormat(long ctx, VertexFormat format) {
        if (ctx == 0L || format == null) return 0;
        if (format instanceof FormatIdAccess access) {
            int cached = access.metalmc$getFormatId();
            if (cached >= 0) return cached;
        }
        int[] attrOffsets = new int[]{-1, -1, -1, -1, -1, -1};
        int[] attrFormats = new int[]{
            MVertexAttrFormat.NONE, MVertexAttrFormat.NONE, MVertexAttrFormat.NONE,
            MVertexAttrFormat.NONE, MVertexAttrFormat.NONE, MVertexAttrFormat.NONE
        };
        List<String> names = format.getElementAttributeNames();
        List<VertexFormatElement> elems = format.getElements();
        for (int i = 0; i < elems.size(); i++) {
            String name = names.get(i);
            int off = format.getOffset(i);
            int fmt = MVertexAttrFormat.fromMcElement(elems.get(i));
            int slot = switch (name) {
                case "Position" -> MVertexAttrFormat.ATTR_POS;
                case "Color" -> MVertexAttrFormat.ATTR_COLOR;
                case "UV0", "UV" -> MVertexAttrFormat.ATTR_UV0;
                case "UV1" -> MVertexAttrFormat.ATTR_UV1;
                case "UV2" -> MVertexAttrFormat.ATTR_UV2;
                case "Normal" -> MVertexAttrFormat.ATTR_NORMAL;
                default -> -1;
            };
            if (slot >= 0) {
                attrOffsets[slot] = off;
                attrFormats[slot] = fmt;
            }
        }
        int id = MetalNative.registerVertexFormat(ctx, format.getVertexSize(), attrOffsets, attrFormats);
        if (format instanceof FormatIdAccess access) {
            access.metalmc$setFormatId(id);
        }
        return id;
    }

    public static ByteBuffer ensureQuadIndicesU16(int indexCount) {
        if (quadIndexU16 != null && quadIndexCapacity >= indexCount) {
            quadIndexU16.clear();
            quadIndexU16.limit(indexCount * 2);
            return quadIndexU16;
        }
        int quads = (indexCount + 5) / 6;
        int cap = Math.max(4096, quads * 6);
        ByteBuffer buf = ByteBuffer.allocateDirect(cap * 2).order(ByteOrder.nativeOrder());
        for (int q = 0; q < quads; q++) {
            int v = q * 4;
            buf.putShort((short) v);
            buf.putShort((short) (v + 1));
            buf.putShort((short) (v + 2));
            buf.putShort((short) (v + 2));
            buf.putShort((short) (v + 3));
            buf.putShort((short) v);
        }
        buf.flip();
        quadIndexU16 = buf;
        quadIndexCapacity = cap;
        quadIndexU16.limit(indexCount * 2);
        return quadIndexU16;
    }

    public static ByteBuffer ensureQuadIndicesU32(int indexCount) {
        if (quadIndexU32 != null && quadIndex32Capacity >= indexCount) {
            quadIndexU32.clear();
            quadIndexU32.limit(indexCount * 4);
            return quadIndexU32;
        }
        int quads = (indexCount + 5) / 6;
        int cap = Math.max(4096, quads * 6);
        ByteBuffer buf = ByteBuffer.allocateDirect(cap * 4).order(ByteOrder.nativeOrder());
        for (int q = 0; q < quads; q++) {
            int v = q * 4;
            buf.putInt(v);
            buf.putInt(v + 1);
            buf.putInt(v + 2);
            buf.putInt(v + 2);
            buf.putInt(v + 3);
            buf.putInt(v);
        }
        buf.flip();
        quadIndexU32 = buf;
        quadIndex32Capacity = cap;
        quadIndexU32.limit(indexCount * 4);
        return quadIndexU32;
    }

    public static ByteBuffer ensureFanIndicesU16(int vertexCount) {
        int triCount = Math.max(0, vertexCount - 2);
        int idxCount = triCount * 3;
        if (fanIndexU16 == null || fanIndexCapacity < idxCount) {
            int cap = Math.max(256, idxCount);
            ByteBuffer buf = ByteBuffer.allocateDirect(cap * 2).order(ByteOrder.nativeOrder());
            for (int t = 0; t < cap / 3; t++) {
                buf.putShort((short) 0);
                buf.putShort((short) (t + 1));
                buf.putShort((short) (t + 2));
            }
            buf.flip();
            fanIndexU16 = buf;
            fanIndexCapacity = cap;
        }
        fanIndexU16.clear();
        fanIndexU16.limit(idxCount * 2);
        return fanIndexU16;
    }

    public static ByteBuffer ensureFanIndicesU32(int vertexCount) {
        int triCount = Math.max(0, vertexCount - 2);
        int idxCount = triCount * 3;
        if (fanIndexU32 == null || fanIndex32Capacity < idxCount) {
            int cap = Math.max(256, idxCount);
            ByteBuffer buf = ByteBuffer.allocateDirect(cap * 4).order(ByteOrder.nativeOrder());
            for (int t = 0; t < cap / 3; t++) {
                buf.putInt(0);
                buf.putInt(t + 1);
                buf.putInt(t + 2);
            }
            buf.flip();
            fanIndexU32 = buf;
            fanIndex32Capacity = cap;
        }
        fanIndexU32.clear();
        fanIndexU32.limit(idxCount * 4);
        return fanIndexU32;
    }

    public static int getOrCreateSharedQuadIbo(long ctx, int indexCount) {
        if (ctx == 0L) return 0;
        if (indexCount > 98304) {
            if (sharedQuadIboU32 == 0 || sharedQuadIboU32Capacity < indexCount) {
                ByteBuffer idx = ensureQuadIndicesU32(indexCount);
                sharedQuadIboU32 = MetalNative.createOrUpdateBuffer(ctx, sharedQuadIboU32, idx, idx.remaining());
                sharedQuadIboU32Capacity = quadIndex32Capacity;
            }
            return sharedQuadIboU32;
        } else {
            if (sharedQuadIboU16 == 0 || sharedQuadIboU16Capacity < indexCount) {
                ByteBuffer idx = ensureQuadIndicesU16(indexCount);
                sharedQuadIboU16 = MetalNative.createOrUpdateBuffer(ctx, sharedQuadIboU16, idx, idx.remaining());
                sharedQuadIboU16Capacity = quadIndexCapacity;
            }
            return sharedQuadIboU16;
        }
    }

    public static void destroySharedIbos(long ctx) {
        if (ctx != 0L) {
            if (sharedQuadIboU16 > 0) MetalNative.queueBufferDelete(ctx, sharedQuadIboU16);
            if (sharedQuadIboU32 > 0) MetalNative.queueBufferDelete(ctx, sharedQuadIboU32);
        }
        resetSharedIbos();
    }

    public static void resetSharedIbos() {
        sharedQuadIboU16 = 0;
        sharedQuadIboU16Capacity = 0;
        sharedQuadIboU32 = 0;
        sharedQuadIboU32Capacity = 0;
    }

    public static void onBeginFrame(long ctx) {
        if (ctx == 0L) return;
        int slot = MetalNative.getCurrentFrameSlot(ctx);
        RING.resetSlot(slot);
        lastSlot = slot;
        if (!RING.hasSlice(slot)) {
            ByteBuffer mapped = MetalNative.getRingBufferSlice(ctx, slot);
            if (mapped != null) {
                RING.setSlice(slot, mapped);
            }
        }
    }

    public static void resetState() {
        lastSlot = -1;
    }

    public static int ensureActiveSlot(long ctx) {
        int slot = MetalNative.getCurrentFrameSlot(ctx);
        if (slot != lastSlot) {
            RING.resetSlot(slot);
            lastSlot = slot;
        }
        if (!RING.hasSlice(slot)) {
            ByteBuffer mapped = MetalNative.getRingBufferSlice(ctx, slot);
            if (mapped != null) {
                RING.setSlice(slot, mapped);
            }
        }
        return slot;
    }

    public static void draw(BufferBuilder.RenderedBuffer rendered, ShaderInstance shader) {
        long ctx = MRenderSystem.ctx();
        if (ctx == 0L || rendered == null) return;

        BufferBuilder.DrawState ds = rendered.drawState();
        VertexFormat format = ds.format();
        int formatId = getOrRegisterVertexFormat(ctx, format);
        MPipeline pipeline = MPipeline.from(shader, format);
        int shaderKind = pipeline.shaderProgramId();

        ByteBuffer vBuf = rendered.vertexBuffer().slice();
        int vBytes = vBuf.remaining();
        int indexCount = ds.indexCount();
        if (vBytes <= 0 || indexCount <= 0) return;

        int slot = ensureActiveSlot(ctx);
        MRenderSystem.diagRecordImmDraw();
        MRenderSystem.syncDrawStateQueued(null, null, shader, pipeline, false, MRenderSystem.getScaledWidth(), MRenderSystem.getScaledHeight(), RING, slot);
        MRenderSystem.bindPipelineAndStateQueued(shaderKind, formatId);

        int vOffset = RING.allocate(slot, vBytes, 16);
        if (vOffset < 0) {
            MCommandEncoder.flush(ctx);
            MRenderSystem.syncDrawState(null, null, shader, pipeline, false, MRenderSystem.getScaledWidth(), MRenderSystem.getScaledHeight());
            drawOverflow(ctx, vBuf, vBytes, rendered, ds, indexCount, shaderKind, formatId);
            return;
        }
        long dstAddr = RING.baseAddress(slot);
        if (dstAddr == 0L) return;
        MemoryUtil.memCopy(MemoryUtil.memAddress(vBuf), dstAddr + vOffset, vBytes);

        int primMode = MPrimitiveMode.fromMcMode(ds.mode());
        if (ds.sequentialIndex() && (ds.mode() == VertexFormat.Mode.QUADS || ds.mode() == VertexFormat.Mode.LINES)) {
            if (indexCount <= MAX_SHARED_QUAD_INDICES) {
                MCommandEncoder.recordDrawRing(ctx, slot, vOffset, -1, 1, indexCount, MIndexType.UINT32, primMode, shaderKind, formatId);
            } else {
                MCommandEncoder.flush(ctx);
                MRenderSystem.syncDrawState(null, null, shader, pipeline, false, MRenderSystem.getScaledWidth(), MRenderSystem.getScaledHeight());
                drawOverflow(ctx, vBuf, vBytes, rendered, ds, indexCount, shaderKind, formatId);
            }
        } else if (ds.mode() == VertexFormat.Mode.TRIANGLE_FAN
                && (ds.sequentialIndex() || rendered.indexBuffer() == null || rendered.indexBuffer().remaining() == 0)) {
            int vCount = ds.vertexCount();
            int fanIdxCount = Math.max(0, (vCount - 2) * 3);
            if (fanIdxCount > 0) {
                boolean useU32 = vCount > 65535;
                ByteBuffer idx = useU32 ? ensureFanIndicesU32(vCount) : ensureFanIndicesU16(vCount);
                int iBytes = fanIdxCount * (useU32 ? 4 : 2);
                int iOffset = RING.allocate(slot, iBytes, 4);
                if (iOffset < 0) {
                    MCommandEncoder.flush(ctx);
                    MRenderSystem.syncDrawState(null, null, shader, pipeline, false, MRenderSystem.getScaledWidth(), MRenderSystem.getScaledHeight());
                    drawOverflow(ctx, vBuf, vBytes, rendered, ds, indexCount, shaderKind, formatId);
                    return;
                }
                MemoryUtil.memCopy(MemoryUtil.memAddress(idx), dstAddr + iOffset, iBytes);
                MCommandEncoder.recordDrawRing(
                    ctx, slot, vOffset, iOffset, 0, fanIdxCount,
                    useU32 ? MIndexType.UINT32 : MIndexType.UINT16, MPrimitiveMode.TRIANGLES, shaderKind, formatId
                );
            }
        } else if (!ds.sequentialIndex() && rendered.indexBuffer() != null && rendered.indexBuffer().remaining() > 0) {
            ByteBuffer iBuf = rendered.indexBuffer().slice();
            int iBytes = iBuf.remaining();
            int iOffset = RING.allocate(slot, iBytes, 4);
            if (iOffset < 0) {
                MCommandEncoder.flush(ctx);
                MRenderSystem.syncDrawState(null, null, shader, pipeline, false, MRenderSystem.getScaledWidth(), MRenderSystem.getScaledHeight());
                drawOverflow(ctx, vBuf, vBytes, rendered, ds, indexCount, shaderKind, formatId);
                return;
            }
            MemoryUtil.memCopy(MemoryUtil.memAddress(iBuf), dstAddr + iOffset, iBytes);
            MCommandEncoder.recordDrawRing(ctx, slot, vOffset, iOffset, 0, indexCount, MIndexType.fromMcIndexType(ds.indexType()), primMode, shaderKind, formatId);
        } else {
            int drawVerts = ds.vertexCount() > 0 ? ds.vertexCount() : indexCount;
            MCommandEncoder.recordDrawRing(ctx, slot, vOffset, -1, 0, drawVerts, MIndexType.NONE, primMode, shaderKind, formatId);
        }
    }

    private static void drawOverflow(
        long ctx, ByteBuffer vBuf, int vBytes, BufferBuilder.RenderedBuffer rendered,
        BufferBuilder.DrawState ds, int indexCount, int shaderKind, int formatId
    ) {
        vBuf.rewind();
        MBuffer tmpVbo = new MBuffer(0, 0);
        tmpVbo.upload(ctx, vBuf);
        MBuffer tmpIbo = null;
        int ibo = 0;
        int idxType = MIndexType.NONE;
        int mode = MPrimitiveMode.fromMcMode(ds.mode());
        int drawCount = indexCount;

        if (ds.sequentialIndex() && (ds.mode() == VertexFormat.Mode.QUADS || ds.mode() == VertexFormat.Mode.LINES)) {
            ibo = getOrCreateSharedQuadIbo(ctx, indexCount);
            idxType = (indexCount > 98304) ? MIndexType.UINT32 : MIndexType.UINT16;
        } else if (ds.mode() == VertexFormat.Mode.TRIANGLE_FAN
                && (ds.sequentialIndex() || rendered.indexBuffer() == null || rendered.indexBuffer().remaining() == 0)) {
            int vCount = ds.vertexCount();
            drawCount = Math.max(0, (vCount - 2) * 3);
            if (drawCount > 0) {
                boolean useU32 = vCount > 65535;
                tmpIbo = new MBuffer(0, 0);
                tmpIbo.upload(ctx, useU32 ? ensureFanIndicesU32(vCount) : ensureFanIndicesU16(vCount));
                ibo = tmpIbo.handle();
                idxType = useU32 ? MIndexType.UINT32 : MIndexType.UINT16;
                mode = MPrimitiveMode.TRIANGLES;
            }
        } else if (!ds.sequentialIndex() && rendered.indexBuffer() != null && rendered.indexBuffer().remaining() > 0) {
            tmpIbo = new MBuffer(0, 0);
            tmpIbo.upload(ctx, rendered.indexBuffer().slice());
            ibo = tmpIbo.handle();
            idxType = MIndexType.fromMcIndexType(ds.indexType());
        } else {
            drawCount = ds.vertexCount() > 0 ? ds.vertexCount() : indexCount;
        }

        if (tmpVbo.handle() > 0 && drawCount > 0) {
            MCommandEncoder.invalidatePipelineState();
            MRenderSystem.bindPipelineAndStateQueued(shaderKind, formatId);
            MCommandEncoder.recordDrawIndexed(ctx, tmpVbo.handle(), ibo, 0, drawCount, idxType, mode, shaderKind, formatId);
            MCommandEncoder.flush(ctx);
        }
        tmpVbo.close(ctx);
        if (tmpIbo != null) tmpIbo.close(ctx);
    }
}
