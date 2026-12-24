package com.metalmc.integration.opengl;

import org.lwjgl.PointerBuffer;
import org.lwjgl.opengl.GLCapabilities;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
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
public final class GlCallsiteDispatch {
    private static final int MAX_TRACKED_BUFFER_BYTES = 64 * 1024 * 1024;
    private static final int GL_BUFFER_SIZE = 0x8764;
    private static final int GL_BUFFER_MAPPED = 0x88BC;
    private static final int GL_FRAMEBUFFER_COMPLETE = 0x8CD5;

    private static final AtomicInteger NEXT_BUFFER = new AtomicInteger(1);
    private static final AtomicInteger NEXT_TEXTURE = new AtomicInteger(1);
    private static final AtomicInteger NEXT_FRAMEBUFFER = new AtomicInteger(1);
    private static final AtomicInteger NEXT_RENDERBUFFER = new AtomicInteger(1);
    private static final AtomicInteger NEXT_VAO = new AtomicInteger(1);
    private static final AtomicInteger NEXT_SHADER = new AtomicInteger(1);
    private static final AtomicInteger NEXT_PROGRAM = new AtomicInteger(1);
    private static final AtomicInteger NEXT_QUERY = new AtomicInteger(1);

    private static final Map<Integer, Integer> BOUND_BUFFERS = new ConcurrentHashMap<>();
    private static final Map<Integer, Long> BUFFER_SIZES = new ConcurrentHashMap<>();
    private static final Map<Integer, ByteBuffer> BUFFER_DATA = new ConcurrentHashMap<>();
    private static final Set<Integer> MAPPED_BUFFERS = ConcurrentHashMap.newKeySet();

    private static volatile GLCapabilities blankCapabilities;

    private GlCallsiteDispatch() {
    }

    public static boolean capability(String name) {
        return false;
    }

    public static GLCapabilities getCapabilities() {
        return ensureBlankCapabilities();
    }

    public static GLCapabilities createCapabilities() {
        return ensureBlankCapabilities();
    }

    public static GLCapabilities createCapabilities(boolean forwardCompatible) {
        return ensureBlankCapabilities();
    }

    public static GLCapabilities createCapabilities(boolean forwardCompatible, IntFunction<PointerBuffer> bufferFactory) {
        return ensureBlankCapabilities();
    }

    private static GLCapabilities ensureBlankCapabilities() {
        GLCapabilities cached = blankCapabilities;
        if (cached != null) {
            return cached;
        }
        synchronized (GlCallsiteDispatch.class) {
            if (blankCapabilities != null) {
                return blankCapabilities;
            }
            try {
                Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
                Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
                theUnsafe.setAccessible(true);
                Object unsafe = theUnsafe.get(null);
                Method allocateInstance = unsafeClass.getMethod("allocateInstance", Class.class);
                blankCapabilities = (GLCapabilities) allocateInstance.invoke(unsafe, GLCapabilities.class);
            } catch (Throwable ignored) {
                blankCapabilities = null;
            }
            return blankCapabilities;
        }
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
            case 0x8073 -> 2048;  // GL_MAX_3D_TEXTURE_SIZE
            case 0x851C -> 16384; // GL_MAX_CUBE_MAP_TEXTURE_SIZE
            case 0x88FF -> 2048;  // GL_MAX_ARRAY_TEXTURE_LAYERS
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
            default -> 0;
        };
    }

    public static void glGetIntegerv(int pname, int[] params) {
        if (params != null && params.length > 0) {
            params[0] = glGetInteger(pname);
        }
    }

    public static void glGetIntegerv(int pname, IntBuffer params) {
        if (params != null && params.hasRemaining()) {
            params.put(params.position(), glGetInteger(pname));
        }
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
        return false;
    }

    public static String glGetString(int name) {
        return switch (name) {
            case 0x1F00 -> "Apple";                                     // GL_VENDOR
            case 0x1F01 -> "Apple Metal (MetalMC)";                     // GL_RENDERER
            case 0x1F02 -> "4.1 Metal - MetalMC 1.0.0";                 // GL_VERSION
            case 0x8B8C -> "4.10";                                      // GL_SHADING_LANGUAGE_VERSION
            case 0x1F03 -> "";                                          // GL_EXTENSIONS
            default -> "";
        };
    }

    public static String glGetStringi(int name, int index) {
        return "";
    }

    public static int glGetError() {
        return 0;
    }

    public static boolean glIsEnabled(int cap) {
        return false;
    }

    public static void glEnable(int target) {
    }

    public static void glDisable(int target) {
    }

    public static void glViewport(int x, int y, int width, int height) {
    }

    public static void glScissor(int x, int y, int width, int height) {
    }

    public static void glClear(int mask) {
    }

    public static void glClearColor(float red, float green, float blue, float alpha) {
    }

    public static void glClearDepth(double depth) {
    }

    public static void glClearStencil(int s) {
    }

    public static void glBlendFunc(int sfactor, int dfactor) {
    }

    public static void glDepthMask(boolean flag) {
    }

    public static void glDepthFunc(int func) {
    }

    public static void glDepthRange(double zNear, double zFar) {
    }

    public static void glColorMask(boolean red, boolean green, boolean blue, boolean alpha) {
    }

    public static void glCullFace(int mode) {
    }

    public static void glFrontFace(int dir) {
    }

    public static void glPolygonMode(int face, int mode) {
    }

    public static void glPolygonOffset(float factor, float units) {
    }

    public static void glLineWidth(float width) {
    }

    public static void glPointSize(float size) {
    }

    public static void glStencilFunc(int func, int ref, int mask) {
    }

    public static void glStencilOp(int sfail, int dpfail, int dppass) {
    }

    public static void glStencilMask(int mask) {
    }

    public static void glLogicOp(int opcode) {
    }

    public static void glFlush() {
    }

    public static void glFinish() {
    }

    public static void glPixelStorei(int pname, int param) {
    }

    public static void glReadBuffer(int src) {
    }

    public static void glDrawBuffer(int buf) {
    }

    public static void glReadPixels(int x, int y, int width, int height, int format, int type, ByteBuffer pixels) {
    }

    public static void glReadPixels(int x, int y, int width, int height, int format, int type, long pixels) {
    }

    public static void glReadPixels(int x, int y, int width, int height, int format, int type, IntBuffer pixels) {
    }

    public static void glDrawArrays(int mode, int first, int count) {
    }

    public static void glDrawElements(int mode, int count, int type, long indices) {
    }

    public static void glDrawElements(int mode, int type, ByteBuffer indices) {
    }

    public static void glDrawElements(int mode, IntBuffer indices) {
    }

    // ---- GL11 / GL12 / GL13 textures ----

    public static int glGenTextures() {
        return NEXT_TEXTURE.getAndIncrement();
    }

    public static void glGenTextures(int[] textures) {
        if (textures != null) {
            for (int i = 0; i < textures.length; i++) {
                textures[i] = NEXT_TEXTURE.getAndIncrement();
            }
        }
    }

    public static void glGenTextures(IntBuffer textures) {
        if (textures != null) {
            for (int i = textures.position(); i < textures.limit(); i++) {
                textures.put(i, NEXT_TEXTURE.getAndIncrement());
            }
        }
    }

    public static void glDeleteTextures(int texture) {
    }

    public static void glDeleteTextures(int[] textures) {
    }

    public static void glDeleteTextures(IntBuffer textures) {
    }

    public static void glBindTexture(int target, int texture) {
    }

    public static void glActiveTexture(int texture) {
    }

    public static void glTexParameteri(int target, int pname, int param) {
    }

    public static void glTexParameterf(int target, int pname, float param) {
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
    }

    public static void glTexImage2D(int target, int level, int internalformat, int width, int height, int border, int format, int type, IntBuffer pixels) {
    }

    public static void glTexImage2D(int target, int level, int internalformat, int width, int height, int border, int format, int type, FloatBuffer pixels) {
    }

    public static void glTexImage2D(int target, int level, int internalformat, int width, int height, int border, int format, int type, long pixels) {
    }

    public static void glTexSubImage2D(int target, int level, int xoffset, int yoffset, int width, int height, int format, int type, ByteBuffer pixels) {
    }

    public static void glTexSubImage2D(int target, int level, int xoffset, int yoffset, int width, int height, int format, int type, IntBuffer pixels) {
    }

    public static void glTexSubImage2D(int target, int level, int xoffset, int yoffset, int width, int height, int format, int type, FloatBuffer pixels) {
    }

    public static void glTexSubImage2D(int target, int level, int xoffset, int yoffset, int width, int height, int format, int type, long pixels) {
    }

    public static void glTexImage3D(int target, int level, int internalformat, int width, int height, int depth, int border, int format, int type, ByteBuffer pixels) {
    }

    public static void glTexImage3D(int target, int level, int internalformat, int width, int height, int depth, int border, int format, int type, long pixels) {
    }

    public static void glTexSubImage3D(int target, int level, int xoffset, int yoffset, int zoffset, int width, int height, int depth, int format, int type, ByteBuffer pixels) {
    }

    public static void glTexSubImage3D(int target, int level, int xoffset, int yoffset, int zoffset, int width, int height, int depth, int format, int type, int[] pixels) {
    }

    public static void glTexSubImage3D(int target, int level, int xoffset, int yoffset, int zoffset, int width, int height, int depth, int format, int type, long pixels) {
    }

    public static void glCopyTexSubImage2D(int target, int level, int xoffset, int yoffset, int x, int y, int width, int height) {
    }

    public static void glGetTexImage(int target, int level, int format, int type, ByteBuffer pixels) {
    }

    public static void glGetTexImage(int target, int level, int format, int type, IntBuffer pixels) {
    }

    public static void glGetTexImage(int target, int level, int format, int type, long pixels) {
    }

    public static boolean glIsTexture(int texture) {
        return false;
    }

    // ---- GL14 blending ----

    public static void glBlendFuncSeparate(int sfactorRGB, int dfactorRGB, int sfactorAlpha, int dfactorAlpha) {
    }

    public static void glBlendEquation(int mode) {
    }

    public static void glBlendEquationSeparate(int modeRGB, int modeAlpha) {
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
    }

    public static void glDeleteBuffers(int buffer) {
        if (buffer == 0) {
            return;
        }
        BUFFER_SIZES.remove(buffer);
        BUFFER_DATA.remove(buffer);
        MAPPED_BUFFERS.remove(buffer);
        BOUND_BUFFERS.values().removeIf(v -> v == buffer);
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
        if (buffer != null) {
            long safeSize = Math.max(0L, Math.min(size, MAX_TRACKED_BUFFER_BYTES));
            BUFFER_SIZES.put(buffer, safeSize);
            BUFFER_DATA.remove(buffer);
            MAPPED_BUFFERS.remove(buffer);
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
            } else {
                ByteBuffer backing = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder());
                ByteBuffer src = data.duplicate();
                src.limit(src.position() + size);
                backing.put(src);
                backing.clear();
                BUFFER_DATA.put(buffer, backing);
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
            } else {
                ByteBuffer backing = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder());
                IntBuffer src = data.duplicate();
                src.limit(src.position() + elems);
                backing.asIntBuffer().put(src);
                BUFFER_DATA.put(buffer, backing);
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
            } else {
                ByteBuffer backing = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder());
                FloatBuffer src = data.duplicate();
                src.limit(src.position() + elems);
                backing.asFloatBuffer().put(src);
                BUFFER_DATA.put(buffer, backing);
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
        }
        return true;
    }

    public static void glFlushMappedBufferRange(int target, long offset, long length) {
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
        ByteBuffer dst = data.duplicate();
        Integer buffer = BOUND_BUFFERS.get(target);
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
        return NEXT_SHADER.getAndIncrement();
    }

    public static void glDeleteShader(int shader) {
    }

    public static void glShaderSource(int shader, CharSequence string) {
    }

    public static void glShaderSource(int shader, CharSequence[] strings) {
    }

    public static void glCompileShader(int shader) {
    }

    public static int glGetShaderi(int shader, int pname) {
        return pname == 0x8B81 ? 1 : 0; // GL_COMPILE_STATUS
    }

    public static String glGetShaderInfoLog(int shader) {
        return "";
    }

    public static String glGetShaderInfoLog(int shader, int maxLength) {
        return "";
    }

    public static int glCreateProgram() {
        return NEXT_PROGRAM.getAndIncrement();
    }

    public static void glDeleteProgram(int program) {
    }

    public static void glAttachShader(int program, int shader) {
    }

    public static void glDetachShader(int program, int shader) {
    }

    public static void glLinkProgram(int program) {
    }

    public static void glValidateProgram(int program) {
    }

    public static void glUseProgram(int program) {
    }

    public static int glGetProgrami(int program, int pname) {
        return (pname == 0x8B82 || pname == 0x8B83) ? 1 : 0; // GL_LINK_STATUS, GL_VALIDATE_STATUS
    }

    public static String glGetProgramInfoLog(int program) {
        return "";
    }

    public static String glGetProgramInfoLog(int program, int maxLength) {
        return "";
    }

    public static int glGetUniformLocation(int program, CharSequence name) {
        return -1;
    }

    public static int glGetAttribLocation(int program, CharSequence name) {
        return -1;
    }

    public static void glBindAttribLocation(int program, int index, CharSequence name) {
    }

    public static void glUniform1i(int location, int v0) {
    }

    public static void glUniform2i(int location, int v0, int v1) {
    }

    public static void glUniform3i(int location, int v0, int v1, int v2) {
    }

    public static void glUniform1f(int location, float v0) {
    }

    public static void glUniform2f(int location, float v0, float v1) {
    }

    public static void glUniform3f(int location, float v0, float v1, float v2) {
    }

    public static void glUniform4f(int location, float v0, float v1, float v2, float v3) {
    }

    public static void glUniform1fv(int location, FloatBuffer value) {
    }

    public static void glUniform2fv(int location, FloatBuffer value) {
    }

    public static void glUniform3fv(int location, FloatBuffer value) {
    }

    public static void glUniform4fv(int location, FloatBuffer value) {
    }

    public static void glUniform1iv(int location, IntBuffer value) {
    }

    public static void glUniformMatrix3fv(int location, boolean transpose, FloatBuffer value) {
    }

    public static void glUniformMatrix3fv(int location, boolean transpose, float[] value) {
    }

    public static void glUniformMatrix4fv(int location, boolean transpose, FloatBuffer value) {
    }

    public static void glUniformMatrix4fv(int location, boolean transpose, float[] value) {
    }

    public static void glEnableVertexAttribArray(int index) {
    }

    public static void glDisableVertexAttribArray(int index) {
    }

    public static void glVertexAttribPointer(int index, int size, int type, boolean normalized, int stride, long pointer) {
    }

    public static void glVertexAttribPointer(int index, int size, int type, boolean normalized, int stride, ByteBuffer pointer) {
    }

    public static void glVertexAttribIPointer(int index, int size, int type, int stride, long pointer) {
    }

    public static void glVertexAttribDivisor(int index, int divisor) {
    }

    public static void glDrawBuffers(int buf) {
    }

    public static void glDrawBuffers(int[] bufs) {
    }

    public static void glDrawBuffers(IntBuffer bufs) {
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

    public static void glBindFramebuffer(int target, int framebuffer) {
    }

    public static void glDeleteFramebuffers(int framebuffer) {
    }

    public static void glDeleteFramebuffers(int[] framebuffers) {
    }

    public static void glDeleteFramebuffers(IntBuffer framebuffers) {
    }

    public static int glCheckFramebufferStatus(int target) {
        return GL_FRAMEBUFFER_COMPLETE;
    }

    public static void glFramebufferTexture2D(int target, int attachment, int textarget, int texture, int level) {
    }

    public static void glFramebufferRenderbuffer(int target, int attachment, int renderbuffertarget, int renderbuffer) {
    }

    public static void glBlitFramebuffer(int srcX0, int srcY0, int srcX1, int srcY1, int dstX0, int dstY0, int dstX1, int dstY1, int mask, int filter) {
    }

    public static int glGenRenderbuffers() {
        return NEXT_RENDERBUFFER.getAndIncrement();
    }

    public static void glBindRenderbuffer(int target, int renderbuffer) {
    }

    public static void glDeleteRenderbuffers(int renderbuffer) {
    }

    public static void glRenderbufferStorage(int target, int internalformat, int width, int height) {
    }

    public static void glGenerateMipmap(int target) {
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
    }

    public static void glDeleteVertexArrays(int array) {
    }

    public static void glDeleteVertexArrays(int[] arrays) {
    }

    public static void glDeleteVertexArrays(IntBuffer arrays) {
    }

    public static void glBindBufferBase(int target, int index, int buffer) {
    }

    public static void glBindBufferRange(int target, int index, int buffer, long offset, long size) {
    }

    public static void glTransformFeedbackVaryings(int program, CharSequence[] varyings, int bufferMode) {
    }

    public static void glBeginTransformFeedback(int primitiveMode) {
    }

    public static void glEndTransformFeedback() {
    }

    // ---- GL31 / GL32 / GL33 / GL42 / GL43 instancing, tex buffers, barriers, sync ----

    public static void glTexBuffer(int target, int internalformat, int buffer) {
    }

    public static void glDrawArraysInstanced(int mode, int first, int count, int primcount) {
    }

    public static void glDrawElementsInstanced(int mode, int count, int type, long indices, int primcount) {
    }

    public static void glDrawElementsBaseVertex(int mode, int count, int type, long indices, int basevertex) {
    }

    public static void glMemoryBarrier(int barriers) {
    }

    public static void glTextureBarrier() {
    }

    public static void glDispatchCompute(int numGroupsX, int numGroupsY, int numGroupsZ) {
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
