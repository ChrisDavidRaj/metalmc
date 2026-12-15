package com.metalmc.render;

/**
 * Metal-native render target clear/blit attachment mask (zero GL constants).
 */
public final class MClearMask {
    public static final int COLOR   = 1;
    public static final int DEPTH   = 2;
    public static final int STENCIL = 4;

    private MClearMask() {}

    public static int fromGlMask(int glMask) {
        int m = 0;
        if ((glMask & 0x4000) != 0) m |= COLOR;
        if ((glMask & 0x0100) != 0) m |= DEPTH;
        if ((glMask & 0x0400) != 0) m |= STENCIL;
        return m;
    }
}
