package com.metalmc.world;

import com.metalmc.world.buffer.MDrawBuffers;
import com.metalmc.world.util.StaticQueue;

/**
 * Spatial 8x4x8 section area (128x64x128 blocks) owning pooled MDrawBuffers
 * and the per-frame queue of visible RenderSections inside it.
 */
public final class ChunkArea {
    public final int areaX;
    public final int areaY;
    public final int areaZ;
    public final float minX;
    public final float minY;
    public final float minZ;
    public final float maxX;
    public final float maxY;
    public final float maxZ;

    private final MDrawBuffers drawBuffers = new MDrawBuffers();
    private final StaticQueue<RenderSection> sectionQueue = new StaticQueue<>(256);

    private int lastQueuedFrame = -1;
    private int frustumFrame = -1;
    private int frustumState = -1; // -2=INSIDE, -1=INTERSECT, >=0=OUTSIDE

    public ChunkArea(int areaX, int areaY, int areaZ) {
        this.areaX = areaX;
        this.areaY = areaY;
        this.areaZ = areaZ;
        this.minX = areaX << 7;
        this.minY = areaY << 6;
        this.minZ = areaZ << 7;
        this.maxX = this.minX + 128.0f;
        this.maxY = this.minY + 64.0f;
        this.maxZ = this.minZ + 128.0f;
    }

    public boolean markQueuedIfNew(int frameStamp) {
        if (this.lastQueuedFrame == frameStamp) {
            return false;
        }
        this.lastQueuedFrame = frameStamp;
        this.sectionQueue.clear();
        return true;
    }

    public void addSection(RenderSection section) {
        this.sectionQueue.add(section);
    }

    public StaticQueue<RenderSection> sectionQueue() {
        return this.sectionQueue;
    }

    public MDrawBuffers drawBuffers() {
        return this.drawBuffers;
    }

    public int getOrComputeFrustumState(int frameId, MWorldRenderer.FrustumAccess frustum) {
        if (this.frustumFrame != frameId) {
            this.frustumFrame = frameId;
            this.frustumState = (frustum != null)
                ? frustum.metalmc$intersectAab(this.minX, this.minY, this.minZ, this.maxX, this.maxY, this.maxZ)
                : -1;
        }
        return this.frustumState;
    }

    public void close(long ctx) {
        this.sectionQueue.clear();
        this.drawBuffers.close(ctx);
    }
}
