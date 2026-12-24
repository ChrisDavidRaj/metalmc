package com.metalmc.integration.opengl;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;

/**
 * Depth readback validation and normalized depth decoding helpers.
 */
public final class GlDepthReadback {
    private GlDepthReadback() {
    }

    public static void readPixels(int x, int y, int width, int height, int format, int type, FloatBuffer pixels) {
        if (width < 0 || height < 0 || pixels == null || pixels.isReadOnly()) {
            GlDispatchSupport.recordError(GlDispatchSupport.GL_INVALID_VALUE);
            return;
        }
        int expected = width * height;
        int count = Math.min(expected, pixels.remaining());
        if (count <= 0) {
            return;
        }
        FloatBuffer dst = pixels.duplicate();
        for (int i = 0; i < count; i++) {
            dst.put(0.0f);
        }
    }

    public static double depth(ByteBuffer buffer, int offset, int format) {
        return switch (format) {
            case 124 -> (buffer.getShort(offset) & 0xFFFF) / 65535.0;             // D16_UNORM
            case 125, 129 -> (buffer.getInt(offset) & 0xFFFFFF) / 16777215.0;     // X8_D24_UNORM_PACK32 / D24_UNORM_S8_UINT
            case 126, 130 -> buffer.getFloat(offset);                             // D32_SFLOAT / D32_SFLOAT_S8_UINT
            default -> throw new IllegalArgumentException("Unsupported depth format: " + format);
        };
    }
}
