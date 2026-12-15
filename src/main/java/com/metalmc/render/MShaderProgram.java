package com.metalmc.render;

/**
 * Complete Minecraft 1.20.1 MSL shader program table (IDs 0..15).
 */
public enum MShaderProgram {
    POSITION(0),
    POSITION_NO_FOG(1),
    POSITION_COLOR(2),
    POSITION_TEX(3),
    POSITION_TEX_COLOR(4),
    TERRAIN(5),
    TERRAIN_COMPACT(6),
    ENTITY_LIT(7),
    ENTITY_EMISSIVE(8),
    GLINT(9),
    PARTICLE(10),
    TEXT(11),
    TEXT_INTENSITY(12),
    CLOUDS(13),
    LINES(14),
    END_PORTAL(15);

    public static final int COUNT = 16;

    // DrawUniforms.drawParams.y bitmask flags
    public static final int FLAG_FOG      = 1 << 0;
    public static final int FLAG_LIGHTMAP = 1 << 1;
    public static final int FLAG_OVERLAY  = 1 << 2;
    public static final int FLAG_GLINT    = 1 << 3;

    public final int id;

    MShaderProgram(int id) {
        this.id = id;
    }
}
