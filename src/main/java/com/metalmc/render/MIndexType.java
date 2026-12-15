package com.metalmc.render;

import com.mojang.blaze3d.vertex.VertexFormat;

/**
 * Metal-native index buffer type constants (zero GL constants).
 */
public final class MIndexType {
    public static final int NONE   = 0;
    public static final int UINT16 = 1;
    public static final int UINT32 = 2;

    private MIndexType() {}

    public static int fromMcIndexType(VertexFormat.IndexType type) {
        if (type == null) return NONE;
        return (type == VertexFormat.IndexType.INT) ? UINT32 : UINT16;
    }
}
