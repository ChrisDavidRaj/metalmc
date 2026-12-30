package com.metalmc.integration.opengl;

import com.metalmc.MetalMCMod;
import com.metalmc.integration.opengl.glsl.GlslReflection.AttribInfo;
import com.metalmc.integration.opengl.glsl.GlslReflection.BindingKind;
import com.metalmc.integration.opengl.glsl.GlslReflection.ProgramLayout;
import com.metalmc.integration.opengl.glsl.GlslReflection.TextureBindingInfo;
import com.metalmc.integration.opengl.glsl.GlslReflection.UniformInfo;
import com.metalmc.nativebridge.MetalNative;
import com.metalmc.render.MCommandEncoder;
import com.metalmc.render.MRenderSystem;
import com.metalmc.texture.MTextureSelector;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.ShortBuffer;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Runtime state and Metal execution bridge for redirected raw OpenGL calls (Layer 3).
 *
 * <p>Tracks GL buffers, textures (2D / 2DArray / 3D / Cube / TextureBuffer), VAOs,
 * transform feedback bindings, blend/depth/cull/scissor/viewport state, and stages
 * program uniforms directly into Metal-compatible byte layouts for {@link MetalNative}.
 */
public final class GlMetalBackend {

    // GL target / cap constants
    private static final int GL_TEXTURE_2D = 0x0DE1;
    private static final int GL_TEXTURE_3D = 0x806F;
    private static final int GL_TEXTURE_2D_ARRAY = 0x8C1A;
    private static final int GL_TEXTURE_CUBE_MAP = 0x8513;
    private static final int GL_TEXTURE_BUFFER = 0x8C2A;
    private static final int GL_TEXTURE_CUBE_MAP_POS_X = 0x8515;
    private static final int GL_TEXTURE_CUBE_MAP_NEG_Z = 0x851A;
    private static final int GL_TEXTURE0 = 0x84C0;

    private static final int GL_TEXTURE_MAG_FILTER = 0x2800;
    private static final int GL_TEXTURE_MIN_FILTER = 0x2801;
    private static final int GL_TEXTURE_WRAP_S = 0x2802;
    private static final int GL_TEXTURE_WRAP_T = 0x2803;
    private static final int GL_TEXTURE_WRAP_R = 0x8072;
    private static final int GL_NEAREST = 0x2600;
    private static final int GL_LINEAR = 0x2601;
    private static final int GL_NEAREST_MIPMAP_NEAREST = 0x2700;
    private static final int GL_LINEAR_MIPMAP_NEAREST = 0x2701;
    private static final int GL_NEAREST_MIPMAP_LINEAR = 0x2702;
    private static final int GL_LINEAR_MIPMAP_LINEAR = 0x2703;
    private static final int GL_REPEAT = 0x2901;

    private static final int GL_BLEND = 0x0BE2;
    private static final int GL_CULL_FACE = 0x0B44;
    private static final int GL_DEPTH_TEST = 0x0B71;
    private static final int GL_SCISSOR_TEST = 0x0C11;
    private static final int GL_STENCIL_TEST = 0x0B90;
    private static final int GL_POLYGON_OFFSET_FILL = 0x8037;
    private static final int GL_RASTERIZER_DISCARD = 0x8C89;

    private static final int GL_FRONT = 0x0404;
    private static final int GL_BACK = 0x0405;
    private static final int GL_CW = 0x0900;
    private static final int GL_CCW = 0x0901;

    private static final int GL_ELEMENT_ARRAY_BUFFER = 0x8893;
    private static final int GL_UNIFORM_BUFFER = 0x8A11;
    private static final int GL_TRANSFORM_FEEDBACK_BUFFER = 0x8C8E;
    private static final int GL_SHADER_STORAGE_BUFFER = 0x90D2;

    private static final int GL_COLOR_ATTACHMENT0 = 0x8CE0;
    private static final int GL_COLOR_ATTACHMENT7 = 0x8CE7;
    private static final int GL_DEPTH_ATTACHMENT = 0x8D00;
    private static final int GL_DEPTH_STENCIL_ATTACHMENT = 0x821A;
    private static final int GL_STENCIL_ATTACHMENT = 0x8D20;
    private static final int GL_NONE = 0;

    private static final int GL_UNSIGNED_BYTE = 0x1401;
    private static final int GL_UNSIGNED_SHORT = 0x1403;
    private static final int GL_UNSIGNED_INT = 0x1405;

    private static final int MAX_TEX_UNITS = 16;
    private static final int MAX_ATTRIBS = 16;
    private static final int MAX_INDEXED_SLOTS = 16;
    private static final int MAX_TF_BUFFERS = 4;
    private static final int MAX_MRT_BUFFERS = 8;
    private static final int SCRATCH_IBO_ID = 0x7F00_0001;
    private static final int RBO_TEX_BASE = 0x6000_0000;

    private static final Object STATE_LOCK = new Object();

    // Per-unit bound textures [unit][0=2D, 1=2DArray, 2=3D, 3=Cube, 4=Buffer]
    private static int activeTexUnit = 0;
    private static final int[][] BOUND_TEX = new int[MAX_TEX_UNITS][5];
    private static final Map<Integer, TexMeta> TEX_META = new ConcurrentHashMap<>();
    private static final Map<Integer, Integer> BUF_SIZES = new ConcurrentHashMap<>();
    private static final Map<Integer, VaoState> VAOS = new ConcurrentHashMap<>();
    private static int activeVao = 0;

    // Indexed buffer bindings
    private static final BufferRange[] TF_BINDINGS = new BufferRange[MAX_INDEXED_SLOTS];
    private static final BufferRange[] UBO_BINDINGS = new BufferRange[MAX_INDEXED_SLOTS];
    private static final BufferRange[] SSBO_BINDINGS = new BufferRange[MAX_INDEXED_SLOTS];

    // Transform Feedback active state
    private static boolean tfActive = false;
    private static int tfPrimitiveMode = 0;

    // Render state
    private static boolean blendEnabled = false;
    private static int blendSrcRgb = 4;    // SRC_ALPHA
    private static int blendDstRgb = 5;    // ONE_MINUS_SRC_ALPHA
    private static int blendSrcAlpha = 1;  // ONE
    private static int blendDstAlpha = 5;  // ONE_MINUS_SRC_ALPHA
    private static int blendOp = 0;        // ADD
    private static boolean depthTest = true;
    private static boolean depthWrite = true;
    private static int depthFunc = 3;      // LEQUAL
    private static boolean cullEnabled = false;
    private static int cullFaceMode = GL_BACK;
    private static boolean frontFaceCCW = true;
    private static int colorMask = 0xF;
    private static boolean polyOffsetEnabled = false;
    private static float polyFactor = 0.0f;
    private static float polyUnits = 0.0f;
    private static boolean rasterizerDiscard = false;
    private static int vpX = 0, vpY = 0, vpW = 0, vpH = 0;
    private static boolean scissorEnabled = false;
    private static int scX = 0, scY = 0, scW = 0, scH = 0;

    // Stencil & clear state
    private static boolean stencilTest = false;
    private static int stencilFunc = 7; // ALWAYS
    private static int stencilRef = 0;
    private static int stencilReadMask = 0xFF;
    private static int stencilWriteMask = 0xFF;
    private static int stencilFail = 0;      // KEEP
    private static int stencilDepthFail = 0; // KEEP
    private static int stencilPass = 0;      // KEEP
    private static float clearR = 0.0f, clearG = 0.0f, clearB = 0.0f, clearA = 0.0f;
    private static float clearDepth = 1.0f;
    private static int clearStencil = 0;
    private static int boundRenderbuffer = 0;

    // MRT active draw buffers (attachment indices 0..7 or -1 for GL_NONE)
    private static final int[] DRAW_BUFFERS = new int[]{0, -1, -1, -1, -1, -1, -1, -1};
    private static int drawBufferCount = 1;

    // Reusable native scratch buffers
    private static final ByteBuffer ATTRIB_PACK = ByteBuffer.allocateDirect(MAX_ATTRIBS * 32).order(ByteOrder.nativeOrder());
    private static final int[] DRAW_TEX_IDS = new int[MAX_TEX_UNITS];
    private static final int[] DRAW_TEX_TYPES = new int[MAX_TEX_UNITS];
    private static final int[] DRAW_TBO_IDS = new int[12];
    private static final long[] DRAW_TBO_OFFSETS = new long[12];
    private static final int[] STATE_INTS = new int[29];
    private static final float[] STATE_FLOATS = new float[2];
    private static final int[] TF_BUF_IDS = new int[MAX_TF_BUFFERS];
    private static final long[] TF_BUF_OFFSETS = new long[MAX_TF_BUFFERS];
    private static final int[] TF_STRIDES = new int[MAX_TF_BUFFERS];
    private static int diagDrawLogs = 0;
    private static int diagTfDrawLogs = 0;
    private static int diagModDrawLogs = 0;
    private static int diagDrawFailLogs = 0;
    private static int diagSkipLogs = 0;
    private static int diagTexBufLogs = 0;
    private static int diagTexUploadLogs = 0;
    private static int diagMslPreviewLogs = 0;
    private static int diagTfLogs = 0;
    private static int diagTfBindLogs = 0;
    private static int diagOtherBindLogs = 0;
    private static final Set<Integer> DIAG_PROGS_LOGGED = ConcurrentHashMap.newKeySet();

    private GlMetalBackend() {}

    private static boolean metalReady() {
        return MRenderSystem.isInitialized();
    }

    private static long ctx() {
        return MRenderSystem.ctx();
    }

    public static int activeVao() {
        synchronized (STATE_LOCK) {
            return activeVao;
        }
    }

    private static VaoState currentVao() {
        return VAOS.computeIfAbsent(activeVao, k -> new VaoState());
    }

    // -------------------------------------------------------------------------
    // Buffer operations
    // -------------------------------------------------------------------------

    public static void uploadBufferData(int bufId, long size) {
        if (bufId <= 0 || size < 0) return;
        BUF_SIZES.put(bufId, (int) Math.min(Integer.MAX_VALUE, size));
        if (metalReady()) {
            MetalNative.glCreateOrUpdateBuffer(ctx(), bufId, 0L, (int) Math.min(Integer.MAX_VALUE, size));
        }
    }

    public static void uploadBufferData(int bufId, long ptr, int sizeBytes) {
        if (bufId <= 0 || sizeBytes < 0) return;
        BUF_SIZES.put(bufId, sizeBytes);
        if (metalReady()) {
            MetalNative.glCreateOrUpdateBuffer(ctx(), bufId, ptr, sizeBytes);
        }
    }

    public static void uploadBufferData(int bufId, ByteBuffer data) {
        if (bufId <= 0 || data == null) return;
        int bytes = data.remaining();
        if (bytes <= 0) {
            uploadBufferData(bufId, 0);
            return;
        }
        if (data.isDirect()) {
            uploadBufferData(bufId, MemoryUtil.memAddress(data), bytes);
        } else {
            ByteBuffer tmp = MemoryUtil.memAlloc(bytes);
            try {
                int pos = data.position();
                tmp.put(data.slice());
                tmp.flip();
                data.position(pos);
                uploadBufferData(bufId, MemoryUtil.memAddress(tmp), bytes);
            } finally {
                MemoryUtil.memFree(tmp);
            }
        }
    }

    public static void uploadBufferData(int bufId, FloatBuffer data) {
        if (bufId <= 0 || data == null) return;
        int bytes = data.remaining() * Float.BYTES;
        if (bytes <= 0) {
            uploadBufferData(bufId, 0);
            return;
        }
        if (data.isDirect()) {
            uploadBufferData(bufId, MemoryUtil.memAddress(data), bytes);
        } else {
            ByteBuffer tmp = MemoryUtil.memAlloc(bytes);
            try {
                tmp.order(ByteOrder.nativeOrder()).asFloatBuffer().put(data.duplicate());
                uploadBufferData(bufId, MemoryUtil.memAddress(tmp), bytes);
            } finally {
                MemoryUtil.memFree(tmp);
            }
        }
    }

    public static void uploadBufferData(int bufId, IntBuffer data) {
        if (bufId <= 0 || data == null) return;
        int bytes = data.remaining() * Integer.BYTES;
        if (bytes <= 0) {
            uploadBufferData(bufId, 0);
            return;
        }
        if (data.isDirect()) {
            uploadBufferData(bufId, MemoryUtil.memAddress(data), bytes);
        } else {
            ByteBuffer tmp = MemoryUtil.memAlloc(bytes);
            try {
                tmp.order(ByteOrder.nativeOrder()).asIntBuffer().put(data.duplicate());
                uploadBufferData(bufId, MemoryUtil.memAddress(tmp), bytes);
            } finally {
                MemoryUtil.memFree(tmp);
            }
        }
    }

    public static void uploadBufferData(int bufId, ShortBuffer data) {
        if (bufId <= 0 || data == null) return;
        int bytes = data.remaining() * Short.BYTES;
        if (bytes <= 0) {
            uploadBufferData(bufId, 0);
            return;
        }
        if (data.isDirect()) {
            uploadBufferData(bufId, MemoryUtil.memAddress(data), bytes);
        } else {
            ByteBuffer tmp = MemoryUtil.memAlloc(bytes);
            try {
                tmp.order(ByteOrder.nativeOrder()).asShortBuffer().put(data.duplicate());
                uploadBufferData(bufId, MemoryUtil.memAddress(tmp), bytes);
            } finally {
                MemoryUtil.memFree(tmp);
            }
        }
    }

    public static void uploadBufferData(int bufId, float[] data) {
        if (bufId <= 0 || data == null) return;
        int bytes = data.length * Float.BYTES;
        if (bytes <= 0) {
            uploadBufferData(bufId, 0);
            return;
        }
        ByteBuffer tmp = MemoryUtil.memAlloc(bytes);
        try {
            tmp.order(ByteOrder.nativeOrder()).asFloatBuffer().put(data);
            uploadBufferData(bufId, MemoryUtil.memAddress(tmp), bytes);
        } finally {
            MemoryUtil.memFree(tmp);
        }
    }

    public static void uploadBufferData(int bufId, int[] data) {
        if (bufId <= 0 || data == null) return;
        int bytes = data.length * Integer.BYTES;
        if (bytes <= 0) {
            uploadBufferData(bufId, 0);
            return;
        }
        ByteBuffer tmp = MemoryUtil.memAlloc(bytes);
        try {
            tmp.order(ByteOrder.nativeOrder()).asIntBuffer().put(data);
            uploadBufferData(bufId, MemoryUtil.memAddress(tmp), bytes);
        } finally {
            MemoryUtil.memFree(tmp);
        }
    }

    public static void uploadBufferSubData(int bufId, long offset, long ptr, int sizeBytes) {
        if (bufId <= 0 || offset < 0 || sizeBytes <= 0 || ptr == 0L) return;
        if (metalReady()) {
            MetalNative.glUpdateBufferSubData(ctx(), bufId, offset, ptr, sizeBytes);
        }
    }

    public static void uploadBufferSubData(int bufId, long offset, ByteBuffer data) {
        if (bufId <= 0 || data == null || !data.hasRemaining()) return;
        int bytes = data.remaining();
        if (data.isDirect()) {
            uploadBufferSubData(bufId, offset, MemoryUtil.memAddress(data), bytes);
        } else {
            ByteBuffer tmp = MemoryUtil.memAlloc(bytes);
            try {
                tmp.put(data.duplicate());
                tmp.flip();
                uploadBufferSubData(bufId, offset, MemoryUtil.memAddress(tmp), bytes);
            } finally {
                MemoryUtil.memFree(tmp);
            }
        }
    }

    public static void uploadBufferSubData(int bufId, long offset, FloatBuffer data) {
        if (bufId <= 0 || data == null || !data.hasRemaining()) return;
        int bytes = data.remaining() * Float.BYTES;
        if (data.isDirect()) {
            uploadBufferSubData(bufId, offset, MemoryUtil.memAddress(data), bytes);
        } else {
            ByteBuffer tmp = MemoryUtil.memAlloc(bytes);
            try {
                tmp.order(ByteOrder.nativeOrder()).asFloatBuffer().put(data.duplicate());
                uploadBufferSubData(bufId, offset, MemoryUtil.memAddress(tmp), bytes);
            } finally {
                MemoryUtil.memFree(tmp);
            }
        }
    }

    public static void uploadBufferSubData(int bufId, long offset, IntBuffer data) {
        if (bufId <= 0 || data == null || !data.hasRemaining()) return;
        int bytes = data.remaining() * Integer.BYTES;
        if (data.isDirect()) {
            uploadBufferSubData(bufId, offset, MemoryUtil.memAddress(data), bytes);
        } else {
            ByteBuffer tmp = MemoryUtil.memAlloc(bytes);
            try {
                tmp.order(ByteOrder.nativeOrder()).asIntBuffer().put(data.duplicate());
                uploadBufferSubData(bufId, offset, MemoryUtil.memAddress(tmp), bytes);
            } finally {
                MemoryUtil.memFree(tmp);
            }
        }
    }

    public static void readBufferSubData(int bufId, long offset, ByteBuffer dst) {
        if (bufId <= 0 || dst == null || !dst.hasRemaining() || !metalReady()) return;
        int bytes = dst.remaining();
        if (dst.isDirect()) {
            MetalNative.glReadBufferSubData(ctx(), bufId, offset, MemoryUtil.memAddress(dst), bytes);
        } else {
            ByteBuffer tmp = MemoryUtil.memAlloc(bytes);
            try {
                MetalNative.glReadBufferSubData(ctx(), bufId, offset, MemoryUtil.memAddress(tmp), bytes);
                tmp.limit(bytes).position(0);
                int pos = dst.position();
                dst.put(tmp);
                dst.position(pos);
            } finally {
                MemoryUtil.memFree(tmp);
            }
        }
    }

    public static void readBufferSubData(int bufId, long offset, FloatBuffer dst) {
        if (bufId <= 0 || dst == null || !dst.hasRemaining() || !metalReady()) return;
        int bytes = dst.remaining() * Float.BYTES;
        if (dst.isDirect()) {
            MetalNative.glReadBufferSubData(ctx(), bufId, offset, MemoryUtil.memAddress(dst), bytes);
        } else {
            ByteBuffer tmp = MemoryUtil.memAlloc(bytes);
            try {
                MetalNative.glReadBufferSubData(ctx(), bufId, offset, MemoryUtil.memAddress(tmp), bytes);
                int pos = dst.position();
                dst.put(tmp.order(ByteOrder.nativeOrder()).asFloatBuffer());
                dst.position(pos);
            } finally {
                MemoryUtil.memFree(tmp);
            }
        }
    }

    public static void readBufferSubData(int bufId, long offset, IntBuffer dst) {
        if (bufId <= 0 || dst == null || !dst.hasRemaining() || !metalReady()) return;
        int bytes = dst.remaining() * Integer.BYTES;
        if (dst.isDirect()) {
            MetalNative.glReadBufferSubData(ctx(), bufId, offset, MemoryUtil.memAddress(dst), bytes);
        } else {
            ByteBuffer tmp = MemoryUtil.memAlloc(bytes);
            try {
                MetalNative.glReadBufferSubData(ctx(), bufId, offset, MemoryUtil.memAddress(tmp), bytes);
                int pos = dst.position();
                dst.put(tmp.order(ByteOrder.nativeOrder()).asIntBuffer());
                dst.position(pos);
            } finally {
                MemoryUtil.memFree(tmp);
            }
        }
    }

    public static void readBufferSubData(int bufId, long offset, float[] dst) {
        if (bufId <= 0 || dst == null || dst.length == 0 || !metalReady()) return;
        int bytes = dst.length * Float.BYTES;
        ByteBuffer tmp = MemoryUtil.memAlloc(bytes);
        try {
            MetalNative.glReadBufferSubData(ctx(), bufId, offset, MemoryUtil.memAddress(tmp), bytes);
            tmp.order(ByteOrder.nativeOrder()).asFloatBuffer().get(dst);
        } finally {
            MemoryUtil.memFree(tmp);
        }
    }

    public static void copyBufferSubData(int srcBufId, int dstBufId, long srcOff, long dstOff, long size) {
        if (srcBufId <= 0 || dstBufId <= 0 || size <= 0 || !metalReady()) return;
        MetalNative.glCopyBufferSubData(ctx(), srcBufId, dstBufId, srcOff, dstOff, (int) Math.min(Integer.MAX_VALUE, size));
    }

    public static void deleteBuffer(int bufId) {
        if (bufId <= 0) return;
        BUF_SIZES.remove(bufId);
        if (metalReady()) {
            MetalNative.glDeleteBuffer(ctx(), bufId);
        }
    }

    public static void bindBufferBase(int target, int index, int bufId) {
        bindBufferRange(target, index, bufId, 0L, -1L);
    }

    public static void bindBufferRange(int target, int index, int bufId, long offset, long size) {
        if (index < 0 || index >= MAX_INDEXED_SLOTS) return;
        BufferRange range = bufId == 0 ? null : new BufferRange(bufId, Math.max(0L, offset), size);
        synchronized (STATE_LOCK) {
            if (target == GL_TRANSFORM_FEEDBACK_BUFFER) {
                TF_BINDINGS[index] = range;
                if (diagTfBindLogs < 12) {
                    diagTfBindLogs++;
                    MetalMCMod.LOGGER.info("[MetalMC-GL] TF bind(idx={}, buf={}, off={}, size={}, caller={})",
                        index, bufId, offset, size, MRenderSystem.diagCaller());
                }
            } else if (target == GL_UNIFORM_BUFFER) {
                UBO_BINDINGS[index] = range;
                if (bufId > 0 && diagOtherBindLogs < 4) {
                    diagOtherBindLogs++;
                    MetalMCMod.LOGGER.info("[MetalMC-GL] UBO bind(idx={}, buf={}, off={}, size={}, caller={})",
                        index, bufId, offset, size, MRenderSystem.diagCaller());
                }
            } else if (target == GL_SHADER_STORAGE_BUFFER) {
                SSBO_BINDINGS[index] = range;
                if (bufId > 0 && diagOtherBindLogs < 4) {
                    diagOtherBindLogs++;
                    MetalMCMod.LOGGER.info("[MetalMC-GL] SSBO bind(idx={}, buf={}, off={}, size={}, caller={})",
                        index, bufId, offset, size, MRenderSystem.diagCaller());
                }
            }
        }
    }

    public static void bindElementArrayBuffer(int bufId) {
        synchronized (STATE_LOCK) {
            currentVao().elementArrayBuffer = bufId;
        }
    }

    // -------------------------------------------------------------------------
    // Texture operations
    // -------------------------------------------------------------------------

    private static int slotForTarget(int target) {
        if (target == GL_TEXTURE_2D_ARRAY) return 1;
        if (target == GL_TEXTURE_3D) return 2;
        if (target == GL_TEXTURE_CUBE_MAP || (target >= GL_TEXTURE_CUBE_MAP_POS_X && target <= GL_TEXTURE_CUBE_MAP_NEG_Z)) return 3;
        if (target == GL_TEXTURE_BUFFER) return 4;
        return 0;
    }

    public static void activeTexture(int texEnum) {
        activeTextureUnit(texEnum - GL_TEXTURE0);
    }

    public static void activeTextureUnit(int unit) {
        if (unit >= 0 && unit < MAX_TEX_UNITS) {
            activeTexUnit = unit;
        }
    }

    public static int getActiveTextureUnit() {
        return activeTexUnit;
    }

    public static void bindTexture(int target, int texId) {
        int s = slotForTarget(target);
        synchronized (STATE_LOCK) {
            BOUND_TEX[activeTexUnit][s] = Math.max(0, texId);
        }
        if (texId > 0) {
            TEX_META.computeIfAbsent(texId, k -> new TexMeta(s));
        }
    }

    public static void setBoundTexture2D(int unit, int texId) {
        if (unit < 0 || unit >= MAX_TEX_UNITS) return;
        int id = Math.max(0, texId);
        if (id > 0) {
            TexMeta meta = TEX_META.get(id);
            if (meta != null && (meta.slotType == 4 || meta.tboBufferId > 0)) {
                synchronized (STATE_LOCK) {
                    BOUND_TEX[unit][4] = id;
                }
                return;
            }
            TEX_META.computeIfAbsent(id, k -> new TexMeta(0));
        }
        synchronized (STATE_LOCK) {
            BOUND_TEX[unit][0] = id;
        }
    }

    public static void clearBoundTexture2D(int texId) {
        if (texId <= 0) return;
        synchronized (STATE_LOCK) {
            for (int u = 0; u < MAX_TEX_UNITS; u++) {
                if (BOUND_TEX[u][0] == texId) BOUND_TEX[u][0] = 0;
                if (BOUND_TEX[u][4] == texId) BOUND_TEX[u][4] = 0;
            }
        }
    }

    public static int getBoundTexture(int target) {
        int s = slotForTarget(target);
        synchronized (STATE_LOCK) {
            return BOUND_TEX[activeTexUnit][s];
        }
    }

    public static void texBuffer(int target, int internalFormat, int bufId) {
        int texId = getBoundTexture(GL_TEXTURE_BUFFER);
        if (texId <= 0) return;
        TexMeta meta = TEX_META.computeIfAbsent(texId, k -> new TexMeta(4));
        meta.slotType = 4;
        meta.tboBufferId = bufId;
        meta.tboComps = encodeTboFormat(internalFormat);
        if (diagTexBufLogs < 16) {
            diagTexBufLogs++;
            int bufSize = BUF_SIZES.getOrDefault(bufId, 0);
            MetalMCMod.LOGGER.info("[MetalMC-GL] texBuffer(tex={}, fmt=0x{}, buf={}, bufBytes={}, comps={}, kind={}, caller={})",
                texId, Integer.toHexString(internalFormat), bufId, bufSize,
                meta.tboComps & 0xFF, (meta.tboComps >> 8) & 0xFF, MRenderSystem.diagCaller());
        }
    }

    public static void texImage2D(int target, int level, int internalFmt, int w, int h, int glFmt, int glType, long pixelsPtr) {
        int texId = getBoundTexture(target);
        if (texId <= 0 || !metalReady()) return;
        if (diagTexUploadLogs < 12) {
            diagTexUploadLogs++;
            MetalMCMod.LOGGER.info("[MetalMC-GL] texImage2D(tex={}, tgt=0x{}, lvl={}, {}x{}, intFmt=0x{}, fmt=0x{}, type=0x{}, ptr={}, caller={})",
                texId, Integer.toHexString(target), level, w, h, Integer.toHexString(internalFmt),
                Integer.toHexString(glFmt), Integer.toHexString(glType), pixelsPtr != 0L, MRenderSystem.diagCaller());
        }
        TexMeta meta = TEX_META.computeIfAbsent(texId, k -> new TexMeta(slotForTarget(target)));
        meta.slotType = slotForTarget(target);
        MetalNative.glUploadTexture2D(ctx(), texId, target, level, 0, 0, w, h, internalFmt, glFmt, glType, pixelsPtr, 1, w, h);
    }

    public static void texImage2D(int target, int level, int internalFmt, int w, int h, int glFmt, int glType, ByteBuffer pixels) {
        if (pixels == null) {
            texImage2D(target, level, internalFmt, w, h, glFmt, glType, 0L);
            return;
        }
        if (pixels.isDirect()) {
            texImage2D(target, level, internalFmt, w, h, glFmt, glType, MemoryUtil.memAddress(pixels));
        } else {
            ByteBuffer tmp = MemoryUtil.memAlloc(pixels.remaining());
            try {
                tmp.put(pixels.duplicate()).flip();
                texImage2D(target, level, internalFmt, w, h, glFmt, glType, MemoryUtil.memAddress(tmp));
            } finally {
                MemoryUtil.memFree(tmp);
            }
        }
    }

    public static void texImage2D(int target, int level, int internalFmt, int w, int h, int glFmt, int glType, FloatBuffer pixels) {
        if (pixels == null) {
            texImage2D(target, level, internalFmt, w, h, glFmt, glType, 0L);
            return;
        }
        if (pixels.isDirect()) {
            texImage2D(target, level, internalFmt, w, h, glFmt, glType, MemoryUtil.memAddress(pixels));
        } else {
            ByteBuffer tmp = MemoryUtil.memAlloc(pixels.remaining() * Float.BYTES);
            try {
                tmp.order(ByteOrder.nativeOrder()).asFloatBuffer().put(pixels.duplicate());
                texImage2D(target, level, internalFmt, w, h, glFmt, glType, MemoryUtil.memAddress(tmp));
            } finally {
                MemoryUtil.memFree(tmp);
            }
        }
    }

    public static void texImage2D(int target, int level, int internalFmt, int w, int h, int glFmt, int glType, IntBuffer pixels) {
        if (pixels == null) {
            texImage2D(target, level, internalFmt, w, h, glFmt, glType, 0L);
            return;
        }
        if (pixels.isDirect()) {
            texImage2D(target, level, internalFmt, w, h, glFmt, glType, MemoryUtil.memAddress(pixels));
        } else {
            ByteBuffer tmp = MemoryUtil.memAlloc(pixels.remaining() * Integer.BYTES);
            try {
                tmp.order(ByteOrder.nativeOrder()).asIntBuffer().put(pixels.duplicate());
                texImage2D(target, level, internalFmt, w, h, glFmt, glType, MemoryUtil.memAddress(tmp));
            } finally {
                MemoryUtil.memFree(tmp);
            }
        }
    }

    public static void texSubImage2D(int target, int level, int x, int y, int w, int h, int glFmt, int glType, long pixelsPtr) {
        int texId = getBoundTexture(target);
        if (texId <= 0 || pixelsPtr == 0L || !metalReady()) return;
        if (diagTexUploadLogs < 12) {
            diagTexUploadLogs++;
            MetalMCMod.LOGGER.info("[MetalMC-GL] texSubImage2D(tex={}, tgt=0x{}, lvl={}, rect={},{}+{}x{}, fmt=0x{}, type=0x{}, caller={})",
                texId, Integer.toHexString(target), level, x, y, w, h,
                Integer.toHexString(glFmt), Integer.toHexString(glType), MRenderSystem.diagCaller());
        }
        MetalNative.glUploadTexture2D(ctx(), texId, target, level, x, y, w, h, 0, glFmt, glType, pixelsPtr, 0, w, h);
    }

    public static void texSubImage2D(int target, int level, int x, int y, int w, int h, int glFmt, int glType, ByteBuffer pixels) {
        if (pixels == null) return;
        if (pixels.isDirect()) {
            texSubImage2D(target, level, x, y, w, h, glFmt, glType, MemoryUtil.memAddress(pixels));
        } else {
            ByteBuffer tmp = MemoryUtil.memAlloc(pixels.remaining());
            try {
                tmp.put(pixels.duplicate()).flip();
                texSubImage2D(target, level, x, y, w, h, glFmt, glType, MemoryUtil.memAddress(tmp));
            } finally {
                MemoryUtil.memFree(tmp);
            }
        }
    }

    public static void texSubImage2D(int target, int level, int x, int y, int w, int h, int glFmt, int glType, FloatBuffer pixels) {
        if (pixels == null) return;
        if (pixels.isDirect()) {
            texSubImage2D(target, level, x, y, w, h, glFmt, glType, MemoryUtil.memAddress(pixels));
        } else {
            ByteBuffer tmp = MemoryUtil.memAlloc(pixels.remaining() * Float.BYTES);
            try {
                tmp.order(ByteOrder.nativeOrder()).asFloatBuffer().put(pixels.duplicate());
                texSubImage2D(target, level, x, y, w, h, glFmt, glType, MemoryUtil.memAddress(tmp));
            } finally {
                MemoryUtil.memFree(tmp);
            }
        }
    }

    public static void texSubImage2D(int target, int level, int x, int y, int w, int h, int glFmt, int glType, IntBuffer pixels) {
        if (pixels == null) return;
        if (pixels.isDirect()) {
            texSubImage2D(target, level, x, y, w, h, glFmt, glType, MemoryUtil.memAddress(pixels));
        } else {
            ByteBuffer tmp = MemoryUtil.memAlloc(pixels.remaining() * Integer.BYTES);
            try {
                tmp.order(ByteOrder.nativeOrder()).asIntBuffer().put(pixels.duplicate());
                texSubImage2D(target, level, x, y, w, h, glFmt, glType, MemoryUtil.memAddress(tmp));
            } finally {
                MemoryUtil.memFree(tmp);
            }
        }
    }

    public static void texImage3D(int target, int level, int internalFmt, int w, int h, int d, int glFmt, int glType, long pixelsPtr) {
        int texId = getBoundTexture(target);
        if (texId <= 0 || !metalReady()) return;
        TexMeta meta = TEX_META.computeIfAbsent(texId, k -> new TexMeta(slotForTarget(target)));
        meta.slotType = slotForTarget(target);
        MetalNative.glUploadTexture3D(ctx(), texId, target, level, 0, 0, 0, w, h, d, internalFmt, glFmt, glType, pixelsPtr, 1, w, h, d);
    }

    public static void texImage3D(int target, int level, int internalFmt, int w, int h, int d, int glFmt, int glType, ByteBuffer pixels) {
        if (pixels == null) {
            texImage3D(target, level, internalFmt, w, h, d, glFmt, glType, 0L);
            return;
        }
        if (pixels.isDirect()) {
            texImage3D(target, level, internalFmt, w, h, d, glFmt, glType, MemoryUtil.memAddress(pixels));
        } else {
            ByteBuffer tmp = MemoryUtil.memAlloc(pixels.remaining());
            try {
                tmp.put(pixels.duplicate()).flip();
                texImage3D(target, level, internalFmt, w, h, d, glFmt, glType, MemoryUtil.memAddress(tmp));
            } finally {
                MemoryUtil.memFree(tmp);
            }
        }
    }

    public static void texSubImage3D(int target, int level, int x, int y, int z, int w, int h, int d, int glFmt, int glType, long pixelsPtr) {
        int texId = getBoundTexture(target);
        if (texId <= 0 || pixelsPtr == 0L || !metalReady()) return;
        MetalNative.glUploadTexture3D(ctx(), texId, target, level, x, y, z, w, h, d, 0, glFmt, glType, pixelsPtr, 0, w, h, d);
    }

    public static void texSubImage3D(int target, int level, int x, int y, int z, int w, int h, int d, int glFmt, int glType, ByteBuffer pixels) {
        if (pixels == null) return;
        if (pixels.isDirect()) {
            texSubImage3D(target, level, x, y, z, w, h, d, glFmt, glType, MemoryUtil.memAddress(pixels));
        } else {
            ByteBuffer tmp = MemoryUtil.memAlloc(pixels.remaining());
            try {
                tmp.put(pixels.duplicate()).flip();
                texSubImage3D(target, level, x, y, z, w, h, d, glFmt, glType, MemoryUtil.memAddress(tmp));
            } finally {
                MemoryUtil.memFree(tmp);
            }
        }
    }

    public static void texSubImage3D(int target, int level, int x, int y, int z, int w, int h, int d, int glFmt, int glType, int[] pixels) {
        if (pixels == null || pixels.length == 0) return;
        ByteBuffer tmp = MemoryUtil.memAlloc(pixels.length * Integer.BYTES);
        try {
            tmp.order(ByteOrder.nativeOrder()).asIntBuffer().put(pixels);
            texSubImage3D(target, level, x, y, z, w, h, d, glFmt, glType, MemoryUtil.memAddress(tmp));
        } finally {
            MemoryUtil.memFree(tmp);
        }
    }

    public static void texSubImage3D(int target, int level, int x, int y, int z, int w, int h, int d, int glFmt, int glType, float[] pixels) {
        if (pixels == null || pixels.length == 0) return;
        ByteBuffer tmp = MemoryUtil.memAlloc(pixels.length * Float.BYTES);
        try {
            tmp.order(ByteOrder.nativeOrder()).asFloatBuffer().put(pixels);
            texSubImage3D(target, level, x, y, z, w, h, d, glFmt, glType, MemoryUtil.memAddress(tmp));
        } finally {
            MemoryUtil.memFree(tmp);
        }
    }

    public static void texParameteri(int target, int pname, int param) {
        int texId = getBoundTexture(target);
        if (texId <= 0) return;
        TexMeta meta = TEX_META.computeIfAbsent(texId, k -> new TexMeta(slotForTarget(target)));
        switch (pname) {
            case GL_TEXTURE_MIN_FILTER -> {
                meta.linear = (param == GL_LINEAR || param == GL_LINEAR_MIPMAP_LINEAR || param == GL_LINEAR_MIPMAP_NEAREST);
                meta.mipmapped = (param == GL_NEAREST_MIPMAP_NEAREST || param == GL_LINEAR_MIPMAP_NEAREST
                    || param == GL_NEAREST_MIPMAP_LINEAR || param == GL_LINEAR_MIPMAP_LINEAR);
            }
            case GL_TEXTURE_MAG_FILTER -> meta.linear = (param != GL_NEAREST);
            case GL_TEXTURE_WRAP_S -> meta.clampS = (param != GL_REPEAT);
            case GL_TEXTURE_WRAP_T -> meta.clampT = (param != GL_REPEAT);
            case GL_TEXTURE_WRAP_R -> meta.clampR = (param != GL_REPEAT);
            default -> { return; }
        }
        if (metalReady()) {
            MetalNative.glSetTextureSampler(ctx(), texId, meta.linear, meta.clampS, meta.clampT, meta.clampR, meta.mipmapped);
        }
    }

    public static void generateMipmap(int target) {
        int texId = getBoundTexture(target);
        if (texId <= 0 || !metalReady()) return;
        MetalNative.glGenerateMipmap(ctx(), texId);
    }

    public static void deleteTexture(int texId) {
        if (texId <= 0) return;
        TEX_META.remove(texId);
        synchronized (STATE_LOCK) {
            for (int u = 0; u < MAX_TEX_UNITS; u++) {
                for (int s = 0; s < 5; s++) {
                    if (BOUND_TEX[u][s] == texId) BOUND_TEX[u][s] = 0;
                }
            }
        }
        if (metalReady()) {
            MetalNative.glDestroyTexture(ctx(), texId);
        }
    }

    // -------------------------------------------------------------------------
    // VAO & vertex attribute state
    // -------------------------------------------------------------------------

    public static void bindVertexArray(int vao) {
        synchronized (STATE_LOCK) {
            activeVao = Math.max(0, vao);
            if (activeVao > 0) {
                VAOS.computeIfAbsent(activeVao, k -> new VaoState());
            }
        }
    }

    public static void deleteVertexArray(int vao) {
        if (vao <= 0) return;
        synchronized (STATE_LOCK) {
            VAOS.remove(vao);
            if (activeVao == vao) activeVao = 0;
        }
    }

    public static void enableVertexAttribArray(int index) {
        if (index < 0 || index >= MAX_ATTRIBS) return;
        synchronized (STATE_LOCK) {
            currentVao().attribs[index].enabled = true;
        }
    }

    public static void disableVertexAttribArray(int index) {
        if (index < 0 || index >= MAX_ATTRIBS) return;
        synchronized (STATE_LOCK) {
            currentVao().attribs[index].enabled = false;
        }
    }

    public static void vertexAttribPointer(int index, int size, int type, boolean normalized, int stride, long offset, int arrayBufferId) {
        if (index < 0 || index >= MAX_ATTRIBS) return;
        synchronized (STATE_LOCK) {
            AttribState a = currentVao().attribs[index];
            a.bufferId = arrayBufferId;
            a.size = size;
            a.glType = type;
            a.normalized = normalized;
            a.isInt = false;
            a.stride = stride;
            a.offset = (int) Math.max(0L, offset);
        }
    }

    public static void vertexAttribIPointer(int index, int size, int type, int stride, long offset, int arrayBufferId) {
        if (index < 0 || index >= MAX_ATTRIBS) return;
        synchronized (STATE_LOCK) {
            AttribState a = currentVao().attribs[index];
            a.bufferId = arrayBufferId;
            a.size = size;
            a.glType = type;
            a.normalized = false;
            a.isInt = true;
            a.stride = stride;
            a.offset = (int) Math.max(0L, offset);
        }
    }

    public static void vertexAttribDivisor(int index, int divisor) {
        if (index < 0 || index >= MAX_ATTRIBS) return;
        synchronized (STATE_LOCK) {
            currentVao().attribs[index].divisor = Math.max(0, divisor);
        }
    }

    // -------------------------------------------------------------------------
    // Render state
    // -------------------------------------------------------------------------

    public static void setCap(int cap, boolean enabled) {
        synchronized (STATE_LOCK) {
            switch (cap) {
                case GL_BLEND -> blendEnabled = enabled;
                case GL_DEPTH_TEST -> depthTest = enabled;
                case GL_CULL_FACE -> cullEnabled = enabled;
                case GL_SCISSOR_TEST -> scissorEnabled = enabled;
                case GL_STENCIL_TEST -> stencilTest = enabled;
                case GL_POLYGON_OFFSET_FILL -> polyOffsetEnabled = enabled;
                case GL_RASTERIZER_DISCARD -> rasterizerDiscard = enabled;
                default -> {}
            }
        }
    }

    public static void stencilFunc(int func, int ref, int mask) {
        synchronized (STATE_LOCK) {
            if (func >= 0x0200 && func <= 0x0207) {
                stencilFunc = func - 0x0200;
            }
            stencilRef = ref & 0xFF;
            stencilReadMask = mask & 0xFF;
        }
    }

    public static void stencilOp(int sfail, int dpfail, int dppass) {
        synchronized (STATE_LOCK) {
            stencilFail = glStencilOpToIdx(sfail);
            stencilDepthFail = glStencilOpToIdx(dpfail);
            stencilPass = glStencilOpToIdx(dppass);
        }
    }

    public static void stencilMask(int mask) {
        synchronized (STATE_LOCK) {
            stencilWriteMask = mask & 0xFF;
        }
    }

    public static void clearColor(float r, float g, float b, float a) {
        synchronized (STATE_LOCK) {
            clearR = r; clearG = g; clearB = b; clearA = a;
        }
    }

    public static void clearDepth(double depth) {
        synchronized (STATE_LOCK) {
            clearDepth = (float) Math.max(0.0, Math.min(1.0, depth));
        }
    }

    public static void clearStencil(int s) {
        synchronized (STATE_LOCK) {
            clearStencil = s & 0xFF;
        }
    }

    public static void clearFramebuffer(int fboId, int glMask) {
        if (!metalReady()) return;
        int m = 0;
        if ((glMask & 0x4000) != 0) m |= 1; // GL_COLOR_BUFFER_BIT
        if ((glMask & 0x0100) != 0) m |= 2; // GL_DEPTH_BUFFER_BIT
        if ((glMask & 0x0400) != 0) m |= 4; // GL_STENCIL_BUFFER_BIT
        if (m == 0) return;
        float r, g, b, a, d;
        int s;
        synchronized (STATE_LOCK) {
            r = clearR; g = clearG; b = clearB; a = clearA;
            d = clearDepth; s = clearStencil;
        }
        long c = ctx();
        com.metalmc.render.MCommandEncoder.flush(c);
        if (fboId > 0) {
            MetalNative.glClearCustomFbo(c, fboId, r, g, b, a, d, s, m);
        } else {
            int rtFbo = com.metalmc.render.MRenderSystem.getBoundFboId();
            if (rtFbo > 0) {
                com.metalmc.render.MRenderSystem.diagLogClear("GL->RT", rtFbo, m & 3, r, g, b, a, d);
                MetalNative.clearRenderTarget(c, rtFbo, r, g, b, a, d, m & 3);
            } else {
                com.metalmc.render.MRenderSystem.diagLogClear("GL", 0, m & 3, r, g, b, a, d);
                MetalNative.clearRenderTarget(c, 0, r, g, b, a, d, m & 3);
            }
        }
    }

    private static int glStencilOpToIdx(int op) {
        return switch (op) {
            case 0x0000 -> 1; // GL_ZERO -> MTLStencilOperationZero
            case 0x1E01 -> 2; // GL_REPLACE -> Replace
            case 0x1E02 -> 3; // GL_INCR -> IncrementClamp
            case 0x1E03 -> 4; // GL_DECR -> DecrementClamp
            case 0x150A -> 5; // GL_INVERT -> Invert
            case 0x8507 -> 6; // GL_INCR_WRAP -> IncrementWrap
            case 0x8508 -> 7; // GL_DECR_WRAP -> DecrementWrap
            default -> 0;     // GL_KEEP -> Keep
        };
    }

    public static void blendFunc(int sfactor, int dfactor) {
        blendFuncSeparate(sfactor, dfactor, sfactor, dfactor);
    }

    public static void blendFuncSeparate(int srcRgb, int dstRgb, int srcAlpha, int dstAlpha) {
        synchronized (STATE_LOCK) {
            blendSrcRgb = glBlendFactorToIdx(srcRgb);
            blendDstRgb = glBlendFactorToIdx(dstRgb);
            blendSrcAlpha = glBlendFactorToIdx(srcAlpha);
            blendDstAlpha = glBlendFactorToIdx(dstAlpha);
        }
    }

    public static void blendEquation(int mode) {
        synchronized (STATE_LOCK) {
            blendOp = switch (mode) {
                case 0x800A -> 1; // GL_FUNC_SUBTRACT
                case 0x800B -> 2; // GL_FUNC_REVERSE_SUBTRACT
                case 0x8007 -> 3; // GL_MIN
                case 0x8008 -> 4; // GL_MAX
                default -> 0;     // GL_FUNC_ADD
            };
        }
    }

    public static void depthMask(boolean flag) {
        synchronized (STATE_LOCK) {
            depthWrite = flag;
        }
    }

    public static void depthFunc(int func) {
        synchronized (STATE_LOCK) {
            if (func >= 0x0200 && func <= 0x0207) {
                depthFunc = func - 0x0200;
            }
        }
    }

    public static void colorMask(boolean r, boolean g, boolean b, boolean a) {
        synchronized (STATE_LOCK) {
            colorMask = (r ? 1 : 0) | (g ? 2 : 0) | (b ? 4 : 0) | (a ? 8 : 0);
        }
    }

    public static void cullFace(int mode) {
        synchronized (STATE_LOCK) {
            cullFaceMode = mode;
        }
    }

    public static void frontFace(int mode) {
        synchronized (STATE_LOCK) {
            frontFaceCCW = (mode == GL_CCW || mode != GL_CW);
        }
    }

    public static void polygonOffset(float factor, float units) {
        synchronized (STATE_LOCK) {
            polyFactor = factor;
            polyUnits = units;
        }
    }

    public static void viewport(int x, int y, int w, int h) {
        synchronized (STATE_LOCK) {
            vpX = x; vpY = y; vpW = Math.max(0, w); vpH = Math.max(0, h);
        }
    }

    public static void scissor(int x, int y, int w, int h) {
        synchronized (STATE_LOCK) {
            scX = x; scY = y; scW = Math.max(0, w); scH = Math.max(0, h);
        }
    }

    // -------------------------------------------------------------------------
    // Transform Feedback & FBO
    // -------------------------------------------------------------------------

    public static void beginTransformFeedback(int primitiveMode) {
        int tfBuf0;
        boolean shouldLog;
        synchronized (STATE_LOCK) {
            tfActive = true;
            tfPrimitiveMode = primitiveMode;
            tfBuf0 = (TF_BINDINGS[0] != null) ? TF_BINDINGS[0].bufferId : 0;
            shouldLog = diagTfLogs < 4;
            if (shouldLog) diagTfLogs++;
        }
        if (shouldLog) {
            MetalMCMod.LOGGER.info("[MetalMC-GL] beginTransformFeedback(mode=0x{}, tfBuf0={}, genericTfBuf={}, caller={})",
                Integer.toHexString(primitiveMode), tfBuf0,
                GlCallsiteDispatch.getBoundBuffer(GL_TRANSFORM_FEEDBACK_BUFFER),
                MRenderSystem.diagCaller());
        }
    }

    public static void endTransformFeedback() {
        synchronized (STATE_LOCK) {
            tfActive = false;
            tfPrimitiveMode = 0;
        }
    }

    public static void framebufferTexture2D(int fboId, int attachment, int textarget, int texId, int level) {
        if (fboId <= 0 || !metalReady()) return;
        if (attachment >= GL_COLOR_ATTACHMENT0 && attachment <= GL_COLOR_ATTACHMENT7) {
            int slot = attachment - GL_COLOR_ATTACHMENT0;
            MetalNative.glRegisterFboAttachmentEx(ctx(), fboId, slot, texId, Math.max(0, level));
        } else if (attachment == GL_DEPTH_ATTACHMENT) {
            MetalNative.glRegisterFboAttachmentEx(ctx(), fboId, 8, texId, Math.max(0, level));
        } else if (attachment == GL_DEPTH_STENCIL_ATTACHMENT) {
            MetalNative.glRegisterFboAttachmentEx(ctx(), fboId, 9, texId, Math.max(0, level));
        } else if (attachment == GL_STENCIL_ATTACHMENT) {
            MetalNative.glRegisterFboAttachmentEx(ctx(), fboId, 10, texId, Math.max(0, level));
        }
    }

    public static void setDrawBuffers(int fboId, int[] bufs, int count) {
        if (bufs == null || count <= 0) return;
        int n = Math.min(MAX_MRT_BUFFERS, count);
        int[] slots = new int[MAX_MRT_BUFFERS];
        synchronized (STATE_LOCK) {
            for (int i = 0; i < MAX_MRT_BUFFERS; i++) {
                if (i < n) {
                    int b = bufs[i];
                    if (b >= GL_COLOR_ATTACHMENT0 && b <= GL_COLOR_ATTACHMENT7) {
                        slots[i] = b - GL_COLOR_ATTACHMENT0;
                    } else if (b == GL_NONE) {
                        slots[i] = -1;
                    } else {
                        slots[i] = 0;
                    }
                } else {
                    slots[i] = -1;
                }
                DRAW_BUFFERS[i] = slots[i];
            }
            drawBufferCount = n;
        }
        if (fboId > 0 && metalReady()) {
            MetalNative.glSetFboDrawBuffers(ctx(), fboId, slots, n);
        }
    }

    public static void bindRenderbuffer(int renderbuffer) {
        synchronized (STATE_LOCK) {
            boundRenderbuffer = Math.max(0, renderbuffer);
        }
    }

    public static void deleteRenderbuffer(int renderbuffer) {
        if (renderbuffer <= 0) return;
        synchronized (STATE_LOCK) {
            if (boundRenderbuffer == renderbuffer) boundRenderbuffer = 0;
        }
        if (metalReady()) {
            MetalNative.glDestroyTexture(ctx(), RBO_TEX_BASE + renderbuffer);
        }
    }

    public static void renderbufferStorage(int internalformat, int width, int height) {
        int rbo;
        synchronized (STATE_LOCK) {
            rbo = boundRenderbuffer;
        }
        if (rbo <= 0 || width <= 0 || height <= 0 || !metalReady()) return;
        int glFmt = 0x1908; // GL_RGBA
        int glType = GL_UNSIGNED_BYTE;
        if (internalformat == 0x81A5 || internalformat == 0x81A6 || internalformat == 0x81A7 || internalformat == 0x8CAC || internalformat == 0x1902) {
            glFmt = 0x1902; // GL_DEPTH_COMPONENT
            glType = 0x1406; // GL_FLOAT
        } else if (internalformat == 0x88F0 || internalformat == 0x84F9 || internalformat == 0x8CAD || internalformat == 0x88F1) {
            glFmt = 0x84F9; // GL_DEPTH_STENCIL
            glType = 0x84FA; // GL_UNSIGNED_INT_24_8
        } else if (internalformat == 0x8D48 || internalformat == 0x1901) {
            glFmt = 0x1901; // GL_STENCIL_INDEX
            glType = GL_UNSIGNED_BYTE;
        }
        MetalNative.glUploadTexture2D(ctx(), RBO_TEX_BASE + rbo, 0x0DE1, 0, 0, 0, width, height, internalformat, glFmt, glType, 0L, 1, width, height);
    }

    public static void framebufferRenderbuffer(int fboId, int attachment, int renderbuffer) {
        if (fboId <= 0) return;
        int texId = renderbuffer > 0 ? (RBO_TEX_BASE + renderbuffer) : 0;
        framebufferTexture2D(fboId, attachment, 0x0DE1, texId, 0);
    }

    public static void blitFramebuffer(int srcFboId, int dstFboId, int sx0, int sy0, int sx1, int sy1, int dx0, int dy0, int dx1, int dy1, int glMask, int filter) {
        if (!metalReady()) return;
        int m = 0;
        if ((glMask & 0x4000) != 0) m |= 1;
        if ((glMask & 0x0100) != 0) m |= 2;
        if ((glMask & 0x0400) != 0) m |= 4;
        if (m == 0) return;
        boolean linear = (filter == 0x2601); // GL_LINEAR
        MetalNative.glBlitCustomFbo(ctx(), srcFboId, dstFboId, sx0, sy0, sx1, sy1, dx0, dy0, dx1, dy1, m, linear);
    }

    public static void copyTexSubImage2D(int readFboId, int target, int level, int xoff, int yoff, int x, int y, int width, int height) {
        if (!metalReady() || width <= 0 || height <= 0) return;
        int texId = getBoundTexture(target);
        if (texId <= 0) return;
        MetalNative.glCopyTexSubImage2D(ctx(), readFboId, texId, Math.max(0, level), xoff, yoff, x, y, width, height);
    }

    public static boolean readPixels(int readFboId, int x, int y, int width, int height, int format, int type, long dstPtr, int dstBytes) {
        if (!metalReady() || dstPtr == 0L || width <= 0 || height <= 0 || dstBytes <= 0) return false;
        return MetalNative.glReadFboPixels(ctx(), readFboId, x, y, width, height, format, type, dstPtr, dstBytes);
    }

    public static boolean getTexImage(int target, int level, int format, int type, long dstPtr, int dstBytes) {
        if (!metalReady() || dstPtr == 0L || dstBytes <= 0) return false;
        int texId = getBoundTexture(target);
        if (texId <= 0) return false;
        return MetalNative.glGetTexImage(ctx(), texId, Math.max(0, level), format, type, dstPtr, dstBytes);
    }

    public static void deleteFramebuffer(int fboId) {
        if (fboId <= 0 || !metalReady()) return;
        MetalNative.glDeleteFbo(ctx(), fboId);
    }

    // -------------------------------------------------------------------------
    // Uniform staging into active GlProgramRuntime uniform buffer
    // -------------------------------------------------------------------------

    private static UniformInfo resolveUniform(int location) {
        if (location < 0) return null;
        return GlProgramRuntime.findActiveUniformByLocation(location);
    }

    private static int uniformOffset(UniformInfo u, int location) {
        int elem = Math.max(0, location - u.location());
        return u.offset() + elem * u.elementStride();
    }

    public static void uniform1i(int loc, int v0) {
        UniformInfo u = resolveUniform(loc);
        if (u == null) return;
        if (u.isSampler() || u.isBufferTexture()) {
            GlProgramRuntime.setActiveSamplerUnit(u.bindingSlot(), u.isBufferTexture(), v0);
            return;
        }
        ByteBuffer buf = GlProgramRuntime.currentUniformBuffer();
        if (buf == null) return;
        int off = uniformOffset(u, loc);
        if (off + 4 <= buf.capacity()) buf.putInt(off, v0);
    }

    public static void uniform2i(int loc, int v0, int v1) {
        UniformInfo u = resolveUniform(loc);
        ByteBuffer buf = GlProgramRuntime.currentUniformBuffer();
        if (u == null || buf == null || u.isSampler()) return;
        int off = uniformOffset(u, loc);
        if (off + 8 <= buf.capacity()) { buf.putInt(off, v0); buf.putInt(off + 4, v1); }
    }

    public static void uniform3i(int loc, int v0, int v1, int v2) {
        UniformInfo u = resolveUniform(loc);
        ByteBuffer buf = GlProgramRuntime.currentUniformBuffer();
        if (u == null || buf == null || u.isSampler()) return;
        int off = uniformOffset(u, loc);
        if (off + 12 <= buf.capacity()) {
            buf.putInt(off, v0); buf.putInt(off + 4, v1); buf.putInt(off + 8, v2);
        }
    }

    public static void uniform4i(int loc, int v0, int v1, int v2, int v3) {
        UniformInfo u = resolveUniform(loc);
        ByteBuffer buf = GlProgramRuntime.currentUniformBuffer();
        if (u == null || buf == null || u.isSampler()) return;
        int off = uniformOffset(u, loc);
        if (off + 16 <= buf.capacity()) {
            buf.putInt(off, v0); buf.putInt(off + 4, v1); buf.putInt(off + 8, v2); buf.putInt(off + 12, v3);
        }
    }

    public static void uniform1f(int loc, float v0) {
        UniformInfo u = resolveUniform(loc);
        ByteBuffer buf = GlProgramRuntime.currentUniformBuffer();
        if (u == null || buf == null || u.isSampler()) return;
        int off = uniformOffset(u, loc);
        if (off + 4 <= buf.capacity()) buf.putFloat(off, v0);
    }

    public static void uniform2f(int loc, float v0, float v1) {
        UniformInfo u = resolveUniform(loc);
        ByteBuffer buf = GlProgramRuntime.currentUniformBuffer();
        if (u == null || buf == null || u.isSampler()) return;
        int off = uniformOffset(u, loc);
        if (off + 8 <= buf.capacity()) { buf.putFloat(off, v0); buf.putFloat(off + 4, v1); }
    }

    public static void uniform3f(int loc, float v0, float v1, float v2) {
        UniformInfo u = resolveUniform(loc);
        ByteBuffer buf = GlProgramRuntime.currentUniformBuffer();
        if (u == null || buf == null || u.isSampler()) return;
        int off = uniformOffset(u, loc);
        if (off + 12 <= buf.capacity()) {
            buf.putFloat(off, v0); buf.putFloat(off + 4, v1); buf.putFloat(off + 8, v2);
        }
    }

    public static void uniform4f(int loc, float v0, float v1, float v2, float v3) {
        UniformInfo u = resolveUniform(loc);
        ByteBuffer buf = GlProgramRuntime.currentUniformBuffer();
        if (u == null || buf == null || u.isSampler()) return;
        int off = uniformOffset(u, loc);
        if (off + 16 <= buf.capacity()) {
            buf.putFloat(off, v0); buf.putFloat(off + 4, v1); buf.putFloat(off + 8, v2); buf.putFloat(off + 12, v3);
        }
    }

    private static int maxUniformElems(UniformInfo u, int location) {
        int elem = Math.max(0, location - u.location());
        return Math.max(1, u.arraySize() - elem);
    }

    public static void uniform1fv(int loc, float[] values) {
        if (values == null) return;
        UniformInfo u = resolveUniform(loc);
        ByteBuffer buf = GlProgramRuntime.currentUniformBuffer();
        if (u == null || buf == null || u.isSampler() || u.isBufferTexture()) return;
        int off = uniformOffset(u, loc);
        int count = Math.min(values.length, maxUniformElems(u, loc));
        for (int i = 0; i < count; i++) {
            int o = off + i * u.elementStride();
            if (o + 4 > buf.capacity()) break;
            buf.putFloat(o, values[i]);
        }
    }

    public static void uniform2fv(int loc, float[] values) {
        if (values == null) return;
        UniformInfo u = resolveUniform(loc);
        ByteBuffer buf = GlProgramRuntime.currentUniformBuffer();
        if (u == null || buf == null || u.isSampler() || u.isBufferTexture()) return;
        int off = uniformOffset(u, loc);
        int count = Math.min(values.length / 2, maxUniformElems(u, loc));
        for (int i = 0; i < count; i++) {
            int o = off + i * u.elementStride();
            if (o + 8 > buf.capacity()) break;
            buf.putFloat(o, values[i * 2]);
            buf.putFloat(o + 4, values[i * 2 + 1]);
        }
    }

    public static void uniform3fv(int loc, float[] values) {
        if (values == null) return;
        UniformInfo u = resolveUniform(loc);
        ByteBuffer buf = GlProgramRuntime.currentUniformBuffer();
        if (u == null || buf == null || u.isSampler() || u.isBufferTexture()) return;
        int off = uniformOffset(u, loc);
        int count = Math.min(values.length / 3, maxUniformElems(u, loc));
        for (int i = 0; i < count; i++) {
            int o = off + i * u.elementStride();
            if (o + 12 > buf.capacity()) break;
            buf.putFloat(o, values[i * 3]);
            buf.putFloat(o + 4, values[i * 3 + 1]);
            buf.putFloat(o + 8, values[i * 3 + 2]);
        }
    }

    public static void uniform4fv(int loc, float[] values) {
        if (values == null) return;
        UniformInfo u = resolveUniform(loc);
        ByteBuffer buf = GlProgramRuntime.currentUniformBuffer();
        if (u == null || buf == null || u.isSampler() || u.isBufferTexture()) return;
        int off = uniformOffset(u, loc);
        int count = Math.min(values.length / 4, maxUniformElems(u, loc));
        for (int i = 0; i < count; i++) {
            int o = off + i * u.elementStride();
            if (o + 16 > buf.capacity()) break;
            buf.putFloat(o, values[i * 4]);
            buf.putFloat(o + 4, values[i * 4 + 1]);
            buf.putFloat(o + 8, values[i * 4 + 2]);
            buf.putFloat(o + 12, values[i * 4 + 3]);
        }
    }

    public static void uniform1iv(int loc, int[] values) {
        if (values == null) return;
        UniformInfo u = resolveUniform(loc);
        if (u == null) return;
        if (u.isSampler() || u.isBufferTexture()) {
            if (values.length > 0) {
                GlProgramRuntime.setActiveSamplerUnit(u.bindingSlot(), u.isBufferTexture(), values[0]);
            }
            return;
        }
        ByteBuffer buf = GlProgramRuntime.currentUniformBuffer();
        if (buf == null) return;
        int off = uniformOffset(u, loc);
        int count = Math.min(values.length, maxUniformElems(u, loc));
        for (int i = 0; i < count; i++) {
            int o = off + i * u.elementStride();
            if (o + 4 > buf.capacity()) break;
            buf.putInt(o, values[i]);
        }
    }

    public static void uniform2iv(int loc, int[] values) {
        if (values == null) return;
        UniformInfo u = resolveUniform(loc);
        ByteBuffer buf = GlProgramRuntime.currentUniformBuffer();
        if (u == null || buf == null || u.isSampler() || u.isBufferTexture()) return;
        int off = uniformOffset(u, loc);
        int count = Math.min(values.length / 2, maxUniformElems(u, loc));
        for (int i = 0; i < count; i++) {
            int o = off + i * u.elementStride();
            if (o + 8 > buf.capacity()) break;
            buf.putInt(o, values[i * 2]);
            buf.putInt(o + 4, values[i * 2 + 1]);
        }
    }

    public static void uniform3iv(int loc, int[] values) {
        if (values == null) return;
        UniformInfo u = resolveUniform(loc);
        ByteBuffer buf = GlProgramRuntime.currentUniformBuffer();
        if (u == null || buf == null || u.isSampler() || u.isBufferTexture()) return;
        int off = uniformOffset(u, loc);
        int count = Math.min(values.length / 3, maxUniformElems(u, loc));
        for (int i = 0; i < count; i++) {
            int o = off + i * u.elementStride();
            if (o + 12 > buf.capacity()) break;
            buf.putInt(o, values[i * 3]);
            buf.putInt(o + 4, values[i * 3 + 1]);
            buf.putInt(o + 8, values[i * 3 + 2]);
        }
    }

    public static void uniform4iv(int loc, int[] values) {
        if (values == null) return;
        UniformInfo u = resolveUniform(loc);
        ByteBuffer buf = GlProgramRuntime.currentUniformBuffer();
        if (u == null || buf == null || u.isSampler() || u.isBufferTexture()) return;
        int off = uniformOffset(u, loc);
        int count = Math.min(values.length / 4, maxUniformElems(u, loc));
        for (int i = 0; i < count; i++) {
            int o = off + i * u.elementStride();
            if (o + 16 > buf.capacity()) break;
            buf.putInt(o, values[i * 4]);
            buf.putInt(o + 4, values[i * 4 + 1]);
            buf.putInt(o + 8, values[i * 4 + 2]);
            buf.putInt(o + 12, values[i * 4 + 3]);
        }
    }

    public static void uniformMatrix2fv(int loc, boolean transpose, float[] values) {
        if (values == null || values.length < 4) return;
        UniformInfo u = resolveUniform(loc);
        ByteBuffer buf = GlProgramRuntime.currentUniformBuffer();
        if (u == null || buf == null) return;
        int off = uniformOffset(u, loc);
        int mats = Math.min(values.length / 4, maxUniformElems(u, loc));
        for (int m = 0; m < mats; m++) {
            int base = m * 4;
            int o = off + m * u.elementStride();
            if (o + 16 > buf.capacity()) break;
            if (!transpose) {
                buf.putFloat(o, values[base]); buf.putFloat(o + 4, values[base + 1]);
                buf.putFloat(o + 8, values[base + 2]); buf.putFloat(o + 12, values[base + 3]);
            } else {
                buf.putFloat(o, values[base]); buf.putFloat(o + 4, values[base + 2]);
                buf.putFloat(o + 8, values[base + 1]); buf.putFloat(o + 12, values[base + 3]);
            }
        }
    }

    /** Writes GLSL mat3 into Metal float3x3 (3 columns of float3 padded to 16 bytes each = 48 bytes). */
    public static void uniformMatrix3fv(int loc, boolean transpose, float[] values) {
        if (values == null || values.length < 9) return;
        UniformInfo u = resolveUniform(loc);
        ByteBuffer buf = GlProgramRuntime.currentUniformBuffer();
        if (u == null || buf == null) return;
        int off = uniformOffset(u, loc);
        int mats = Math.min(values.length / 9, maxUniformElems(u, loc));
        for (int m = 0; m < mats; m++) {
            int b = m * 9;
            int o = off + m * u.elementStride();
            if (o + 48 > buf.capacity()) break;
            for (int col = 0; col < 3; col++) {
                int co = o + col * 16;
                if (!transpose) {
                    buf.putFloat(co, values[b + col * 3]);
                    buf.putFloat(co + 4, values[b + col * 3 + 1]);
                    buf.putFloat(co + 8, values[b + col * 3 + 2]);
                } else {
                    buf.putFloat(co, values[b + col]);
                    buf.putFloat(co + 4, values[b + 3 + col]);
                    buf.putFloat(co + 8, values[b + 6 + col]);
                }
                buf.putFloat(co + 12, 0.0f);
            }
        }
    }

    public static void uniformMatrix4fv(int loc, boolean transpose, float[] values) {
        if (values == null || values.length < 16) return;
        UniformInfo u = resolveUniform(loc);
        ByteBuffer buf = GlProgramRuntime.currentUniformBuffer();
        if (u == null || buf == null) return;
        int off = uniformOffset(u, loc);
        int mats = Math.min(values.length / 16, maxUniformElems(u, loc));
        for (int m = 0; m < mats; m++) {
            int b = m * 16;
            int o = off + m * u.elementStride();
            if (o + 64 > buf.capacity()) break;
            for (int col = 0; col < 4; col++) {
                int co = o + col * 16;
                if (!transpose) {
                    buf.putFloat(co, values[b + col * 4]);
                    buf.putFloat(co + 4, values[b + col * 4 + 1]);
                    buf.putFloat(co + 8, values[b + col * 4 + 2]);
                    buf.putFloat(co + 12, values[b + col * 4 + 3]);
                } else {
                    buf.putFloat(co, values[b + col]);
                    buf.putFloat(co + 4, values[b + 4 + col]);
                    buf.putFloat(co + 8, values[b + 8 + col]);
                    buf.putFloat(co + 12, values[b + 12 + col]);
                }
            }
        }
    }

    public static void uniformMatrix2fv(int loc, boolean transpose, FloatBuffer values) {
        if (values == null || values.remaining() < 4) return;
        float[] arr = new float[values.remaining()];
        values.duplicate().get(arr);
        uniformMatrix2fv(loc, transpose, arr);
    }

    public static void uniformMatrix3fv(int loc, boolean transpose, FloatBuffer values) {
        if (values == null || values.remaining() < 9) return;
        float[] arr = new float[values.remaining()];
        values.duplicate().get(arr);
        uniformMatrix3fv(loc, transpose, arr);
    }

    public static void uniformMatrix4fv(int loc, boolean transpose, FloatBuffer values) {
        if (values == null || values.remaining() < 16) return;
        float[] arr = new float[values.remaining()];
        values.duplicate().get(arr);
        uniformMatrix4fv(loc, transpose, arr);
    }

    public static void uniform1fv(int loc, FloatBuffer values) {
        if (values == null || !values.hasRemaining()) return;
        float[] arr = new float[values.remaining()];
        values.duplicate().get(arr);
        uniform1fv(loc, arr);
    }

    public static void uniform2fv(int loc, FloatBuffer values) {
        if (values == null || values.remaining() < 2) return;
        float[] arr = new float[values.remaining()];
        values.duplicate().get(arr);
        uniform2fv(loc, arr);
    }

    public static void uniform3fv(int loc, FloatBuffer values) {
        if (values == null || values.remaining() < 3) return;
        float[] arr = new float[values.remaining()];
        values.duplicate().get(arr);
        uniform3fv(loc, arr);
    }

    public static void uniform4fv(int loc, FloatBuffer values) {
        if (values == null || values.remaining() < 4) return;
        float[] arr = new float[values.remaining()];
        values.duplicate().get(arr);
        uniform4fv(loc, arr);
    }

    public static void uniform1iv(int loc, IntBuffer values) {
        if (values == null || !values.hasRemaining()) return;
        int[] arr = new int[values.remaining()];
        values.duplicate().get(arr);
        uniform1iv(loc, arr);
    }

    public static void uniform2iv(int loc, IntBuffer values) {
        if (values == null || values.remaining() < 2) return;
        int[] arr = new int[values.remaining()];
        values.duplicate().get(arr);
        uniform2iv(loc, arr);
    }

    public static void uniform3iv(int loc, IntBuffer values) {
        if (values == null || values.remaining() < 3) return;
        int[] arr = new int[values.remaining()];
        values.duplicate().get(arr);
        uniform3iv(loc, arr);
    }

    public static void uniform4iv(int loc, IntBuffer values) {
        if (values == null || values.remaining() < 4) return;
        int[] arr = new int[values.remaining()];
        values.duplicate().get(arr);
        uniform4iv(loc, arr);
    }

    // -------------------------------------------------------------------------
    // Draw & Compute Execution
    // -------------------------------------------------------------------------

    public static boolean drawArrays(int mode, int first, int count, int instanceCount, int fboId) {
        return executeDraw(mode, first, count, Math.max(1, instanceCount), 0, 0, 0L, fboId);
    }

    public static boolean drawElements(int mode, int count, int glIndexType, long indexByteOffset, int instanceCount, int baseVertex, int fboId) {
        int ibo;
        synchronized (STATE_LOCK) {
            ibo = currentVao().elementArrayBuffer;
        }
        int idxType = glIndexTypeCode(glIndexType);
        return executeDraw(mode, baseVertex, count, Math.max(1, instanceCount), idxType, ibo, indexByteOffset, fboId);
    }

    public static boolean drawElementsClientBuffer(int mode, int count, int glIndexType, ByteBuffer indices, int instanceCount, int baseVertex, int fboId) {
        if (indices == null || count <= 0 || !metalReady()) return false;
        int bytes = indices.remaining();
        if (bytes <= 0) return false;
        uploadBufferData(SCRATCH_IBO_ID, indices);
        return executeDraw(mode, baseVertex, count, Math.max(1, instanceCount), glIndexTypeCode(glIndexType), SCRATCH_IBO_ID, 0L, fboId);
    }

    private static boolean executeDraw(
        int glMode,
        int firstOrBaseVertex,
        int count,
        int instanceCount,
        int indexType,
        int indexBufId,
        long indexByteOffset,
        int fboId
    ) {
        if (!metalReady() || count <= 0 || instanceCount <= 0) return false;
        int progId = GlProgramRuntime.currentProgram();
        if (progId <= 0) {
            if (diagSkipLogs < 8) {
                diagSkipLogs++;
                com.metalmc.render.MPipeline bp = MRenderSystem.boundPipeline();
                int vaoId;
                int tfBuf0;
                boolean tfOn;
                boolean rdOn;
                StringBuilder attrsDesc = new StringBuilder();
                StringBuilder tbosDesc = new StringBuilder();
                synchronized (STATE_LOCK) {
                    vaoId = activeVao;
                    tfBuf0 = TF_BINDINGS[0] != null ? TF_BINDINGS[0].bufferId : 0;
                    tfOn = tfActive;
                    rdOn = rasterizerDiscard;
                    VaoState vao = currentVao();
                    for (int ai = 0; ai < MAX_ATTRIBS; ai++) {
                        AttribState as = vao.attribs[ai];
                        if (as.enabled) {
                            if (attrsDesc.length() > 0) attrsDesc.append(',');
                            attrsDesc.append(ai).append(":b").append(as.bufferId)
                                .append('/').append(as.size).append('x')
                                .append(Integer.toHexString(as.glType))
                                .append("/s").append(as.stride)
                                .append("/o").append(as.offset);
                        }
                    }
                    for (int u = 0; u < MAX_TEX_UNITS; u++) {
                        int t = BOUND_TEX[u][4];
                        if (t > 0) {
                            TexMeta tm = TEX_META.get(t);
                            if (tbosDesc.length() > 0) tbosDesc.append(',');
                            tbosDesc.append(u).append(":t").append(t)
                                .append("->b").append(tm != null ? tm.tboBufferId : 0);
                        }
                    }
                }
                int tex0;
                synchronized (STATE_LOCK) {
                    tex0 = BOUND_TEX[0][0];
                }
                MetalMCMod.LOGGER.warn(
                    "[MetalMC-GL] draw skipped: no active program (mode={} count={} inst={} idxType={} ibo={} vao={} fbo={} tf={} tfBuf0={} genericTfBuf={} discard={} lastProg={} boundPipeline={} tex0={} attrs=[{}] tbos=[{}])",
                    glMode, count, instanceCount, indexType, indexBufId, vaoId, fboId, tfOn, tfBuf0,
                    GlCallsiteDispatch.getBoundBuffer(GL_TRANSFORM_FEEDBACK_BUFFER), rdOn,
                    GlProgramRuntime.lastNonZeroProgram(), bp != null ? bp.name() : "null", tex0, attrsDesc, tbosDesc
                );
                if (diagSkipLogs == 1) {
                    StringBuilder sb = new StringBuilder();
                    StackTraceElement[] st = Thread.currentThread().getStackTrace();
                    int added = 0;
                    for (int i = 2; i < st.length && added < 6; i++) {
                        String cn = st[i].getClassName();
                        if (!cn.startsWith("com.metalmc.") && !cn.startsWith("java.lang.")) {
                            if (added > 0) sb.append(" <- ");
                            sb.append(cn).append('.').append(st[i].getMethodName()).append(':').append(st[i].getLineNumber());
                            added++;
                        }
                    }
                    MetalMCMod.LOGGER.warn("[MetalMC-GL] first skipped draw stack: {}", sb);
                }
            }
            return false;
        }

        int metalProgId = GlProgramRuntime.ensureCompiledMetalHandle(progId);
        ProgramLayout layout = GlProgramRuntime.getActiveLayout();
        if (metalProgId <= 0 || layout == null || layout.hasCompute()) {
            if (diagSkipLogs < 12) {
                diagSkipLogs++;
                MetalMCMod.LOGGER.warn("[MetalMC-GL] draw skipped: prog={} metalHandle={} hasLayout={} validLayout={} compute={}",
                    progId, metalProgId, layout != null, layout != null && layout.isValid(), layout != null && layout.hasCompute());
            }
            return false;
        }

        ByteBuffer uniformBuf = GlProgramRuntime.currentUniformBuffer();
        int[] texUnits = GlProgramRuntime.currentSamplerUnits();
        int[] tboUnits = GlProgramRuntime.currentTboUnits();

        synchronized (STATE_LOCK) {
            // Pack vertex attributes for all program-declared attributes
            VaoState vao = currentVao();
            int packedCount = 0;
            ATTRIB_PACK.clear();
            for (AttribInfo ai : layout.attributes()) {
                int loc = ai.location();
                if (loc < 0 || loc >= MAX_ATTRIBS || packedCount >= MAX_ATTRIBS) continue;
                AttribState as = vao.attribs[loc];
                int base = packedCount * 32;
                ATTRIB_PACK.putInt(base, loc);
                ATTRIB_PACK.putInt(base + 4, as.enabled ? as.bufferId : 0);
                ATTRIB_PACK.putInt(base + 8, as.enabled ? Math.max(1, as.size) : 4);
                ATTRIB_PACK.putInt(base + 12, as.enabled ? as.glType : 0x1406);
                int flags = (as.normalized ? 1 : 0) | ((as.isInt || ai.isInteger()) ? 2 : 0);
                ATTRIB_PACK.putInt(base + 16, flags);
                ATTRIB_PACK.putInt(base + 20, as.enabled ? as.stride : 0);
                ATTRIB_PACK.putInt(base + 24, as.enabled ? as.offset : 0);
                ATTRIB_PACK.putInt(base + 28, as.enabled ? as.divisor : 0);
                packedCount++;
            }

            // Resolve textures 0..15
            for (int i = 0; i < MAX_TEX_UNITS; i++) {
                DRAW_TEX_IDS[i] = 0;
                DRAW_TEX_TYPES[i] = 0;
            }
            for (TextureBindingInfo tb : layout.textureBindings()) {
                int slot = tb.slot();
                if (slot < 0 || slot >= MAX_TEX_UNITS) continue;
                int unit = (texUnits != null && slot < texUnits.length) ? texUnits[slot] : slot;
                unit = Math.max(0, Math.min(MAX_TEX_UNITS - 1, unit));
                int kindIdx = tb.kind().metalTexType;
                int texId = BOUND_TEX[unit][kindIdx];
                if (texId == 0 && kindIdx == 0 && unit < 3) texId = MTextureSelector.getBoundId(unit);
                DRAW_TEX_IDS[slot] = texId;
                DRAW_TEX_TYPES[slot] = kindIdx;
            }

            // Resolve texture buffers / SSBOs 0..11 + write _gl_tbo_comps into uniformBuf
            for (int i = 0; i < 12; i++) {
                DRAW_TBO_IDS[i] = 0;
                DRAW_TBO_OFFSETS[i] = 0L;
            }
            for (TextureBindingInfo bb : layout.bufferBindings()) {
                int slot = bb.slot();
                if (slot < 0 || slot >= 12) continue;
                int comps = 4;
                if (bb.kind() == BindingKind.TEX_BUFFER) {
                    int unit = (tboUnits != null && slot < tboUnits.length) ? tboUnits[slot] : slot;
                    unit = Math.max(0, Math.min(MAX_TEX_UNITS - 1, unit));
                    int tboTexId = BOUND_TEX[unit][4];
                    TexMeta meta = tboTexId > 0 ? TEX_META.get(tboTexId) : null;
                    if (meta == null || meta.tboBufferId <= 0) {
                        int tex2d = BOUND_TEX[unit][0];
                        if (tex2d == 0 && unit < 3) tex2d = MTextureSelector.getBoundId(unit);
                        TexMeta alt = tex2d > 0 ? TEX_META.get(tex2d) : null;
                        if (alt != null && alt.tboBufferId > 0) {
                            meta = alt;
                        }
                    }
                    if (meta != null && meta.tboBufferId > 0) {
                        DRAW_TBO_IDS[slot] = meta.tboBufferId;
                        DRAW_TBO_OFFSETS[slot] = 0L;
                        comps = meta.tboComps;
                    }
                } else {
                    BufferRange r = slot < MAX_INDEXED_SLOTS ? SSBO_BINDINGS[slot] : null;
                    if (r != null) {
                        DRAW_TBO_IDS[slot] = r.bufferId;
                        DRAW_TBO_OFFSETS[slot] = r.offset;
                    }
                }
                if (uniformBuf != null && layout.tboCompsOffset() >= 0 && layout.tboCompsOffset() + slot * 4 + 4 <= uniformBuf.capacity()) {
                    uniformBuf.putInt(layout.tboCompsOffset() + slot * 4, comps);
                }
            }

            // Pack state arrays
            STATE_INTS[0] = blendEnabled ? 1 : 0;
            STATE_INTS[1] = blendSrcRgb;
            STATE_INTS[2] = blendDstRgb;
            STATE_INTS[3] = blendSrcAlpha;
            STATE_INTS[4] = blendDstAlpha;
            STATE_INTS[5] = blendOp;
            STATE_INTS[6] = depthTest ? 1 : 0;
            STATE_INTS[7] = depthWrite ? 1 : 0;
            STATE_INTS[8] = depthFunc;
            STATE_INTS[9] = cullEnabled ? (cullFaceMode == GL_FRONT ? 2 : 1) : 0;
            STATE_INTS[10] = frontFaceCCW ? 1 : 0;
            STATE_INTS[11] = colorMask;
            STATE_INTS[12] = vpX;
            STATE_INTS[13] = vpY;
            STATE_INTS[14] = vpW;
            STATE_INTS[15] = vpH;
            STATE_INTS[16] = scissorEnabled ? 1 : 0;
            STATE_INTS[17] = scX;
            STATE_INTS[18] = scY;
            STATE_INTS[19] = scW;
            STATE_INTS[20] = scH;
            STATE_INTS[21] = stencilTest ? 1 : 0;
            STATE_INTS[22] = stencilFunc;
            STATE_INTS[23] = stencilRef;
            STATE_INTS[24] = stencilReadMask;
            STATE_INTS[25] = stencilWriteMask;
            STATE_INTS[26] = stencilFail;
            STATE_INTS[27] = stencilDepthFail;
            STATE_INTS[28] = stencilPass;
            STATE_FLOATS[0] = polyOffsetEnabled ? polyFactor : 0.0f;
            STATE_FLOATS[1] = polyOffsetEnabled ? polyUnits : 0.0f;

            boolean anyTfBound = false;
            int tfSeparate = layout.isTfSeparateAttribs() ? 1 : 0;
            int[] layoutStrides = layout.tfBufferStrides();
            for (int ti = 0; ti < MAX_TF_BUFFERS; ti++) {
                BufferRange tfR = (tfActive && ti < TF_BINDINGS.length) ? TF_BINDINGS[ti] : null;
                if (tfActive && tfSeparate == 0 && ti > 0) tfR = null;
                TF_BUF_IDS[ti] = tfR != null ? tfR.bufferId : 0;
                TF_BUF_OFFSETS[ti] = tfR != null ? tfR.offset : 0L;
                int stride = (layoutStrides != null && ti < layoutStrides.length)
                    ? layoutStrides[ti]
                    : (ti == 0 ? layout.tfStrideBytes() : 0);
                TF_STRIDES[ti] = stride;
                if (tfR != null && tfR.bufferId > 0) anyTfBound = true;
            }

            int tfFlag = (tfActive && anyTfBound) ? 1 : (!layout.tfVaryings().isEmpty() ? 2 : 0);
            long c = ctx();
            MCommandEncoder.flush(c);
            MTextureSelector.flush(c);
            boolean ok = MetalNative.glDrawGeneric(
                c, metalProgId, fboId, glMode,
                firstOrBaseVertex, count, instanceCount,
                indexType, indexBufId, indexByteOffset,
                packedCount > 0 ? MemoryUtil.memAddress(ATTRIB_PACK) : 0L, packedCount,
                uniformBuf != null ? MemoryUtil.memAddress(uniformBuf) : 0L, uniformBuf != null ? uniformBuf.capacity() : 0,
                DRAW_TEX_IDS, DRAW_TEX_TYPES,
                DRAW_TBO_IDS, DRAW_TBO_OFFSETS,
                STATE_INTS, STATE_FLOATS,
                tfFlag,
                rasterizerDiscard ? 1 : 0,
                TF_BUF_IDS, TF_BUF_OFFSETS, TF_STRIDES, tfSeparate,
                DRAW_BUFFERS
            );
            MCommandEncoder.invalidatePipelineState();
            MTextureSelector.invalidate();
            if (!ok && diagDrawFailLogs < 12) {
                diagDrawFailLogs++;
                String err = MetalNative.glGetLastDynamicError(c);
                MetalMCMod.LOGGER.error(
                    "[MetalMC-GL] glDrawGeneric returned FALSE: prog={} metal={} fbo={} boundRtFbo={} mode={} first={} count={} inst={} idxType={} ibo={} attribs={} tf={} tfFlag={} sep={} discard={} tfBuf0={} genericTfBuf={} tfStride0={} err={}",
                    progId, metalProgId, fboId, MRenderSystem.getBoundFboId(), glMode, firstOrBaseVertex, count, instanceCount,
                    indexType, indexBufId, packedCount, tfActive, tfFlag, tfSeparate, rasterizerDiscard,
                    TF_BUF_IDS[0], GlCallsiteDispatch.getBoundBuffer(GL_TRANSFORM_FEEDBACK_BUFFER), TF_STRIDES[0],
                    (err != null && !err.isEmpty()) ? err : "<empty>"
                );
            } else if (ok) {
                boolean isTf = (tfFlag != 0);
                boolean firstForMetalProg = DIAG_PROGS_LOGGED.size() < 6 && DIAG_PROGS_LOGGED.add(metalProgId);
                boolean shouldLog = firstForMetalProg
                    || (diagDrawLogs < 6)
                    || (isTf && diagTfDrawLogs < 6);
                if (shouldLog) {
                    diagDrawLogs++;
                    if (isTf) diagTfDrawLogs++;
                    MetalMCMod.LOGGER.info(
                        "[MetalMC-GL] draw OK: prog={} metal={} fbo={} boundRtFbo={} mode={} first={} count={} inst={} idxType={} ibo={}({}) attribs={} tf={} tfFlag={} sep={} discard={} tfBuf0={} tfStride0={} tex=({},{},{},{}) tbo=({},{},{},{})",
                        progId, metalProgId, fboId, MRenderSystem.getBoundFboId(), glMode, firstOrBaseVertex, count, instanceCount,
                        indexType, indexBufId, BUF_SIZES.getOrDefault(indexBufId, 0), packedCount, tfActive, tfFlag, tfSeparate, rasterizerDiscard, TF_BUF_IDS[0], TF_STRIDES[0],
                        DRAW_TEX_IDS[0], DRAW_TEX_IDS[1], DRAW_TEX_IDS[2], DRAW_TEX_IDS[3],
                        DRAW_TBO_IDS[0], DRAW_TBO_IDS[1], DRAW_TBO_IDS[2], DRAW_TBO_IDS[3]
                    );
                    if (firstForMetalProg) {
                        StringBuilder attrStr = new StringBuilder();
                        for (int pi = 0; pi < packedCount; pi++) {
                            int base = pi * 32;
                            int loc = ATTRIB_PACK.getInt(base);
                            int buf = ATTRIB_PACK.getInt(base + 4);
                            int sz = ATTRIB_PACK.getInt(base + 8);
                            int tp = ATTRIB_PACK.getInt(base + 12);
                            int fl = ATTRIB_PACK.getInt(base + 16);
                            int st = ATTRIB_PACK.getInt(base + 20);
                            int off = ATTRIB_PACK.getInt(base + 24);
                            int div = ATTRIB_PACK.getInt(base + 28);
                            if (pi > 0) attrStr.append(", ");
                            attrStr.append(loc).append(":b").append(buf).append('(').append(BUF_SIZES.getOrDefault(buf, 0)).append("B)/")
                                .append(sz).append('x').append(Integer.toHexString(tp)).append("/f").append(fl)
                                .append("/s").append(st).append("/o").append(off).append("/d").append(div);
                        }
                        StringBuilder tboStr = new StringBuilder();
                        for (TextureBindingInfo bb : layout.bufferBindings()) {
                            int s = bb.slot();
                            if (s < 0 || s >= 12) continue;
                            int bid = DRAW_TBO_IDS[s];
                            int unit = (tboUnits != null && s < tboUnits.length) ? tboUnits[s] : s;
                            int tId = (unit >= 0 && unit < MAX_TEX_UNITS) ? BOUND_TEX[unit][4] : 0;
                            TexMeta tm = tId > 0 ? TEX_META.get(tId) : null;
                            if (tboStr.length() > 0) tboStr.append(", ");
                            tboStr.append(s).append(':').append(bb.name()).append("(u=").append(unit).append(")->b").append(bid)
                                .append('(').append(BUF_SIZES.getOrDefault(bid, 0)).append("B,c=").append(tm != null ? (tm.tboComps & 0xFF) : -1)
                                .append(",k=").append(tm != null ? ((tm.tboComps >> 8) & 0xFF) : -1).append(')');
                        }
                        String uniStr = formatUniformSample(layout, uniformBuf);
                        MetalMCMod.LOGGER.info(
                            "[MetalMC-GL] prog={} diag: vp=({},{},{}x{}) sc=({},{},{},{}x{}) cull={} ccw={} depth={}/{}/{} blend={}[{}:{}->{}:{}] mask=0x{} | attribs=[{}] | tbo=[{}] | uniforms=[{}]",
                            metalProgId, vpX, vpY, vpW, vpH, scissorEnabled ? 1 : 0, scX, scY, scW, scH,
                            cullEnabled ? (cullFaceMode == GL_FRONT ? "FRONT" : "BACK") : "OFF", frontFaceCCW,
                            depthTest, depthWrite, depthFunc, blendEnabled, blendSrcRgb, blendDstRgb, blendSrcAlpha, blendDstAlpha,
                            Integer.toHexString(colorMask), attrStr, tboStr, uniStr
                        );
                        if (layout.hasFragment() && !isTf && diagMslPreviewLogs < 2) {
                            diagMslPreviewLogs++;
                            String msl = layout.mslSource();
                            if (msl != null && msl.length() > 3500) {
                                msl = msl.substring(0, 3500) + "...(truncated)";
                            }
                            MetalMCMod.LOGGER.info("[MetalMC-GL] prog={} MSL preview:\n{}", metalProgId, msl);
                        }
                    }
                }
            }
            return ok;
        }
    }

    public static boolean dispatchCompute(int gx, int gy, int gz) {
        if (!metalReady() || gx <= 0 || gy <= 0 || gz <= 0) return false;
        int progId = GlProgramRuntime.currentProgram();
        if (progId <= 0) return false;
        int metalProgId = GlProgramRuntime.ensureCompiledMetalHandle(progId);
        ProgramLayout layout = GlProgramRuntime.getActiveLayout();
        if (metalProgId <= 0 || layout == null || !layout.hasCompute()) return false;

        ByteBuffer uniformBuf = GlProgramRuntime.currentUniformBuffer();
        int[] texUnits = GlProgramRuntime.currentSamplerUnits();
        int[] tboUnits = GlProgramRuntime.currentTboUnits();

        synchronized (STATE_LOCK) {
            for (int i = 0; i < MAX_TEX_UNITS; i++) {
                DRAW_TEX_IDS[i] = 0;
                DRAW_TEX_TYPES[i] = 0;
            }
            for (TextureBindingInfo tb : layout.textureBindings()) {
                int slot = tb.slot();
                if (slot < 0 || slot >= MAX_TEX_UNITS) continue;
                int unit = (texUnits != null && slot < texUnits.length) ? texUnits[slot] : slot;
                unit = Math.max(0, Math.min(MAX_TEX_UNITS - 1, unit));
                int kindIdx = tb.kind().metalTexType;
                DRAW_TEX_IDS[slot] = BOUND_TEX[unit][kindIdx];
                DRAW_TEX_TYPES[slot] = kindIdx;
            }
            for (int i = 0; i < 12; i++) {
                DRAW_TBO_IDS[i] = 0;
                DRAW_TBO_OFFSETS[i] = 0L;
            }
            for (TextureBindingInfo bb : layout.bufferBindings()) {
                int slot = bb.slot();
                if (slot < 0 || slot >= 12) continue;
                if (bb.kind() == BindingKind.TEX_BUFFER) {
                    int unit = (tboUnits != null && slot < tboUnits.length) ? tboUnits[slot] : slot;
                    unit = Math.max(0, Math.min(MAX_TEX_UNITS - 1, unit));
                    int tboTexId = BOUND_TEX[unit][4];
                    TexMeta meta = tboTexId > 0 ? TEX_META.get(tboTexId) : null;
                    if (meta == null || meta.tboBufferId <= 0) {
                        int tex2d = BOUND_TEX[unit][0];
                        if (tex2d == 0 && unit < 3) tex2d = MTextureSelector.getBoundId(unit);
                        TexMeta alt = tex2d > 0 ? TEX_META.get(tex2d) : null;
                        if (alt != null && alt.tboBufferId > 0) {
                            meta = alt;
                        }
                    }
                    if (meta != null && meta.tboBufferId > 0) {
                        DRAW_TBO_IDS[slot] = meta.tboBufferId;
                        if (uniformBuf != null && layout.tboCompsOffset() >= 0 && layout.tboCompsOffset() + slot * 4 + 4 <= uniformBuf.capacity()) {
                            uniformBuf.putInt(layout.tboCompsOffset() + slot * 4, meta.tboComps);
                        }
                    }
                } else {
                    BufferRange r = slot < MAX_INDEXED_SLOTS ? SSBO_BINDINGS[slot] : null;
                    if (r != null) {
                        DRAW_TBO_IDS[slot] = r.bufferId;
                        DRAW_TBO_OFFSETS[slot] = r.offset;
                    }
                }
            }
            long c = ctx();
            MCommandEncoder.flush(c);
            boolean ok = MetalNative.glDispatchComputeGeneric(
                c, metalProgId, gx, gy, gz,
                layout.localSizeX(), layout.localSizeY(), layout.localSizeZ(),
                uniformBuf != null ? MemoryUtil.memAddress(uniformBuf) : 0L, uniformBuf != null ? uniformBuf.capacity() : 0,
                DRAW_TEX_IDS, DRAW_TEX_TYPES,
                DRAW_TBO_IDS, DRAW_TBO_OFFSETS
            );
            MCommandEncoder.invalidatePipelineState();
            MTextureSelector.invalidate();
            return ok;
        }
    }

    public static void syncGpu() {
        if (metalReady()) {
            long c = ctx();
            MCommandEncoder.flush(c);
            MetalNative.glSyncGpu(c);
            MCommandEncoder.invalidatePipelineState();
            MTextureSelector.invalidate();
        }
    }

    public static void reset() {
        synchronized (STATE_LOCK) {
            activeTexUnit = 0;
            activeVao = 0;
            tfActive = false;
            rasterizerDiscard = false;
            VAOS.clear();
            TEX_META.clear();
            BUF_SIZES.clear();
            for (int u = 0; u < MAX_TEX_UNITS; u++) {
                for (int s = 0; s < 5; s++) BOUND_TEX[u][s] = 0;
            }
            for (int i = 0; i < MAX_INDEXED_SLOTS; i++) {
                TF_BINDINGS[i] = null;
                UBO_BINDINGS[i] = null;
                SSBO_BINDINGS[i] = null;
            }
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static int glIndexTypeCode(int glType) {
        return switch (glType) {
            case GL_UNSIGNED_BYTE -> 1;
            case GL_UNSIGNED_SHORT -> 2;
            case GL_UNSIGNED_INT -> 4;
            default -> 2;
        };
    }

    private static int glBlendFactorToIdx(int glFactor) {
        return switch (glFactor) {
            case 0x0000 -> 0;  // GL_ZERO
            case 0x0001 -> 1;  // GL_ONE
            case 0x0300 -> 2;  // GL_SRC_COLOR
            case 0x0301 -> 3;  // GL_ONE_MINUS_SRC_COLOR
            case 0x0302 -> 4;  // GL_SRC_ALPHA
            case 0x0303 -> 5;  // GL_ONE_MINUS_SRC_ALPHA
            case 0x0306 -> 6;  // GL_DST_COLOR
            case 0x0307 -> 7;  // GL_ONE_MINUS_DST_COLOR
            case 0x0304 -> 8;  // GL_DST_ALPHA
            case 0x0305 -> 9;  // GL_ONE_MINUS_DST_ALPHA
            case 0x0308 -> 10; // GL_SRC_ALPHA_SATURATE
            default -> 1;
        };
    }

    private static int encodeTboFormat(int fmt) {
        return (tboKindForInternalFormat(fmt) << 8) | componentsForInternalFormat(fmt);
    }

    private static int tboKindForInternalFormat(int fmt) {
        return switch (fmt) {
            case 0x8229, 0x822B, 0x8051, 0x8058 -> 1; // R8/RG8/RGB8/RGBA8 unorm
            case 0x8F94, 0x8F95, 0x8F96, 0x8F97 -> 2; // R8/RG8/RGB8/RGBA8 snorm
            case 0x822A, 0x822C, 0x8054, 0x805B -> 3; // R16/RG16/RGB16/RGBA16 unorm
            case 0x8F98, 0x8F99, 0x8F9A, 0x8F9B -> 4; // R16/RG16/RGB16/RGBA16 snorm
            case 0x822D, 0x822F, 0x881B, 0x881A -> 5; // R16F/RG16F/RGB16F/RGBA16F
            case 0x8232, 0x8238, 0x8D7D, 0x8D7C -> 6; // R8UI/RG8UI/RGB8UI/RGBA8UI
            case 0x8231, 0x8237, 0x8D8F, 0x8D8E -> 7; // R8I/RG8I/RGB8I/RGBA8I
            case 0x8234, 0x823A, 0x8D77, 0x8D76 -> 8; // R16UI/RG16UI/RGB16UI/RGBA16UI
            case 0x8233, 0x8239, 0x8D89, 0x8D88 -> 9; // R16I/RG16I/RGB16I/RGBA16I
            default -> 0; // 32-bit F32/I32/U32
        };
    }

    private static int componentsForInternalFormat(int fmt) {
        return switch (fmt) {
            case 0x8229, 0x822A, 0x822D, 0x822E, 0x8231, 0x8232, 0x8233, 0x8234, 0x8235, 0x8236, 0x8F94, 0x8F98 -> 1;
            case 0x822B, 0x822C, 0x822F, 0x8230, 0x8237, 0x8238, 0x8239, 0x823A, 0x823B, 0x823C, 0x8F95, 0x8F99 -> 2;
            case 0x8051, 0x8054, 0x881B, 0x8815, 0x8D71, 0x8D77, 0x8D7D, 0x8D83, 0x8D89, 0x8D8F, 0x8F96, 0x8F9A -> 3;
            default -> 4;
        };
    }

    private static String formatUniformSample(ProgramLayout layout, ByteBuffer buf) {
        if (layout == null || buf == null) return "";
        StringBuilder sb = new StringBuilder();
        int shown = 0;
        for (UniformInfo u : layout.uniformsByName().values()) {
            if (u.isSampler() || u.isBufferTexture()) continue;
            if (shown >= 12) { sb.append(", ..."); break; }
            int off = u.offset();
            if (off < 0 || off + 4 > buf.capacity()) continue;
            if (shown > 0) sb.append(", ");
            sb.append(u.name()).append('(').append(u.glslType()).append(")=");
            if (u.isMatrix()) {
                sb.append('[');
                int maxF = Math.min(4, u.rows() * u.cols());
                for (int k = 0; k < maxF && off + k * 4 + 4 <= buf.capacity(); k++) {
                    if (k > 0) sb.append(',');
                    sb.append(String.format("%.3f", buf.getFloat(off + k * 4)));
                }
                sb.append(']');
            } else if (com.metalmc.integration.opengl.glsl.GlslReflection.isIntegerType(u.glslType())) {
                sb.append(buf.getInt(off));
            } else if (u.componentCount() > 1) {
                sb.append('(');
                for (int c = 0; c < Math.min(4, u.componentCount()) && off + c * 4 + 4 <= buf.capacity(); c++) {
                    if (c > 0) sb.append(',');
                    sb.append(String.format("%.3f", buf.getFloat(off + c * 4)));
                }
                sb.append(')');
            } else {
                sb.append(String.format("%.3f", buf.getFloat(off)));
            }
            shown++;
        }
        return sb.toString();
    }

    private record BufferRange(int bufferId, long offset, long size) {}

    private static final class TexMeta {
        int slotType;
        int tboBufferId;
        int tboComps = 4;
        boolean linear = false;
        boolean clampS = false;
        boolean clampT = false;
        boolean clampR = false;
        boolean mipmapped = false;

        TexMeta(int slotType) {
            this.slotType = slotType;
        }
    }

    private static final class AttribState {
        boolean enabled = false;
        int bufferId = 0;
        int size = 4;
        int glType = 0x1406;
        boolean normalized = false;
        boolean isInt = false;
        int stride = 0;
        int offset = 0;
        int divisor = 0;
    }

    private static final class VaoState {
        int elementArrayBuffer = 0;
        final AttribState[] attribs = new AttribState[MAX_ATTRIBS];

        VaoState() {
            for (int i = 0; i < MAX_ATTRIBS; i++) attribs[i] = new AttribState();
        }
    }
}
