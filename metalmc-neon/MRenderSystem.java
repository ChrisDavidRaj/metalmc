package com.metalmc.render;

import com.metalmc.MetalBenchRecorder;
import com.metalmc.MetalMCMod;
import com.metalmc.nativebridge.MetalNative;
import com.metalmc.texture.MTextureSelector;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ShaderInstance;
import org.joml.Matrix4f;
import org.lwjgl.glfw.GLFWNativeCocoa;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Direct Metal 2.4 render system state and frame/target owner.
 * Stores state as a packed 64-bit Metal-native key (zero GL constants).
 */
public final class MRenderSystem {
    public interface PixelsAccess {
        long metalmc$getPixels();
    }

    // Metal MTLBlendFactor indices (0..10)
    public static final int BF_ZERO = 0;
    public static final int BF_ONE = 1;
    public static final int BF_SRC_COLOR = 2;
    public static final int BF_ONE_MINUS_SRC_COLOR = 3;
    public static final int BF_SRC_ALPHA = 4;
    public static final int BF_ONE_MINUS_SRC_ALPHA = 5;
    public static final int BF_DST_COLOR = 6;
    public static final int BF_ONE_MINUS_DST_COLOR = 7;
    public static final int BF_DST_ALPHA = 8;
    public static final int BF_ONE_MINUS_DST_ALPHA = 9;
    public static final int BF_SRC_ALPHA_SATURATED = 10;

    // Metal MTLBlendOperation indices (0..4)
    public static final int OP_ADD = 0;
    public static final int OP_SUBTRACT = 1;
    public static final int OP_REVERSE_SUBTRACT = 2;
    public static final int OP_MIN = 3;
    public static final int OP_MAX = 4;

    // Metal MTLCompareFunction indices (0..7)
    public static final int CMP_NEVER = 0;
    public static final int CMP_LESS = 1;
    public static final int CMP_EQUAL = 2;
    public static final int CMP_LESS_EQUAL = 3;
    public static final int CMP_GREATER = 4;
    public static final int CMP_NOT_EQUAL = 5;
    public static final int CMP_GREATER_EQUAL = 6;
    public static final int CMP_ALWAYS = 7;

    private static long ctx = 0L;
    private static int currentWidth = 1;
    private static int currentHeight = 1;
    private static boolean frameActive = false;
    private static long frameCounter = 0L;
    private static long worldFramesAfterLoad = 0L;
    private static boolean testWorldTriggered = false;
    private static final long AUTO_EXIT_FRAMES = parseAutoExitFrames();
    private static final float RENDER_SCALE = parseRenderScale();
    private static final String TEST_WORLD = System.getProperty("metalmc.testWorld", System.getenv("METALMC_TEST_WORLD"));
    private static final AtomicInteger NEXT_SYNTH_SHADER = new AtomicInteger(1);

    private static boolean blendEnabled = false;
    private static int srcRgb = BF_ONE;
    private static int dstRgb = BF_ZERO;
    private static int srcAlpha = BF_ONE;
    private static int dstAlpha = BF_ZERO;
    private static int blendOp = OP_ADD;

    private static boolean depthTest = false;
    private static boolean depthWrite = true;
    private static int depthFunc = CMP_LESS;

    private static boolean cullEnabled = true;
    private static int colorMask = 0xF; // RGBA
    private static boolean polyOffsetEnabled = false;
    private static float polyFactor = 0.0f;
    private static float polyUnits = 0.0f;

    private static float clearR = 0.0f, clearG = 0.0f, clearB = 0.0f, clearA = 1.0f;
    private static float clearDepth = 1.0f;
    private static int boundFboId = 0;

    private static MPipeline boundPipeline = null;
    private static long lastPushedKey = -1L;
    private static float lastPolyFactor = Float.NaN;
    private static float lastPolyUnits = Float.NaN;

    private MRenderSystem() {}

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

    public static long ctx() { return ctx; }
    public static boolean isInitialized() { return ctx != 0L; }
    public static float getRenderScale() { return RENDER_SCALE; }
    public static int getScaledWidth() { return Math.max(1, Math.round(currentWidth * RENDER_SCALE)); }
    public static int getScaledHeight() { return Math.max(1, Math.round(currentHeight * RENDER_SCALE)); }
    public static int nextSyntheticShaderId() { return NEXT_SYNTH_SHADER.getAndIncrement(); }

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
        beginFrame();
    }

    public static void onResize(int width, int height) {
        if (ctx == 0L) return;
        currentWidth = Math.max(1, width);
        currentHeight = Math.max(1, height);
        MetalNative.resize(ctx, getScaledWidth(), getScaledHeight());
    }

    public static void beginFrame() {
        if (ctx == 0L || frameActive) return;
        MetalNative.beginFrame(ctx, 0.0f, 0.0f, 0.0f, 1.0f);
        frameActive = true;
    }

    public static void endFrame() {
        if (ctx == 0L || !frameActive) return;
        MCommandEncoder.flush(ctx);
        MetalNative.endFrame(ctx);
        frameActive = false;
    }

    public static void presentFrame() {
        if (ctx == 0L) return;
        endFrame();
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
        MetalBenchRecorder.onFrame("Metal");
        if (AUTO_EXIT_FRAMES > 0 && frameCounter >= AUTO_EXIT_FRAMES) {
            MetalMCMod.LOGGER.info("[MetalMC] Reached autoExitFrames={}, stopping test client.", AUTO_EXIT_FRAMES);
            shutdown();
            System.exit(0);
            return;
        }
        beginFrame();
    }

    public static void endFrameAndBeginNext() {
        presentFrame();
    }

    public static void shutdown() {
        resetFrameCache();
        MPipelineCache.clear();
        MDepthStencilCache.clear();
        MDrawer.resetSharedIbos();
        com.metalmc.world.SectionBuilder.clearPending();
        com.metalmc.world.TerrainVertexFormat.reset();
        frameActive = false;
        if (ctx != 0L) {
            MetalNative.shutdown(ctx);
            ctx = 0L;
        }
    }

    private static String loadShaderSource() {
        try (InputStream in = MRenderSystem.class.getResourceAsStream("/metalmc/shaders/metalmc_shaders.metal")) {
            if (in == null) {
                throw new IllegalStateException("Missing /metalmc/shaders/metalmc_shaders.metal");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new RuntimeException("Failed reading Metal shader source", e);
        }
    }

    public static void bindPipeline(MPipeline pipeline) { boundPipeline = pipeline; }
    public static MPipeline boundPipeline() { return boundPipeline; }

    public static void setClearColor(float r, float g, float b, float a) {
        clearR = r; clearG = g; clearB = b; clearA = a;
    }
    public static float getClearR() { return clearR; }
    public static float getClearG() { return clearG; }
    public static float getClearB() { return clearB; }
    public static float getClearA() { return clearA; }
    public static void setClearDepth(double d) { clearDepth = (float) d; }
    public static float getClearDepth() { return clearDepth; }
    public static void setBoundFboId(int id) { boundFboId = id; }
    public static int getBoundFboId() { return boundFboId; }

    public static void setBlendEnabled(boolean enabled) { blendEnabled = enabled; }
    public static void setBlendFuncSeparate(int sRgb, int dRgb, int sA, int dA) {
        srcRgb = sRgb; dstRgb = dRgb; srcAlpha = sA; dstAlpha = dA;
    }
    public static void setBlendOp(int op) { blendOp = op; }
    public static void setDepthTest(boolean enabled) { depthTest = enabled; }
    public static void setDepthWrite(boolean enabled) { depthWrite = enabled; }
    public static void setDepthFunc(int func) { depthFunc = func; }
    public static void setCullEnabled(boolean enabled) { cullEnabled = enabled; }
    public static void setColorMask(boolean r, boolean g, boolean b, boolean a) {
        colorMask = (r ? 1 : 0) | (g ? 2 : 0) | (b ? 4 : 0) | (a ? 8 : 0);
    }
    public static void setPolygonOffset(boolean enabled, float factor, float units) {
        polyOffsetEnabled = enabled;
        polyFactor = factor;
        polyUnits = units;
    }
    public static void setPolygonOffsetEnabled(boolean enabled) { polyOffsetEnabled = enabled; }
    public static void setPolygonOffsetValues(float factor, float units) {
        polyFactor = factor;
        polyUnits = units;
    }

    public static int packBlendBits() {
        int b = (blendEnabled ? 1 : 0);
        b |= (srcRgb & 0xF) << 1;
        b |= (dstRgb & 0xF) << 5;
        b |= (srcAlpha & 0xF) << 9;
        b |= (dstAlpha & 0xF) << 13;
        b |= (blendOp & 0x7) << 17;
        return b;
    }

    public static long packStateKey() {
        long k = packBlendBits() & 0xFFFFFL;
        k |= (depthTest ? 1L : 0L) << 20;
        k |= (depthWrite ? 1L : 0L) << 21;
        k |= ((long) (depthFunc & 0x7)) << 22;
        k |= (cullEnabled ? 1L : 0L) << 25;
        k |= ((long) (colorMask & 0xF)) << 26;
        k |= (polyOffsetEnabled ? 1L : 0L) << 30;
        return k;
    }

    public static void bindPipelineAndDepth(int shaderId, int vertexFormatId, int colorFmt, int depthFmt) {
        if (ctx == 0L) return;
        long pso = MPipelineCache.getOrCreate(ctx, shaderId, vertexFormatId, packBlendBits(), colorMask, colorFmt, depthFmt);
        long ds = MDepthStencilCache.getOrCreate(ctx, depthTest, depthWrite, depthFunc);
        MetalNative.bindPipelineState(ctx, pso, ds, cullEnabled, polyOffsetEnabled, polyFactor, polyUnits);
    }

    public static void flushRenderState() {
        if (ctx == 0L) return;
        long key = packStateKey();
        if (key != lastPushedKey || polyFactor != lastPolyFactor || polyUnits != lastPolyUnits) {
            lastPushedKey = key;
            lastPolyFactor = polyFactor;
            lastPolyUnits = polyUnits;
            MetalNative.setRenderState(ctx, key, polyFactor, polyUnits);
        }
    }

    public static void flushRenderStateQueued() {
        if (ctx == 0L) return;
        long key = packStateKey();
        if (key != lastPushedKey || polyFactor != lastPolyFactor || polyUnits != lastPolyUnits) {
            lastPushedKey = key;
            lastPolyFactor = polyFactor;
            lastPolyUnits = polyUnits;
            MCommandEncoder.recordSetState(ctx, key, polyFactor, polyUnits);
        }
    }

    private static void populateUniforms(
        Matrix4f modelView, Matrix4f projection, ShaderInstance shader,
        MPipeline pipeline, boolean useShaderUniformMatrices, int screenW, int screenH
    ) {
        if (modelView != null) {
            MUniformManager.setDrawModelView(modelView);
        } else if (useShaderUniformMatrices && shader != null && shader.MODEL_VIEW_MATRIX != null) {
            MUniformManager.setDrawModelViewBuffer(shader.MODEL_VIEW_MATRIX.getFloatBuffer());
        } else {
            MUniformManager.setDrawModelView(RenderSystem.getModelViewMatrix());
        }

        if (projection != null) {
            MUniformManager.setProjectionMatrix(projection);
        } else if (useShaderUniformMatrices && shader != null && shader.PROJECTION_MATRIX != null) {
            MUniformManager.setProjectionBuffer(shader.PROJECTION_MATRIX.getFloatBuffer());
        } else {
            MUniformManager.setProjectionMatrix(RenderSystem.getProjectionMatrix());
        }

        float[] col = RenderSystem.getShaderColor();
        float cutoff = (pipeline != null) ? pipeline.alphaCutoff() : 0.0f;
        MUniformManager.setDrawColorAndCutoff(col[0], col[1], col[2], col[3], cutoff);
        MUniformManager.setDrawTextureMatrix(RenderSystem.getTextureMatrix());

        MUniformManager.setFog(
            RenderSystem.getShaderFogColor(),
            RenderSystem.getShaderFogStart(),
            RenderSystem.getShaderFogEnd(),
            RenderSystem.getShaderFogShape().getIndex()
        );
        MUniformManager.setLights(shader);
        MUniformManager.setScreenAndTime((float) screenW, (float) screenH, RenderSystem.getShaderGameTime(), 1.0f);

        for (int unit = 0; unit < 3; unit++) {
            int texId = RenderSystem.getShaderTexture(unit);
            if (unit == 0 && texId <= 0) continue;
            MTextureSelector.bindId(unit, texId);
        }
    }

    public static void syncDrawState(
        Matrix4f modelView, Matrix4f projection, ShaderInstance shader,
        MPipeline pipeline, boolean useShaderUniformMatrices, int screenW, int screenH
    ) {
        if (ctx == 0L) return;
        populateUniforms(modelView, projection, shader, pipeline, useShaderUniformMatrices, screenW, screenH);
        MUniformManager.flush(ctx);
        MTextureSelector.flush(ctx);
        flushRenderState();
    }

    public static void syncDrawStateQueued(
        Matrix4f modelView, Matrix4f projection, ShaderInstance shader,
        MPipeline pipeline, boolean useShaderUniformMatrices, int screenW, int screenH,
        com.metalmc.memory.MRingBuffer ring, int slot
    ) {
        if (ctx == 0L) return;
        populateUniforms(modelView, projection, shader, pipeline, useShaderUniformMatrices, screenW, screenH);
        MUniformManager.flushQueued(ctx, ring, slot);
        MTextureSelector.flushQueued(ctx);
        flushRenderStateQueued();
    }

    public static void resetFrameCache() {
        lastPushedKey = -1L;
        lastPolyFactor = Float.NaN;
        lastPolyUnits = Float.NaN;
        MUniformManager.invalidate();
        MTextureSelector.reset();
    }

    public static int glBlendToMetal(int glFactor) {
        return switch (glFactor) {
            case 0 -> BF_ZERO;
            case 1 -> BF_ONE;
            case 0x0300 -> BF_SRC_COLOR;
            case 0x0301 -> BF_ONE_MINUS_SRC_COLOR;
            case 0x0302 -> BF_SRC_ALPHA;
            case 0x0303 -> BF_ONE_MINUS_SRC_ALPHA;
            case 0x0304 -> BF_DST_ALPHA;
            case 0x0305 -> BF_ONE_MINUS_DST_ALPHA;
            case 0x0306 -> BF_DST_COLOR;
            case 0x0307 -> BF_ONE_MINUS_DST_COLOR;
            case 0x0308 -> BF_SRC_ALPHA_SATURATED;
            default -> BF_ONE;
        };
    }

    public static int glBlendOpToMetal(int glOp) {
        return switch (glOp) {
            case 0x8006 -> OP_ADD;
            case 0x800A -> OP_SUBTRACT;
            case 0x800B -> OP_REVERSE_SUBTRACT;
            case 0x8007 -> OP_MIN;
            case 0x8008 -> OP_MAX;
            default -> OP_ADD;
        };
    }

    public static int glCompareToMetal(int glFunc) {
        return switch (glFunc) {
            case 0x0200 -> CMP_NEVER;
            case 0x0201 -> CMP_LESS;
            case 0x0202 -> CMP_EQUAL;
            case 0x0203 -> CMP_LESS_EQUAL;
            case 0x0204 -> CMP_GREATER;
            case 0x0205 -> CMP_NOT_EQUAL;
            case 0x0206 -> CMP_GREATER_EQUAL;
            case 0x0207 -> CMP_ALWAYS;
            default -> CMP_LESS_EQUAL;
        };
    }
}
