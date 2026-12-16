package com.metalmc.memory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Per-frame-in-flight zero-copy shared Metal ring buffer (MTLResourceStorageModeShared).
 */
public final class MRingBuffer {
    public static final int MAX_FRAMES_IN_FLIGHT = 3;
    private final ByteBuffer[] slices = new ByteBuffer[MAX_FRAMES_IN_FLIGHT];
    private final int[] offsets = new int[MAX_FRAMES_IN_FLIGHT];
    private volatile int lastUsedBytes = 0;

    public void setSlice(int slot, ByteBuffer slice) {
        if (slot >= 0 && slot < MAX_FRAMES_IN_FLIGHT && slice != null) {
            slices[slot] = slice.order(ByteOrder.nativeOrder());
        }
    }

    public void resetSlot(int slot) {
        if (slot >= 0 && slot < MAX_FRAMES_IN_FLIGHT) {
            if (offsets[slot] > 0) {
                lastUsedBytes = offsets[slot];
            }
            offsets[slot] = 0;
        }
    }

    public int lastUsedBytes() {
        return lastUsedBytes;
    }

    public int capacityBytes() {
        ByteBuffer b = slices[0];
        return b != null ? b.capacity() : 0;
    }

    public int allocate(int slot, int bytes, int alignment) {
        int alignMask = alignment - 1;
        int aligned = (offsets[slot] + alignMask) & ~alignMask;
        ByteBuffer buf = slices[slot];
        if (buf == null || aligned + bytes > buf.capacity()) {
            return -1;
        }
        offsets[slot] = aligned + bytes;
        return aligned;
    }

    public int allocate256(int slot, int bytes) {
        return allocate(slot, bytes, 256);
    }

    public ByteBuffer slice(int slot) {
        return slices[slot];
    }
}
