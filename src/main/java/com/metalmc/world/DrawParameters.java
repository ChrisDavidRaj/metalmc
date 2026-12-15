package com.metalmc.world;

import com.metalmc.nativebridge.MetalNative;

/**
 * Per-layer Metal buffer allocation and draw parameters owned by a RenderSection.
 */
public final class DrawParameters {
    public MAreaBuffer areaBuffer;
    public int vboByteOffset;
    public int vboByteSize;
    public int baseVertex;
    public int indexCount;
    public int iboHandle;

    public boolean ready() {
        return this.areaBuffer != null && this.indexCount > 0;
    }

    public void reset(long ctx) {
        if (this.areaBuffer != null && this.vboByteSize > 0) {
            this.areaBuffer.free(this.vboByteOffset, this.vboByteSize);
        }
        if (ctx != 0L && this.iboHandle > 0) {
            MetalNative.queueBufferDelete(ctx, this.iboHandle);
        }
        this.areaBuffer = null;
        this.vboByteOffset = 0;
        this.vboByteSize = 0;
        this.baseVertex = 0;
        this.indexCount = 0;
        this.iboHandle = 0;
    }

    public void resetIndexBuffer(long ctx) {
        if (ctx != 0L && this.iboHandle > 0) {
            MetalNative.queueBufferDelete(ctx, this.iboHandle);
        }
        this.iboHandle = 0;
    }
}
