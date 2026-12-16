package com.metalmc.world.buffer;

import com.metalmc.nativebridge.MetalNative;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Free-list sub-allocator over a single MTLStorageModePrivate MTLBuffer with 3-frame deferred
 * segment reclamation and automatic GPU-to-GPU blit resizing via MetalNative.copyBufferRange.
 */
public final class MAreaBuffer {
    public static final int FRAMES_IN_FLIGHT = 3;

    private static volatile long globalFrame = 0L;

    public static void advanceFrame() {
        globalFrame++;
    }

    public static long currentFrame() {
        return globalFrame;
    }

    private static final class DeferredFree {
        final long releaseFrame;
        final int offset;
        final int size;

        DeferredFree(long releaseFrame, int offset, int size) {
            this.releaseFrame = releaseFrame;
            this.offset = offset;
            this.size = size;
        }
    }

    private int bufferHandle;
    private int capacityBytes;
    private final List<int[]> freeBlocks = new ArrayList<>(); // [offset, size] sorted ascending by offset
    private final ArrayDeque<DeferredFree> deferredFrees = new ArrayDeque<>();

    public MAreaBuffer(int bufferHandle, int capacityBytes) {
        this.bufferHandle = bufferHandle;
        this.capacityBytes = capacityBytes;
        if (capacityBytes > 0) {
            this.freeBlocks.add(new int[]{0, capacityBytes});
        }
    }

    public int bufferHandle() {
        return this.bufferHandle;
    }

    public int capacityBytes() {
        return this.capacityBytes;
    }

    public synchronized void flushDeferredFrees() {
        long now = globalFrame;
        while (!this.deferredFrees.isEmpty()) {
            DeferredFree head = this.deferredFrees.peekFirst();
            if (head.releaseFrame > now) {
                break;
            }
            this.deferredFrees.pollFirst();
            insertAndCoalesce(head.offset, head.size);
        }
    }

    public synchronized int allocate(int bytes, int alignment) {
        flushDeferredFrees();
        if (bytes <= 0 || alignment <= 0) return -1;
        for (int i = 0; i < this.freeBlocks.size(); i++) {
            int[] blk = this.freeBlocks.get(i);
            int start = blk[0];
            int size = blk[1];
            int aligned = ((start + alignment - 1) / alignment) * alignment;
            int pad = aligned - start;
            if (pad + bytes <= size) {
                int end = start + size;
                int allocEnd = aligned + bytes;
                this.freeBlocks.remove(i);
                if (pad > 0) {
                    this.freeBlocks.add(i, new int[]{start, pad});
                    i++;
                }
                if (allocEnd < end) {
                    this.freeBlocks.add(i, new int[]{allocEnd, end - allocEnd});
                }
                return aligned;
            }
        }
        return -1;
    }

    /**
     * Queues a freed byte range for reclamation after 3 frames so in-flight GPU encoders never read overwritten data.
     */
    public synchronized void queueFree(int offset, int bytes) {
        if (offset < 0 || bytes <= 0 || this.bufferHandle <= 0) return;
        this.deferredFrees.addLast(new DeferredFree(globalFrame + FRAMES_IN_FLIGHT, offset, bytes));
    }

    public synchronized void freeImmediate(int offset, int bytes) {
        if (offset < 0 || bytes <= 0) return;
        insertAndCoalesce(offset, bytes);
    }

    private void insertAndCoalesce(int offset, int bytes) {
        if (bytes <= 0) return;
        int insertIdx = 0;
        while (insertIdx < this.freeBlocks.size() && this.freeBlocks.get(insertIdx)[0] < offset) {
            insertIdx++;
        }
        this.freeBlocks.add(insertIdx, new int[]{offset, bytes});

        if (insertIdx + 1 < this.freeBlocks.size()) {
            int[] cur = this.freeBlocks.get(insertIdx);
            int[] nxt = this.freeBlocks.get(insertIdx + 1);
            if (cur[0] + cur[1] == nxt[0]) {
                cur[1] += nxt[1];
                this.freeBlocks.remove(insertIdx + 1);
            }
        }
        if (insertIdx > 0) {
            int[] prev = this.freeBlocks.get(insertIdx - 1);
            int[] cur = this.freeBlocks.get(insertIdx);
            if (prev[0] + prev[1] == cur[0]) {
                prev[1] += cur[1];
                this.freeBlocks.remove(insertIdx);
            }
        }
    }

    /**
     * Grows this pool to newCapacityBytes using GPU-to-GPU blit (MetalNative.copyBufferRange) and deletes the old MTLBuffer.
     */
    public synchronized boolean resizeAndCopy(long ctx, int newCapacityBytes) {
        if (ctx == 0L || newCapacityBytes <= this.capacityBytes) return false;
        int alignedCap = ((newCapacityBytes + 4095) / 4096) * 4096;
        int newHandle = MetalNative.createAreaBuffer(ctx, alignedCap);
        if (newHandle <= 0) return false;

        int oldHandle = this.bufferHandle;
        int oldCap = this.capacityBytes;
        if (oldHandle > 0 && oldCap > 0) {
            // Copy all non-free (live + deferred-free) byte spans from old buffer to new buffer at matching offsets.
            int cursor = 0;
            for (int i = 0; i < this.freeBlocks.size(); i++) {
                int[] fb = this.freeBlocks.get(i);
                int liveLen = fb[0] - cursor;
                if (liveLen > 0) {
                    MetalNative.copyBufferRange(ctx, oldHandle, cursor, newHandle, cursor, liveLen);
                }
                cursor = fb[0] + fb[1];
            }
            if (cursor < oldCap) {
                MetalNative.copyBufferRange(ctx, oldHandle, cursor, newHandle, cursor, oldCap - cursor);
            }
            MetalNative.queueBufferDelete(ctx, oldHandle);
        }

        this.bufferHandle = newHandle;
        insertAndCoalesce(oldCap, alignedCap - oldCap);
        this.capacityBytes = alignedCap;
        return true;
    }

    public synchronized void close(long ctx) {
        if (ctx != 0L && this.bufferHandle > 0) {
            MetalNative.queueBufferDelete(ctx, this.bufferHandle);
        }
        this.bufferHandle = 0;
        this.freeBlocks.clear();
        this.deferredFrees.clear();
    }
}
