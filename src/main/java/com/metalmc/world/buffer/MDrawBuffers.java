package com.metalmc.world.buffer;

import com.metalmc.nativebridge.MetalNative;
import com.metalmc.world.DrawParameters;
import com.metalmc.world.TerrainRenderType;
import com.metalmc.world.TerrainVertexFormat;

import java.nio.ByteBuffer;

/**
 * Per-ChunkArea GPU buffer manager holding sub-allocated MAreaBuffer pools per terrain layer
 * plus a pooled MAreaBuffer for sorted translucent index buffers.
 */
public final class MDrawBuffers {
    public static final int INITIAL_VERTEX_POOL_BYTES = 2 * 1024 * 1024;
    public static final int INITIAL_INDEX_POOL_BYTES = 512 * 1024;

    private final MAreaBuffer[] vertexPools = new MAreaBuffer[TerrainRenderType.VALUES.length];
    private MAreaBuffer translucentIndexPool;

    public synchronized boolean uploadVertices(
        long ctx, TerrainRenderType layer, ByteBuffer vBuf, int vertexCount, DrawParameters dp
    ) {
        if (ctx == 0L || layer == null || vBuf == null || vertexCount <= 0) return false;
        int bytes = vBuf.remaining();
        if (bytes <= 0) return false;

        int l = layer.id;
        MAreaBuffer pool = this.vertexPools[l];
        int stride = TerrainVertexFormat.STRIDE;
        if (pool == null) {
            int initCap = Math.max(INITIAL_VERTEX_POOL_BYTES, ((bytes + stride + 4095) / 4096) * 4096);
            int handle = MetalNative.createAreaBuffer(ctx, initCap);
            if (handle <= 0) return false;
            pool = new MAreaBuffer(handle, initCap);
            this.vertexPools[l] = pool;
        }

        int off = pool.allocate(bytes, stride);
        if (off < 0) {
            int curCap = pool.capacityBytes();
            int newCap = Math.max(curCap * 2, curCap + bytes + stride);
            if (!pool.resizeAndCopy(ctx, newCap)) return false;
            off = pool.allocate(bytes, stride);
            if (off < 0) return false;
        }

        MetalNative.uploadAreaSubRange(ctx, pool.bufferHandle(), off, vBuf, bytes);
        dp.areaBuffer = pool;
        dp.vboByteOffset = off;
        dp.vboByteSize = bytes;
        dp.baseVertex = off / stride;
        dp.indexCount = (vertexCount >>> 2) * 6;
        dp.indexType = 0;
        return true;
    }

    public synchronized boolean uploadTranslucentIndices(
        long ctx, ByteBuffer iBuf, int indexCount, int indexType, DrawParameters dp
    ) {
        if (ctx == 0L || iBuf == null || indexCount <= 0) return false;
        int bytes = iBuf.remaining();
        if (bytes <= 0) return false;

        dp.freeIndexBuffer(ctx);

        MAreaBuffer pool = this.translucentIndexPool;
        if (pool == null) {
            int initCap = Math.max(INITIAL_INDEX_POOL_BYTES, ((bytes + 16 + 4095) / 4096) * 4096);
            int handle = MetalNative.createAreaBuffer(ctx, initCap);
            if (handle <= 0) return false;
            pool = new MAreaBuffer(handle, initCap);
            this.translucentIndexPool = pool;
        }

        int off = pool.allocate(bytes, 4);
        if (off < 0) {
            int curCap = pool.capacityBytes();
            int newCap = Math.max(curCap * 2, curCap + bytes + 16);
            if (!pool.resizeAndCopy(ctx, newCap)) return false;
            off = pool.allocate(bytes, 4);
            if (off < 0) return false;
        }

        MetalNative.uploadAreaSubRange(ctx, pool.bufferHandle(), off, iBuf, bytes);
        dp.iboAreaBuffer = pool;
        dp.iboByteOffset = off;
        dp.iboByteSize = bytes;
        dp.iboHandle = 0;
        dp.indexCount = indexCount;
        dp.indexType = indexType;
        return true;
    }

    public synchronized void flushDeferredFrees() {
        for (int i = 0; i < this.vertexPools.length; i++) {
            if (this.vertexPools[i] != null) {
                this.vertexPools[i].flushDeferredFrees();
            }
        }
        if (this.translucentIndexPool != null) {
            this.translucentIndexPool.flushDeferredFrees();
        }
    }

    public synchronized void close(long ctx) {
        for (int i = 0; i < this.vertexPools.length; i++) {
            if (this.vertexPools[i] != null) {
                this.vertexPools[i].close(ctx);
                this.vertexPools[i] = null;
            }
        }
        if (this.translucentIndexPool != null) {
            this.translucentIndexPool.close(ctx);
            this.translucentIndexPool = null;
        }
    }
}
