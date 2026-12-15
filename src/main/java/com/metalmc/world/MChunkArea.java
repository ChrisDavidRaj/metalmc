package com.metalmc.world;

import com.metalmc.nativebridge.MetalNative;

import java.util.ArrayList;
import java.util.List;

/**
 * Spatial 8x4x8 chunk area owning pooled MAreaBuffer instances per render layer.
 */
public final class MChunkArea {
    public static final int DEFAULT_AREA_BYTES = 4 * 1024 * 1024; // 4 MB per layer pool
    public static final int NUM_LAYERS = 5;

    private final int areaX;
    private final int areaY;
    private final int areaZ;
    @SuppressWarnings("unchecked")
    private final List<MAreaBuffer>[] layerBuffers = new List[NUM_LAYERS];

    public MChunkArea(int areaX, int areaY, int areaZ) {
        this.areaX = areaX;
        this.areaY = areaY;
        this.areaZ = areaZ;
        for (int i = 0; i < NUM_LAYERS; i++) {
            layerBuffers[i] = new ArrayList<>(1);
        }
    }

    public int areaX() { return areaX; }
    public int areaY() { return areaY; }
    public int areaZ() { return areaZ; }

    public synchronized MAreaBuffer allocateBuffer(long ctx, int layer, int bytes, int alignment, int[] outOffset) {
        int l = (layer >= 0 && layer < NUM_LAYERS) ? layer : 0;
        List<MAreaBuffer> list = layerBuffers[l];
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

    public synchronized void close(long ctx) {
        for (int i = 0; i < NUM_LAYERS; i++) {
            for (MAreaBuffer buf : layerBuffers[i]) {
                buf.close(ctx);
            }
            layerBuffers[i].clear();
        }
    }
}
