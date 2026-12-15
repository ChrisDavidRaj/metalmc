package com.metalmc.render;

import com.metalmc.nativebridge.MetalNative;

import java.util.Arrays;

/**
 * Flat 32-entry O(1) lookup table for immutable native MTLDepthStencilState handles (zero hashing).
 */
public final class MDepthStencilCache {
    private static final long[] CACHE = new long[32];

    private MDepthStencilCache() {}

    public static int makeKey(boolean depthTest, boolean depthWrite, int compareFunc) {
        return (depthTest ? 1 : 0) | ((depthWrite ? 1 : 0) << 1) | ((compareFunc & 0x7) << 2);
    }

    public static long getOrCreate(long ctx, boolean depthTest, boolean depthWrite, int compareFunc) {
        if (ctx == 0L) return 0L;
        int key = makeKey(depthTest, depthWrite, compareFunc);
        long existing = CACHE[key];
        if (existing != 0L) return existing;
        long handle = MetalNative.getDepthStencilState(ctx, depthTest, depthWrite, compareFunc);
        if (handle != 0L) {
            CACHE[key] = handle;
        }
        return handle;
    }

    public static void clear() {
        Arrays.fill(CACHE, 0L);
    }
}
