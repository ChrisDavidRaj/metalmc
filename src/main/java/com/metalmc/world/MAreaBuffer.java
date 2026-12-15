package com.metalmc.world;

import com.metalmc.nativebridge.MetalNative;

import java.util.ArrayList;
import java.util.List;

/**
 * Free-list sub-allocator over a pooled Metal vertex buffer for chunk areas.
 */
public final class MAreaBuffer {
    private int bufferHandle;
    private final int capacityBytes;
    private final List<int[]> freeBlocks = new ArrayList<>(); // [offset, size] sorted by offset

    public MAreaBuffer(int bufferHandle, int capacityBytes) {
        this.bufferHandle = bufferHandle;
        this.capacityBytes = capacityBytes;
        if (capacityBytes > 0) {
            this.freeBlocks.add(new int[]{0, capacityBytes});
        }
    }

    public int bufferHandle() { return bufferHandle; }
    public int capacityBytes() { return capacityBytes; }

    public synchronized int allocate(int bytes, int alignment) {
        if (bytes <= 0 || alignment <= 0) return -1;
        for (int i = 0; i < freeBlocks.size(); i++) {
            int[] blk = freeBlocks.get(i);
            int start = blk[0];
            int size = blk[1];
            int aligned = ((start + alignment - 1) / alignment) * alignment;
            int pad = aligned - start;
            if (pad + bytes <= size) {
                int end = start + size;
                int allocEnd = aligned + bytes;
                freeBlocks.remove(i);
                if (pad > 0) {
                    freeBlocks.add(i, new int[]{start, pad});
                    i++;
                }
                if (allocEnd < end) {
                    freeBlocks.add(i, new int[]{allocEnd, end - allocEnd});
                }
                return aligned;
            }
        }
        return -1;
    }

    public synchronized void free(int offset, int bytes) {
        if (offset < 0 || bytes <= 0) return;
        int insertIdx = 0;
        while (insertIdx < freeBlocks.size() && freeBlocks.get(insertIdx)[0] < offset) {
            insertIdx++;
        }
        freeBlocks.add(insertIdx, new int[]{offset, bytes});

        // Coalesce with next
        if (insertIdx + 1 < freeBlocks.size()) {
            int[] cur = freeBlocks.get(insertIdx);
            int[] nxt = freeBlocks.get(insertIdx + 1);
            if (cur[0] + cur[1] == nxt[0]) {
                cur[1] += nxt[1];
                freeBlocks.remove(insertIdx + 1);
            }
        }
        // Coalesce with prev
        if (insertIdx > 0) {
            int[] prev = freeBlocks.get(insertIdx - 1);
            int[] cur = freeBlocks.get(insertIdx);
            if (prev[0] + prev[1] == cur[0]) {
                prev[1] += cur[1];
                freeBlocks.remove(insertIdx);
            }
        }
    }

    public synchronized void close(long ctx) {
        if (ctx != 0L && this.bufferHandle > 0) {
            MetalNative.queueBufferDelete(ctx, this.bufferHandle);
        }
        this.bufferHandle = 0;
        this.freeBlocks.clear();
    }
}
