package com.metalmc.world;

import com.metalmc.nativebridge.MetalNative;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Compact 20-byte terrain vertex layout (37.5% smaller than Mojang's 32-byte BLOCK format):
 *   0..7   (8B): short4 normalized pos (x,y,z scaled by 1024 / 32767, w=0)
 *   8..11  (4B): ubyte4 normalized color (RGBA8)
 *  12..15  (4B): ushort2 normalized uv0
 *  16..19  (4B): short2 uv2 (lightmap)
 */
public final class TerrainVertexFormat {
    public static final int STRIDE = 20;
    public static final int VANILLA_STRIDE = 32;
    public static final int SHADER_KIND_COMPACT = com.metalmc.render.MShaderProgram.TERRAIN_COMPACT.id;

    private static int registeredFormatId = -1;

    private TerrainVertexFormat() {}

    public static int getOrRegister(long ctx) {
        if (ctx == 0L) return 0;
        if (registeredFormatId >= 0) return registeredFormatId;
        int[] offsets = new int[]{0, 8, 12, -1, 16, -1};
        int[] formats = new int[]{
            com.metalmc.render.MVertexAttrFormat.SHORT4_NORM,
            com.metalmc.render.MVertexAttrFormat.UBYTE4_NORM,
            com.metalmc.render.MVertexAttrFormat.USHORT2_NORM,
            com.metalmc.render.MVertexAttrFormat.NONE,
            com.metalmc.render.MVertexAttrFormat.SHORT2,
            com.metalmc.render.MVertexAttrFormat.NONE
        };
        registeredFormatId = MetalNative.registerVertexFormat(ctx, STRIDE, offsets, formats);
        return registeredFormatId;
    }

    public static void reset() {
        registeredFormatId = -1;
    }

    /**
     * Compacts Mojang 32-byte DefaultVertexFormat.BLOCK vertices into 20-byte TerrainVertexFormat.
     */
    public static ByteBuffer compact(ByteBuffer vanillaSrc, int vertexCount) {
        ByteBuffer src = vanillaSrc.duplicate().order(ByteOrder.nativeOrder());
        ByteBuffer dst = MemoryUtil.memAlloc(vertexCount * STRIDE).order(ByteOrder.nativeOrder());
        int srcBase = src.position();
        for (int i = 0; i < vertexCount; i++) {
            int s = srcBase + i * VANILLA_STRIDE;
            int d = i * STRIDE;

            float x = src.getFloat(s);
            float y = src.getFloat(s + 4);
            float z = src.getFloat(s + 8);
            int color = src.getInt(s + 12);
            float u = src.getFloat(s + 16);
            float v = src.getFloat(s + 20);
            int uv2 = src.getInt(s + 24);

            dst.putShort(d,     (short) Math.max(-32767, Math.min(32767, Math.round(x * 1024.0f))));
            dst.putShort(d + 2, (short) Math.max(-32767, Math.min(32767, Math.round(y * 1024.0f))));
            dst.putShort(d + 4, (short) Math.max(-32767, Math.min(32767, Math.round(z * 1024.0f))));
            dst.putShort(d + 6, (short) 0);
            dst.putInt(d + 8, color);
            dst.putShort(d + 12, (short) Math.max(0, Math.min(65535, Math.round(u * 65535.0f))));
            dst.putShort(d + 14, (short) Math.max(0, Math.min(65535, Math.round(v * 65535.0f))));
            dst.putInt(d + 16, uv2);
        }
        dst.position(0).limit(vertexCount * STRIDE);
        return dst;
    }
}
