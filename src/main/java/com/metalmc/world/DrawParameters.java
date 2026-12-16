package com.metalmc.world;

import com.metalmc.nativebridge.MetalNative;
import com.metalmc.world.buffer.MAreaBuffer;

/**
 * Per-layer Metal buffer sub-allocation and draw parameters owned by a RenderSection.
 */
public final class DrawParameters {
    public MAreaBuffer areaBuffer;
    public int vboByteOffset;
    public int vboByteSize;
    public int baseVertex;
    public int indexCount;
    public MAreaBuffer iboAreaBuffer;
    public int iboByteOffset;
    public int iboByteSize;
    public int iboHandle;
    public int indexType;

    public boolean ready() {
        return this.areaBuffer != null && this.areaBuffer.bufferHandle() > 0 && this.indexCount > 0;
    }

    public int effectiveIboHandle() {
        return (this.iboAreaBuffer != null) ? this.iboAreaBuffer.bufferHandle() : this.iboHandle;
    }

    public void reset(long ctx) {
        if (this.areaBuffer != null && this.vboByteSize > 0) {
            this.areaBuffer.queueFree(this.vboByteOffset, this.vboByteSize);
        }
        freeIndexBuffer(ctx);
        this.areaBuffer = null;
        this.vboByteOffset = 0;
        this.vboByteSize = 0;
        this.baseVertex = 0;
        this.indexCount = 0;
    }

    public void freeIndexBuffer(long ctx) {
        if (this.iboAreaBuffer != null && this.iboByteSize > 0) {
            this.iboAreaBuffer.queueFree(this.iboByteOffset, this.iboByteSize);
        } else if (ctx != 0L && this.iboHandle > 0) {
            MetalNative.queueBufferDelete(ctx, this.iboHandle);
        }
        this.iboAreaBuffer = null;
        this.iboByteOffset = 0;
        this.iboByteSize = 0;
        this.iboHandle = 0;
        this.indexType = 0;
    }
}
