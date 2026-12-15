package com.metalmc.render;

import com.metalmc.nativebridge.MetalNative;

/**
 * Coordinates pre-render texture region uploads and staging blit flushes before render passes begin.
 */
public final class MUploadManager {
    private static long pendingUploads = 0L;

    private MUploadManager() {}

    public static void uploadTexture(
        long ctx, int texId, int level, int xOff, int yOff, int width, int height,
        int stridePixels, int skipPixels, int skipRows, long pixelsPtr, int components
    ) {
        if (ctx == 0L || texId <= 0 || pixelsPtr == 0L || width <= 0 || height <= 0) return;
        MetalNative.uploadTextureRegion(
            ctx, texId, level, xOff, yOff, width, height,
            stridePixels, skipPixels, skipRows, pixelsPtr, components
        );
        pendingUploads++;
    }

    public static void flush(long ctx) {
        if (ctx == 0L) return;
        MetalNative.flushUploads(ctx);
        pendingUploads = 0L;
    }

    public static long pendingUploadCount() {
        return pendingUploads;
    }
}
