package com.metalmc.world;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;

/**
 * Manages spatial ChunkAreas covering the active render distance and releases areas outside range.
 */
public final class ChunkAreaManager {
    private final Long2ObjectOpenHashMap<ChunkArea> areas = new Long2ObjectOpenHashMap<>();

    private static long packKey(int ax, int ay, int az) {
        return (((long) ax & 0x1FFFFFL) << 42)
             | (((long) ay & 0xFFFFFL) << 22)
             | ((long) az & 0x3FFFFFL);
    }

    public ChunkArea getOrCreateForSection(int secX, int secY, int secZ) {
        int ax = secX >> 3;
        int ay = secY >> 2;
        int az = secZ >> 3;
        long key = packKey(ax, ay, az);
        ChunkArea area = this.areas.get(key);
        if (area == null) {
            area = new ChunkArea(ax, ay, az);
            this.areas.put(key, area);
        }
        return area;
    }

    public void pruneOutsideRadius(long ctx, int centerSecX, int centerSecZ, int renderDistance) {
        int minAx = (centerSecX - renderDistance) >> 3;
        int maxAx = (centerSecX + renderDistance) >> 3;
        int minAz = (centerSecZ - renderDistance) >> 3;
        int maxAz = (centerSecZ + renderDistance) >> 3;

        ObjectIterator<Long2ObjectOpenHashMap.Entry<ChunkArea>> it = this.areas.long2ObjectEntrySet().fastIterator();
        while (it.hasNext()) {
            Long2ObjectOpenHashMap.Entry<ChunkArea> entry = it.next();
            ChunkArea area = entry.getValue();
            if (area.areaX < minAx - 1 || area.areaX > maxAx + 1 || area.areaZ < minAz - 1 || area.areaZ > maxAz + 1) {
                area.close(ctx);
                it.remove();
            }
        }
    }

    public void clear(long ctx) {
        for (ChunkArea area : this.areas.values()) {
            area.close(ctx);
        }
        this.areas.clear();
    }

    public int areaCount() {
        return this.areas.size();
    }
}
