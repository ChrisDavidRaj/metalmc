package com.metalmc.integration.opengl;

import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GLCapabilities;
import org.lwjgl.system.Callback;
import org.lwjgl.system.FunctionProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.PrintStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Shared dispatch guard, sticky GL error tracking, diagnostics counters, and core LWJGL hooks
 * inherited by {@link GlCallsiteDispatch}.
 */
public class GlDispatchSupport {
    static final Logger LOGGER = LoggerFactory.getLogger("MetalMCGLRedirect");
    static final String COUNTERS_FLAG = "metalmc.glRedirect.counters";
    private static final boolean COUNTERS = Boolean.getBoolean(COUNTERS_FLAG);

    static final int GL_NO_ERROR = 0;
    static final int GL_INVALID_ENUM = 1280;
    static final int GL_INVALID_VALUE = 1281;
    static final int GL_INVALID_OPERATION = 1282;
    static final int GL_OUT_OF_MEMORY = 1285;
    static final int GL_FRAMEBUFFER_COMPLETE = 0x8CD5;

    private static final Counters BIND = new Counters();
    private static final Counters STATUS = new Counters();
    private static final Counters SCISSOR = new Counters();
    private static final Map<String, Counters> SERVICE_COUNTERS = new ConcurrentHashMap<>();
    private static final Set<String> REPORTED_REASONS = ConcurrentHashMap.newKeySet();
    private static final AtomicInteger LAST_ERROR = new AtomicInteger(GL_NO_ERROR);

    private static final Method RENDER_THREAD_CHECK = resolveRenderThreadCheck();
    private static final Method RENDERER_INIT_CHECK = resolveRendererInitCheck();

    GlDispatchSupport() {
    }

    public static void glBindFramebuffer(int target, int framebuffer) {
        if (COUNTERS) {
            BIND.entered.incrementAndGet();
        }
        if (canDispatch("glBindFramebuffer", false)) {
            try {
                GlCompatFunctions.bindFramebuffer(target, framebuffer);
            } catch (RuntimeException t) {
                recordFault("glBindFramebuffer", t);
            }
        }
    }

    public static int glCheckFramebufferStatus(int target) {
        if (COUNTERS) {
            STATUS.entered.incrementAndGet();
        }
        if (canDispatch("glCheckFramebufferStatus", false)) {
            try {
                return GlCompatFunctions.checkFramebufferStatus(target);
            } catch (RuntimeException t) {
                recordFault("glCheckFramebufferStatus", t);
            }
        }
        return 0;
    }

    public static void glScissor(int x, int y, int width, int height) {
        if (COUNTERS) {
            SCISSOR.entered.incrementAndGet();
        }
        if (canDispatch("glScissor", false)) {
            try {
                GlCompatFunctions.scissor(x, y, width, height);
            } catch (RuntimeException t) {
                recordFault("glScissor", t);
            }
        }
    }

    public static GLCapabilities getCapabilities() {
        if (COUNTERS) {
            counters("getCapabilities").entered.incrementAndGet();
        }
        try {
            return EmptyCapabilities.INSTANCE;
        } catch (RuntimeException | LinkageError t) {
            recordFault("getCapabilities", t);
            throw t;
        }
    }

    public static GLCapabilities createCapabilities() {
        if (COUNTERS) {
            counters("createCapabilities").entered.incrementAndGet();
        }
        return EmptyCapabilities.INSTANCE;
    }

    public static FunctionProvider getFunctionProvider() {
        if (COUNTERS) {
            counters("getFunctionProvider").entered.incrementAndGet();
        }
        return GL.getFunctionProvider();
    }

    public static boolean capability(String name) {
        return false;
    }

    public static Callback setupDebugMessageCallback(PrintStream stream) {
        if (stream != null) {
            stream.println("[MetalMC] OpenGL driver debug output unavailable; no callback installed.");
        }
        return null;
    }

    static boolean isContextMetadata(int pname) {
        return switch (pname) {
            case 33307, 33308, 33309, 33310, 37158 -> true;
            default -> false;
        };
    }

    static void recordError(int error) {
        if (error == GL_NO_ERROR) {
            return;
        }
        LAST_ERROR.compareAndSet(GL_NO_ERROR, error);
    }

    static int getAndClearError() {
        return LAST_ERROR.getAndSet(GL_NO_ERROR);
    }

    static int peekError() {
        return LAST_ERROR.get();
    }

    static void enter(String function) {
        enter(function, false);
    }

    static void enter(String function, boolean allowUninitializedRenderer) {
        if (COUNTERS) {
            counters(function).entered.incrementAndGet();
        }
        if (!canDispatch(function, allowUninitializedRenderer)) {
            throw new IllegalStateException("Cannot dispatch redirected OpenGL call: " + function);
        }
    }

    static void fault(String function, Throwable throwable) {
        recordFault(function, throwable);
    }

    static void removed() {
        recordError(GL_INVALID_OPERATION);
    }

    static int removed(int value) {
        removed();
        return value;
    }

    static long removed(long value) {
        removed();
        return value;
    }

    static float removed(float value) {
        removed();
        return value;
    }

    static double removed(double value) {
        removed();
        return value;
    }

    static boolean removed(boolean value) {
        removed();
        return value;
    }

    static Object removed(Object value) {
        removed();
        return value;
    }

    static void unadvertised() {
        recordError(GL_INVALID_OPERATION);
    }

    static Snapshot diagnostics(String function) {
        Counters c = counters(function);
        long entered = c.entered.get();
        long wrongThread = c.wrongThread.get();
        long rendererNotReady = c.rendererNotReady.get();
        long faults = c.faults.get();
        return new Snapshot(entered, entered - wrongThread - rendererNotReady - faults, wrongThread, rendererNotReady, faults);
    }

    private static boolean canDispatch(String function, boolean allowUninitializedRenderer) {
        if (!isOnRenderThreadSafe()) {
            if (COUNTERS) {
                counters(function).wrongThread.incrementAndGet();
            }
            reportRejection(function, "wrong-thread");
            recordError(GL_INVALID_OPERATION);
            return false;
        }
        if (allowUninitializedRenderer) {
            return true;
        }
        if (!isRendererReadySafe()) {
            if (COUNTERS) {
                counters(function).rendererNotReady.incrementAndGet();
            }
            reportRejection(function, "renderer-not-ready");
            recordError(GL_INVALID_OPERATION);
            return false;
        }
        return true;
    }

    private static void reportRejection(String function, String reason) {
        if (REPORTED_REASONS.add(function + ":" + reason)) {
            LOGGER.warn("METALMC_GL_REDIRECT dispatch rejected function={} reason={}", function, reason);
        }
    }

    private static void recordFault(String function, Throwable throwable) {
        if (COUNTERS) {
            counters(function).faults.incrementAndGet();
        }
        if (REPORTED_REASONS.add("fault:" + function)) {
            LOGGER.error("METALMC_GL_REDIRECT dispatch failed in {}", function, throwable);
        }
        recordError(GL_INVALID_OPERATION);
    }

    private static Counters counters(String function) {
        return switch (function) {
            case "glBindFramebuffer" -> BIND;
            case "glCheckFramebufferStatus" -> STATUS;
            case "glScissor" -> SCISSOR;
            default -> SERVICE_COUNTERS.computeIfAbsent(function, ignored -> new Counters());
        };
    }

    private static Method resolveRenderThreadCheck() {
        try {
            Class<?> rs = Class.forName("com.mojang.blaze3d.systems.RenderSystem");
            return rs.getMethod("isOnRenderThread");
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method resolveRendererInitCheck() {
        try {
            Class<?> mrs = Class.forName("com.metalmc.render.MRenderSystem");
            return mrs.getMethod("isInitialized");
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isOnRenderThreadSafe() {
        if (RENDER_THREAD_CHECK == null) {
            return true;
        }
        try {
            Object result = RENDER_THREAD_CHECK.invoke(null);
            return !(result instanceof Boolean b) || b;
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static boolean isRendererReadySafe() {
        if (RENDERER_INIT_CHECK == null) {
            return true;
        }
        try {
            Object result = RENDERER_INIT_CHECK.invoke(null);
            return !(result instanceof Boolean b) || b;
        } catch (Throwable ignored) {
            return true;
        }
    }

    static final class Counters {
        final AtomicLong entered = new AtomicLong();
        final AtomicLong wrongThread = new AtomicLong();
        final AtomicLong rendererNotReady = new AtomicLong();
        final AtomicLong faults = new AtomicLong();
    }

    static final record Snapshot(
        long entered,
        long delegatedReturned,
        long wrongThread,
        long rendererNotReady,
        long faults
    ) {
    }

    static final class EmptyCapabilities {
        static final GLCapabilities INSTANCE = allocate();

        private EmptyCapabilities() {
        }

        private static GLCapabilities allocate() {
            try {
                Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
                Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
                theUnsafe.setAccessible(true);
                Object unsafe = theUnsafe.get(null);
                Method allocateInstance = unsafeClass.getMethod("allocateInstance", Class.class);
                return (GLCapabilities) allocateInstance.invoke(unsafe, GLCapabilities.class);
            } catch (Throwable ignored) {
                return null;
            }
        }
    }
}
