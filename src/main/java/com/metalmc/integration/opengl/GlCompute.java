package com.metalmc.integration.opengl;

/**
 * Compute image unit state tracking and barrier/dispatch validation for redirected OpenGL calls.
 * GPU compute shader execution is not yet backed by Metal compute pipelines in MetalMC.
 */
public final class GlCompute {
    static final int IMAGES = 8;
    private static final int GL_READ_ONLY = 35000;
    private static final int GL_READ_WRITE = 35002;
    private static final int GL_R8 = 33321;

    private static final Image[] UNITS = new Image[IMAGES];

    private GlCompute() {
    }

    private static void error(int code) {
        GlDispatchSupport.recordError(code);
    }

    public static void deleted(int textureId) {
        if (textureId == 0) {
            return;
        }
        synchronized (UNITS) {
            for (int i = 0; i < IMAGES; i++) {
                Image img = UNITS[i];
                if (img != null && img.id() == textureId) {
                    UNITS[i] = null;
                }
            }
        }
    }

    static void bindImage(int unit, int texture, int level, boolean layered, int layer, int access, int format) {
        if (unit < 0 || unit >= IMAGES || level < 0 || (!layered && layer < 0)) {
            error(GlDispatchSupport.GL_INVALID_VALUE);
            return;
        }
        if (access < GL_READ_ONLY || access > GL_READ_WRITE) {
            error(GlDispatchSupport.GL_INVALID_ENUM);
            return;
        }
        synchronized (UNITS) {
            if (texture == 0) {
                UNITS[unit] = null;
                return;
            }
            if (!GlCallsiteDispatch.isKnownTexture(texture)) {
                error(GlDispatchSupport.GL_INVALID_VALUE);
                return;
            }
            UNITS[unit] = new Image(texture, level, access, format);
        }
    }

    static int imageParameter(int unit, int pname) {
        if (unit < 0 || unit >= IMAGES) {
            error(GlDispatchSupport.GL_INVALID_VALUE);
            return 0;
        }
        Image img;
        synchronized (UNITS) {
            img = UNITS[unit];
        }
        return switch (pname) {
            case 36666 -> img == null ? 0 : img.id();               // GL_IMAGE_BINDING_NAME
            case 36667 -> img == null ? 0 : img.level();            // GL_IMAGE_BINDING_LEVEL
            case 36670 -> img == null ? GL_READ_ONLY : img.access(); // GL_IMAGE_BINDING_ACCESS
            case 36974 -> img == null ? GL_R8 : img.format();       // GL_IMAGE_BINDING_FORMAT
            default -> 0;
        };
    }

    static Image getBoundImage(int unit) {
        if (unit < 0 || unit >= IMAGES) {
            return null;
        }
        synchronized (UNITS) {
            return UNITS[unit];
        }
    }

    static void barrier(int barriers) {
        if (barriers != 0) {
            GlCallsiteDispatch.glFinish();
        }
    }

    static void dispatchCompute(int numGroupsX, int numGroupsY, int numGroupsZ) {
        if (numGroupsX < 0 || numGroupsY < 0 || numGroupsZ < 0) {
            error(GlDispatchSupport.GL_INVALID_VALUE);
            return;
        }
        if (numGroupsX > 0 && numGroupsY > 0 && numGroupsZ > 0) {
            GlMetalBackend.dispatchCompute(numGroupsX, numGroupsY, numGroupsZ);
        }
    }

    static void reset() {
        synchronized (UNITS) {
            for (int i = 0; i < IMAGES; i++) {
                UNITS[i] = null;
            }
        }
    }

    record Image(int id, int level, int access, int format) {
    }
}
