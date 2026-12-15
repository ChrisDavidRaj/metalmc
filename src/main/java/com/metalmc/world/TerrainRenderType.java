package com.metalmc.world;

import net.minecraft.client.renderer.RenderType;

/**
 * Terrain render layers mapped cleanly onto Metal terrain shader passes.
 * Supports merging SOLID + CUTOUT_MIPPED into CUTOUT_MIPPED (uniqueOpaqueLayer).
 */
public enum TerrainRenderType {
    SOLID(0, RenderType.solid(), 0.0f),
    CUTOUT_MIPPED(1, RenderType.cutoutMipped(), 0.5f),
    CUTOUT(2, RenderType.cutout(), 0.1f),
    TRANSLUCENT(3, RenderType.translucent(), 0.0f),
    TRIPWIRE(4, RenderType.tripwire(), 0.1f);

    public static final TerrainRenderType[] VALUES = values();
    public static final TerrainRenderType[] COMPACT_RENDER_TYPES = {
        CUTOUT_MIPPED, CUTOUT, TRANSLUCENT, TRIPWIRE
    };

    public final int id;
    public final RenderType mcRenderType;
    public final float alphaCutout;

    TerrainRenderType(int id, RenderType mcRenderType, float alphaCutout) {
        this.id = id;
        this.mcRenderType = mcRenderType;
        this.alphaCutout = alphaCutout;
    }

    public static TerrainRenderType get(RenderType renderType) {
        if (renderType == RenderType.solid()) return SOLID;
        if (renderType == RenderType.cutoutMipped()) return CUTOUT_MIPPED;
        if (renderType == RenderType.cutout()) return CUTOUT;
        if (renderType == RenderType.translucent()) return TRANSLUCENT;
        if (renderType == RenderType.tripwire()) return TRIPWIRE;
        return null;
    }

    public static TerrainRenderType uniqueOpaqueLayer(TerrainRenderType type) {
        return (type == SOLID) ? CUTOUT_MIPPED : type;
    }

    public static boolean isMergedSolidSkipped(TerrainRenderType type) {
        return type == SOLID;
    }
}
