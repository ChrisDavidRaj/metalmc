package com.metalmc.memory;

import com.metalmc.nativebridge.MetalNative;

import java.nio.ByteBuffer;

/**
 * Persistent Metal vertex/index buffer handle with deferred deletion support.
 */
public final class MBuffer {
    private int handle;
    private int sizeBytes;

    public MBuffer(int handle, int sizeBytes) {
        this.handle = handle;
        this.sizeBytes = sizeBytes;
    }

    public int handle() { return handle; }
    public int sizeBytes() { return sizeBytes; }

    public void update(int handle, int sizeBytes) {
        this.handle = handle;
        this.sizeBytes = sizeBytes;
    }

    public void upload(long ctx, ByteBuffer data) {
        if (ctx == 0L || data == null) return;
        int len = data.remaining();
        if (len <= 0) return;
        this.handle = MetalNative.createOrUpdateBuffer(ctx, this.handle, data, len);
        this.sizeBytes = len;
    }

    public void close(long ctx) {
        if (ctx != 0L && this.handle > 0) {
            MetalNative.queueBufferDelete(ctx, this.handle);
        }
        this.handle = 0;
        this.sizeBytes = 0;
    }
}
