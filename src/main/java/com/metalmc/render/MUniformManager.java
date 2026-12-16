package com.metalmc.render;

import com.metalmc.nativebridge.MetalNative;
import net.minecraft.client.renderer.ShaderInstance;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * Split-frequency uniform manager for Direct Metal:
 * - Global Frame UBO (192 bytes, [[buffer(1)]])
 * - Per-Draw UBO (160 bytes, [[buffer(2)]])
 */
public final class MUniformManager {
    public static final int GLOBAL_UBO_BYTES = 256;
    public static final int DRAW_UBO_BYTES = 256;
    public static final int CHUNK_OFFSET_BYTES = 16;

    private static final ByteBuffer GLOBAL_BUF = MemoryUtil.memAlloc(GLOBAL_UBO_BYTES).order(ByteOrder.nativeOrder());
    private static final FloatBuffer GLOBAL_FLOATS = GLOBAL_BUF.asFloatBuffer();
    private static final float[] LAST_GLOBAL = new float[GLOBAL_UBO_BYTES / 4];

    private static final ByteBuffer DRAW_BUF = MemoryUtil.memAlloc(DRAW_UBO_BYTES).order(ByteOrder.nativeOrder());
    private static final FloatBuffer DRAW_FLOATS = DRAW_BUF.asFloatBuffer();
    private static final float[] LAST_DRAW = new float[DRAW_UBO_BYTES / 4];

    private static boolean globalInitialized = false;
    private static boolean drawInitialized = false;
    private static int lastSlot = -1;

    static {
        // Initialize identity matrices and default color/params
        GLOBAL_FLOATS.put(0, 1.0f); GLOBAL_FLOATS.put(5, 1.0f); GLOBAL_FLOATS.put(10, 1.0f); GLOBAL_FLOATS.put(15, 1.0f);
        // DrawUniforms: mvpMat (0..15), modelViewMat (16..31), textureMat (32..47), colorModulator (48..51), drawParams (52..55)
        DRAW_FLOATS.put(0, 1.0f); DRAW_FLOATS.put(5, 1.0f); DRAW_FLOATS.put(10, 1.0f); DRAW_FLOATS.put(15, 1.0f);
        DRAW_FLOATS.put(16, 1.0f); DRAW_FLOATS.put(21, 1.0f); DRAW_FLOATS.put(26, 1.0f); DRAW_FLOATS.put(31, 1.0f);
        DRAW_FLOATS.put(32, 1.0f); DRAW_FLOATS.put(37, 1.0f); DRAW_FLOATS.put(42, 1.0f); DRAW_FLOATS.put(47, 1.0f);
        DRAW_FLOATS.put(48, 1.0f); DRAW_FLOATS.put(49, 1.0f); DRAW_FLOATS.put(50, 1.0f); DRAW_FLOATS.put(51, 1.0f);
        DRAW_FLOATS.put(54, 1.0f); // glintAlpha = 1.0
    }

    private MUniformManager() {}

    public static void setProjectionMapped(com.metalmc.memory.MappedBuffer src) {
        if (src != null) {
            src.copyTo(MemoryUtil.memAddress(GLOBAL_BUF), 64);
        }
    }

    public static void setProjectionMatrix(Matrix4f projMat) {
        if (projMat != null) {
            projMat.get(0, GLOBAL_FLOATS);
        }
    }

    public static void setProjectionBuffer(FloatBuffer projBuf) {
        if (projBuf != null) {
            for (int i = 0; i < 16; i++) GLOBAL_FLOATS.put(i, projBuf.get(i));
        }
    }

    public static void setFogMapped(com.metalmc.memory.MappedBuffer fogColorBuf, float fogStart, float fogEnd, int fogShape) {
        setFogMapped(fogColorBuf, fogStart, fogEnd, fogShape, 1.0f);
    }

    public static void setFogMapped(com.metalmc.memory.MappedBuffer fogColorBuf, float fogStart, float fogEnd, int fogShape, float lineWidth) {
        if (fogColorBuf != null) {
            fogColorBuf.copyTo(MemoryUtil.memAddress(GLOBAL_BUF) + 64L, 16);
        }
        GLOBAL_FLOATS.put(20, fogStart);
        GLOBAL_FLOATS.put(21, fogEnd);
        GLOBAL_FLOATS.put(22, (float) fogShape);
        GLOBAL_FLOATS.put(23, lineWidth);
    }

    public static void setFog(float[] fogColor, float fogStart, float fogEnd, int fogShape) {
        setFog(fogColor, fogStart, fogEnd, fogShape, 1.0f);
    }

    public static void setFog(float[] fogColor, float fogStart, float fogEnd, int fogShape, float lineWidth) {
        if (fogColor != null && fogColor.length >= 4) {
            GLOBAL_FLOATS.put(16, fogColor[0]);
            GLOBAL_FLOATS.put(17, fogColor[1]);
            GLOBAL_FLOATS.put(18, fogColor[2]);
            GLOBAL_FLOATS.put(19, fogColor[3]);
        }
        GLOBAL_FLOATS.put(20, fogStart);
        GLOBAL_FLOATS.put(21, fogEnd);
        GLOBAL_FLOATS.put(22, (float) fogShape);
        GLOBAL_FLOATS.put(23, lineWidth);
    }

    public static void setLightsMapped(com.metalmc.memory.MappedBuffer l0, com.metalmc.memory.MappedBuffer l1) {
        if (l0 != null) l0.copyTo(MemoryUtil.memAddress(GLOBAL_BUF) + 96L, 16);
        if (l1 != null) l1.copyTo(MemoryUtil.memAddress(GLOBAL_BUF) + 112L, 16);
    }

    public static void setLights(ShaderInstance shader) {
        if (shader != null && shader.LIGHT0_DIRECTION != null) {
            FloatBuffer lb0 = shader.LIGHT0_DIRECTION.getFloatBuffer();
            GLOBAL_FLOATS.put(24, lb0.get(0));
            GLOBAL_FLOATS.put(25, lb0.get(1));
            GLOBAL_FLOATS.put(26, lb0.get(2));
            GLOBAL_FLOATS.put(27, 0.0f);
        } else {
            GLOBAL_FLOATS.put(24, 0.2f); GLOBAL_FLOATS.put(25, 1.0f); GLOBAL_FLOATS.put(26, -0.7f); GLOBAL_FLOATS.put(27, 0.0f);
        }
        if (shader != null && shader.LIGHT1_DIRECTION != null) {
            FloatBuffer lb1 = shader.LIGHT1_DIRECTION.getFloatBuffer();
            GLOBAL_FLOATS.put(28, lb1.get(0));
            GLOBAL_FLOATS.put(29, lb1.get(1));
            GLOBAL_FLOATS.put(30, lb1.get(2));
            GLOBAL_FLOATS.put(31, 0.0f);
        } else {
            GLOBAL_FLOATS.put(28, -0.2f); GLOBAL_FLOATS.put(29, 1.0f); GLOBAL_FLOATS.put(30, 0.7f); GLOBAL_FLOATS.put(31, 0.0f);
        }
    }

    public static void setScreenAndTime(float width, float height, float gameTime, float glintAlpha) {
        GLOBAL_FLOATS.put(32, width);
        GLOBAL_FLOATS.put(33, height);
        GLOBAL_FLOATS.put(34, gameTime);
        GLOBAL_FLOATS.put(35, glintAlpha);
    }

    public static void setDrawMvpMapped(com.metalmc.memory.MappedBuffer src) {
        if (src != null) {
            src.copyTo(MemoryUtil.memAddress(DRAW_BUF), 64);
        }
    }

    public static void setDrawMvpMatrix(Matrix4f mvp) {
        if (mvp != null) mvp.get(0, DRAW_FLOATS);
    }

    public static void setDrawModelViewMapped(com.metalmc.memory.MappedBuffer src) {
        if (src != null) {
            src.copyTo(MemoryUtil.memAddress(DRAW_BUF) + 64L, 64);
        }
    }

    public static void setDrawModelView(Matrix4f mv) {
        if (mv != null) mv.get(16, DRAW_FLOATS);
    }

    public static void setDrawModelViewBuffer(FloatBuffer mvBuf) {
        if (mvBuf != null) {
            for (int i = 0; i < 16; i++) DRAW_FLOATS.put(16 + i, mvBuf.get(i));
        }
    }

    public static void setDrawColorMappedAndParams(
        com.metalmc.memory.MappedBuffer colorBuf, float alphaCutoff, float shaderFlags, float glintAlpha, float worldDarken
    ) {
        if (colorBuf != null) {
            colorBuf.copyTo(MemoryUtil.memAddress(DRAW_BUF) + 192L, 16);
        }
        DRAW_FLOATS.put(52, alphaCutoff);
        DRAW_FLOATS.put(53, shaderFlags);
        DRAW_FLOATS.put(54, glintAlpha);
        DRAW_FLOATS.put(55, worldDarken);
    }

    public static void setDrawColorMappedAndCutoff(com.metalmc.memory.MappedBuffer colorBuf, float alphaCutoff) {
        setDrawColorMappedAndParams(colorBuf, alphaCutoff, 0.0f, 1.0f, 0.0f);
    }

    public static void setDrawColorAndCutoff(float r, float g, float b, float a, float alphaCutoff) {
        DRAW_FLOATS.put(48, r);
        DRAW_FLOATS.put(49, g);
        DRAW_FLOATS.put(50, b);
        DRAW_FLOATS.put(51, a);
        DRAW_FLOATS.put(52, alphaCutoff);
    }

    public static void setDrawTextureMapped(com.metalmc.memory.MappedBuffer src) {
        if (src != null) {
            src.copyTo(MemoryUtil.memAddress(DRAW_BUF) + 128L, 64);
        }
    }

    public static void setDrawTextureMatrix(Matrix4f texMat) {
        if (texMat != null) texMat.get(32, DRAW_FLOATS);
    }

    public static void flush(long ctx) {
        if (ctx == 0L) return;
        boolean gDirty = !globalInitialized;
        int gCount = GLOBAL_UBO_BYTES / 4;
        for (int i = 0; i < gCount; i++) {
            float v = GLOBAL_FLOATS.get(i);
            if (!gDirty && Float.floatToRawIntBits(v) != Float.floatToRawIntBits(LAST_GLOBAL[i])) {
                gDirty = true;
            }
            LAST_GLOBAL[i] = v;
        }
        if (gDirty) {
            globalInitialized = true;
            MetalNative.updateGlobalUniforms(ctx, GLOBAL_BUF);
        }

        boolean dDirty = !drawInitialized;
        int dCount = DRAW_UBO_BYTES / 4;
        for (int i = 0; i < dCount; i++) {
            float v = DRAW_FLOATS.get(i);
            if (!dDirty && Float.floatToRawIntBits(v) != Float.floatToRawIntBits(LAST_DRAW[i])) {
                dDirty = true;
            }
            LAST_DRAW[i] = v;
        }
        if (dDirty) {
            drawInitialized = true;
            MetalNative.updateDrawUniforms(ctx, DRAW_BUF);
        }
    }

    public static void flushQueued(long ctx, com.metalmc.memory.MRingBuffer ring, int slot) {
        if (ctx == 0L) return;
        if (slot != lastSlot) {
            globalInitialized = false;
            drawInitialized = false;
            lastSlot = slot;
        }
        boolean gDirty = !globalInitialized;
        int gCount = GLOBAL_UBO_BYTES / 4;
        for (int i = 0; i < gCount; i++) {
            float v = GLOBAL_FLOATS.get(i);
            if (!gDirty && Float.floatToRawIntBits(v) != Float.floatToRawIntBits(LAST_GLOBAL[i])) {
                gDirty = true;
            }
            LAST_GLOBAL[i] = v;
        }
        if (gDirty) {
            globalInitialized = true;
            int gOff = (ring != null && slot >= 0) ? ring.allocate256(slot, GLOBAL_UBO_BYTES) : -1;
            if (gOff >= 0) {
                ByteBuffer dst = ring.slice(slot);
                GLOBAL_BUF.position(0).limit(GLOBAL_UBO_BYTES);
                dst.position(gOff);
                dst.put(GLOBAL_BUF);
                GLOBAL_BUF.clear();
                MCommandEncoder.recordGlobalUniform(ctx, slot, gOff);
            } else {
                MCommandEncoder.flush(ctx);
                MetalNative.updateGlobalUniforms(ctx, GLOBAL_BUF);
            }
        }

        boolean dDirty = !drawInitialized;
        int dCount = DRAW_UBO_BYTES / 4;
        for (int i = 0; i < dCount; i++) {
            float v = DRAW_FLOATS.get(i);
            if (!dDirty && Float.floatToRawIntBits(v) != Float.floatToRawIntBits(LAST_DRAW[i])) {
                dDirty = true;
            }
            LAST_DRAW[i] = v;
        }
        if (dDirty) {
            drawInitialized = true;
            int dOff = (ring != null && slot >= 0) ? ring.allocate256(slot, DRAW_UBO_BYTES) : -1;
            if (dOff >= 0) {
                ByteBuffer dst = ring.slice(slot);
                DRAW_BUF.position(0).limit(DRAW_UBO_BYTES);
                dst.position(dOff);
                dst.put(DRAW_BUF);
                DRAW_BUF.clear();
                MCommandEncoder.recordDrawUniform(ctx, slot, dOff);
            } else {
                MCommandEncoder.flush(ctx);
                MetalNative.updateDrawUniforms(ctx, DRAW_BUF);
            }
        }
    }

    public static void invalidate() {
        globalInitialized = false;
        drawInitialized = false;
    }

    public static ByteBuffer globalBuffer() { return GLOBAL_BUF; }
    public static ByteBuffer drawBuffer() { return DRAW_BUF; }
}
