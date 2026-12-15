package com.metalmc.render;

import com.mojang.blaze3d.vertex.VertexFormatElement;

/**
 * Explicit Metal vertex attribute format enum mapped directly to MTLVertexFormat in native code.
 */
public final class MVertexAttrFormat {
    public static final int NONE         = 0;
    public static final int FLOAT3       = 1;
    public static final int FLOAT2       = 2;
    public static final int UBYTE4_NORM  = 3;
    public static final int SHORT2       = 4;
    public static final int SHORT4_NORM  = 5;
    public static final int USHORT2_NORM = 6;
    public static final int BYTE3_NORM   = 7;
    public static final int UBYTE4       = 8;

    public static final int ATTR_POS    = 0;
    public static final int ATTR_COLOR  = 1;
    public static final int ATTR_UV0    = 2;
    public static final int ATTR_UV1    = 3;
    public static final int ATTR_UV2    = 4;
    public static final int ATTR_NORMAL = 5;
    public static final int NUM_ATTRS   = 6;

    private MVertexAttrFormat() {}

    public static int fromMcElement(VertexFormatElement elem) {
        if (elem == null) return NONE;
        VertexFormatElement.Type type = elem.getType();
        int count = elem.getCount();
        VertexFormatElement.Usage usage = elem.getUsage();
        return switch (type) {
            case FLOAT -> (count == 2) ? FLOAT2 : FLOAT3;
            case UBYTE -> (usage == VertexFormatElement.Usage.COLOR || usage == VertexFormatElement.Usage.NORMAL)
                ? UBYTE4_NORM
                : UBYTE4;
            case SHORT -> (count >= 4) ? SHORT4_NORM : SHORT2;
            case USHORT -> USHORT2_NORM;
            case BYTE -> BYTE3_NORM;
            default -> NONE;
        };
    }
}
