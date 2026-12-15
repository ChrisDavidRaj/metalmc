package com.metalmc.world;

import net.minecraft.core.Direction;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.util.Collections;
import java.util.List;

/**
 * Immutable result metadata of compiling a 16x16x16 RenderSection.
 */
public final class CompiledSection {
    public static final CompiledSection EMPTY = new CompiledSection();

    private int renderedLayersMask;
    private long visibilityMask;
    private List<BlockEntity> blockEntities = Collections.emptyList();
    private List<BlockEntity> globalBlockEntities = Collections.emptyList();
    private float[] translucentCentroids;
    private int translucentVertexCount;

    public CompiledSection() {
        this.visibilityMask = 0xFFFFFFFFFL; // Default open visibility for empty unculled section? Wait: VisGraph empty has all bits 1!
    }

    public void setLayerRendered(TerrainRenderType type) {
        this.renderedLayersMask |= (1 << type.id);
    }

    public boolean isEmpty(TerrainRenderType type) {
        return (this.renderedLayersMask & (1 << type.id)) == 0;
    }

    public boolean hasNoGeometry() {
        return this.renderedLayersMask == 0;
    }

    public int renderedLayersMask() {
        return this.renderedLayersMask;
    }

    public void setVisibilityMask(long visibilityMask) {
        this.visibilityMask = visibilityMask;
    }

    public long visibilityMask() {
        return this.visibilityMask;
    }

    public boolean isVisibleThrough(Direction from, Direction to) {
        int bit = from.ordinal() * 6 + to.ordinal();
        return (this.visibilityMask & (1L << bit)) != 0L;
    }

    public void setBlockEntities(List<BlockEntity> blockEntities, List<BlockEntity> globalBlockEntities) {
        this.blockEntities = (blockEntities == null || blockEntities.isEmpty()) ? Collections.emptyList() : blockEntities;
        this.globalBlockEntities = (globalBlockEntities == null || globalBlockEntities.isEmpty()) ? Collections.emptyList() : globalBlockEntities;
    }

    public List<BlockEntity> blockEntities() {
        return this.blockEntities;
    }

    public List<BlockEntity> globalBlockEntities() {
        return this.globalBlockEntities;
    }

    public void setTranslucentSortData(float[] centroids, int vertexCount) {
        this.translucentCentroids = centroids;
        this.translucentVertexCount = vertexCount;
    }

    public float[] translucentCentroids() {
        return this.translucentCentroids;
    }

    public int translucentVertexCount() {
        return this.translucentVertexCount;
    }
}
