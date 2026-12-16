package com.metalmc.render;

import com.mojang.blaze3d.vertex.VertexFormat;

/**
 * Metal-native primitive topology constants (zero GL constants).
 */
public final class MPrimitiveMode {
    public static final int LINES          = 0;
    public static final int LINE_STRIP     = 1;
    public static final int TRIANGLES      = 2;
    public static final int TRIANGLE_STRIP = 3;
    public static final int QUADS          = 4;

    private MPrimitiveMode() {}

    public static int fromMcMode(VertexFormat.Mode mode) {
        if (mode == null) return TRIANGLES;
        return switch (mode) {
            case LINES -> TRIANGLES;
            case DEBUG_LINES -> LINES;
            case LINE_STRIP, DEBUG_LINE_STRIP -> LINE_STRIP;
            case TRIANGLE_STRIP -> TRIANGLE_STRIP;
            case QUADS -> QUADS;
            case TRIANGLES, TRIANGLE_FAN -> TRIANGLES;
        };
    }
}
