package com.metalmc.integration.opengl;

import org.lwjgl.PointerBuffer;
import org.lwjgl.opengl.GLCapabilities;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.DoubleBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.nio.ShortBuffer;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;

/**
 * Pure JDK + LWJGL runtime dispatch target for redirected OpenGL callsites under MetalMC.
 */
public final class GlCallsiteDispatch extends GlDispatchSupport {
    private static final int MAX_TRACKED_BUFFER_BYTES = 64 * 1024 * 1024;
    private static final int GL_BUFFER_SIZE = 0x8764;
    private static final int GL_BUFFER_MAPPED = 0x88BC;
    private static final int GL_READ_FRAMEBUFFER = 0x8CA8;
    private static final int GL_DRAW_FRAMEBUFFER = 0x8CA9;
    private static final int GL_FRAMEBUFFER = 0x8D40;
    private static final int GL_VIEWPORT = 0x0BA2;
    private static final int GL_SCISSOR_BOX = 0x0C10;
    private static final int GL_DONT_CARE = 0x1100;
    private static final int GL_FASTEST = 0x1101;
    private static final int GL_NICEST = 0x1102;

    private static final AtomicInteger NEXT_BUFFER = new AtomicInteger(1);
    private static final AtomicInteger NEXT_TEXTURE = new AtomicInteger(0x2000_0000);
    private static final AtomicInteger NEXT_FRAMEBUFFER = new AtomicInteger(1);
    private static final AtomicInteger NEXT_RENDERBUFFER = new AtomicInteger(1);
    private static final AtomicInteger NEXT_VAO = new AtomicInteger(1);
    private static final AtomicInteger NEXT_QUERY = new AtomicInteger(1);

    private static final Map<Integer, Integer> BOUND_BUFFERS = new ConcurrentHashMap<>();
    private static final Map<Integer, Long> BUFFER_SIZES = new ConcurrentHashMap<>();
    private static final Map<Integer, ByteBuffer> BUFFER_DATA = new ConcurrentHashMap<>();
    private static final Set<Integer> MAPPED_BUFFERS = ConcurrentHashMap.newKeySet();
    private static final Set<Integer> ENABLED_CAPS = ConcurrentHashMap.newKeySet();
    private static final Set<Integer> KNOWN_TEXTURES = ConcurrentHashMap.newKeySet();
    private static final int[] VIEWPORT = new int[4];
    private static final int[] SCISSOR_BOX = new int[4];
    private static volatile int drawFramebuffer = 0;
    private static volatile int readFramebuffer = 0;

    private GlCallsiteDispatch() {
    }

    public static GLCapabilities createCapabilities(boolean forwardCompatible) {
        return getCapabilities();
    }

    public static GLCapabilities createCapabilities(boolean forwardCompatible, IntFunction<PointerBuffer> bufferFactory) {
        return getCapabilities();
    }

    // ---- Package-private state hooks for helper classes ----

    static int getBoundBuffer(int target) {
        return BOUND_BUFFERS.getOrDefault(target, 0);
    }

    static long getBufferSize(int buffer) {
        return buffer == 0 ? 0L : BUFFER_SIZES.getOrDefault(buffer, 0L);
    }

    static ByteBuffer getBufferDataView(int target, long offset, long length) {
        Integer buffer = BOUND_BUFFERS.get(target);
        if (buffer == null || offset < 0L || length < 0L || length > Integer.MAX_VALUE) {
            return null;
        }
        ByteBuffer backing = BUFFER_DATA.get(buffer);
        if (backing == null || offset > backing.capacity() || length > backing.capacity() - offset) {
            return null;
        }
        int start = (int) offset;
        int end = start + (int) length;
        ByteBuffer view = backing.duplicate().order(ByteOrder.nativeOrder());
        view.position(start).limit(end);
        return view.slice().order(ByteOrder.nativeOrder()).asReadOnlyBuffer();
    }

    static boolean isKnownTexture(int texture) {
        return texture != 0 && KNOWN_TEXTURES.contains(texture);
    }

    static void trackFramebuffer(int target, int framebuffer) {
        if (target == GL_FRAMEBUFFER) {
            drawFramebuffer = framebuffer;
            readFramebuffer = framebuffer;
        } else if (target == GL_DRAW_FRAMEBUFFER) {
            drawFramebuffer = framebuffer;
        } else if (target == GL_READ_FRAMEBUFFER) {
            readFramebuffer = framebuffer;
        } else {
            recordError(GL_INVALID_ENUM);
        }
    }

    static int checkFramebufferStatusImpl(int target) {
        if (target != GL_FRAMEBUFFER && target != GL_DRAW_FRAMEBUFFER && target != GL_READ_FRAMEBUFFER) {
            recordError(GL_INVALID_ENUM);
            return 0;
        }
        return GL_FRAMEBUFFER_COMPLETE;
    }

    static void trackScissor(int x, int y, int width, int height) {
        synchronized (SCISSOR_BOX) {
            SCISSOR_BOX[0] = x;
            SCISSOR_BOX[1] = y;
            SCISSOR_BOX[2] = width;
            SCISSOR_BOX[3] = height;
        }
        GlMetalBackend.scissor(x, y, width, height);
    }

    // ---- GL11 state & queries ----

    public static int glGetInteger(int pname) {
        return switch (pname) {
            case 0x0D33 -> 16384; // GL_MAX_TEXTURE_SIZE
            case 0x80E8 -> 65536; // GL_MAX_ELEMENTS_VERTICES
            case 0x80E9 -> 65536; // GL_MAX_ELEMENTS_INDICES
            case 0x8869 -> 16;    // GL_MAX_VERTEX_ATTRIBS
            case 0x84E2 -> 16;    // GL_MAX_TEXTURE_IMAGE_UNITS
            case 0x8872 -> 16;    // GL_MAX_TEXTURE_IMAGE_UNITS
            case 0x8B4C -> 16;    // GL_MAX_VERTEX_TEXTURE_IMAGE_UNITS
            case 0x8B4D -> 32;    // GL_MAX_COMBINED_TEXTURE_IMAGE_UNITS
            case 0x8CDF -> 8;     // GL_MAX_COLOR_ATTACHMENTS
            case 0x8824 -> 8;     // GL_MAX_DRAW_BUFFERS
            case 0x821B -> 4;     // GL_MAJOR_VERSION
            case 0x821C -> 1;     // GL_MINOR_VERSION
            case 0x821D -> extensionCount(); // GL_NUM_EXTENSIONS
            case 0x821E -> 0;     // GL_CONTEXT_FLAGS
            case 0x9126 -> 1;     // GL_CONTEXT_PROFILE_MASK (CORE_PROFILE_BIT)
            case 0x8073 -> 2048;  // GL_MAX_3D_TEXTURE_SIZE
            case 0x851C -> 16384; // GL_MAX_CUBE_MAP_TEXTURE_SIZE
            case 0x88FF -> 2048;  // GL_MAX_ARRAY_TEXTURE_LAYERS
            case 0x80EF -> BOUND_BUFFERS.getOrDefault(GlMultiDraw.GL_PARAMETER_BUFFER, 0); // GL_PARAMETER_BUFFER_BINDING
            case 0x8894 -> BOUND_BUFFERS.getOrDefault(0x8892, 0); // GL_ARRAY_BUFFER_BINDING
            case 0x8895 -> BOUND_BUFFERS.getOrDefault(0x8893, 0); // GL_ELEMENT_ARRAY_BUFFER_BINDING
            case 0x88ED -> BOUND_BUFFERS.getOrDefault(0x88EB, 0); // GL_PIXEL_PACK_BUFFER_BINDING
            case 0x88EF -> BOUND_BUFFERS.getOrDefault(0x88EC, 0); // GL_PIXEL_UNPACK_BUFFER_BINDING
            case 0x8A28 -> BOUND_BUFFERS.getOrDefault(0x8A11, 0); // GL_UNIFORM_BUFFER_BINDING
            case 0x8C2A -> BOUND_BUFFERS.getOrDefault(0x8C2A, 0); // GL_TEXTURE_BUFFER_BINDING
            case 0x8C8F -> BOUND_BUFFERS.getOrDefault(0x8C8E, 0); // GL_TRANSFORM_FEEDBACK_BUFFER_BINDING
            case 0x8F36 -> BOUND_BUFFERS.getOrDefault(0x8F36, 0); // GL_COPY_READ_BUFFER_BINDING
            case 0x8F37 -> BOUND_BUFFERS.getOrDefault(0x8F37, 0); // GL_COPY_WRITE_BUFFER_BINDING
            case 0x8F43 -> BOUND_BUFFERS.getOrDefault(0x8F3F, 0); // GL_DRAW_INDIRECT_BUFFER_BINDING
            case 0x90D3 -> BOUND_BUFFERS.getOrDefault(0x90D2, 0); // GL_SHADER_STORAGE_BUFFER_BINDING
            case 0x90EF -> BOUND_BUFFERS.getOrDefault(0x90EE, 0); // GL_DISPATCH_INDIRECT_BUFFER_BINDING
            case 0x92C1 -> BOUND_BUFFERS.getOrDefault(0x92C0, 0); // GL_ATOMIC_COUNTER_BUFFER_BINDING
            case 0x8B8D -> GlProgramRuntime.currentProgram();     // GL_CURRENT_PROGRAM
            case 0x85B5 -> GlMetalBackend.activeVao();            // GL_VERTEX_ARRAY_BINDING
            case 0x8CA6 -> drawFramebuffer;                       // GL_DRAW_FRAMEBUFFER_BINDING
            case 0x8CAA -> readFramebuffer;                       // GL_READ_FRAMEBUFFER_BINDING
            case 0x8A2F -> 16;       // GL_MAX_UNIFORM_BUFFER_BINDINGS
            case 0x8A30 -> 65536;    // GL_MAX_UNIFORM_BLOCK_SIZE
            case 0x8A34 -> 256;      // GL_UNIFORM_BUFFER_OFFSET_ALIGNMENT
            case 0x8C2B -> 16777216; // GL_MAX_TEXTURE_BUFFER_SIZE
            case 0x8C80 -> 4;        // GL_MAX_TRANSFORM_FEEDBACK_SEPARATE_COMPONENTS
            case 0x8C8A -> 64;       // GL_MAX_TRANSFORM_FEEDBACK_INTERLEAVED_COMPONENTS
            case 0x8C8B -> 4;        // GL_MAX_TRANSFORM_FEEDBACK_SEPARATE_ATTRIBS
            case 0x90DD -> 12;       // GL_MAX_SHADER_STORAGE_BUFFER_BINDINGS
            case 0x90DF -> 256;      // GL_SHADER_STORAGE_BUFFER_OFFSET_ALIGNMENT
            case 0x84E0 -> 0x84C0 + GlMetalBackend.getActiveTextureUnit(); // GL_ACTIVE_TEXTURE
            default -> {
                if (LOGGED_UNKNOWN_GET_INTS.size() < 12 && LOGGED_UNKNOWN_GET_INTS.add(pname)) {
                    LOGGER.info("[MetalMC-GL] glGetInteger unknown pname=0x{} (caller={})",
                        Integer.toHexString(pname), firstExternalCaller());
                }
                yield 0;
            }
        };
    }

    private static final Set<Integer> LOGGED_UNKNOWN_GET_INTS = ConcurrentHashMap.newKeySet();
    private static final Set<Integer> LOGGED_GET_BOOLEANS = ConcurrentHashMap.newKeySet();
    private static final AtomicInteger DIAG_TF_BIND_BUF_LOGS = new AtomicInteger(0);
    private static final AtomicInteger DIAG_GL_ERROR_LOGS = new AtomicInteger(0);
    private static final AtomicInteger DIAG_TF_BUF_DATA_LOGS = new AtomicInteger(0);

    private static String firstExternalCaller() {
        StackTraceElement[] st = Thread.currentThread().getStackTrace();
        for (int i = 2; i < st.length; i++) {
            String cn = st[i].getClassName();
            if (!cn.startsWith("com.metalmc.") && !cn.startsWith("java.lang.")) {
                return cn + "." + st[i].getMethodName() + ":" + st[i].getLineNumber();
            }
        }
        return "unknown";
    }

    public static void glGetIntegerv(int pname, int[] params) {
        if (params == null || params.length == 0) {
            return;
        }
        if ((pname == GL_VIEWPORT || pname == GL_SCISSOR_BOX) && params.length >= 4) {
            int[] src = pname == GL_VIEWPORT ? VIEWPORT : SCISSOR_BOX;
            synchronized (src) {
                System.arraycopy(src, 0, params, 0, 4);
            }
            return;
        }
        params[0] = glGetInteger(pname);
    }

    public static void glGetIntegerv(int pname, IntBuffer params) {
        if (params == null || !params.hasRemaining() || params.isReadOnly()) {
            return;
        }
        if ((pname == GL_VIEWPORT || pname == GL_SCISSOR_BOX) && params.remaining() >= 4) {
            int[] src = pname == GL_VIEWPORT ? VIEWPORT : SCISSOR_BOX;
            int pos = params.position();
            synchronized (src) {
                for (int i = 0; i < 4; i++) {
                    params.put(pos + i, src[i]);
                }
            }
            return;
        }
        params.put(params.position(), glGetInteger(pname));
    }

    public static float glGetFloat(int pname) {
        return 0.0f;
    }

    public static void glGetFloatv(int pname, float[] params) {
        if (params != null && params.length > 0) {
            params[0] = 0.0f;
        }
    }

    public static void glGetFloatv(int pname, FloatBuffer params) {
        if (params != null && params.hasRemaining()) {
            params.put(params.position(), 0.0f);
        }
    }

    public static boolean glGetBoolean(int pname) {
        if (LOGGED_GET_BOOLEANS.size() < 8 && LOGGED_GET_BOOLEANS.add(pname)) {
            LOGGER.info("[MetalMC-GL] glGetBoolean pname=0x{} -> false (caller={})",
                Integer.toHexString(pname), firstExternalCaller());
        }
        return false;
    }

    public static String glGetString(int name) {
        return switch (name) {
            case 0x1F00 -> "Apple";                                     // GL_VENDOR
            case 0x1F01 -> "Apple Metal (MetalMC)";                     // GL_RENDERER
            case 0x1F02 -> "4.1 Metal - MetalMC 1.0.0";                 // GL_VERSION
            case 0x8B8C -> "4.10";                                      // GL_SHADING_LANGUAGE_VERSION
            case 0x1F03 -> extensionsString();                          // GL_EXTENSIONS
            default -> "";
        };
    }

    public static String glGetStringi(int name, int index) {
        if (name == 0x1F03) { // GL_EXTENSIONS
            return extensionAt(index);
        }
        return "";
    }

    public static int glGetError() {
        int err = getAndClearError();
        if (err != 0 && DIAG_GL_ERROR_LOGS.getAndIncrement() < 12) {
            LOGGER.info("[MetalMC-GL] glGetError() -> 0x{} (caller={})",
                Integer.toHexString(err), firstExternalCaller());
        }
        return err;
    }

    public static boolean glIsEnabled(int cap) {
        return ENABLED_CAPS.contains(cap);
    }

    public static void glEnable(int target) {
        ENABLED_CAPS.add(target);
        GlMetalBackend.setCap(target, true);
    }

    public static void glDisable(int target) {
        ENABLED_CAPS.remove(target);
        GlMetalBackend.setCap(target, false);
    }

    public static void glViewport(int x, int y, int width, int height) {
        if (width < 0 || height < 0) {
            recordError(GL_INVALID_VALUE);
            return;
        }
        synchronized (VIEWPORT) {
            VIEWPORT[0] = x;
            VIEWPORT[1] = y;
            VIEWPORT[2] = width;
            VIEWPORT[3] = height;
        }
        GlMetalBackend.viewport(x, y, width, height);
    }

    public static void glHint(int target, int mode) {
        if (mode != GL_DONT_CARE && mode != GL_FASTEST && mode != GL_NICEST) {
            recordError(GL_INVALID_ENUM);
        }
    }

    public static void glClear(int mask) {
        GlMetalBackend.clearFramebuffer(drawFramebuffer, mask);
    }

    public static void glClearColor(float red, float green, float blue, float alpha) {
        GlMetalBackend.clearColor(red, green, blue, alpha);
    }

    public static void glClearDepth(double depth) {
        GlMetalBackend.clearDepth(depth);
    }

    public static void glClearStencil(int s) {
        GlMetalBackend.clearStencil(s);
    }

    public static void glBlendFunc(int sfactor, int dfactor) {
        GlMetalBackend.blendFunc(sfactor, dfactor);
    }

    public static void glDepthMask(boolean flag) {
        GlMetalBackend.depthMask(flag);
    }

    public static void glDepthFunc(int func) {
        GlMetalBackend.depthFunc(func);
    }

    public static void glDepthRange(double zNear, double zFar) {
    }

    public static void glColorMask(boolean red, boolean green, boolean blue, boolean alpha) {
        GlMetalBackend.colorMask(red, green, blue, alpha);
    }

    public static void glCullFace(int mode) {
        GlMetalBackend.cullFace(mode);
    }

    public static void glFrontFace(int dir) {
        GlMetalBackend.frontFace(dir);
    }

    public static void glPolygonMode(int face, int mode) {
    }

    public static void glPolygonOffset(float factor, float units) {
        GlMetalBackend.polygonOffset(factor, units);
    }

    public static void glLineWidth(float width) {
    }

    public static void glPointSize(float size) {
    }

    public static void glStencilFunc(int func, int ref, int mask) {
        GlMetalBackend.stencilFunc(func, ref, mask);
    }

    public static void glStencilOp(int sfail, int dpfail, int dppass) {
        GlMetalBackend.stencilOp(sfail, dpfail, dppass);
    }

    public static void glStencilMask(int mask) {
        GlMetalBackend.stencilMask(mask);
    }

    public static void glLogicOp(int opcode) {
    }

    public static void glFlush() {
    }

    public static void glFinish() {
        GlMetalBackend.syncGpu();
    }

    public static void glPixelStorei(int pname, int param) {
    }

    public static void glReadBuffer(int src) {
    }

    public static void glDrawBuffer(int buf) {
    }

    public static void glReadPixels(int x, int y, int width, int height, int format, int type, ByteBuffer pixels) {
        if (pixels == null || width <= 0 || height <= 0 || pixels.remaining() <= 0) return;
        if (pixels.isDirect()) {
            GlMetalBackend.readPixels(readFramebuffer, x, y, width, height, format, type, MemoryUtil.memAddress(pixels), pixels.remaining());
        } else {
            ByteBuffer tmp = MemoryUtil.memAlloc(pixels.remaining());
            try {
                if (GlMetalBackend.readPixels(readFramebuffer, x, y, width, height, format, type, MemoryUtil.memAddress(tmp), tmp.remaining())) {
                    pixels.duplicate().put(tmp);
                }
            } finally {
                MemoryUtil.memFree(tmp);
            }
        }
    }

    public static void glReadPixels(int x, int y, int width, int height, int format, int type, long pixels) {
        if (pixels == 0L || width <= 0 || height <= 0) return;
        int estBytes = Math.max(0, width) * Math.max(0, height) * 16;
        GlMetalBackend.readPixels(readFramebuffer, x, y, width, height, format, type, pixels, estBytes);
    }

    public static void glReadPixels(int x, int y, int width, int height, int format, int type, IntBuffer pixels) {
        if (pixels == null || width <= 0 || height <= 0 || pixels.remaining() <= 0) return;
        int bytes = pixels.remaining() * 4;
        if (pixels.isDirect()) {
            GlMetalBackend.readPixels(readFramebuffer, x, y, width, height, format, type, MemoryUtil.memAddress(pixels), bytes);
        } else {
            ByteBuffer tmp = MemoryUtil.memAlloc(bytes);
            try {
                if (GlMetalBackend.readPixels(readFramebuffer, x, y, width, height, format, type, MemoryUtil.memAddress(tmp), bytes)) {
                    tmp.order(ByteOrder.nativeOrder()).asIntBuffer().get(pixels.array(), pixels.arrayOffset() + pixels.position(), pixels.remaining());
                }
            } finally {
                MemoryUtil.memFree(tmp);
            }
        }
    }

    public static void glReadPixels(int x, int y, int width, int height, int format, int type, FloatBuffer pixels) {
        if (readFramebuffer > 0 && pixels != null && pixels.isDirect() && pixels.remaining() > 0) {
            if (GlMetalBackend.readPixels(readFramebuffer, x, y, width, height, format, type, MemoryUtil.memAddress(pixels), pixels.remaining() * 4)) {
                return;
            }
        }
        GlDepthReadback.readPixels(x, y, width, height, format, type, pixels);
    }

    public static void glDrawArrays(int mode, int first, int count) {
        GlMetalBackend.drawArrays(mode, first, count, 1, drawFramebuffer);
    }

    public static void glDrawElements(int mode, int count, int type, long indices) {
        GlMetalBackend.drawElements(mode, count, type, indices, 1, 0, drawFramebuffer);
    }

    public static void glDrawElements(int mode, int type, ByteBuffer indices) {
        if (indices == null) return;
        int idxBytes = (type == 0x1405) ? 4 : (type == 0x1403 ? 2 : 1);
        int count = indices.remaining() / idxBytes;
        GlMetalBackend.drawElementsClientBuffer(mode, count, type, indices, 1, 0, drawFramebuffer);
    }

    public static void glDrawElements(int mode, IntBuffer indices) {
        if (indices == null || !indices.hasRemaining()) return;
        ByteBuffer tmp = ByteBuffer.allocateDirect(indices.remaining() * Integer.BYTES).order(ByteOrder.nativeOrder());
        tmp.asIntBuffer().put(indices.duplicate());
        GlMetalBackend.drawElementsClientBuffer(mode, indices.remaining(), 0x1405, tmp, 1, 0, drawFramebuffer);
    }

    public static void glDrawRangeElements(int mode, int start, int end, int count, int type, long indices) {
        GlMultiDraw.drawRangeElements(mode, start, end, count, type, indices, 0);
    }

    public static void glMultiDrawArrays(int mode, long first, long count, int drawcount) {
        GlMultiDraw.arrays(mode, first, count, drawcount);
    }

    public static void glMultiDrawArrays(int mode, IntBuffer first, IntBuffer count) {
        GlMultiDraw.arrays(mode, first, count);
    }

    public static void glMultiDrawArrays(int mode, int[] first, int[] count) {
        GlMultiDraw.arrays(mode, first, count);
    }

    public static void glMultiDrawElements(int mode, long count, int type, long indices, int drawcount) {
        GlMultiDraw.elements(mode, count, type, indices, drawcount, 0L);
    }

    public static void glMultiDrawElements(int mode, IntBuffer count, int type, PointerBuffer indices) {
        GlMultiDraw.elements(mode, count, type, indices, null);
    }

    public static void glMultiDrawElements(int mode, int[] count, int type, PointerBuffer indices) {
        GlMultiDraw.elements(mode, count, type, indices, null);
    }

    public static void glMultiDrawElementsBaseVertex(int mode, long count, int type, long indices, int drawcount, long basevertex) {
        GlMultiDraw.elements(mode, count, type, indices, drawcount, basevertex);
    }

    public static void glMultiDrawElementsBaseVertex(int mode, IntBuffer count, int type, PointerBuffer indices, IntBuffer basevertex) {
        GlMultiDraw.elements(mode, count, type, indices, basevertex);
    }

    public static void glMultiDrawElementsBaseVertex(int mode, int[] count, int type, PointerBuffer indices, int[] basevertex) {
        GlMultiDraw.elements(mode, count, type, indices, basevertex);
    }

    // ---- GL11 / GL12 / GL13 textures ----

    public static int glGenTextures() {
        int id = NEXT_TEXTURE.getAndIncrement();
        KNOWN_TEXTURES.add(id);
        return id;
    }

    public static void glGenTextures(int[] textures) {
        if (textures != null) {
            for (int i = 0; i < textures.length; i++) {
                textures[i] = glGenTextures();
            }
        }
    }

    public static void glGenTextures(IntBuffer textures) {
        if (textures != null) {
            for (int i = textures.position(); i < textures.limit(); i++) {
                textures.put(i, glGenTextures());
            }
        }
    }

    public static void glDeleteTextures(int texture) {
        if (texture == 0) {
            return;
        }
        KNOWN_TEXTURES.remove(texture);
        GlCompute.deleted(texture);
        GlMetalBackend.deleteTexture(texture);
    }

    public static void glDeleteTextures(int[] textures) {
        if (textures != null) {
            for (int texture : textures) {
                glDeleteTextures(texture);
            }
        }
    }

    public static void glDeleteTextures(IntBuffer textures) {
        if (textures != null) {
            for (int i = textures.position(); i < textures.limit(); i++) {
                glDeleteTextures(textures.get(i));
            }
        }
    }

    public static void glBindTexture(int target, int texture) {
        GlMetalBackend.bindTexture(target, texture);
    }

    public static void glActiveTexture(int texture) {
        GlMetalBackend.activeTexture(texture);
    }

    public static void glTexParameteri(int target, int pname, int param) {
        GlMetalBackend.texParameteri(target, pname, param);
    }

    public static void glTexParameterf(int target, int pname, float param) {
        GlMetalBackend.texParameteri(target, pname, Math.round(param));
    }

    public static void glTexParameteriv(int target, int pname, int[] params) {
    }

    public static void glTexParameteriv(int target, int pname, IntBuffer params) {
    }

    public static int glGetTexParameteri(int target, int pname) {
        return 0;
    }

    public static int glGetTexLevelParameteri(int target, int level, int pname) {
        return 0;
    }

    public static void glTexImage2D(int target, int level, int internalformat, int width, int height, int border, int format, int type, ByteBuffer pixels) {
        GlMetalBackend.texImage2D(target, level, internalformat, width, height, format, type, pixels);
    }

    public static void glTexImage2D(int target, int level, int internalformat, int width, int height, int border, int format, int type, IntBuffer pixels) {
        GlMetalBackend.texImage2D(target, level, internalformat, width, height, format, type, pixels);
    }

    public static void glTexImage2D(int target, int level, int internalformat, int width, int height, int border, int format, int type, FloatBuffer pixels) {
        GlMetalBackend.texImage2D(target, level, internalformat, width, height, format, type, pixels);
    }

    public static void glTexImage2D(int target, int level, int internalformat, int width, int height, int border, int format, int type, long pixels) {
        int pbo = BOUND_BUFFERS.getOrDefault(0x88EC, 0); // GL_PIXEL_UNPACK_BUFFER
        if (pbo > 0) {
            ByteBuffer view = getBufferDataView(0x88EC, pixels, Math.max(0L, BUFFER_SIZES.getOrDefault(pbo, 0L) - Math.max(0L, pixels)));
            GlMetalBackend.texImage2D(target, level, internalformat, width, height, format, type, view);
            return;
        }
        GlMetalBackend.texImage2D(target, level, internalformat, width, height, format, type, pixels);
    }

    public static void glTexSubImage2D(int target, int level, int xoffset, int yoffset, int width, int height, int format, int type, ByteBuffer pixels) {
        GlMetalBackend.texSubImage2D(target, level, xoffset, yoffset, width, height, format, type, pixels);
    }

    public static void glTexSubImage2D(int target, int level, int xoffset, int yoffset, int width, int height, int format, int type, IntBuffer pixels) {
        GlMetalBackend.texSubImage2D(target, level, xoffset, yoffset, width, height, format, type, pixels);
    }

    public static void glTexSubImage2D(int target, int level, int xoffset, int yoffset, int width, int height, int format, int type, FloatBuffer pixels) {
        GlMetalBackend.texSubImage2D(target, level, xoffset, yoffset, width, height, format, type, pixels);
    }

    public static void glTexSubImage2D(int target, int level, int xoffset, int yoffset, int width, int height, int format, int type, long pixels) {
        int pbo = BOUND_BUFFERS.getOrDefault(0x88EC, 0); // GL_PIXEL_UNPACK_BUFFER
        if (pbo > 0) {
            ByteBuffer view = getBufferDataView(0x88EC, pixels, Math.max(0L, BUFFER_SIZES.getOrDefault(pbo, 0L) - Math.max(0L, pixels)));
            GlMetalBackend.texSubImage2D(target, level, xoffset, yoffset, width, height, format, type, view);
            return;
        }
        GlMetalBackend.texSubImage2D(target, level, xoffset, yoffset, width, height, format, type, pixels);
    }

    public static void glTexImage3D(int target, int level, int internalformat, int width, int height, int depth, int border, int format, int type, ByteBuffer pixels) {
        GlMetalBackend.texImage3D(target, level, internalformat, width, height, depth, format, type, pixels);
    }

    public static void glTexImage3D(int target, int level, int internalformat, int width, int height, int depth, int border, int format, int type, long pixels) {
        int pbo = BOUND_BUFFERS.getOrDefault(0x88EC, 0); // GL_PIXEL_UNPACK_BUFFER
        if (pbo > 0) {
            ByteBuffer view = getBufferDataView(0x88EC, pixels, Math.max(0L, BUFFER_SIZES.getOrDefault(pbo, 0L) - Math.max(0L, pixels)));
            GlMetalBackend.texImage3D(target, level, internalformat, width, height, depth, format, type, view);
            return;
        }
        GlMetalBackend.texImage3D(target, level, internalformat, width, height, depth, format, type, pixels);
    }

    public static void glTexSubImage3D(int target, int level, int xoffset, int yoffset, int zoffset, int width, int height, int depth, int format, int type, ByteBuffer pixels) {
        GlMetalBackend.texSubImage3D(target, level, xoffset, yoffset, zoffset, width, height, depth, format, type, pixels);
    }

    public static void glTexSubImage3D(int target, int level, int xoffset, int yoffset, int zoffset, int width, int height, int depth, int format, int type, int[] pixels) {
        GlMetalBackend.texSubImage3D(target, level, xoffset, yoffset, zoffset, width, height, depth, format, type, pixels);
    }

    public static void glTexSubImage3D(int target, int level, int xoffset, int yoffset, int zoffset, int width, int height, int depth, int format, int type, long pixels) {
        int pbo = BOUND_BUFFERS.getOrDefault(0x88EC, 0); // GL_PIXEL_UNPACK_BUFFER
        if (pbo > 0) {
            ByteBuffer view = getBufferDataView(0x88EC, pixels, Math.max(0L, BUFFER_SIZES.getOrDefault(pbo, 0L) - Math.max(0L, pixels)));
            GlMetalBackend.texSubImage3D(target, level, xoffset, yoffset, zoffset, width, height, depth, format, type, view);
            return;
        }
        GlMetalBackend.texSubImage3D(target, level, xoffset, yoffset, zoffset, width, height, depth, format, type, pixels);
    }

    public static void glCopyTexSubImage2D(int target, int level, int xoffset, int yoffset, int x, int y, int width, int height) {
        GlMetalBackend.copyTexSubImage2D(readFramebuffer, target, level, xoffset, yoffset, x, y, width, height);
    }

    public static void glGetTexImage(int target, int level, int format, int type, ByteBuffer pixels) {
        if (pixels == null || pixels.remaining() <= 0) return;
        if (pixels.isDirect()) {
            GlMetalBackend.getTexImage(target, level, format, type, MemoryUtil.memAddress(pixels), pixels.remaining());
        } else {
            ByteBuffer tmp = MemoryUtil.memAlloc(pixels.remaining());
            try {
                if (GlMetalBackend.getTexImage(target, level, format, type, MemoryUtil.memAddress(tmp), tmp.remaining())) {
                    pixels.duplicate().put(tmp);
                }
            } finally {
                MemoryUtil.memFree(tmp);
            }
        }
    }

    public static void glGetTexImage(int target, int level, int format, int type, IntBuffer pixels) {
        if (pixels == null || pixels.remaining() <= 0) return;
        int bytes = pixels.remaining() * 4;
        if (pixels.isDirect()) {
            GlMetalBackend.getTexImage(target, level, format, type, MemoryUtil.memAddress(pixels), bytes);
        } else {
            ByteBuffer tmp = MemoryUtil.memAlloc(bytes);
            try {
                if (GlMetalBackend.getTexImage(target, level, format, type, MemoryUtil.memAddress(tmp), bytes)) {
                    tmp.order(ByteOrder.nativeOrder()).asIntBuffer().get(pixels.array(), pixels.arrayOffset() + pixels.position(), pixels.remaining());
                }
            } finally {
                MemoryUtil.memFree(tmp);
            }
        }
    }

    public static void glGetTexImage(int target, int level, int format, int type, long pixels) {
        if (pixels == 0L) return;
        GlMetalBackend.getTexImage(target, level, format, type, pixels, 64 * 1024 * 1024);
    }

    public static boolean glIsTexture(int texture) {
        return isKnownTexture(texture);
    }

    // ---- GL14 blending ----

    public static void glBlendFuncSeparate(int sfactorRGB, int dfactorRGB, int sfactorAlpha, int dfactorAlpha) {
        GlMetalBackend.blendFuncSeparate(sfactorRGB, dfactorRGB, sfactorAlpha, dfactorAlpha);
    }

    public static void glBlendEquation(int mode) {
        GlMetalBackend.blendEquation(mode);
    }

    public static void glBlendEquationSeparate(int modeRGB, int modeAlpha) {
        GlMetalBackend.blendEquation(modeRGB);
    }

    public static void glBlendColor(float red, float green, float blue, float alpha) {
    }

    // ---- GL15 buffers + mapped buffer tracking ----

    public static int glGenBuffers() {
        return NEXT_BUFFER.getAndIncrement();
    }

    public static void glGenBuffers(int[] buffers) {
        if (buffers != null) {
            for (int i = 0; i < buffers.length; i++) {
                buffers[i] = NEXT_BUFFER.getAndIncrement();
            }
        }
    }

    public static void glGenBuffers(IntBuffer buffers) {
        if (buffers != null) {
            for (int i = buffers.position(); i < buffers.limit(); i++) {
                buffers.put(i, NEXT_BUFFER.getAndIncrement());
            }
        }
    }

    public static void glBindBuffer(int target, int buffer) {
        if (buffer == 0) {
            BOUND_BUFFERS.remove(target);
        } else {
            BOUND_BUFFERS.put(target, buffer);
        }
        if (target == 0x8893) { // GL_ELEMENT_ARRAY_BUFFER
            GlMetalBackend.bindElementArrayBuffer(buffer);
        } else if (target == 0x8C8E && DIAG_TF_BIND_BUF_LOGS.getAndIncrement() < 4) { // GL_TRANSFORM_FEEDBACK_BUFFER
            LOGGER.info("[MetalMC-GL] glBindBuffer(GL_TRANSFORM_FEEDBACK_BUFFER, buf={}, caller={})",
                buffer, firstExternalCaller());
        }
    }

    public static void glDeleteBuffers(int buffer) {
        if (buffer == 0) {
            return;
        }
        BUFFER_SIZES.remove(buffer);
        BUFFER_DATA.remove(buffer);
        MAPPED_BUFFERS.remove(buffer);
        BOUND_BUFFERS.values().removeIf(v -> v == buffer);
        GlMetalBackend.deleteBuffer(buffer);
    }

    public static void glDeleteBuffers(int[] buffers) {
        if (buffers != null) {
            for (int b : buffers) {
                glDeleteBuffers(b);
            }
        }
    }

    public static void glDeleteBuffers(IntBuffer buffers) {
        if (buffers != null) {
            for (int i = buffers.position(); i < buffers.limit(); i++) {
                glDeleteBuffers(buffers.get(i));
            }
        }
    }

    public static boolean glIsBuffer(int buffer) {
        return buffer != 0 && BUFFER_SIZES.containsKey(buffer);
    }

    public static void glBufferData(int target, long size, int usage) {
        Integer buffer = BOUND_BUFFERS.get(target);
        if ((target == 0x8C8E || buffer == null || buffer == 0) && DIAG_TF_BUF_DATA_LOGS.getAndIncrement() < 8) {
            LOGGER.info("[MetalMC-GL] glBufferData(target=0x{}, buf={}, size={}, usage=0x{}, caller={})",
                Integer.toHexString(target), buffer, size, Integer.toHexString(usage), firstExternalCaller());
        }
        if (buffer != null) {
            long safeSize = Math.max(0L, Math.min(size, MAX_TRACKED_BUFFER_BYTES));
            BUFFER_SIZES.put(buffer, safeSize);
            BUFFER_DATA.remove(buffer);
            MAPPED_BUFFERS.remove(buffer);
            GlMetalBackend.uploadBufferData(buffer, safeSize);
        }
    }

    public static void glBufferData(int target, ByteBuffer data, int usage) {
        Integer buffer = BOUND_BUFFERS.get(target);
        if (buffer != null) {
            int size = data == null ? 0 : Math.min(data.remaining(), MAX_TRACKED_BUFFER_BYTES);
            BUFFER_SIZES.put(buffer, (long) size);
            MAPPED_BUFFERS.remove(buffer);
            if (size == 0) {
                BUFFER_DATA.remove(buffer);
                GlMetalBackend.uploadBufferData(buffer, 0L);
            } else {
                ByteBuffer backing = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder());
                ByteBuffer src = data.duplicate();
                src.limit(src.position() + size);
                backing.put(src);
                backing.clear();
                BUFFER_DATA.put(buffer, backing);
                GlMetalBackend.uploadBufferData(buffer, backing);
            }
        }
    }

    public static void glBufferData(int target, ShortBuffer data, int usage) {
        Integer buffer = BOUND_BUFFERS.get(target);
        if (buffer != null) {
            int elems = data == null ? 0 : Math.min(data.remaining(), MAX_TRACKED_BUFFER_BYTES / Short.BYTES);
            int size = elems * Short.BYTES;
            BUFFER_SIZES.put(buffer, (long) size);
            MAPPED_BUFFERS.remove(buffer);
            if (size == 0) {
                BUFFER_DATA.remove(buffer);
            } else {
                ByteBuffer backing = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder());
                ShortBuffer src = data.duplicate();
                src.limit(src.position() + elems);
                backing.asShortBuffer().put(src);
                BUFFER_DATA.put(buffer, backing);
                GlMetalBackend.uploadBufferData(buffer, backing);
            }
        }
    }

    public static void glBufferData(int target, IntBuffer data, int usage) {
        Integer buffer = BOUND_BUFFERS.get(target);
        if (buffer != null) {
            int elems = data == null ? 0 : Math.min(data.remaining(), MAX_TRACKED_BUFFER_BYTES / Integer.BYTES);
            int size = elems * Integer.BYTES;
            BUFFER_SIZES.put(buffer, (long) size);
            MAPPED_BUFFERS.remove(buffer);
            if (size == 0) {
                BUFFER_DATA.remove(buffer);
                GlMetalBackend.uploadBufferData(buffer, 0L);
            } else {
                ByteBuffer backing = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder());
                IntBuffer src = data.duplicate();
                src.limit(src.position() + elems);
                backing.asIntBuffer().put(src);
                BUFFER_DATA.put(buffer, backing);
                GlMetalBackend.uploadBufferData(buffer, backing);
            }
        }
    }

    public static void glBufferData(int target, FloatBuffer data, int usage) {
        Integer buffer = BOUND_BUFFERS.get(target);
        if (buffer != null) {
            int elems = data == null ? 0 : Math.min(data.remaining(), MAX_TRACKED_BUFFER_BYTES / Float.BYTES);
            int size = elems * Float.BYTES;
            BUFFER_SIZES.put(buffer, (long) size);
            MAPPED_BUFFERS.remove(buffer);
            if (size == 0) {
                BUFFER_DATA.remove(buffer);
                GlMetalBackend.uploadBufferData(buffer, 0L);
            } else {
                ByteBuffer backing = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder());
                FloatBuffer src = data.duplicate();
                src.limit(src.position() + elems);
                backing.asFloatBuffer().put(src);
                BUFFER_DATA.put(buffer, backing);
                GlMetalBackend.uploadBufferData(buffer, backing);
            }
        }
    }

    public static void glBufferData(int target, DoubleBuffer data, int usage) {
        Integer buffer = BOUND_BUFFERS.get(target);
        if (buffer != null) {
            int elems = data == null ? 0 : Math.min(data.remaining(), MAX_TRACKED_BUFFER_BYTES / Double.BYTES);
            int size = elems * Double.BYTES;
            BUFFER_SIZES.put(buffer, (long) size);
            MAPPED_BUFFERS.remove(buffer);
            if (size == 0) {
                BUFFER_DATA.remove(buffer);
            } else {
                ByteBuffer backing = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder());
                DoubleBuffer src = data.duplicate();
                src.limit(src.position() + elems);
                backing.asDoubleBuffer().put(src);
                BUFFER_DATA.put(buffer, backing);
            }
        }
    }

    public static void glBufferData(int target, LongBuffer data, int usage) {
        Integer buffer = BOUND_BUFFERS.get(target);
        if (buffer != null) {
            int elems = data == null ? 0 : Math.min(data.remaining(), MAX_TRACKED_BUFFER_BYTES / Long.BYTES);
            int size = elems * Long.BYTES;
            BUFFER_SIZES.put(buffer, (long) size);
            MAPPED_BUFFERS.remove(buffer);
            if (size == 0) {
                BUFFER_DATA.remove(buffer);
            } else {
                ByteBuffer backing = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder());
                LongBuffer src = data.duplicate();
                src.limit(src.position() + elems);
                backing.asLongBuffer().put(src);
                BUFFER_DATA.put(buffer, backing);
            }
        }
    }

    public static void glBufferData(int target, float[] data, int usage) {
        glBufferData(target, data == null ? null : FloatBuffer.wrap(data), usage);
    }

    public static void glBufferData(int target, int[] data, int usage) {
        glBufferData(target, data == null ? null : IntBuffer.wrap(data), usage);
    }

    public static void glBufferSubData(int target, long offset, ByteBuffer data) {
        Integer buffer = BOUND_BUFFERS.get(target);
        if (buffer == null || data == null || !data.hasRemaining() || offset < 0L || offset >= MAX_TRACKED_BUFFER_BYTES) {
            return;
        }
        int copyBytes = (int) Math.min(data.remaining(), MAX_TRACKED_BUFFER_BYTES - offset);
        int end = (int) (offset + copyBytes);
        long trackedSize = BUFFER_SIZES.merge(buffer, (long) end, Math::max);
        int required = (int) Math.min(Math.max(trackedSize, end), MAX_TRACKED_BUFFER_BYTES);
        ByteBuffer backing = ensureBufferData(buffer, required, null);
        ByteBuffer dup = backing.duplicate().order(ByteOrder.nativeOrder());
        dup.position((int) offset);
        ByteBuffer src = data.duplicate();
        src.limit(src.position() + copyBytes);
        dup.put(src);
        GlMetalBackend.uploadBufferSubData(buffer, offset, data);
    }

    public static void glBufferSubData(int target, long offset, IntBuffer data) {
        Integer buffer = BOUND_BUFFERS.get(target);
        if (buffer == null || data == null || !data.hasRemaining() || offset < 0L || offset >= MAX_TRACKED_BUFFER_BYTES) {
            return;
        }
        int elems = (int) Math.min(data.remaining(), (MAX_TRACKED_BUFFER_BYTES - offset) / Integer.BYTES);
        if (elems <= 0) {
            return;
        }
        int end = (int) (offset + (long) elems * Integer.BYTES);
        long trackedSize = BUFFER_SIZES.merge(buffer, (long) end, Math::max);
        int required = (int) Math.min(Math.max(trackedSize, end), MAX_TRACKED_BUFFER_BYTES);
        ByteBuffer backing = ensureBufferData(buffer, required, null);
        ByteBuffer dup = backing.duplicate().order(ByteOrder.nativeOrder());
        dup.position((int) offset);
        IntBuffer src = data.duplicate();
        src.limit(src.position() + elems);
        dup.asIntBuffer().put(src);
        GlMetalBackend.uploadBufferSubData(buffer, offset, data);
    }

    public static void glBufferSubData(int target, long offset, FloatBuffer data) {
        Integer buffer = BOUND_BUFFERS.get(target);
        if (buffer == null || data == null || !data.hasRemaining() || offset < 0L || offset >= MAX_TRACKED_BUFFER_BYTES) {
            return;
        }
        int elems = (int) Math.min(data.remaining(), (MAX_TRACKED_BUFFER_BYTES - offset) / Float.BYTES);
        if (elems <= 0) {
            return;
        }
        int end = (int) (offset + (long) elems * Float.BYTES);
        long trackedSize = BUFFER_SIZES.merge(buffer, (long) end, Math::max);
        int required = (int) Math.min(Math.max(trackedSize, end), MAX_TRACKED_BUFFER_BYTES);
        ByteBuffer backing = ensureBufferData(buffer, required, null);
        ByteBuffer dup = backing.duplicate().order(ByteOrder.nativeOrder());
        dup.position((int) offset);
        FloatBuffer src = data.duplicate();
        src.limit(src.position() + elems);
        dup.asFloatBuffer().put(src);
        GlMetalBackend.uploadBufferSubData(buffer, offset, data);
    }

    public static ByteBuffer glMapBuffer(int target, int access) {
        return glMapBuffer(target, access, null);
    }

    public static ByteBuffer glMapBuffer(int target, int access, ByteBuffer oldBuffer) {
        Integer buffer = BOUND_BUFFERS.get(target);
        long size = buffer == null ? 0L : BUFFER_SIZES.getOrDefault(buffer, 0L);
        int cap = (int) Math.max(0L, Math.min(size, MAX_TRACKED_BUFFER_BYTES));
        ByteBuffer backing = ensureBufferData(buffer, cap, oldBuffer);
        if (buffer != null) {
            MAPPED_BUFFERS.add(buffer);
        }
        ByteBuffer view = backing.duplicate().order(ByteOrder.nativeOrder());
        view.clear().limit(cap);
        return view;
    }

    public static ByteBuffer glMapBuffer(int target, int access, long length, ByteBuffer oldBuffer) {
        Integer buffer = BOUND_BUFFERS.get(target);
        int cap = (int) Math.max(0L, Math.min(length, MAX_TRACKED_BUFFER_BYTES));
        if (buffer != null) {
            BUFFER_SIZES.put(buffer, (long) cap);
        }
        ByteBuffer backing = ensureBufferData(buffer, cap, oldBuffer);
        if (buffer != null) {
            MAPPED_BUFFERS.add(buffer);
        }
        ByteBuffer view = backing.duplicate().order(ByteOrder.nativeOrder());
        view.clear().limit(cap);
        return view;
    }

    public static ByteBuffer glMapBufferRange(int target, long offset, long length, int access) {
        return glMapBufferRange(target, offset, length, access, null);
    }

    public static ByteBuffer glMapBufferRange(int target, long offset, long length, int access, ByteBuffer oldBuffer) {
        Integer buffer = BOUND_BUFFERS.get(target);
        int safeLen = (int) Math.max(0L, Math.min(length, MAX_TRACKED_BUFFER_BYTES));
        long required = Math.min(Math.max(0L, offset) + safeLen, MAX_TRACKED_BUFFER_BYTES);
        if (buffer != null) {
            BUFFER_SIZES.merge(buffer, required, Math::max);
        }
        ByteBuffer backing = ensureBufferData(buffer, (int) required, oldBuffer);
        if (buffer != null) {
            MAPPED_BUFFERS.add(buffer);
        }
        int start = (int) Math.max(0L, Math.min(offset, backing.capacity()));
        int end = (int) Math.min(backing.capacity(), start + safeLen);
        ByteBuffer slice = backing.duplicate().order(ByteOrder.nativeOrder());
        slice.position(start).limit(end);
        return slice.slice().order(ByteOrder.nativeOrder());
    }

    public static boolean glUnmapBuffer(int target) {
        Integer buffer = BOUND_BUFFERS.get(target);
        if (buffer != null) {
            MAPPED_BUFFERS.remove(buffer);
            ByteBuffer backing = BUFFER_DATA.get(buffer);
            if (backing != null) {
                ByteBuffer view = backing.duplicate();
                view.clear();
                GlMetalBackend.uploadBufferData(buffer, view);
            }
        }
        return true;
    }

    public static void glFlushMappedBufferRange(int target, long offset, long length) {
        Integer buffer = BOUND_BUFFERS.get(target);
        if (buffer != null && offset >= 0 && length > 0) {
            ByteBuffer backing = BUFFER_DATA.get(buffer);
            if (backing != null && offset < backing.capacity()) {
                int len = (int) Math.min(length, backing.capacity() - offset);
                ByteBuffer view = backing.duplicate();
                view.position((int) offset).limit((int) offset + len);
                GlMetalBackend.uploadBufferSubData(buffer, offset, view);
            }
        }
    }

    public static int glGetBufferParameteri(int target, int pname) {
        Integer buffer = BOUND_BUFFERS.get(target);
        if (buffer == null) {
            return 0;
        }
        if (pname == GL_BUFFER_SIZE) {
            return (int) Math.min(Integer.MAX_VALUE, BUFFER_SIZES.getOrDefault(buffer, 0L));
        }
        if (pname == GL_BUFFER_MAPPED) {
            return MAPPED_BUFFERS.contains(buffer) ? 1 : 0;
        }
        return 0;
    }

    public static long glGetBufferParameteri64(int target, int pname) {
        Integer buffer = BOUND_BUFFERS.get(target);
        if (buffer == null) {
            return 0L;
        }
        if (pname == GL_BUFFER_SIZE) {
            return BUFFER_SIZES.getOrDefault(buffer, 0L);
        }
        if (pname == GL_BUFFER_MAPPED) {
            return MAPPED_BUFFERS.contains(buffer) ? 1L : 0L;
        }
        return 0L;
    }

    public static void glGetBufferParameteriv(int target, int pname, IntBuffer params) {
        if (params != null && params.hasRemaining()) {
            params.put(params.position(), glGetBufferParameteri(target, pname));
        }
    }

    public static void glGetBufferSubData(int target, long offset, ByteBuffer data) {
        if (data == null || !data.hasRemaining()) {
            return;
        }
        Integer buffer = BOUND_BUFFERS.get(target);
        if (buffer != null && com.metalmc.render.MRenderSystem.isInitialized()) {
            GlMetalBackend.readBufferSubData(buffer, offset, data);
            return;
        }
        ByteBuffer dst = data.duplicate();
        ByteBuffer backing = buffer == null ? null : BUFFER_DATA.get(buffer);
        if (backing != null && offset >= 0 && offset < backing.capacity()) {
            int count = (int) Math.min(dst.remaining(), backing.capacity() - offset);
            ByteBuffer src = backing.duplicate();
            src.position((int) offset).limit((int) offset + count);
            dst.put(src);
        }
        while (dst.hasRemaining()) {
            dst.put((byte) 0);
        }
    }

    public static void glCopyBufferSubData(int readTarget, int writeTarget, long readOffset, long writeOffset, long size) {
        Integer srcBuf = BOUND_BUFFERS.get(readTarget);
        Integer dstBuf = BOUND_BUFFERS.get(writeTarget);
        if (srcBuf != null && dstBuf != null && size > 0) {
            GlMetalBackend.copyBufferSubData(srcBuf, dstBuf, readOffset, writeOffset, size);
        }
    }

    private static ByteBuffer ensureBufferData(Integer buffer, int capacity, ByteBuffer reusable) {
        int safeCap = Math.max(0, Math.min(capacity, MAX_TRACKED_BUFFER_BYTES));
        ByteBuffer existing = buffer == null ? null : BUFFER_DATA.get(buffer);
        if (existing != null && existing.capacity() >= safeCap) {
            return existing;
        }
        ByteBuffer allocated;
        if (existing == null && reusable != null && reusable.isDirect() && reusable.capacity() >= safeCap) {
            allocated = reusable.order(ByteOrder.nativeOrder());
        } else {
            allocated = ByteBuffer.allocateDirect(safeCap).order(ByteOrder.nativeOrder());
        }
        if (existing != null && existing.capacity() > 0 && safeCap > 0) {
            ByteBuffer src = existing.duplicate();
            src.clear().limit(Math.min(existing.capacity(), safeCap));
            ByteBuffer dst = allocated.duplicate();
            dst.clear();
            dst.put(src);
        }
        if (buffer != null) {
            BUFFER_DATA.put(buffer, allocated);
        }
        return allocated;
    }

    // ---- GL15 queries ----

    public static int glGenQueries() {
        return NEXT_QUERY.getAndIncrement();
    }

    public static void glDeleteQueries(int id) {
    }

    public static void glBeginQuery(int target, int id) {
    }

    public static void glEndQuery(int target) {
    }

    public static int glGetQueryObjecti(int id, int pname) {
        return 0;
    }

    public static long glGetQueryObjecti64(int id, int pname) {
        return 0L;
    }

    public static int glGetQueryObjectui(int id, int pname) {
        return 0;
    }

    public static long glGetQueryObjectui64(int id, int pname) {
        return 0L;
    }

    // ---- GL20 shaders, programs, uniforms, attribs ----

    public static int glCreateShader(int type) {
        return GlProgramRuntime.createShader(type);
    }

    public static void glDeleteShader(int shader) {
        GlProgramRuntime.deleteShader(shader);
    }

    public static boolean glIsShader(int shader) {
        return GlProgramRuntime.isShader(shader);
    }

    public static void glShaderSource(int shader, CharSequence string) {
        GlProgramRuntime.shaderSource(shader, string);
    }

    public static void glShaderSource(int shader, CharSequence[] strings) {
        GlProgramRuntime.shaderSource(shader, strings);
    }

    public static String glGetShaderSource(int shader) {
        return GlProgramRuntime.getShaderSource(shader, Integer.MAX_VALUE);
    }

    public static String glGetShaderSource(int shader, int bufSize) {
        return GlProgramRuntime.getShaderSource(shader, bufSize);
    }

    public static void glCompileShader(int shader) {
        GlProgramRuntime.compileShader(shader);
    }

    public static int glGetShaderi(int shader, int pname) {
        return GlProgramRuntime.getShaderi(shader, pname);
    }

    public static String glGetShaderInfoLog(int shader) {
        return GlProgramRuntime.getShaderInfoLog(shader, Integer.MAX_VALUE);
    }

    public static String glGetShaderInfoLog(int shader, int maxLength) {
        return GlProgramRuntime.getShaderInfoLog(shader, maxLength);
    }

    public static int glCreateProgram() {
        return GlProgramRuntime.createProgram();
    }

    public static void glDeleteProgram(int program) {
        GlProgramRuntime.deleteProgram(program);
    }

    public static boolean glIsProgram(int program) {
        return GlProgramRuntime.isProgram(program);
    }

    public static void glAttachShader(int program, int shader) {
        GlProgramRuntime.attachShader(program, shader);
    }

    public static void glDetachShader(int program, int shader) {
        GlProgramRuntime.detachShader(program, shader);
    }

    public static void glGetAttachedShaders(int program, int[] count, int[] shaders) {
        IntBuffer countBuf = count == null ? null : IntBuffer.wrap(count);
        IntBuffer shaderBuf = shaders == null ? null : IntBuffer.wrap(shaders);
        int maxCount = shaders == null ? 0 : shaders.length;
        GlProgramRuntime.getAttachedShaders(program, maxCount, countBuf, shaderBuf);
    }

    public static void glGetAttachedShaders(int program, IntBuffer count, IntBuffer shaders) {
        int maxCount = shaders == null ? 0 : shaders.remaining();
        GlProgramRuntime.getAttachedShaders(program, maxCount, count, shaders);
    }

    public static void glLinkProgram(int program) {
        GlProgramRuntime.linkProgram(program);
    }

    public static void glValidateProgram(int program) {
        GlProgramRuntime.validateProgram(program);
    }

    public static void glUseProgram(int program) {
        GlProgramRuntime.useProgram(program);
    }

    public static int glGetProgrami(int program, int pname) {
        return GlProgramRuntime.getProgrami(program, pname);
    }

    public static String glGetProgramInfoLog(int program) {
        return GlProgramRuntime.getProgramInfoLog(program, Integer.MAX_VALUE);
    }

    public static String glGetProgramInfoLog(int program, int maxLength) {
        return GlProgramRuntime.getProgramInfoLog(program, maxLength);
    }

    public static int glGetUniformLocation(int program, CharSequence name) {
        return GlProgramRuntime.getUniformLocation(program, name);
    }

    public static int glGetAttribLocation(int program, CharSequence name) {
        return GlProgramRuntime.getAttribLocation(program, name);
    }

    public static void glBindAttribLocation(int program, int index, CharSequence name) {
        GlProgramRuntime.bindAttribLocation(program, index, name);
    }

    public static void glBindFragDataLocation(int program, int colorNumber, CharSequence name) {
        GlProgramRuntime.bindFragDataLocation(program, colorNumber, name);
    }

    public static int glGetFragDataLocation(int program, CharSequence name) {
        return GlProgramRuntime.getFragDataLocation(program, name);
    }

    public static int glGetUniformBlockIndex(int program, CharSequence uniformBlockName) {
        return GlCompatFunctions.getUniformBlockIndex(program, uniformBlockName);
    }

    public static void glUniformBlockBinding(int program, int uniformBlockIndex, int uniformBlockBinding) {
        GlCompatFunctions.uniformBlockBinding(program, uniformBlockIndex, uniformBlockBinding);
    }

    public static int glGetProgramInterfacei(int program, int programInterface, int pname) {
        return GlResources.query(program, programInterface, pname);
    }

    public static String glGetProgramResourceName(int program, int programInterface, int index) {
        return GlResources.name(program, programInterface, index);
    }

    public static String glGetProgramResourceName(int program, int programInterface, int index, int bufSize) {
        return GlResources.name(program, programInterface, index, bufSize);
    }

    public static void glGetProgramResourceiv(int program, int programInterface, int index, int[] props, int[] length, int[] params) {
        GlResources.properties(program, programInterface, index, props, length, params);
    }

    public static void glGetProgramResourceiv(int program, int programInterface, int index, IntBuffer props, IntBuffer length, IntBuffer params) {
        GlResources.properties(program, programInterface, index, props, length, params);
    }

    public static void glUniform1i(int location, int v0) {
        GlMetalBackend.uniform1i(location, v0);
    }

    public static void glUniform2i(int location, int v0, int v1) {
        GlMetalBackend.uniform2i(location, v0, v1);
    }

    public static void glUniform3i(int location, int v0, int v1, int v2) {
        GlMetalBackend.uniform3i(location, v0, v1, v2);
    }

    public static void glUniform4i(int location, int v0, int v1, int v2, int v3) {
        GlMetalBackend.uniform4i(location, v0, v1, v2, v3);
    }

    public static void glUniform1f(int location, float v0) {
        GlMetalBackend.uniform1f(location, v0);
    }

    public static void glUniform2f(int location, float v0, float v1) {
        GlMetalBackend.uniform2f(location, v0, v1);
    }

    public static void glUniform3f(int location, float v0, float v1, float v2) {
        GlMetalBackend.uniform3f(location, v0, v1, v2);
    }

    public static void glUniform4f(int location, float v0, float v1, float v2, float v3) {
        GlMetalBackend.uniform4f(location, v0, v1, v2, v3);
    }

    public static void glUniform1fv(int location, FloatBuffer value) {
        GlMetalBackend.uniform1fv(location, value);
    }

    public static void glUniform2fv(int location, FloatBuffer value) {
        GlMetalBackend.uniform2fv(location, value);
    }

    public static void glUniform3fv(int location, FloatBuffer value) {
        GlMetalBackend.uniform3fv(location, value);
    }

    public static void glUniform4fv(int location, FloatBuffer value) {
        GlMetalBackend.uniform4fv(location, value);
    }

    public static void glUniform1iv(int location, IntBuffer value) {
        GlMetalBackend.uniform1iv(location, value);
    }

    public static void glUniformMatrix3fv(int location, boolean transpose, FloatBuffer value) {
        GlMetalBackend.uniformMatrix3fv(location, transpose, value);
    }

    public static void glUniformMatrix3fv(int location, boolean transpose, float[] value) {
        GlMetalBackend.uniformMatrix3fv(location, transpose, value);
    }

    public static void glUniformMatrix4fv(int location, boolean transpose, FloatBuffer value) {
        GlMetalBackend.uniformMatrix4fv(location, transpose, value);
    }

    public static void glUniformMatrix4fv(int location, boolean transpose, float[] value) {
        GlMetalBackend.uniformMatrix4fv(location, transpose, value);
    }

    public static void glEnableVertexAttribArray(int index) {
        GlMetalBackend.enableVertexAttribArray(index);
    }

    public static void glDisableVertexAttribArray(int index) {
        GlMetalBackend.disableVertexAttribArray(index);
    }

    public static void glVertexAttribPointer(int index, int size, int type, boolean normalized, int stride, long pointer) {
        GlMetalBackend.vertexAttribPointer(index, size, type, normalized, stride, pointer, BOUND_BUFFERS.getOrDefault(0x8892, 0));
    }

    public static void glVertexAttribPointer(int index, int size, int type, boolean normalized, int stride, ByteBuffer pointer) {
        if (pointer != null && BOUND_BUFFERS.getOrDefault(0x8892, 0) == 0) {
            int scratch = 0x7F00_1000 + Math.max(0, Math.min(15, index));
            GlMetalBackend.uploadBufferData(scratch, pointer);
            GlMetalBackend.vertexAttribPointer(index, size, type, normalized, stride, 0L, scratch);
        } else {
            GlMetalBackend.vertexAttribPointer(index, size, type, normalized, stride, 0L, BOUND_BUFFERS.getOrDefault(0x8892, 0));
        }
    }

    public static void glVertexAttribIPointer(int index, int size, int type, int stride, long pointer) {
        GlMetalBackend.vertexAttribIPointer(index, size, type, stride, pointer, BOUND_BUFFERS.getOrDefault(0x8892, 0));
    }

    public static void glVertexAttribDivisor(int index, int divisor) {
        GlMetalBackend.vertexAttribDivisor(index, divisor);
    }

    public static void glDrawBuffers(int buf) {
        GlMetalBackend.setDrawBuffers(drawFramebuffer, new int[]{buf}, 1);
    }

    public static void glDrawBuffers(int[] bufs) {
        if (bufs != null && bufs.length > 0) {
            GlMetalBackend.setDrawBuffers(drawFramebuffer, bufs, bufs.length);
        }
    }

    public static void glDrawBuffers(IntBuffer bufs) {
        if (bufs != null && bufs.remaining() > 0) {
            int n = Math.min(8, bufs.remaining());
            int[] arr = new int[n];
            IntBuffer dup = bufs.duplicate();
            for (int i = 0; i < n; i++) {
                arr[i] = dup.get();
            }
            GlMetalBackend.setDrawBuffers(drawFramebuffer, arr, n);
        }
    }

    // ---- GL30 framebuffers, renderbuffers, VAOs ----

    public static int glGenFramebuffers() {
        return NEXT_FRAMEBUFFER.getAndIncrement();
    }

    public static void glGenFramebuffers(int[] framebuffers) {
        if (framebuffers != null) {
            for (int i = 0; i < framebuffers.length; i++) {
                framebuffers[i] = NEXT_FRAMEBUFFER.getAndIncrement();
            }
        }
    }

    public static void glGenFramebuffers(IntBuffer framebuffers) {
        if (framebuffers != null) {
            for (int i = framebuffers.position(); i < framebuffers.limit(); i++) {
                framebuffers.put(i, NEXT_FRAMEBUFFER.getAndIncrement());
            }
        }
    }

    public static void glDeleteFramebuffers(int framebuffer) {
        if (framebuffer == 0) {
            return;
        }
        if (drawFramebuffer == framebuffer) {
            drawFramebuffer = 0;
        }
        if (readFramebuffer == framebuffer) {
            readFramebuffer = 0;
        }
        GlMetalBackend.deleteFramebuffer(framebuffer);
    }

    public static void glDeleteFramebuffers(int[] framebuffers) {
        if (framebuffers != null) {
            for (int fbo : framebuffers) {
                glDeleteFramebuffers(fbo);
            }
        }
    }

    public static void glDeleteFramebuffers(IntBuffer framebuffers) {
        if (framebuffers != null) {
            for (int i = framebuffers.position(); i < framebuffers.limit(); i++) {
                glDeleteFramebuffers(framebuffers.get(i));
            }
        }
    }

    public static void glFramebufferTexture2D(int target, int attachment, int textarget, int texture, int level) {
        int fbo = (target == GL_READ_FRAMEBUFFER) ? readFramebuffer : drawFramebuffer;
        GlMetalBackend.framebufferTexture2D(fbo, attachment, textarget, texture, level);
    }

    public static void glFramebufferRenderbuffer(int target, int attachment, int renderbuffertarget, int renderbuffer) {
        int fbo = (target == GL_READ_FRAMEBUFFER) ? readFramebuffer : drawFramebuffer;
        GlMetalBackend.framebufferRenderbuffer(fbo, attachment, renderbuffer);
    }

    public static void glBlitFramebuffer(int srcX0, int srcY0, int srcX1, int srcY1, int dstX0, int dstY0, int dstX1, int dstY1, int mask, int filter) {
        GlMetalBackend.blitFramebuffer(readFramebuffer, drawFramebuffer, srcX0, srcY0, srcX1, srcY1, dstX0, dstY0, dstX1, dstY1, mask, filter);
    }

    public static int glGenRenderbuffers() {
        return NEXT_RENDERBUFFER.getAndIncrement();
    }

    public static void glBindRenderbuffer(int target, int renderbuffer) {
        GlMetalBackend.bindRenderbuffer(renderbuffer);
    }

    public static void glDeleteRenderbuffers(int renderbuffer) {
        GlMetalBackend.deleteRenderbuffer(renderbuffer);
    }

    public static void glRenderbufferStorage(int target, int internalformat, int width, int height) {
        GlMetalBackend.renderbufferStorage(internalformat, width, height);
    }

    public static void glGenerateMipmap(int target) {
        GlMetalBackend.generateMipmap(target);
    }

    public static int glGenVertexArrays() {
        return NEXT_VAO.getAndIncrement();
    }

    public static void glGenVertexArrays(int[] arrays) {
        if (arrays != null) {
            for (int i = 0; i < arrays.length; i++) {
                arrays[i] = NEXT_VAO.getAndIncrement();
            }
        }
    }

    public static void glGenVertexArrays(IntBuffer arrays) {
        if (arrays != null) {
            for (int i = arrays.position(); i < arrays.limit(); i++) {
                arrays.put(i, NEXT_VAO.getAndIncrement());
            }
        }
    }

    public static void glBindVertexArray(int array) {
        GlMetalBackend.bindVertexArray(array);
    }

    public static void glDeleteVertexArrays(int array) {
        GlMetalBackend.deleteVertexArray(array);
    }

    public static void glDeleteVertexArrays(int[] arrays) {
        if (arrays != null) {
            for (int a : arrays) {
                GlMetalBackend.deleteVertexArray(a);
            }
        }
    }

    public static void glDeleteVertexArrays(IntBuffer arrays) {
        if (arrays != null) {
            for (int i = arrays.position(); i < arrays.limit(); i++) {
                GlMetalBackend.deleteVertexArray(arrays.get(i));
            }
        }
    }

    public static void glBindBufferBase(int target, int index, int buffer) {
        BOUND_BUFFERS.put(target, buffer);
        GlMetalBackend.bindBufferBase(target, index, buffer);
    }

    public static void glBindBufferRange(int target, int index, int buffer, long offset, long size) {
        BOUND_BUFFERS.put(target, buffer);
        GlMetalBackend.bindBufferRange(target, index, buffer, offset, size);
    }

    public static void glTransformFeedbackVaryings(int program, CharSequence[] varyings, int bufferMode) {
        GlProgramRuntime.transformFeedbackVaryings(program, varyings, bufferMode);
    }

    public static void glBeginTransformFeedback(int primitiveMode) {
        GlMetalBackend.beginTransformFeedback(primitiveMode);
    }

    public static void glEndTransformFeedback() {
        GlMetalBackend.endTransformFeedback();
    }

    // ---- GL31 / GL32 / GL33 / GL42 / GL43 instancing, tex buffers, barriers, sync ----

    public static void glTexBuffer(int target, int internalformat, int buffer) {
        GlMetalBackend.texBuffer(target, internalformat, buffer);
    }

    public static void glDrawArraysInstanced(int mode, int first, int count, int primcount) {
        GlMetalBackend.drawArrays(mode, first, count, primcount, drawFramebuffer);
    }

    public static void glDrawElementsInstanced(int mode, int count, int type, long indices, int primcount) {
        GlMetalBackend.drawElements(mode, count, type, indices, primcount, 0, drawFramebuffer);
    }

    public static void glDrawElementsBaseVertex(int mode, int count, int type, long indices, int basevertex) {
        GlMetalBackend.drawElements(mode, count, type, indices, 1, basevertex, drawFramebuffer);
    }

    public static void glDrawArraysIndirect(int mode, long indirect) {
        GlMultiDraw.arraysIndirect(mode, indirect, 1, 0);
    }

    public static void glDrawElementsIndirect(int mode, int type, long indirect) {
        GlMultiDraw.elementsIndirect(mode, type, indirect, 1, 0);
    }

    public static void glMultiDrawArraysIndirect(int mode, long indirect, int drawcount, int stride) {
        GlMultiDraw.arraysIndirect(mode, indirect, drawcount, stride);
    }

    public static void glMultiDrawElementsIndirect(int mode, int type, long indirect, int drawcount, int stride) {
        GlMultiDraw.elementsIndirect(mode, type, indirect, drawcount, stride);
    }

    public static void glMultiDrawElementsIndirectCountARB(int mode, int type, long indirect, long drawcount, int maxdrawcount, int stride) {
        GlMultiDraw.elementsIndirectCount(mode, type, indirect, drawcount, maxdrawcount, stride);
    }

    public static void glBindImageTexture(int unit, int texture, int level, boolean layered, int layer, int access, int format) {
        GlCompute.bindImage(unit, texture, level, layered, layer, access, format);
    }

    public static int glGetImageBindingParameteri(int unit, int pname) {
        return GlCompute.imageParameter(unit, pname);
    }

    public static void glMemoryBarrier(int barriers) {
        GlCompute.barrier(barriers);
    }

    public static void glTextureBarrier() {
        unadvertised();
    }

    public static void glDispatchCompute(int numGroupsX, int numGroupsY, int numGroupsZ) {
        GlCompute.dispatchCompute(numGroupsX, numGroupsY, numGroupsZ);
    }

    public static long glFenceSync(int condition, int flags) {
        return 0L;
    }

    public static void glDeleteSync(long sync) {
    }

    public static int glClientWaitSync(long sync, int flags, long timeout) {
        return 0x911A; // GL_ALREADY_SIGNALED
    }

    public static void glWaitSync(long sync, int flags, long timeout) {
    }

    public static void glObjectLabel(int identifier, int name, CharSequence label) {
    }

    public static void glPushDebugGroup(int source, int id, CharSequence message) {
    }

    public static void glPopDebugGroup() {
    }
}
