package com.metalmc.integration.opengl;

import com.metalmc.MetalMCMod;
import com.metalmc.integration.opengl.glsl.GlslPreprocessor;
import com.metalmc.integration.opengl.glsl.GlslReflection.AttribInfo;
import com.metalmc.integration.opengl.glsl.GlslReflection.ProgramLayout;
import com.metalmc.integration.opengl.glsl.GlslReflection.UniformInfo;
import com.metalmc.integration.opengl.glsl.GlslToMslTranslator;
import com.metalmc.nativebridge.MetalNative;
import com.metalmc.render.MRenderSystem;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * In-memory OpenGL shader and program object store with validation, lifecycle tracking,
 * attachment/binding metadata, and {@link ApiException} error reporting.
 * GLSL-to-MSL compilation and GPU execution are not performed here.
 */
public final class GlProgramRuntime {
    private static final int GL_VERTEX_SHADER = 0x8B31;
    private static final int GL_FRAGMENT_SHADER = 0x8B30;
    private static final int GL_GEOMETRY_SHADER = 0x8DD9;
    private static final int GL_TESS_EVALUATION_SHADER = 0x8E87;
    private static final int GL_TESS_CONTROL_SHADER = 0x8E88;
    private static final int GL_COMPUTE_SHADER = 0x91B9;

    private static final int GL_SHADER_TYPE = 0x8B4F;
    private static final int GL_DELETE_STATUS = 0x8B80;
    private static final int GL_COMPILE_STATUS = 0x8B81;
    private static final int GL_LINK_STATUS = 0x8B82;
    private static final int GL_VALIDATE_STATUS = 0x8B83;
    private static final int GL_INFO_LOG_LENGTH = 0x8B84;
    private static final int GL_ATTACHED_SHADERS = 0x8B85;
    private static final int GL_ACTIVE_UNIFORMS = 0x8B86;
    private static final int GL_ACTIVE_UNIFORM_MAX_LENGTH = 0x8B87;
    private static final int GL_SHADER_SOURCE_LENGTH = 0x8B88;
    private static final int GL_ACTIVE_ATTRIBUTES = 0x8B89;
    private static final int GL_ACTIVE_ATTRIBUTE_MAX_LENGTH = 0x8B8A;
    private static final int GL_ACTIVE_UNIFORM_BLOCK_MAX_NAME_LENGTH = 0x8A35;
    private static final int GL_ACTIVE_UNIFORM_BLOCKS = 0x8A36;
    private static final int GL_TRANSFORM_FEEDBACK_VARYING_MAX_LENGTH = 0x8C76;
    private static final int GL_TRANSFORM_FEEDBACK_BUFFER_MODE = 0x8C7F;
    private static final int GL_TRANSFORM_FEEDBACK_VARYINGS = 0x8C83;
    private static final int GL_INTERLEAVED_ATTRIBS = 0x8C8C;
    private static final int GL_SEPARATE_ATTRIBS = 0x8C8D;

    private static final AtomicInteger NEXT_SHADER_ID = new AtomicInteger(1);
    private static final AtomicInteger NEXT_PROGRAM_ID = new AtomicInteger(1);

    private static final Map<Integer, ShaderState> SHADERS = new ConcurrentHashMap<>();
    private static final Map<Integer, ProgramState> PROGRAMS = new ConcurrentHashMap<>();
    private static volatile int currentProgram = 0;
    private static volatile int lastNonZeroProgram = 0;
    private static final Set<Integer> DIAG_UNKNOWN_PROGI = ConcurrentHashMap.newKeySet();
    private static final Set<String> DIAG_MISSING_UNIFORMS = ConcurrentHashMap.newKeySet();

    private GlProgramRuntime() {
    }

    private static volatile boolean loggedCreateShader = false;
    private static volatile boolean loggedCompileShader = false;
    private static volatile boolean loggedLinkProgram = false;
    private static int diagUseProgLogs = 0;
    private static int diagLazyFailLogs = 0;

    public static int createShader(int type) {
        if (!isValidShaderType(type)) {
            GlDispatchSupport.recordError(GlDispatchSupport.GL_INVALID_ENUM);
            return 0;
        }
        int id = NEXT_SHADER_ID.getAndIncrement();
        SHADERS.put(id, new ShaderState(id, type));
        if (!loggedCreateShader) {
            loggedCreateShader = true;
            MetalMCMod.LOGGER.info("[MetalMC-GL] First createShader(type=0x{}) -> id={} (metalReady={})",
                Integer.toHexString(type), id, MRenderSystem.isInitialized());
        }
        return id;
    }

    public static int createExternalShader(int type) {
        if (!isValidShaderType(type)) {
            GlDispatchSupport.recordError(GlDispatchSupport.GL_INVALID_ENUM);
            return 0;
        }
        int id = MRenderSystem.nextSyntheticShaderId();
        SHADERS.put(id, new ShaderState(id, type));
        return id;
    }

    public static void deleteShader(int shader) {
        if (shader == 0) {
            return;
        }
        ShaderState state = SHADERS.get(shader);
        if (state == null) {
            GlDispatchSupport.recordError(GlDispatchSupport.GL_INVALID_VALUE);
            return;
        }
        synchronized (state) {
            state.deleted = true;
            if (state.attachCount <= 0) {
                SHADERS.remove(shader);
            }
        }
    }

    public static boolean isShader(int shader) {
        return shader != 0 && SHADERS.containsKey(shader);
    }

    public static void shaderSource(int shader, CharSequence source) {
        ShaderState state = requireShader(shader);
        if (state == null) {
            return;
        }
        synchronized (state) {
            state.source = source == null ? "" : source.toString();
        }
    }

    public static void shaderSource(int shader, CharSequence[] strings) {
        ShaderState state = requireShader(shader);
        if (state == null) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        if (strings != null) {
            for (CharSequence part : strings) {
                if (part != null) {
                    sb.append(part);
                }
            }
        }
        synchronized (state) {
            state.source = sb.toString();
        }
    }

    public static String getShaderSource(int shader, int maxLength) {
        if (maxLength < 0) {
            GlDispatchSupport.recordError(GlDispatchSupport.GL_INVALID_VALUE);
            return "";
        }
        ShaderState state = requireShader(shader);
        if (state == null) {
            return "";
        }
        String src;
        synchronized (state) {
            src = state.source;
        }
        return truncateUtf8(src, maxLength);
    }

    public static void compileShader(int shader) {
        ShaderState state = requireShader(shader);
        if (state == null) {
            return;
        }
        synchronized (state) {
            if (state.source == null || state.source.isBlank()) {
                state.compiled = false;
                state.infoLog = "Empty shader source";
                return;
            }
            GlslPreprocessor.Result prep = GlslPreprocessor.preprocess(state.source, Collections.emptyMap());
            state.compiled = true;
            state.infoLog = prep.diagnostics().isEmpty() ? "" : String.join("\n", prep.diagnostics());
            if (!loggedCompileShader) {
                loggedCompileShader = true;
                MetalMCMod.LOGGER.info("[MetalMC-GL] First compileShader(id={}, type=0x{}, len={}, diags={})",
                    shader, Integer.toHexString(state.type), state.source.length(), prep.diagnostics().size());
            }
        }
    }

    public static int getShaderi(int shader, int pname) {
        ShaderState state = requireShader(shader);
        if (state == null) {
            return 0;
        }
        synchronized (state) {
            return switch (pname) {
                case GL_SHADER_TYPE -> state.type;
                case GL_DELETE_STATUS -> state.deleted ? 1 : 0;
                case GL_COMPILE_STATUS -> state.compiled ? 1 : 0;
                case GL_INFO_LOG_LENGTH -> state.infoLog.isEmpty() ? 0 : utf8LengthWithNull(state.infoLog);
                case GL_SHADER_SOURCE_LENGTH -> state.source.isEmpty() ? 0 : utf8LengthWithNull(state.source);
                default -> {
                    GlDispatchSupport.recordError(GlDispatchSupport.GL_INVALID_ENUM);
                    yield 0;
                }
            };
        }
    }

    public static String getShaderInfoLog(int shader, int maxLength) {
        if (maxLength < 0) {
            GlDispatchSupport.recordError(GlDispatchSupport.GL_INVALID_VALUE);
            return "";
        }
        ShaderState state = requireShader(shader);
        if (state == null) {
            return "";
        }
        synchronized (state) {
            return truncateUtf8(state.infoLog, maxLength);
        }
    }

    public static int createProgram() {
        int id = NEXT_PROGRAM_ID.getAndIncrement();
        PROGRAMS.put(id, new ProgramState(id, false));
        return id;
    }

    public static int createExternalProgram() {
        int id = MRenderSystem.nextSyntheticShaderId();
        PROGRAMS.put(id, new ProgramState(id, true));
        return id;
    }

    public static void deleteProgram(int program) {
        if (program == 0) {
            return;
        }
        ProgramState state = PROGRAMS.get(program);
        if (state == null) {
            GlDispatchSupport.recordError(GlDispatchSupport.GL_INVALID_VALUE);
            return;
        }
        synchronized (state) {
            state.deleted = true;
            if (currentProgram != program) {
                detachAllAndRemove(state);
            }
        }
    }

    public static boolean isProgram(int program) {
        return program != 0 && PROGRAMS.containsKey(program);
    }

    public static void attachShader(int program, int shader) {
        ProgramState prog = requireProgram(program);
        if (prog == null) {
            return;
        }
        ShaderState sh = requireShader(shader);
        if (sh == null) {
            return;
        }
        synchronized (prog) {
            if (!prog.attached.add(shader)) {
                GlDispatchSupport.recordError(GlDispatchSupport.GL_INVALID_OPERATION);
                return;
            }
            synchronized (sh) {
                sh.attachCount++;
            }
        }
    }

    public static void detachShader(int program, int shader) {
        ProgramState prog = requireProgram(program);
        if (prog == null) {
            return;
        }
        ShaderState sh = requireShader(shader);
        if (sh == null) {
            return;
        }
        synchronized (prog) {
            if (!prog.attached.remove(shader)) {
                GlDispatchSupport.recordError(GlDispatchSupport.GL_INVALID_OPERATION);
                return;
            }
            releaseShaderAttachment(shader, sh);
        }
    }

    public static void getAttachedShaders(int program, int maxCount, IntBuffer count, IntBuffer shaders) {
        if (maxCount < 0) {
            GlDispatchSupport.recordError(GlDispatchSupport.GL_INVALID_VALUE);
            return;
        }
        ProgramState prog = requireProgram(program);
        if (prog == null) {
            return;
        }
        int written = 0;
        synchronized (prog) {
            int limit = Math.min(maxCount, prog.attached.size());
            if (shaders != null && !shaders.isReadOnly()) {
                limit = Math.min(limit, shaders.remaining());
                int pos = shaders.position();
                for (int id : prog.attached) {
                    if (written >= limit) {
                        break;
                    }
                    shaders.put(pos + written, id);
                    written++;
                }
            } else {
                written = limit;
            }
        }
        if (count != null && !count.isReadOnly() && count.hasRemaining()) {
            count.put(count.position(), written);
        }
    }

    public static void linkProgram(int program) {
        ProgramState prog = requireProgram(program);
        if (prog == null) {
            return;
        }
        synchronized (prog) {
            // Destroy previous Metal handle if re-linking
            if (prog.metalHandle > 0 && MRenderSystem.isInitialized()) {
                MetalNative.glDestroyDynamicProgram(MRenderSystem.ctx(), prog.metalHandle);
            }
            prog.metalHandle = 0;
            prog.metalCompileAttempted = false;
            prog.layout = null;
            prog.layoutAttempted = false;
            prog.uniformBuf = null;
            prog.hasComputeShader = false;

            if (prog.lazyLink) {
                prog.linked = true;
                prog.validated = true;
                prog.infoLog = "";
                return;
            }

            ensureLayoutLocked(prog);
            if (prog.layout == null || !prog.layout.isValid()) {
                return;
            }

            if (MRenderSystem.isInitialized()) {
                compileMetalHandleLocked(prog);
            } else {
                prog.linked = true;
                prog.validated = true;
                prog.infoLog = "";
                if (!loggedLinkProgram) {
                    loggedLinkProgram = true;
                    MetalMCMod.LOGGER.info("[MetalMC-GL] First linkProgram(prog={}) deferred (Metal not yet initialized)", prog.id);
                }
            }
        }
    }

    private static void ensureLayoutLocked(ProgramState prog) {
        if (prog.layoutAttempted) {
            return;
        }
        prog.layoutAttempted = true;

        String vertSrc = null;
        String fragSrc = null;
        String compSrc = null;
        for (int shaderId : prog.attached) {
            ShaderState sh = SHADERS.get(shaderId);
            if (sh == null) continue;
            switch (sh.type) {
                case GL_VERTEX_SHADER -> vertSrc = sh.source;
                case GL_FRAGMENT_SHADER -> fragSrc = sh.source;
                case GL_COMPUTE_SHADER -> {
                    compSrc = sh.source;
                    prog.hasComputeShader = true;
                }
                default -> {}
            }
        }

        ProgramLayout layout = GlslToMslTranslator.translate(
            vertSrc,
            fragSrc,
            compSrc,
            prog.attribBindings,
            prog.fragDataBindings,
            prog.transformFeedbackVaryings,
            prog.transformFeedbackMode
        );
        prog.layout = layout;
        if (!layout.isValid()) {
            prog.infoLog = layout.errorMessage();
            if (!prog.lazyLink) {
                prog.linked = false;
                prog.validated = false;
                MetalMCMod.LOGGER.error("[MetalMC-GL] Program {} GLSL->MSL translation failed: {}", prog.id, prog.infoLog);
            } else if (diagLazyFailLogs < 16) {
                diagLazyFailLogs++;
                MetalMCMod.LOGGER.warn("[MetalMC-GL] Lazy program {} GLSL->MSL translation failed (caller={}): {}",
                    prog.id, firstExternalCaller(), prog.infoLog);
            }
            return;
        }

        int bufSize = Math.max(16, layout.uniformBufferSize());
        prog.uniformBuf = ByteBuffer.allocateDirect(bufSize).order(ByteOrder.nativeOrder());
        for (int i = 0; i < prog.samplerUnits.length; i++) {
            prog.samplerUnits[i] = i;
        }
        for (int i = 0; i < prog.tboUnits.length; i++) {
            prog.tboUnits[i] = i;
        }
    }

    private static int compileMetalHandleLocked(ProgramState prog) {
        if (prog.metalHandle > 0) {
            return prog.metalHandle;
        }
        if (prog.metalCompileAttempted || prog.layout == null || !prog.layout.isValid() || !MRenderSystem.isInitialized()) {
            return 0;
        }
        prog.metalCompileAttempted = true;
        long ctx = MRenderSystem.ctx();
        int handle = MetalNative.glCompileDynamicProgram(ctx, prog.layout.mslSource(), prog.layout.hasFragment(), prog.layout.hasCompute());
        if (handle <= 0) {
            String err = MetalNative.glGetLastDynamicError(ctx);
            prog.infoLog = (err == null || err.isEmpty()) ? "Metal dynamic program compilation failed" : err;
            prog.linked = false;
            prog.validated = false;
            String src = prog.layout.mslSource();
            MetalMCMod.LOGGER.error("[MetalMC-GL] Program {} MSL compile failed: {}\n--- MSL (len={}) ---\n{}",
                prog.id, prog.infoLog, src.length(), src.length() > 12000 ? src.substring(0, 12000) : src);
            return 0;
        }
        prog.metalHandle = handle;
        prog.linked = true;
        prog.validated = true;
        prog.infoLog = "";
        MetalMCMod.LOGGER.info(
            "[MetalMC-GL] Linked prog={} metal={} hasFrag={} compute={} attrs={} uniforms={} tex={} tbo={} tf={}({}B)",
            prog.id, handle, prog.layout.hasFragment(), prog.layout.hasCompute(),
            prog.layout.attributes().size(), prog.layout.uniformsByName().size(),
            prog.layout.textureBindings().size(), prog.layout.bufferBindings().size(),
            prog.layout.tfVaryings().size(), prog.layout.tfStrideBytes()
        );
        return handle;
    }

    public static void validateProgram(int program) {
        ProgramState prog = requireProgram(program);
        if (prog == null) {
            return;
        }
        synchronized (prog) {
            prog.validated = prog.linked;
        }
    }

    public static void useProgram(int program) {
        useProgram(program, "GL");
    }

    public static void useProgram(int program, String source) {
        int prev = currentProgram;
        if (!"GSM".equals(source) && diagUseProgLogs < 20 && prev != program) {
            diagUseProgLogs++;
            MetalMCMod.LOGGER.info("[MetalMC-GL] useProgram[{}]: {} -> {} (caller={})",
                source, prev, program, firstExternalCaller());
        }
        if (program == 0) {
            currentProgram = 0;
            if (prev != 0) {
                ProgramState prevState = PROGRAMS.get(prev);
                if (prevState != null) {
                    synchronized (prevState) {
                        if (prevState.deleted) {
                            detachAllAndRemove(prevState);
                        }
                    }
                }
            }
            return;
        }
        ProgramState prog = requireProgram(program);
        if (prog == null) {
            return;
        }
        currentProgram = program;
        lastNonZeroProgram = program;
        if (prev != 0 && prev != program) {
            ProgramState prevState = PROGRAMS.get(prev);
            if (prevState != null) {
                synchronized (prevState) {
                    if (prevState.deleted) {
                        detachAllAndRemove(prevState);
                    }
                }
            }
        }
    }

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

    public static int currentProgram() {
        return currentProgram;
    }

    public static int lastNonZeroProgram() {
        return lastNonZeroProgram;
    }

    public static int getProgrami(int program, int pname) {
        ProgramState prog = requireProgram(program);
        if (prog == null) {
            return 0;
        }
        synchronized (prog) {
            if (pname == GL_ACTIVE_ATTRIBUTES || pname == GL_ACTIVE_ATTRIBUTE_MAX_LENGTH
                    || pname == GL_ACTIVE_UNIFORMS || pname == GL_ACTIVE_UNIFORM_MAX_LENGTH
                    || pname == GL_ACTIVE_UNIFORM_BLOCKS || pname == GL_ACTIVE_UNIFORM_BLOCK_MAX_NAME_LENGTH) {
                ensureLayoutLocked(prog);
            }
            return switch (pname) {
                case GL_DELETE_STATUS -> prog.deleted ? 1 : 0;
                case GL_LINK_STATUS -> prog.linked ? 1 : 0;
                case GL_VALIDATE_STATUS -> prog.validated ? 1 : 0;
                case GL_INFO_LOG_LENGTH -> prog.infoLog.isEmpty() ? 0 : utf8LengthWithNull(prog.infoLog);
                case GL_ATTACHED_SHADERS -> prog.attached.size();
                case GL_ACTIVE_ATTRIBUTES -> prog.layout == null ? 0 : prog.layout.attributes().size();
                case GL_ACTIVE_ATTRIBUTE_MAX_LENGTH -> prog.layout == null ? 0 : maxAttribNameLen(prog.layout);
                case GL_ACTIVE_UNIFORMS -> prog.layout == null ? 0 : prog.layout.uniformsByName().size();
                case GL_ACTIVE_UNIFORM_MAX_LENGTH -> prog.layout == null ? 0 : maxUniformNameLen(prog.layout);
                case GL_ACTIVE_UNIFORM_BLOCKS -> prog.layout == null ? 0 : prog.layout.uniformBlockBindings().size();
                case GL_ACTIVE_UNIFORM_BLOCK_MAX_NAME_LENGTH -> prog.layout == null ? 0 : maxUtf8Length(new ArrayList<>(prog.layout.uniformBlockBindings().keySet()));
                case GL_TRANSFORM_FEEDBACK_BUFFER_MODE -> prog.transformFeedbackMode;
                case GL_TRANSFORM_FEEDBACK_VARYINGS -> prog.transformFeedbackVaryings.size();
                case GL_TRANSFORM_FEEDBACK_VARYING_MAX_LENGTH -> maxUtf8Length(prog.transformFeedbackVaryings);
                default -> {
                    if (DIAG_UNKNOWN_PROGI.size() < 8 && DIAG_UNKNOWN_PROGI.add(pname)) {
                        MetalMCMod.LOGGER.info("[MetalMC-GL] glGetProgrami unknown pname=0x{} prog={} caller={}",
                            Integer.toHexString(pname), program, firstExternalCaller());
                    }
                    GlDispatchSupport.recordError(GlDispatchSupport.GL_INVALID_ENUM);
                    yield 0;
                }
            };
        }
    }

    public static String getProgramInfoLog(int program, int maxLength) {
        if (maxLength < 0) {
            GlDispatchSupport.recordError(GlDispatchSupport.GL_INVALID_VALUE);
            return "";
        }
        ProgramState prog = requireProgram(program);
        if (prog == null) {
            return "";
        }
        synchronized (prog) {
            return truncateUtf8(prog.infoLog, maxLength);
        }
    }

    public static void bindAttribLocation(int program, int index, CharSequence name) {
        if (index < 0 || name == null) {
            GlDispatchSupport.recordError(GlDispatchSupport.GL_INVALID_VALUE);
            return;
        }
        ProgramState prog = requireProgram(program);
        if (prog == null) {
            return;
        }
        synchronized (prog) {
            prog.attribBindings.put(name.toString(), index);
        }
    }

    public static int getAttribLocation(int program, CharSequence name) {
        if (name == null) {
            return -1;
        }
        ProgramState prog = requireProgram(program);
        if (prog == null) {
            return -1;
        }
        synchronized (prog) {
            ensureLayoutLocked(prog);
            if (prog.layout != null) {
                Integer reflected = prog.layout.attribLocations().get(name.toString());
                if (reflected != null) {
                    return reflected;
                }
            }
            Integer loc = prog.attribBindings.get(name.toString());
            return loc == null ? -1 : loc;
        }
    }

    public static void bindFragDataLocation(int program, int colorNumber, CharSequence name) {
        if (colorNumber < 0 || name == null) {
            GlDispatchSupport.recordError(GlDispatchSupport.GL_INVALID_VALUE);
            return;
        }
        ProgramState prog = requireProgram(program);
        if (prog == null) {
            return;
        }
        synchronized (prog) {
            prog.fragDataBindings.put(name.toString(), colorNumber);
        }
    }

    public static int getFragDataLocation(int program, CharSequence name) {
        if (name == null) {
            return -1;
        }
        ProgramState prog = requireProgram(program);
        if (prog == null) {
            return -1;
        }
        synchronized (prog) {
            Integer loc = prog.fragDataBindings.get(name.toString());
            return loc == null ? -1 : loc;
        }
    }

    public static int getUniformLocation(int program, CharSequence name) {
        if (name == null) {
            return -1;
        }
        ProgramState prog = requireProgram(program);
        if (prog == null) {
            return -1;
        }
        synchronized (prog) {
            ensureLayoutLocked(prog);
            int loc = prog.layout == null ? -1 : prog.layout.findUniformLocation(name.toString());
            if (loc < 0 && prog.layout != null && DIAG_MISSING_UNIFORMS.size() < 16) {
                String key = prog.id + ":" + name;
                if (DIAG_MISSING_UNIFORMS.add(key)) {
                    MetalMCMod.LOGGER.info(
                        "[MetalMC-GL] Missing uniform '{}' in prog={} ext={} valid={} keys={}",
                        name, prog.id, prog.id >= 0x4000_0000, prog.layout.isValid(), prog.layout.uniformsByName().keySet()
                    );
                }
            }
            return loc;
        }
    }

    public static int glGetUniformBlockIndex(int program, CharSequence name) {
        ProgramState prog = requireProgramOrThrow(program);
        if (name == null) {
            throw new ApiException(GlDispatchSupport.GL_INVALID_VALUE, "null uniform block name");
        }
        synchronized (prog) {
            return -1;
        }
    }

    public static void glUniformBlockBinding(int program, int uniformBlockIndex, int uniformBlockBinding) {
        ProgramState prog = requireProgramOrThrow(program);
        if (uniformBlockIndex < 0 || uniformBlockBinding < 0) {
            throw new ApiException(GlDispatchSupport.GL_INVALID_VALUE, "invalid uniform block binding");
        }
        synchronized (prog) {
            prog.uniformBlockBindings.put(uniformBlockIndex, uniformBlockBinding);
        }
    }

    public static void transformFeedbackVaryings(int program, CharSequence[] varyings, int bufferMode) {
        if (bufferMode != GL_INTERLEAVED_ATTRIBS && bufferMode != GL_SEPARATE_ATTRIBS) {
            GlDispatchSupport.recordError(GlDispatchSupport.GL_INVALID_ENUM);
            return;
        }
        ProgramState prog = requireProgram(program);
        if (prog == null) {
            return;
        }
        List<String> names = new ArrayList<>();
        if (varyings != null) {
            for (CharSequence varying : varyings) {
                if (varying != null) {
                    names.add(varying.toString());
                }
            }
        }
        synchronized (prog) {
            prog.transformFeedbackVaryings = names;
            prog.transformFeedbackMode = bufferMode;
        }
    }

    // ---- Package-private reflection hooks for GlResources ----

    static boolean isLinked(int program) {
        ProgramState prog = requireProgramOrThrow(program);
        synchronized (prog) {
            return prog.linked;
        }
    }

    static boolean isComputeProgram(int program) {
        ProgramState prog = PROGRAMS.get(program);
        if (prog == null) {
            return false;
        }
        synchronized (prog) {
            ensureLayoutLocked(prog);
            return prog.hasComputeShader;
        }
    }

    static int ensureCompiledMetalHandle(int program) {
        ProgramState prog = PROGRAMS.get(program);
        if (prog == null) return 0;
        synchronized (prog) {
            ensureLayoutLocked(prog);
            return compileMetalHandleLocked(prog);
        }
    }

    static ProgramLayout getActiveLayout() {
        int id = currentProgram;
        if (id == 0) return null;
        ProgramState prog = PROGRAMS.get(id);
        if (prog == null) return null;
        synchronized (prog) {
            ensureLayoutLocked(prog);
            return prog.layout;
        }
    }

    static UniformInfo findActiveUniformByLocation(int location) {
        int id = currentProgram;
        if (id == 0 || location < 0) return null;
        ProgramState prog = PROGRAMS.get(id);
        if (prog == null) return null;
        synchronized (prog) {
            ensureLayoutLocked(prog);
            if (prog.layout == null) return null;
            UniformInfo direct = prog.layout.uniformsByLocation().get(location);
            if (direct != null) return direct;
            for (UniformInfo ui : prog.layout.uniformsByName().values()) {
                if (location >= ui.location() && location < ui.location() + ui.arraySize()) {
                    return ui;
                }
            }
            return null;
        }
    }

    static ByteBuffer currentUniformBuffer() {
        int id = currentProgram;
        if (id == 0) return null;
        ProgramState prog = PROGRAMS.get(id);
        if (prog == null) return null;
        synchronized (prog) {
            ensureLayoutLocked(prog);
            return prog.uniformBuf;
        }
    }

    static int[] currentSamplerUnits() {
        int id = currentProgram;
        if (id == 0) return null;
        ProgramState prog = PROGRAMS.get(id);
        if (prog == null) return null;
        synchronized (prog) {
            ensureLayoutLocked(prog);
            return prog.samplerUnits;
        }
    }

    static int[] currentTboUnits() {
        int id = currentProgram;
        if (id == 0) return null;
        ProgramState prog = PROGRAMS.get(id);
        if (prog == null) return null;
        synchronized (prog) {
            ensureLayoutLocked(prog);
            return prog.tboUnits;
        }
    }

    static void setActiveSamplerUnit(int slot, boolean isTbo, int unit) {
        int id = currentProgram;
        if (id == 0 || slot < 0) return;
        ProgramState prog = PROGRAMS.get(id);
        if (prog == null) return;
        synchronized (prog) {
            ensureLayoutLocked(prog);
            if (isTbo) {
                if (slot < prog.tboUnits.length) prog.tboUnits[slot] = unit;
            } else {
                if (slot < prog.samplerUnits.length) prog.samplerUnits[slot] = unit;
            }
        }
    }

    static List<ActiveVariable> activeAttribs(int program) {
        ProgramState prog = PROGRAMS.get(program);
        if (prog == null) return Collections.emptyList();
        synchronized (prog) {
            ensureLayoutLocked(prog);
            if (prog.layout == null) return Collections.emptyList();
            List<ActiveVariable> list = new ArrayList<>();
            for (AttribInfo a : prog.layout.attributes()) {
                list.add(new ActiveVariable(a.name(), a.glType(), a.arraySize()));
            }
            return list;
        }
    }

    static List<FragmentOutput> activeOutputs(int program) {
        return Collections.emptyList();
    }

    static List<ActiveUniform> activeUniforms(int program) {
        ProgramState prog = PROGRAMS.get(program);
        if (prog == null) return Collections.emptyList();
        synchronized (prog) {
            ensureLayoutLocked(prog);
            if (prog.layout == null) return Collections.emptyList();
            List<ActiveUniform> list = new ArrayList<>();
            for (UniformInfo u : prog.layout.uniformsByName().values()) {
                list.add(new ActiveUniform(u.name(), u.glType(), u.arraySize(), -1, u.offset(), u.elementStride(), u.elementStride(), false, 3));
            }
            return list;
        }
    }

    static List<NamedBlock> activeUniformBlocks(int program) {
        return Collections.emptyList();
    }

    static List<NamedBlock> activeStorageBlocks(int program) {
        return Collections.emptyList();
    }

    static List<NamedBlock> computeImages(int program) {
        return Collections.emptyList();
    }

    public static String statistics() {
        return "shaders=" + SHADERS.size() + ", programs=" + PROGRAMS.size() + ", currentProgram=" + currentProgram;
    }

    public static void shutdown() {
        if (MRenderSystem.isInitialized()) {
            long ctx = MRenderSystem.ctx();
            for (ProgramState p : PROGRAMS.values()) {
                if (p.metalHandle > 0) {
                    MetalNative.glDestroyDynamicProgram(ctx, p.metalHandle);
                    p.metalHandle = 0;
                }
            }
        }
        currentProgram = 0;
        lastNonZeroProgram = 0;
        PROGRAMS.clear();
        SHADERS.clear();
    }

    // ---- Helpers ----

    private static boolean isValidShaderType(int type) {
        return switch (type) {
            case GL_VERTEX_SHADER,
                 GL_FRAGMENT_SHADER,
                 GL_GEOMETRY_SHADER,
                 GL_TESS_CONTROL_SHADER,
                 GL_TESS_EVALUATION_SHADER,
                 GL_COMPUTE_SHADER -> true;
            default -> false;
        };
    }

    private static ShaderState requireShader(int shader) {
        if (shader == 0) {
            GlDispatchSupport.recordError(GlDispatchSupport.GL_INVALID_VALUE);
            return null;
        }
        ShaderState state = SHADERS.get(shader);
        if (state == null) {
            if (PROGRAMS.containsKey(shader)) {
                GlDispatchSupport.recordError(GlDispatchSupport.GL_INVALID_OPERATION);
            } else {
                GlDispatchSupport.recordError(GlDispatchSupport.GL_INVALID_VALUE);
            }
            return null;
        }
        return state;
    }

    private static ProgramState requireProgram(int program) {
        if (program == 0) {
            GlDispatchSupport.recordError(GlDispatchSupport.GL_INVALID_VALUE);
            return null;
        }
        ProgramState state = PROGRAMS.get(program);
        if (state == null) {
            if (SHADERS.containsKey(program)) {
                GlDispatchSupport.recordError(GlDispatchSupport.GL_INVALID_OPERATION);
            } else {
                GlDispatchSupport.recordError(GlDispatchSupport.GL_INVALID_VALUE);
            }
            return null;
        }
        return state;
    }

    private static ProgramState requireProgramOrThrow(int program) {
        if (program == 0) {
            throw new ApiException(GlDispatchSupport.GL_INVALID_VALUE, "invalid program handle: 0");
        }
        ProgramState state = PROGRAMS.get(program);
        if (state == null) {
            if (SHADERS.containsKey(program)) {
                throw new ApiException(GlDispatchSupport.GL_INVALID_OPERATION, "handle is a shader, not a program: " + program);
            }
            throw new ApiException(GlDispatchSupport.GL_INVALID_VALUE, "unknown program handle: " + program);
        }
        return state;
    }

    private static void detachAllAndRemove(ProgramState prog) {
        if (prog.metalHandle > 0 && MRenderSystem.isInitialized()) {
            MetalNative.glDestroyDynamicProgram(MRenderSystem.ctx(), prog.metalHandle);
            prog.metalHandle = 0;
        }
        for (int shaderId : prog.attached) {
            ShaderState sh = SHADERS.get(shaderId);
            if (sh != null) {
                releaseShaderAttachment(shaderId, sh);
            }
        }
        prog.attached.clear();
        PROGRAMS.remove(prog.id);
    }

    private static void releaseShaderAttachment(int shaderId, ShaderState sh) {
        synchronized (sh) {
            if (sh.attachCount > 0) {
                sh.attachCount--;
            }
            if (sh.deleted && sh.attachCount <= 0) {
                SHADERS.remove(shaderId);
            }
        }
    }

    static int utf8LengthWithNull(String s) {
        return s.getBytes(StandardCharsets.UTF_8).length + 1;
    }

    static String truncateUtf8(String value, int maxLength) {
        if (value == null || value.isEmpty() || maxLength <= 1) {
            return "";
        }
        if (maxLength == Integer.MAX_VALUE) {
            return value;
        }
        int charIndex = 0;
        int byteCount = 0;
        while (charIndex < value.length()) {
            int nextIndex = value.offsetByCodePoints(charIndex, 1);
            int codePointBytes = value.substring(charIndex, nextIndex).getBytes(StandardCharsets.UTF_8).length;
            if (byteCount + codePointBytes >= maxLength) {
                break;
            }
            byteCount += codePointBytes;
            charIndex = nextIndex;
        }
        return value.substring(0, charIndex);
    }

    private static int maxUtf8Length(List<String> items) {
        int max = 0;
        for (String item : items) {
            max = Math.max(max, utf8LengthWithNull(item));
        }
        return max;
    }

    private static int maxAttribNameLen(ProgramLayout layout) {
        int max = 0;
        for (AttribInfo a : layout.attributes()) {
            max = Math.max(max, utf8LengthWithNull(a.name()));
        }
        return max;
    }

    private static int maxUniformNameLen(ProgramLayout layout) {
        int max = 0;
        for (UniformInfo u : layout.uniformsByName().values()) {
            max = Math.max(max, utf8LengthWithNull(u.name()));
        }
        return max;
    }

    private static final class ShaderState {
        final int id;
        final int type;
        String source = "";
        boolean compiled = false;
        boolean deleted = false;
        String infoLog = "";
        int attachCount = 0;

        ShaderState(int id, int type) {
            this.id = id;
            this.type = type;
        }
    }

    private static final class ProgramState {
        final int id;
        final boolean lazyLink;
        final Set<Integer> attached = new LinkedHashSet<>();
        boolean linked = false;
        boolean validated = false;
        boolean deleted = false;
        boolean hasComputeShader = false;
        boolean layoutAttempted = false;
        String infoLog = "";
        final Map<String, Integer> attribBindings = new LinkedHashMap<>();
        final Map<String, Integer> fragDataBindings = new LinkedHashMap<>();
        final Map<Integer, Integer> uniformBlockBindings = new LinkedHashMap<>();
        List<String> transformFeedbackVaryings = Collections.emptyList();
        int transformFeedbackMode = GL_INTERLEAVED_ATTRIBS;
        ProgramLayout layout = null;
        int metalHandle = 0;
        boolean metalCompileAttempted = false;
        ByteBuffer uniformBuf = null;
        final int[] samplerUnits = new int[16];
        final int[] tboUnits = new int[12];

        ProgramState(int id, boolean lazyLink) {
            this.id = id;
            this.lazyLink = lazyLink;
        }
    }

    public static final class ApiException extends RuntimeException {
        private final int errorCode;

        public ApiException(int errorCode, String message) {
            super(message);
            this.errorCode = errorCode;
        }

        public int errorCode() {
            return errorCode;
        }
    }

    record ActiveVariable(String name, int type, int size) {
    }

    record FragmentOutput(String name, int location, int index, int count, int components, int numericType) {
    }

    record ActiveUniform(
        String name,
        int type,
        int size,
        int blockIndex,
        int offset,
        int arrayStride,
        int matrixStride,
        boolean rowMajor,
        int stages
    ) {
    }

    record NamedBlock(String name, int binding, int dataSize, int[] activeVariables) {
    }
}
