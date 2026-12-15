package com.metalmc.world;

import com.metalmc.nativebridge.MetalNative;
import com.metalmc.world.util.StaticQueue;

import java.util.ArrayList;
import java.util.List;

/**
 * Spatial 8x4x8 section area (128x64x128 blocks) owning pooled MAreaBuffers per terrain layer
 * and the per-frame queue of visible RenderSections inside it.
 */
public final class ChunkArea {
    public static final int DEFAULT_AREA_BYTES = 8 * 1024 * 1024;
    public static final int NUM_LAYERS = TerrainRenderType.VALUES.length;

    public final int areaX;
    public final int areaY;
    public final int areaZ;
    public final float minX;
    public final float minY;
    public final float minZ;
    public final float maxX;
    public final float maxY;
    public final float maxZ;

    @SuppressWarnings("unchecked")
    private final List<MAreaBuffer>[] layerBuffers = new List[NUM_LAYERS];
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
        for (int i = 0; i < NUM_LAYERS; i++) {
            this.layerBuffers[i] = new ArrayList<>(1);
        }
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

    public int getOrComputeFrustumState(int frameId, MWorldRenderer.FrustumAccess frustum) {
        if (this.frustumFrame != frameId) {
            this.frustumFrame = frameId;
            this.frustumState = (frustum != null)
                ? frustum.metalmc$intersectAab(this.minX, this.minY, this.minZ, this.maxX, this.maxY, this.maxZ)
                : -1;
        }
        return this.frustumState;
    }

    public synchronized MAreaBuffer allocateBuffer(long ctx, int layer, int bytes, int alignment, int[] outOffset) {
        int l = (layer >= 0 && layer < NUM_LAYERS) ? layer : 0;
        List<MAreaBuffer> list = this.layerBuffers[l];
        for (int i = 0; i < list.size(); i++) {
            MAreaBuffer buf = list.get(i);
            int off = buf.allocate(bytes, alignment);
            if (off >= 0) {
                outOffset[0] = off;
                return buf;
            }
        }
        int cap = Math.max(DEFAULT_AREA_BYTES, ((bytes + alignment + 4095) / 4096) * 4096);
        int handle = MetalNative.createAreaBuffer(ctx, cap);
        if (handle <= 0) return null;
        MAreaBuffer created = new MAreaBuffer(handle, cap);
        int off = created.allocate(bytes, alignment);
        if (off < 0) {
            created.close(ctx);
            return null;
        }
        list.add(created);
        outOffset[0] = off;
        return created;
    }

    public synchronized List<MAreaBuffer> buffersForLayer(int layer) {
        return this.layerBuffers[layer];
    }

    public synchronized void close(long ctx) {
        this.sectionQueue.clear();
        for (int i = 0; i < NUM_LAYERS; i++) {
            for (MAreaBuffer buf : this.layerBuffers[i]) {
                buf.close(ctx);
            }
            this.layerBuffers[i].clear();
        }
    }
}
