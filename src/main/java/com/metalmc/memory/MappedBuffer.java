package com.metalmc.memory;

import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * Off-heap direct memory buffer backed by LWJGL MemoryUtil for zero-GC uniform state.
 */
public final class MappedBuffer {
    private final ByteBuffer buffer;
    private final FloatBuffer floatView;
    private final long address;
    private final int capacity;

    public MappedBuffer(int bytes) {
        this.capacity = bytes;
        this.buffer = MemoryUtil.memAlloc(bytes).order(ByteOrder.nativeOrder());
        this.floatView = this.buffer.asFloatBuffer();
        this.address = MemoryUtil.memAddress(this.buffer);
        MemoryUtil.memSet(this.address, 0, bytes);
    }

    public ByteBuffer buffer() { return buffer; }
    public FloatBuffer floatView() { return floatView; }
    public long address() { return address; }
    public int capacity() { return capacity; }

    public void putFloat(int byteOffset, float value) {
        MemoryUtil.memPutFloat(address + byteOffset, value);
    }

    public float getFloat(int byteOffset) {
        return MemoryUtil.memGetFloat(address + byteOffset);
    }

    public void putFloats(int floatIndex, float v0, float v1, float v2, float v3) {
        long p = address + ((long) floatIndex << 2);
        MemoryUtil.memPutFloat(p, v0);
        MemoryUtil.memPutFloat(p + 4L, v1);
        MemoryUtil.memPutFloat(p + 8L, v2);
        MemoryUtil.memPutFloat(p + 12L, v3);
    }

    public void putMatrix4f(Matrix4f mat) {
        if (mat != null) {
            mat.get(0, buffer);
        }
    }

    public void getMatrix4f(Matrix4f dst) {
        if (dst != null) {
            dst.set(0, buffer);
        }
    }

    public void putMatrix3f(Matrix3f mat) {
        if (mat != null) {
            mat.get(0, buffer);
        }
    }

    public void putFloatBuffer(FloatBuffer src, int floatCount) {
        if (src == null) return;
        int base = src.position();
        for (int i = 0; i < floatCount; i++) {
            MemoryUtil.memPutFloat(address + ((long) i << 2), src.get(base + i));
        }
    }

    public void setIdentity4f() {
        MemoryUtil.memSet(address, 0, 64);
        MemoryUtil.memPutFloat(address, 1.0f);
        MemoryUtil.memPutFloat(address + 20L, 1.0f);
        MemoryUtil.memPutFloat(address + 40L, 1.0f);
        MemoryUtil.memPutFloat(address + 60L, 1.0f);
    }

    public void copyTo(long dstAddress, int bytes) {
        MemoryUtil.memCopy(address, dstAddress, bytes);
    }

    public void copyTo(ByteBuffer dst, int dstByteOffset, int bytes) {
        MemoryUtil.memCopy(address, MemoryUtil.memAddress(dst) + dstByteOffset, bytes);
    }

    public void free() {
        MemoryUtil.memFree(buffer);
    }
}
