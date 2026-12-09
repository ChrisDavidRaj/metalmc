package com.metalmc.backend;

import com.metalmc.MetalMCMod;
import com.metalmc.nativebridge.MetalNative;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ShaderInstance;
import org.joml.Matrix4f;
import org.lwjgl.glfw.GLFWNativeCocoa;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

public final class MetalBackend {
    private static long ctx = 0L;
    private static int currentWidth = 1;
    private static int currentHeight = 1;

    private static final ByteBuffer UNIFORM_BUF = ByteBuffer.allocateDirect(320).order(ByteOrder.nativeOrder());
    private static final FloatBuffer UNIFORM_FLOATS = UNIFORM_BUF.asFloatBuffer();
    private static final Map<VertexFormat, Integer> FORMAT_CACHE = new IdentityHashMap<>();

    private static ByteBuffer quadIndexU16 = null;
    private static int quadIndexCapacity = 0;
    private static ByteBuffer quadIndexU32 = null;
    private static int quadIndex32Capacity = 0;

    private static final AtomicInteger NEXT_SYNTH_TEX = new AtomicInteger(1);
    private static final AtomicInteger NEXT_SYNTH_SHADER = new AtomicInteger(1);

    // GL_UNPACK_* pixel store state for NativeImage._upload
    private static int unpackRowLength = 0;
    private static int unpackSkipPixels = 0;
    private static int unpackSkipRows = 0;

    private MetalBackend() {}

    private static long frameCounter = 0L;
    private static long worldFramesAfterLoad = 0L;
    private static boolean testWorldTriggered = false;
    private static final long AUTO_EXIT_FRAMES = parseAutoExitFrames();
    private static final float RENDER_SCALE = parseRenderScale();
    private static final boolean DUMP_MATRICES = Boolean.getBoolean("metalmc.dumpMatrices");
    private static final String TEST_WORLD = System.getProperty("metalmc.testWorld", System.getenv("METALMC_TEST_WORLD"));

    private static long parseAutoExitFrames() {
        String val = System.getProperty("metalmc.autoExitFrames", System.getenv("METALMC_AUTO_EXIT_FRAMES"));
        if (val == null || val.isBlank()) return 0L;
        try { return Long.parseLong(val.trim()); } catch (NumberFormatException e) { return 0L; }
    }

    private static float parseRenderScale() {
        String val = System.getProperty("metalmc.renderScale", System.getenv("METALMC_RENDER_SCALE"));
        if (val == null || val.isBlank()) return 1.0f;
        try {
            float parsed = Float.parseFloat(val.trim());
            return Math.max(0.25f, Math.min(2.0f, parsed));
        } catch (NumberFormatException e) {
            return 1.0f;
        }
    }

    public static float getRenderScale() {
        return RENDER_SCALE;
    }

    public static int getScaledWidth() {
        return Math.max(1, Math.round(currentWidth * RENDER_SCALE));
    }

    public static int getScaledHeight() {
        return Math.max(1, Math.round(currentHeight * RENDER_SCALE));
    }

    public static void initializeForWindow(long glfwWindow, int width, int height) {
        if (ctx != 0L) return;
        MetalNative.loadLibrary();
        String shaderSrc = loadShaderSource();
        long cocoaPtr = GLFWNativeCocoa.glfwGetCocoaWindow(glfwWindow);
        currentWidth = Math.max(1, width);
        currentHeight = Math.max(1, height);
        int scaledW = getScaledWidth();
        int scaledH = getScaledHeight();
        ctx = MetalNative.init(cocoaPtr, scaledW, scaledH, shaderSrc);
        if (ctx == 0L) {
            throw new IllegalStateException("[MetalMC] Failed to initialize Apple Metal device/layer.");
        }
        boolean diag = "true".equalsIgnoreCase(System.getProperty("metalmc.diag"))
            || "1".equals(System.getenv("METALMC_DIAG"));
        String dumpDir = System.getProperty("metalmc.dumpDir", System.getenv("METALMC_DUMP_DIR"));
        if (diag || (dumpDir != null && !dumpDir.isBlank())) {
            MetalNative.setDiagnosticConfig(ctx, diag, dumpDir != null ? dumpDir : "");
        }
        MetalMCMod.LOGGER.info("[MetalMC] Apple Metal context initialized (fb={}x{}, drawable={}x{}, renderScale={}).",
            currentWidth, currentHeight, scaledW, scaledH, RENDER_SCALE);
        MetalNative.beginFrame(ctx, 0.0f, 0.0f, 0.0f, 1.0f);
    }

    public static boolean isInitialized() {
        return ctx != 0L;
    }

    public static long getContext() {
        return ctx;
    }

    public static void onResize(int width, int height) {
        if (ctx == 0L) return;
        currentWidth = Math.max(1, width);
        currentHeight = Math.max(1, height);
        int scaledW = getScaledWidth();
        int scaledH = getScaledHeight();
        MetalNative.resize(ctx, scaledW, scaledH);
    }

    public static void endFrameAndBeginNext() {
        if (ctx == 0L) return;
        MetalNative.endFrame(ctx);
        frameCounter++;
        if (TEST_WORLD != null && !TEST_WORLD.isBlank()) {
            Minecraft mc = Minecraft.getInstance();
            if (!testWorldTriggered && frameCounter >= 450 && mc.level == null && mc.getOverlay() == null) {
                testWorldTriggered = true;
                MetalMCMod.LOGGER.info("[MetalMC] Creating/loading test world '{}' for 3D Metal verification...", TEST_WORLD);
                mc.execute(() -> mc.createWorldOpenFlows().createFreshLevel(
                    TEST_WORLD,
                    new net.minecraft.world.level.LevelSettings(
                        TEST_WORLD,
                        net.minecraft.world.level.GameType.CREATIVE,
                        false,
                        net.minecraft.world.Difficulty.PEACEFUL,
                        true,
                        new net.minecraft.world.level.GameRules(),
                        net.minecraft.world.level.WorldDataConfiguration.DEFAULT
                    ),
                    net.minecraft.world.level.levelgen.WorldOptions.defaultWithRandomSeed(),
                    net.minecraft.world.level.levelgen.presets.WorldPresets::createNormalWorldDimensions
                ));
            }
            if (mc.level != null && mc.screen == null) {
                worldFramesAfterLoad++;
                if (worldFramesAfterLoad == 1L) {
                    MetalMCMod.LOGGER.info("[MetalMC] World '{}' loaded at frame={}, capturing 3D Metal frames...", TEST_WORLD, frameCounter);
                }
                if (worldFramesAfterLoad >= 180L) {
                    MetalMCMod.LOGGER.info("[MetalMC] Captured {} 3D world frames (total={}), stopping test client.", worldFramesAfterLoad, frameCounter);
                    shutdown();
                    System.exit(0);
                    return;
                }
            }
        }
        com.metalmc.MetalBenchRecorder.onFrame("Metal");
        if (AUTO_EXIT_FRAMES > 0 && frameCounter >= AUTO_EXIT_FRAMES) {
            MetalMCMod.LOGGER.info("[MetalMC] Reached autoExitFrames={}, stopping test client.", AUTO_EXIT_FRAMES);
            shutdown();
            System.exit(0);
            return;
        }
        MetalNative.beginFrame(ctx, 0.0f, 0.0f, 0.0f, 1.0f);
    }

    public static void shutdown() {
        if (ctx != 0L) {
            MetalNative.shutdown(ctx);
            ctx = 0L;
        }
    }

    private static String loadShaderSource() {
        try (InputStream in = MetalBackend.class.getResourceAsStream("/metalmc/shaders/metalmc_shaders.metal")) {
            if (in == null) {
                throw new IllegalStateException("Missing /metalmc/shaders/metalmc_shaders.metal");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new RuntimeException("Failed reading Metal shader source", e);
        }
    }

    public static int getOrRegisterVertexFormat(VertexFormat format) {
        if (ctx == 0L || format == null) return 0;
        Integer cached = FORMAT_CACHE.get(format);
        if (cached != null) return cached;

        int posOff = -1, colorOff = -1, uv0Off = -1, uv1Off = -1, uv2Off = -1, normalOff = -1;
        List<String> names = format.getElementAttributeNames();
        List<VertexFormatElement> elems = format.getElements();
        for (int i = 0; i < elems.size(); i++) {
            String name = names.get(i);
            int off = format.getOffset(i);
            switch (name) {
                case "Position" -> posOff = off;
                case "Color" -> colorOff = off;
                case "UV0", "UV" -> uv0Off = off;
                case "UV1" -> uv1Off = off;
                case "UV2" -> uv2Off = off;
                case "Normal" -> normalOff = off;
                default -> {}
            }
        }
        int id = MetalNative.registerVertexFormat(ctx, format.getVertexSize(), posOff, colorOff, uv0Off, uv1Off, uv2Off, normalOff);
        FORMAT_CACHE.put(format, id);
        return id;
    }

    public static int resolveShaderKind(ShaderInstance shader, VertexFormat format) {
        if (format != null && !format.hasUV(0)) {
            return format.hasColor() ? 1 : 0;
        }
        if (shader != null && shader.getName() != null) {
            String n = shader.getName();
            if (n.equals("position")) return 0;
            if (n.equals("position_color") || n.contains("lines")) return 1;
            if (n.equals("position_tex") || n.equals("blit_screen")) return 2;
            if (n.contains("solid") || n.contains("cutout") || n.contains("translucent") || n.contains("tripwire")) {
                return n.contains("entity") ? 5 : 4;
            }
            if (n.contains("entity") || n.contains("armor") || n.contains("beacon")) return 5;
            if (n.contains("text") || n.contains("gui") || n.contains("particle") || n.contains("position_tex_color") || n.contains("position_color_tex")) {
                return (format != null && !format.hasColor()) ? 2 : 3;
            }
        }
        if (format != null) {
            if (format.hasPosition() && format.hasNormal()) return 5;
            if (format.hasPosition() && format.hasUV(2)) return 4;
            if (format.hasPosition() && format.hasUV(0) && format.hasColor()) return 3;
            if (format.hasPosition() && format.hasUV(0)) return 2;
            if (format.hasPosition() && format.hasColor()) return 1;
            if (format.hasPosition()) return 0;
        }
        return 3;
    }

    private static float resolveAlphaCutoff(ShaderInstance shader) {
        if (shader == null || shader.getName() == null) return 0.0f;
        String n = shader.getName();
        if (n.contains("cutout_mipped") || n.contains("cutout")) return 0.5f;
        if (n.contains("text") || n.contains("particle") || n.contains("entity_cutout")) return 0.1f;
        return 0.0f;
    }

    public static void syncUniformsAndState(Matrix4f modelView, Matrix4f projection, ShaderInstance shader, int shaderKind) {
        if (ctx == 0L) return;

        // Matrices (16 floats each, column-major matching Metal float4x4)
        Matrix4f mv = (modelView != null) ? modelView : RenderSystem.getModelViewMatrix();
        Matrix4f pr = (projection != null) ? projection : RenderSystem.getProjectionMatrix();
        mv.get(0, UNIFORM_FLOATS);
        pr.get(16, UNIFORM_FLOATS);

        // ColorModulator (index 32..35)
        float[] col = RenderSystem.getShaderColor();
        UNIFORM_FLOATS.put(32, col[0]);
        UNIFORM_FLOATS.put(33, col[1]);
        UNIFORM_FLOATS.put(34, col[2]);
        UNIFORM_FLOATS.put(35, col[3]);

        // FogColor (index 36..39)
        float[] fog = RenderSystem.getShaderFogColor();
        UNIFORM_FLOATS.put(36, fog[0]);
        UNIFORM_FLOATS.put(37, fog[1]);
        UNIFORM_FLOATS.put(38, fog[2]);
        UNIFORM_FLOATS.put(39, fog[3]);

        // FogParams (index 40..43)
        UNIFORM_FLOATS.put(40, RenderSystem.getShaderFogStart());
        UNIFORM_FLOATS.put(41, RenderSystem.getShaderFogEnd());
        UNIFORM_FLOATS.put(42, (float) RenderSystem.getShaderFogShape().getIndex());
        UNIFORM_FLOATS.put(43, resolveAlphaCutoff(shader));

        // Light0 / Light1 (index 44..51)
        if (shader != null && shader.LIGHT0_DIRECTION != null) {
            FloatBuffer lb0 = shader.LIGHT0_DIRECTION.getFloatBuffer();
            UNIFORM_FLOATS.put(44, lb0.get(0));
            UNIFORM_FLOATS.put(45, lb0.get(1));
            UNIFORM_FLOATS.put(46, lb0.get(2));
            UNIFORM_FLOATS.put(47, 0.0f);
        } else {
            UNIFORM_FLOATS.put(44, 0.2f); UNIFORM_FLOATS.put(45, 1.0f); UNIFORM_FLOATS.put(46, -0.7f); UNIFORM_FLOATS.put(47, 0.0f);
        }
        if (shader != null && shader.LIGHT1_DIRECTION != null) {
            FloatBuffer lb1 = shader.LIGHT1_DIRECTION.getFloatBuffer();
            UNIFORM_FLOATS.put(48, lb1.get(0));
            UNIFORM_FLOATS.put(49, lb1.get(1));
            UNIFORM_FLOATS.put(50, lb1.get(2));
            UNIFORM_FLOATS.put(51, 0.0f);
        } else {
            UNIFORM_FLOATS.put(48, -0.2f); UNIFORM_FLOATS.put(49, 1.0f); UNIFORM_FLOATS.put(50, 0.7f); UNIFORM_FLOATS.put(51, 0.0f);
        }

        // ScreenAndTime (index 52..55)
        UNIFORM_FLOATS.put(52, (float) currentWidth);
        UNIFORM_FLOATS.put(53, (float) currentHeight);
        UNIFORM_FLOATS.put(54, RenderSystem.getShaderGameTime());
        UNIFORM_FLOATS.put(55, 1.0f);

        // ChunkOffset (index 56..59)
        if (shader != null && shader.CHUNK_OFFSET != null) {
            FloatBuffer cb = shader.CHUNK_OFFSET.getFloatBuffer();
            UNIFORM_FLOATS.put(56, cb.get(0));
            UNIFORM_FLOATS.put(57, cb.get(1));
            UNIFORM_FLOATS.put(58, cb.get(2));
            UNIFORM_FLOATS.put(59, 0.0f);
        } else {
            UNIFORM_FLOATS.put(56, 0.0f); UNIFORM_FLOATS.put(57, 0.0f); UNIFORM_FLOATS.put(58, 0.0f); UNIFORM_FLOATS.put(59, 0.0f);
        }

        // TextureMatrix (index 60..75)
        RenderSystem.getTextureMatrix().get(60, UNIFORM_FLOATS);

        // Bind Blaze3D shader textures (Sampler0, Sampler1, Sampler2) because _drawWithShader skips shader.apply()
        for (int unit = 0; unit < 3; unit++) {
            int texId = RenderSystem.getShaderTexture(unit);
            if (unit == 0 && texId <= 0) continue;
            MetalState.setActiveTextureUnit(unit);
            MetalState.bindTexture(texId);
            MetalNative.bindTexture(ctx, unit, texId);
        }

        if (DUMP_MATRICES && frameCounter >= 1500 && frameCounter <= 1502) {
            String sName = (shader != null) ? shader.getName() : "null";
            MetalMCMod.LOGGER.info(
                String.format(
                    "[MetalMC-Mat] f=%d shader=%s kind=%d mv=[%.3f,%.3f,%.3f,%.3f | %.3f,%.3f,%.3f,%.3f | %.3f,%.3f,%.3f,%.3f | %.3f,%.3f,%.3f,%.3f] chunk=(%.2f,%.2f,%.2f) tex=(%d,%d,%d)",
                    frameCounter, sName, shaderKind,
                    UNIFORM_FLOATS.get(0), UNIFORM_FLOATS.get(1), UNIFORM_FLOATS.get(2), UNIFORM_FLOATS.get(3),
                    UNIFORM_FLOATS.get(4), UNIFORM_FLOATS.get(5), UNIFORM_FLOATS.get(6), UNIFORM_FLOATS.get(7),
                    UNIFORM_FLOATS.get(8), UNIFORM_FLOATS.get(9), UNIFORM_FLOATS.get(10), UNIFORM_FLOATS.get(11),
                    UNIFORM_FLOATS.get(12), UNIFORM_FLOATS.get(13), UNIFORM_FLOATS.get(14), UNIFORM_FLOATS.get(15),
                    UNIFORM_FLOATS.get(56), UNIFORM_FLOATS.get(57), UNIFORM_FLOATS.get(58),
                    RenderSystem.getShaderTexture(0), RenderSystem.getShaderTexture(1), RenderSystem.getShaderTexture(2)
                )
            );
        }

        MetalNative.setUniforms(ctx, UNIFORM_BUF);
        MetalNative.setPipelineState(
            ctx,
            shaderKind,
            MetalState.getBlendSrcRgb(),
            MetalState.getBlendDstRgb(),
            MetalState.getBlendSrcAlpha(),
            MetalState.getBlendDstAlpha(),
            MetalState.isBlendEnabled(),
            MetalState.isDepthTest(),
            MetalState.isDepthWrite(),
            MetalState.getDepthFunc(),
            MetalState.isCullEnabled(),
            MetalState.getColorMask()
        );
        MetalNative.setExtraRenderState(
            ctx,
            MetalState.getBlendOp(),
            MetalState.isPolygonOffsetEnabled(),
            MetalState.getPolygonOffsetFactor(),
            MetalState.getPolygonOffsetUnits()
        );
    }

    public static void drawRenderedBuffer(BufferBuilder.RenderedBuffer rendered, ShaderInstance shader) {
        if (ctx == 0L || rendered == null || rendered.isEmpty()) return;
        BufferBuilder.DrawState ds = rendered.drawState();
        VertexFormat format = ds.format();
        int formatId = getOrRegisterVertexFormat(format);
        int shaderKind = resolveShaderKind(shader, format);

        ByteBuffer vBuf = rendered.vertexBuffer().slice();
        int vBytes = vBuf.remaining();
        int indexCount = ds.indexCount();
        if (vBytes <= 0 || indexCount <= 0) return;

        syncUniformsAndState(null, null, shader, shaderKind);

        if (ds.sequentialIndex() && ds.mode() == VertexFormat.Mode.QUADS) {
            if (ds.vertexCount() > 65535) {
                ByteBuffer idx = ensureQuadIndicesU32(indexCount);
                MetalNative.drawImmediate(ctx, vBuf, vBytes, idx, indexCount * 4, indexCount, 4, ds.mode().asGLMode, shaderKind, formatId);
            } else {
                ByteBuffer idx = ensureQuadIndicesU16(indexCount);
                MetalNative.drawImmediate(ctx, vBuf, vBytes, idx, indexCount * 2, indexCount, 2, ds.mode().asGLMode, shaderKind, formatId);
            }
        } else if (!ds.sequentialIndex()) {
            ByteBuffer iBuf = rendered.indexBuffer().slice();
            int iBytes = iBuf.remaining();
            int idxTypeBytes = ds.indexType().bytes;
            MetalNative.drawImmediate(ctx, vBuf, vBytes, iBuf, iBytes, indexCount, idxTypeBytes, ds.mode().asGLMode, shaderKind, formatId);
        } else {
            // Non-quad sequential primitives (triangles/lines/fans)
            MetalNative.drawImmediate(ctx, vBuf, vBytes, null, 0, indexCount, 2, ds.mode().asGLMode, shaderKind, formatId);
        }
    }

    private static int sharedQuadIboId = 0;
    private static int sharedQuadIboCapacity = 0;
    private static int sharedQuadIbo32Id = 0;
    private static int sharedQuadIbo32Capacity = 0;

    public static int getOrCreateSharedQuadIbo(int indexCount) {
        if (ctx == 0L) return 0;
        if (indexCount > 98304) {
            if (sharedQuadIbo32Id > 0 && sharedQuadIbo32Capacity >= indexCount) {
                return sharedQuadIbo32Id;
            }
            ByteBuffer idx = ensureQuadIndicesU32(indexCount);
            sharedQuadIbo32Id = MetalNative.createOrUpdateBuffer(ctx, sharedQuadIbo32Id, idx, quadIndex32Capacity * 4);
            sharedQuadIbo32Capacity = quadIndex32Capacity;
            return sharedQuadIbo32Id;
        }
        if (sharedQuadIboId > 0 && sharedQuadIboCapacity >= indexCount) {
            return sharedQuadIboId;
        }
        ByteBuffer idx = ensureQuadIndicesU16(indexCount);
        sharedQuadIboId = MetalNative.createOrUpdateBuffer(ctx, sharedQuadIboId, idx, quadIndexCapacity * 2);
        sharedQuadIboCapacity = quadIndexCapacity;
        return sharedQuadIboId;
    }

    public static ByteBuffer ensureQuadIndicesU16(int indexCount) {
        if (quadIndexU16 != null && quadIndexCapacity >= indexCount) {
            return quadIndexU16;
        }
        int quads = Math.max(1024, (indexCount + 5) / 6);
        int totalIndices = quads * 6;
        ByteBuffer buf = ByteBuffer.allocateDirect(totalIndices * 2).order(ByteOrder.nativeOrder());
        for (int q = 0; q < quads; q++) {
            int base = q * 4;
            buf.putShort((short) base);
            buf.putShort((short) (base + 1));
            buf.putShort((short) (base + 2));
            buf.putShort((short) (base + 2));
            buf.putShort((short) (base + 3));
            buf.putShort((short) base);
        }
        buf.flip();
        quadIndexU16 = buf;
        quadIndexCapacity = totalIndices;
        return quadIndexU16;
    }

    public static ByteBuffer ensureQuadIndicesU32(int indexCount) {
        if (quadIndexU32 != null && quadIndex32Capacity >= indexCount) {
            return quadIndexU32;
        }
        int quads = Math.max(16384, (indexCount + 5) / 6);
        int totalIndices = quads * 6;
        ByteBuffer buf = ByteBuffer.allocateDirect(totalIndices * 4).order(ByteOrder.nativeOrder());
        for (int q = 0; q < quads; q++) {
            int base = q * 4;
            buf.putInt(base);
            buf.putInt(base + 1);
            buf.putInt(base + 2);
            buf.putInt(base + 2);
            buf.putInt(base + 3);
            buf.putInt(base);
        }
        buf.flip();
        quadIndexU32 = buf;
        quadIndex32Capacity = totalIndices;
        return quadIndexU32;
    }

    public static int nextSyntheticTextureId() {
        return NEXT_SYNTH_TEX.getAndIncrement();
    }

    public static int nextSyntheticShaderId() {
        return NEXT_SYNTH_SHADER.getAndIncrement();
    }

    public static void setPixelStore(int pname, int param) {
        switch (pname) {
            case 3314 -> unpackRowLength = param;
            case 3316 -> unpackSkipPixels = param;
            case 3315 -> unpackSkipRows = param;
            default -> {}
        }
    }

    public static int getUnpackRowLength() { return unpackRowLength; }
    public static int getUnpackSkipPixels() { return unpackSkipPixels; }
    public static int getUnpackSkipRows() { return unpackSkipRows; }
}
