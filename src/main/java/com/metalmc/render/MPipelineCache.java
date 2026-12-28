package com.metalmc.render;

import com.metalmc.nativebridge.MetalNative;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;

/**
 * Zero-boxing O(1) cache of immutable native MTLRenderPipelineState handles keyed by 64-bit Metal state.
 */
public final class MPipelineCache {
    public static final int FMT_BGRA8_UNORM = 0; // MTLPixelFormatBGRA8Unorm (swapchain)
    public static final int FMT_RGBA8_UNORM = 1; // MTLPixelFormatRGBA8Unorm (offscreen FBO)
    public static final int DEPTH_32_FLOAT  = 1; // MTLPixelFormatDepth32Float
    public static final int DEPTH_NONE      = 0; // MTLPixelFormatInvalid

    private static final Long2LongOpenHashMap CACHE = new Long2LongOpenHashMap(64);

    static {
        CACHE.defaultReturnValue(0L);
    }

    private MPipelineCache() {}

    public static long makeKey(int shaderId, int vertexFormatId, int blendBits, int colorMask, int colorFmt, int depthFmt) {
        long k = ((long) (shaderId & 0xFF));
        k |= ((long) (vertexFormatId & 0xFF)) << 8;
        k |= ((long) (blendBits & 0xFFFFF)) << 16;
        k |= ((long) (colorMask & 0xF)) << 36;
        k |= ((long) (colorFmt & 0x3)) << 40;
        k |= ((long) (depthFmt & 0x3)) << 42;
        return k;
    }

    private static int diagFailedPsoLogs = 0;

    public static long getOrCreate(long ctx, int shaderId, int vertexFormatId, int blendBits, int colorMask, int colorFmt, int depthFmt) {
        if (ctx == 0L) return 0L;
        long key = makeKey(shaderId, vertexFormatId, blendBits, colorMask, colorFmt, depthFmt);
        long existing = CACHE.get(key);
        if (existing != 0L) return existing;
        long handle = MetalNative.createPipeline(ctx, shaderId, vertexFormatId, blendBits, colorMask, colorFmt, depthFmt);
        if (handle != 0L) {
            CACHE.put(key, handle);
        } else if (diagFailedPsoLogs < 16) {
            diagFailedPsoLogs++;
            com.metalmc.MetalMCMod.LOGGER.error(
                "[MetalMC-WorldDiag] createPipeline returned 0: shaderId={} fmtId={} blend=0x{} mask=0x{} colorFmt={} depthFmt={}",
                shaderId, vertexFormatId, Integer.toHexString(blendBits), Integer.toHexString(colorMask), colorFmt, depthFmt
            );
        }
        return handle;
    }

    public static int size() {
        return CACHE.size();
    }

    public static void clear() {
        CACHE.clear();
    }
}
