package com.metalmc.integration.opengl;

import org.lwjgl.system.MemoryUtil;

/**
 * Validating compatibility adapter for redirected OpenGL calls under MetalMC.
 */
public final class GlCompatFunctions {
    private static final int MAX_POINTER_ARRAY_ELEMENTS = 1_000_000;

    private GlCompatFunctions() {
    }

    public static int getError() {
        return GlDispatchSupport.getAndClearError();
    }

    public static long getString(int name) {
        return 0L;
    }

    public static void enable(int cap) {
        GlCallsiteDispatch.glEnable(cap);
    }

    public static void disable(int cap) {
        GlCallsiteDispatch.glDisable(cap);
    }

    public static boolean isEnabled(int cap) {
        return GlCallsiteDispatch.glIsEnabled(cap);
    }

    public static void viewport(int x, int y, int width, int height) {
        if (width < 0 || height < 0) {
            error(GlDispatchSupport.GL_INVALID_VALUE);
            return;
        }
        GlCallsiteDispatch.glViewport(x, y, width, height);
    }

    public static void scissor(int x, int y, int width, int height) {
        if (width < 0 || height < 0) {
            error(GlDispatchSupport.GL_INVALID_VALUE);
            return;
        }
        GlCallsiteDispatch.trackScissor(x, y, width, height);
    }

    public static void bindFramebuffer(int target, int framebuffer) {
        GlCallsiteDispatch.trackFramebuffer(target, framebuffer);
    }

    public static int checkFramebufferStatus(int target) {
        return GlCallsiteDispatch.checkFramebufferStatusImpl(target);
    }

    public static void genTextures(int count, long texturesPtr) {
        if (!validArray(count, texturesPtr)) {
            return;
        }
        for (int i = 0; i < count; i++) {
            MemoryUtil.memPutInt(texturesPtr + 4L * i, GlCallsiteDispatch.glGenTextures());
        }
    }

    public static void deleteTextures(int count, long texturesPtr) {
        if (!validArray(count, texturesPtr)) {
            return;
        }
        for (int i = 0; i < count; i++) {
            GlCallsiteDispatch.glDeleteTextures(MemoryUtil.memGetInt(texturesPtr + 4L * i));
        }
    }

    public static int genBuffer() {
        return GlCallsiteDispatch.glGenBuffers();
    }

    public static void genBuffers(int count, long buffersPtr) {
        if (!validArray(count, buffersPtr)) {
            return;
        }
        for (int i = 0; i < count; i++) {
            MemoryUtil.memPutInt(buffersPtr + 4L * i, GlCallsiteDispatch.glGenBuffers());
        }
    }

    public static void deleteBuffers(int count, long buffersPtr) {
        if (!validArray(count, buffersPtr)) {
            return;
        }
        for (int i = 0; i < count; i++) {
            GlCallsiteDispatch.glDeleteBuffers(MemoryUtil.memGetInt(buffersPtr + 4L * i));
        }
    }

    public static int getUniformBlockIndex(int program, CharSequence name) {
        try {
            return GlProgramRuntime.glGetUniformBlockIndex(program, name);
        } catch (GlProgramRuntime.ApiException ex) {
            error(ex.errorCode());
            return -1;
        }
    }

    public static void uniformBlockBinding(int program, int uniformBlockIndex, int uniformBlockBinding) {
        try {
            GlProgramRuntime.glUniformBlockBinding(program, uniformBlockIndex, uniformBlockBinding);
        } catch (GlProgramRuntime.ApiException ex) {
            error(ex.errorCode());
        }
    }

    public static void shaderStorageBlockBinding(int program, int storageBlockIndex, int storageBlockBinding) {
        error(GlDispatchSupport.GL_INVALID_OPERATION);
    }

    static boolean validArray(int count, long pointer) {
        if (count < 0 || count > MAX_POINTER_ARRAY_ELEMENTS) {
            error(GlDispatchSupport.GL_INVALID_VALUE);
            return false;
        }
        if (count != 0 && pointer == 0L) {
            error(GlDispatchSupport.GL_INVALID_VALUE);
            return false;
        }
        return true;
    }

    static boolean validOutput(long pointer) {
        if (pointer == 0L) {
            error(GlDispatchSupport.GL_INVALID_VALUE);
            return false;
        }
        return true;
    }

    private static void error(int code) {
        GlDispatchSupport.recordError(code);
    }
}
