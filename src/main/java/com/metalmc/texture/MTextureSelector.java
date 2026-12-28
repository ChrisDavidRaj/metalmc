package com.metalmc.texture;

import com.metalmc.nativebridge.MetalNative;
import com.metalmc.render.MRenderSystem;

/**
 * Direct Metal texture slot selector (unit 0 = albedo, unit 1 = overlay, unit 2 = lightmap).
 * Batches unit bindings and flushes all 3 units in a single JNI call.
 */
public final class MTextureSelector {
    private static final int[] BOUND_IDS = {0, 0, 0};
    private static final int[] PUSHED_IDS = {-1, -1, -1};
    private static final MTexture[] BOUND = new MTexture[3];
    private static int activeUnit = 0;

    private MTextureSelector() {}

    public static void setActiveUnit(int unit) {
        if (unit >= 0 && unit < 16) {
            activeUnit = unit;
        }
    }

    public static int getActiveUnit() {
        return activeUnit;
    }

    public static void bind(int unit, MTexture texture) {
        if (unit < 0 || unit >= BOUND.length) return;
        BOUND[unit] = texture;
        BOUND_IDS[unit] = (texture != null) ? texture.handle() : 0;
    }

    public static void bindId(int unit, int texId) {
        if (unit < 0 || unit >= BOUND_IDS.length) return;
        BOUND_IDS[unit] = texId;
        if (BOUND[unit] != null && BOUND[unit].handle() != texId) {
            BOUND[unit] = null;
        }
    }

    public static int getBoundId(int unit) {
        return (unit >= 0 && unit < BOUND_IDS.length) ? BOUND_IDS[unit] : 0;
    }

    public static MTexture getBound(int unit) {
        return (unit >= 0 && unit < BOUND.length) ? BOUND[unit] : null;
    }

    public static void flush(long ctx) {
        if (ctx == 0L) return;
        if (BOUND_IDS[0] != PUSHED_IDS[0] || BOUND_IDS[1] != PUSHED_IDS[1] || BOUND_IDS[2] != PUSHED_IDS[2]) {
            PUSHED_IDS[0] = BOUND_IDS[0];
            PUSHED_IDS[1] = BOUND_IDS[1];
            PUSHED_IDS[2] = BOUND_IDS[2];
            MetalNative.bindTextures(ctx, BOUND_IDS[0], BOUND_IDS[1], BOUND_IDS[2]);
        }
    }

    public static void flushQueued(long ctx) {
        if (ctx == 0L) return;
        if (BOUND_IDS[0] != PUSHED_IDS[0] || BOUND_IDS[1] != PUSHED_IDS[1] || BOUND_IDS[2] != PUSHED_IDS[2]) {
            PUSHED_IDS[0] = BOUND_IDS[0];
            PUSHED_IDS[1] = BOUND_IDS[1];
            PUSHED_IDS[2] = BOUND_IDS[2];
            com.metalmc.render.MCommandEncoder.recordBindTextures(ctx, BOUND_IDS[0], BOUND_IDS[1], BOUND_IDS[2]);
        }
    }

    public static void invalidate() {
        PUSHED_IDS[0] = -1;
        PUSHED_IDS[1] = -1;
        PUSHED_IDS[2] = -1;
    }

    public static void reset() {
        BOUND[0] = null;
        BOUND[1] = null;
        BOUND[2] = null;
        BOUND_IDS[0] = 0;
        BOUND_IDS[1] = 0;
        BOUND_IDS[2] = 0;
        PUSHED_IDS[0] = -1;
        PUSHED_IDS[1] = -1;
        PUSHED_IDS[2] = -1;
    }
}
