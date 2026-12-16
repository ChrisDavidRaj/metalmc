package com.metalmc.render;

import com.metalmc.nativebridge.MetalNative;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * 1 MB direct ByteBuffer command stream flushed in a single JNI call per pass.
 */
public final class MCommandEncoder {
    public static final int CAPACITY = 1024 * 1024;

    public static final byte OP_SET_STATE       = 1;
    public static final byte OP_BIND_TEXTURES   = 2;
    public static final byte OP_GLOBAL_UNIFORM  = 3;
    public static final byte OP_DRAW_UNIFORM    = 4;
    public static final byte OP_DRAW_RING       = 5;
    public static final byte OP_DRAW_INDEXED    = 6;
    public static final byte OP_SET_VIEWPORT    = 7;
    public static final byte OP_SET_SCISSOR     = 8;
    public static final byte OP_DRAW_CHUNK_AREA = 9;
    public static final byte OP_BIND_PIPELINE   = 10;

    private static final ByteBuffer BUF = MemoryUtil.memAlloc(CAPACITY).order(ByteOrder.nativeOrder());
    private static final long ADDR = MemoryUtil.memAddress(BUF);
    private static int pos = 0;

    private static long lastPsoHandle = 0L;
    private static long lastDsHandle = 0L;
    private static int lastCull = -1;
    private static int lastPolyOffset = -1;
    private static float lastPolyFactor = Float.NaN;
    private static float lastPolyUnits = Float.NaN;

    private MCommandEncoder() {}

    private static void ensureSpace(long ctx, int bytes) {
        if (pos + 1 + bytes > CAPACITY) {
            flush(ctx);
        }
    }

    public static void recordBindPipeline(
        long ctx, long psoHandle, long dsHandle,
        boolean cullEnabled, boolean polyOffsetEnabled, float polyFactor, float polyUnits
    ) {
        int cull = cullEnabled ? 1 : 0;
        int poly = polyOffsetEnabled ? 1 : 0;
        float pf = polyOffsetEnabled ? polyFactor : 0.0f;
        float pu = polyOffsetEnabled ? polyUnits : 0.0f;
        if (psoHandle == lastPsoHandle && dsHandle == lastDsHandle
                && cull == lastCull && poly == lastPolyOffset
                && pf == lastPolyFactor && pu == lastPolyUnits) {
            return;
        }
        lastPsoHandle = psoHandle;
        lastDsHandle = dsHandle;
        lastCull = cull;
        lastPolyOffset = poly;
        lastPolyFactor = pf;
        lastPolyUnits = pu;
        ensureSpace(ctx, 32);
        BUF.put(pos, OP_BIND_PIPELINE);
        BUF.putLong(pos + 1, psoHandle);
        BUF.putLong(pos + 9, dsHandle);
        BUF.putInt(pos + 17, cull);
        BUF.putInt(pos + 21, poly);
        BUF.putFloat(pos + 25, pf);
        BUF.putFloat(pos + 29, pu);
        pos += 33;
    }

    public static void recordSetState(long ctx, long packedStateKey, float polyFactor, float polyUnits) {
        ensureSpace(ctx, 16);
        BUF.put(pos, OP_SET_STATE);
        BUF.putLong(pos + 1, packedStateKey);
        BUF.putFloat(pos + 9, polyFactor);
        BUF.putFloat(pos + 13, polyUnits);
        pos += 17;
    }

    public static void recordBindTextures(long ctx, int tex0, int tex1, int tex2) {
        ensureSpace(ctx, 12);
        BUF.put(pos, OP_BIND_TEXTURES);
        BUF.putInt(pos + 1, tex0);
        BUF.putInt(pos + 5, tex1);
        BUF.putInt(pos + 9, tex2);
        pos += 13;
    }

    public static void recordGlobalUniform(long ctx, int slot, int ringOffset) {
        ensureSpace(ctx, 8);
        BUF.put(pos, OP_GLOBAL_UNIFORM);
        BUF.putInt(pos + 1, slot);
        BUF.putInt(pos + 5, ringOffset);
        pos += 9;
    }

    public static void recordDrawUniform(long ctx, int slot, int ringOffset) {
        ensureSpace(ctx, 8);
        BUF.put(pos, OP_DRAW_UNIFORM);
        BUF.putInt(pos + 1, slot);
        BUF.putInt(pos + 5, ringOffset);
        pos += 9;
    }

    public static void recordDrawRing(
        long ctx, int slot, int vOffset, int iOffset, int useSharedQuadIbo,
        int indexCount, int indexType, int primitiveMode, int shaderKind, int vertexFormatId
    ) {
        ensureSpace(ctx, 36);
        BUF.put(pos, OP_DRAW_RING);
        BUF.putInt(pos + 1, slot);
        BUF.putInt(pos + 5, vOffset);
        BUF.putInt(pos + 9, iOffset);
        BUF.putInt(pos + 13, useSharedQuadIbo);
        BUF.putInt(pos + 17, indexCount);
        BUF.putInt(pos + 21, indexType);
        BUF.putInt(pos + 25, primitiveMode);
        BUF.putInt(pos + 29, shaderKind);
        BUF.putInt(pos + 33, vertexFormatId);
        pos += 37;
    }

    public static void recordDrawIndexed(
        long ctx, int vboId, int iboId, int useSharedQuadIbo,
        int indexCount, int indexType, int primitiveMode, int shaderKind, int vertexFormatId
    ) {
        ensureSpace(ctx, 32);
        BUF.put(pos, OP_DRAW_INDEXED);
        BUF.putInt(pos + 1, vboId);
        BUF.putInt(pos + 5, iboId);
        BUF.putInt(pos + 9, useSharedQuadIbo);
        BUF.putInt(pos + 13, indexCount);
        BUF.putInt(pos + 17, indexType);
        BUF.putInt(pos + 21, primitiveMode);
        BUF.putInt(pos + 25, shaderKind);
        BUF.putInt(pos + 29, vertexFormatId);
        pos += 33;
    }

    public static void recordDrawChunkArea(
        long ctx, int areaVboHandle, int ringSlot, int offsetsByteOffset, int cmdsByteOffset,
        int drawCount, int shaderKind, int vertexFormatId
    ) {
        ensureSpace(ctx, 28);
        BUF.put(pos, OP_DRAW_CHUNK_AREA);
        BUF.putInt(pos + 1, areaVboHandle);
        BUF.putInt(pos + 5, ringSlot);
        BUF.putInt(pos + 9, offsetsByteOffset);
        BUF.putInt(pos + 13, cmdsByteOffset);
        BUF.putInt(pos + 17, drawCount);
        BUF.putInt(pos + 21, shaderKind);
        BUF.putInt(pos + 25, vertexFormatId);
        pos += 29;
    }

    public static void recordViewport(long ctx, int x, int y, int w, int h) {
        ensureSpace(ctx, 16);
        BUF.put(pos, OP_SET_VIEWPORT);
        BUF.putInt(pos + 1, x);
        BUF.putInt(pos + 5, y);
        BUF.putInt(pos + 9, w);
        BUF.putInt(pos + 13, h);
        pos += 17;
    }

    public static void recordScissor(long ctx, boolean enabled, int x, int y, int w, int h) {
        ensureSpace(ctx, 20);
        BUF.put(pos, OP_SET_SCISSOR);
        BUF.putInt(pos + 1, enabled ? 1 : 0);
        BUF.putInt(pos + 5, x);
        BUF.putInt(pos + 9, y);
        BUF.putInt(pos + 13, w);
        BUF.putInt(pos + 17, h);
        pos += 21;
    }

    public static void flush(long ctx) {
        if (pos > 0 && ctx != 0L) {
            int len = pos;
            pos = 0;
            MetalNative.flushCommands(ctx, ADDR, len);
        } else {
            pos = 0;
        }
    }

    public static void invalidatePipelineState() {
        lastPsoHandle = 0L;
        lastDsHandle = 0L;
        lastCull = -1;
        lastPolyOffset = -1;
        lastPolyFactor = Float.NaN;
        lastPolyUnits = Float.NaN;
    }

    public static void reset() {
        pos = 0;
        invalidatePipelineState();
    }
}
