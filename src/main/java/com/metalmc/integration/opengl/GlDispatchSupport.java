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
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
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
    private static final Set<String> LOGGED_CAP_QUERIES = ConcurrentHashMap.newKeySet();
    private static final AtomicInteger LAST_ERROR = new AtomicInteger(GL_NO_ERROR);
    private static final AtomicInteger LOGGED_CAP_COUNT = new AtomicInteger(0);
    private static final int MAX_LOGGED_CAP_QUERIES = 48;

    private static final Set<String> SUPPORTED_CAPABILITIES = buildSupportedCapabilities();
    private static final List<String> SUPPORTED_EXTENSIONS = buildSupportedExtensions(SUPPORTED_CAPABILITIES);
    private static final String SUPPORTED_EXTENSIONS_STRING = String.join(" ", SUPPORTED_EXTENSIONS);

    private static final Method RENDER_THREAD_CHECK = resolveRenderThreadCheck();
    private static final Method RENDERER_INIT_CHECK = resolveRendererInitCheck();

    private static Set<String> buildSupportedCapabilities() {
        Set<String> caps = new LinkedHashSet<>();
        // Core OpenGL versions matching GL_VERSION ("4.1 Metal - MetalMC 1.0.0")
        caps.add("OpenGL11");
        caps.add("OpenGL12");
        caps.add("OpenGL13");
        caps.add("OpenGL14");
        caps.add("OpenGL15");
        caps.add("OpenGL20");
        caps.add("OpenGL21");
        caps.add("OpenGL30");
        caps.add("OpenGL31");
        caps.add("OpenGL32");
        caps.add("OpenGL33");
        caps.add("OpenGL40");
        caps.add("OpenGL41");

        // ARB extensions implemented by GlCallsiteDispatch / GlProgramRuntime / GlMetalBackend / GlCompute / GlMultiDraw
        caps.add("GL_ARB_vertex_array_object");
        caps.add("GL_ARB_framebuffer_object");
        caps.add("GL_ARB_texture_buffer_object");
        caps.add("GL_ARB_texture_float");
        caps.add("GL_ARB_texture_rg");
        caps.add("GL_ARB_texture_storage");
        caps.add("GL_ARB_texture_non_power_of_two");
        caps.add("GL_ARB_texture_cube_map");
        caps.add("GL_ARB_uniform_buffer_object");
        caps.add("GL_ARB_map_buffer_range");
        caps.add("GL_ARB_copy_buffer");
        caps.add("GL_ARB_draw_instanced");
        caps.add("GL_ARB_instanced_arrays");
        caps.add("GL_ARB_draw_elements_base_vertex");
        caps.add("GL_ARB_draw_buffers");
        caps.add("GL_ARB_transform_feedback2");
        caps.add("GL_ARB_transform_feedback3");
        caps.add("GL_ARB_shader_objects");
        caps.add("GL_ARB_vertex_shader");
        caps.add("GL_ARB_fragment_shader");
        caps.add("GL_ARB_vertex_buffer_object");
        caps.add("GL_ARB_pixel_buffer_object");
        caps.add("GL_ARB_half_float_pixel");
        caps.add("GL_ARB_half_float_vertex");
        caps.add("GL_ARB_explicit_attrib_location");
        caps.add("GL_ARB_separate_shader_objects");
        caps.add("GL_ARB_sampler_objects");
        caps.add("GL_ARB_depth_clamp");
        caps.add("GL_ARB_multisample");
        caps.add("GL_ARB_occlusion_query");
        caps.add("GL_ARB_timer_query");
        caps.add("GL_ARB_sync");
        caps.add("GL_ARB_get_program_binary");
        caps.add("GL_ARB_compute_shader");
        caps.add("GL_ARB_shader_storage_buffer_object");
        caps.add("GL_ARB_program_interface_query");
        caps.add("GL_ARB_shader_image_load_store");
        caps.add("GL_ARB_draw_indirect");
        caps.add("GL_ARB_multi_draw_indirect");
        caps.add("GL_ARB_ES2_compatibility");
        caps.add("GL_ARB_vertex_type_2_10_10_10_rev");

        // EXT extensions
        caps.add("GL_EXT_framebuffer_object");
        caps.add("GL_EXT_framebuffer_blit");
        caps.add("GL_EXT_transform_feedback");
        caps.add("GL_EXT_texture_array");
        caps.add("GL_EXT_texture_buffer_object");
        caps.add("GL_EXT_texture_integer");
        caps.add("GL_EXT_texture_rg");
        caps.add("GL_EXT_texture_sRGB");
        caps.add("GL_EXT_gpu_shader4");
        caps.add("GL_EXT_draw_instanced");
        caps.add("GL_EXT_packed_depth_stencil");
        caps.add("GL_EXT_packed_float");
        return Collections.unmodifiableSet(caps);
    }

    private static List<String> buildSupportedExtensions(Set<String> caps) {
        List<String> exts = new ArrayList<>();
        for (String name : caps) {
            if (name.startsWith("GL_")) {
                exts.add(name);
            }
        }
        return Collections.unmodifiableList(exts);
    }

    static int extensionCount() {
        return SUPPORTED_EXTENSIONS.size();
    }

    static String extensionAt(int index) {
        return (index >= 0 && index < SUPPORTED_EXTENSIONS.size()) ? SUPPORTED_EXTENSIONS.get(index) : "";
    }

    static String extensionsString() {
        return SUPPORTED_EXTENSIONS_STRING;
    }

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
        if (REPORTED_REASONS.add("diag:getCapabilities")) {
            LOGGER.info("[MetalMC-GL] getCapabilities() queried (capsEnabled={}, extensions={})",
                SUPPORTED_CAPABILITIES.size(), SUPPORTED_EXTENSIONS.size());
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
        if (REPORTED_REASONS.add("diag:createCapabilities")) {
            LOGGER.info("[MetalMC-GL] createCapabilities() queried");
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
        boolean supported = name != null && SUPPORTED_CAPABILITIES.contains(name);
        if (name != null && LOGGED_CAP_COUNT.get() < MAX_LOGGED_CAP_QUERIES && LOGGED_CAP_QUERIES.add(name)) {
            if (LOGGED_CAP_COUNT.incrementAndGet() <= MAX_LOGGED_CAP_QUERIES) {
                LOGGER.info("[MetalMC-GL] capability({}) -> {}", name, supported);
            }
        }
        return supported;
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
                GLCapabilities caps = (GLCapabilities) allocateInstance.invoke(unsafe, GLCapabilities.class);
                int enabled = 0;
                for (Field field : GLCapabilities.class.getDeclaredFields()) {
                    if (field.getType() != boolean.class) {
                        continue;
                    }
                    if (!SUPPORTED_CAPABILITIES.contains(field.getName())) {
                        continue;
                    }
                    try {
                        field.setAccessible(true);
                        field.setBoolean(caps, true);
                        enabled++;
                    } catch (Throwable ignored) {
                    }
                }
                LOGGER.info("[MetalMC-GL] Initialized GLCapabilities with {} supported boolean flags (GL 4.1 Metal)", enabled);
                return caps;
            } catch (Throwable t) {
                LOGGER.warn("[MetalMC-GL] Failed to allocate GLCapabilities", t);
                return null;
            }
        }
    }
}
