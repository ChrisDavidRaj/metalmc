package com.metalmc.world.util;

import com.metalmc.world.ChunkArea;

import java.util.Arrays;

/**
 * Allocation-free ordered set of visible ChunkAreas using per-frame integer stamps.
 */
public final class AreaSetQueue {
    private ChunkArea[] areas;
    private int size;
    private int frameStamp = 1;

    public AreaSetQueue(int initialCapacity) {
        this.areas = new ChunkArea[Math.max(32, initialCapacity)];
        this.size = 0;
    }

    public void clear() {
        Arrays.fill(this.areas, 0, this.size, null);
        this.size = 0;
        this.frameStamp++;
        if (this.frameStamp == Integer.MAX_VALUE) {
            this.frameStamp = 1;
        }
    }

    public void add(ChunkArea area) {
        if (area == null) return;
        if (area.markQueuedIfNew(this.frameStamp)) {
            if (this.size == this.areas.length) {
                this.areas = Arrays.copyOf(this.areas, this.areas.length << 1);
            }
            this.areas[this.size++] = area;
        }
    }

    public int size() {
        return this.size;
    }

    public ChunkArea get(int index) {
        return this.areas[index];
    }
}
