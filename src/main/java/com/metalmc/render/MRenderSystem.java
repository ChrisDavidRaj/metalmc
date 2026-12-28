package com.metalmc.render;

import com.metalmc.MetalBenchRecorder;
import com.metalmc.MetalConfig;
import com.metalmc.MetalMCMod;
import com.metalmc.memory.MappedBuffer;
import com.metalmc.nativebridge.MetalNative;
import com.metalmc.texture.MTextureSelector;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import it.unimi.dsi.fastutil.ints.Int2BooleanOpenHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ShaderInstance;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.glfw.GLFWNativeCocoa;

import java.io.IOException;
import java.io.InputStream;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Direct Metal 2.4 render system state and frame/target owner.
 * Owns off-heap MappedBuffer uniform state pushed directly by Mixin hooks (zero RenderSystem.get* polling).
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

    // Off-heap direct state buffers (mirroring VulkanMod VRenderSystem)
    public static final MappedBuffer modelViewMatrix      = new MappedBuffer(64);
    public static final MappedBuffer projectionMatrix     = new MappedBuffer(64);
    public static final MappedBuffer textureMatrix        = new MappedBuffer(64);
    public static final MappedBuffer mvpMatrix            = new MappedBuffer(64);
    public static final MappedBuffer inverseViewRotMatrix = new MappedBuffer(48);
    public static final MappedBuffer modelOffset          = new MappedBuffer(16);
    public static final MappedBuffer lightDirection0      = new MappedBuffer(16);
    public static final MappedBuffer lightDirection1      = new MappedBuffer(16);
    public static final MappedBuffer shaderColor          = new MappedBuffer(16);
    public static final MappedBuffer shaderFogColor       = new MappedBuffer(16);
    public static final MappedBuffer screenSize           = new MappedBuffer(8);

    private static final Matrix4f SCRATCH_MV   = new Matrix4f();
    private static final Matrix4f SCRATCH_PROJ = new Matrix4f();
    private static final Matrix4f SCRATCH_MVP  = new Matrix4f();

    private static float fogStart = 0.0f;
    private static float fogEnd = 1000.0f;
    private static int fogShape = 0;
    private static float gameTime = 0.0f;
    private static float glintAlpha = 1.0f;
    private static float lineWidth = 1.0f;
    private static float alphaCutout = 0.0f;
    private static float worldDarken = 0.0f;
    private static boolean guiRenderPass = true;

    private static boolean globalUniformDirty = true;
    private static boolean drawUniformDirty = true;
    private static boolean mvpDirty = true;

    static {
        modelViewMatrix.setIdentity4f();
        projectionMatrix.setIdentity4f();
        textureMatrix.setIdentity4f();
        mvpMatrix.setIdentity4f();
        shaderColor.putFloats(0, 1.0f, 1.0f, 1.0f, 1.0f);
        shaderFogColor.putFloats(0, 0.0f, 0.0f, 0.0f, 0.0f);
        lightDirection0.putFloats(0, 0.2f, 1.0f, -0.7f, 0.0f);
        lightDirection1.putFloats(0, -0.2f, 1.0f, 0.7f, 0.0f);
    }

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
    private static final AtomicInteger NEXT_SYNTH_SHADER = new AtomicInteger(0x4000_0000);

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
    private static final Int2BooleanOpenHashMap FBO_DEPTH = new Int2BooleanOpenHashMap(16);

    static {
        FBO_DEPTH.defaultReturnValue(true);
    }

    private static MPipeline boundPipeline = null;

    // Capped first-world-frame diagnostics (written to latest.log, zero steady-state overhead)
    private static int diagWorldFramesLogged = 0;
    private static int diagWorldClearLogs = 0;
    private static int diagWorldBlitLogs = 0;
    private static int diagPostPassLogs = 0;
    private static boolean diagWorldSeen = false;
    private static int diagFrameImmDraws = 0;
    private static int diagFrameVboDraws = 0;
    private static int diagFrameTerrainAreas = 0;
    private static int diagFrameTerrainSections = 0;
    private static int diagFrameColorClears = 0;
    private static int diagFrameOffscreenBlits = 0;
    private static int diagLastVpX = 0, diagLastVpY = 0, diagLastVpW = 0, diagLastVpH = 0;
    private static boolean diagLastScissor = false;
    private static int diagLastScX = 0, diagLastScY = 0, diagLastScW = 0, diagLastScH = 0;
    private static final float[] diagP0 = new float[16];
    private static final float[] diagM0 = new float[16];

    private MRenderSystem() {}

    public static void diagOnWorldFrameStart(String graphicsMode) {
        diagWorldSeen = true;
        diagFrameImmDraws = 0;
        diagFrameVboDraws = 0;
        diagFrameTerrainAreas = 0;
        diagFrameTerrainSections = 0;
        diagFrameColorClears = 0;
        diagFrameOffscreenBlits = 0;
        if (diagWorldFramesLogged < 3) {
            MetalMCMod.LOGGER.info(
                "[MetalMC-WorldDiag] start frame={} fbo={} graphics={} vp=({},{},{},{}) scissor={} clearColor=({},{},{},{})",
                frameCounter, boundFboId, graphicsMode,
                diagLastVpX, diagLastVpY, diagLastVpW, diagLastVpH, diagLastScissor,
                clearR, clearG, clearB, clearA
            );
        }
    }

    public static void diagOnWorldFrameEnd() {
        if (diagWorldFramesLogged < 3) {
            diagWorldFramesLogged++;
            projectionMatrix.getMatrix4f(SCRATCH_PROJ);
            SCRATCH_PROJ.get(diagP0);
            modelViewMatrix.getMatrix4f(SCRATCH_MV);
            SCRATCH_MV.get(diagM0);
            MetalMCMod.LOGGER.info(
                "[MetalMC-WorldDiag] end frame={} imm={} vbo={} terrainAreas={} terrainSecs={} colorClears={} fboBlits={} fbo={} vp=({},{},{},{}) scissor={}({},{},{},{}) depth=(test={},write={},func={}) cull={} mask=0x{} fog=(s={},e={},sh={},rgba=({},{},{},{})) tex=({},{},{}) proj[0,5,10,14]=({},{},{},{}) mv[12,13,14,15]=({},{},{},{})",
                frameCounter, diagFrameImmDraws, diagFrameVboDraws, diagFrameTerrainAreas, diagFrameTerrainSections,
                diagFrameColorClears, diagFrameOffscreenBlits, boundFboId,
                diagLastVpX, diagLastVpY, diagLastVpW, diagLastVpH,
                diagLastScissor, diagLastScX, diagLastScY, diagLastScW, diagLastScH,
                depthTest, depthWrite, depthFunc, cullEnabled, Integer.toHexString(colorMask),
                fogStart, fogEnd, fogShape,
                shaderFogColor.getFloat(0), shaderFogColor.getFloat(4), shaderFogColor.getFloat(8), shaderFogColor.getFloat(12),
                MTextureSelector.getBoundId(0), MTextureSelector.getBoundId(1), MTextureSelector.getBoundId(2),
                diagP0[0], diagP0[5], diagP0[10], diagP0[14],
                diagM0[12], diagM0[13], diagM0[14], diagM0[15]
            );
        }
    }

    public static void diagRecordImmDraw() { if (!guiRenderPass) diagFrameImmDraws++; }
    public static void diagRecordVboDraw() { if (!guiRenderPass) diagFrameVboDraws++; }
    public static void diagRecordTerrain(int areas, int sections) {
        diagFrameTerrainAreas += areas;
        diagFrameTerrainSections += sections;
    }
    public static void diagRecordViewport(int x, int y, int w, int h) {
        diagLastVpX = x; diagLastVpY = y; diagLastVpW = w; diagLastVpH = h;
    }
    public static void diagRecordScissor(boolean en, int x, int y, int w, int h) {
        diagLastScissor = en; diagLastScX = x; diagLastScY = y; diagLastScW = w; diagLastScH = h;
    }

    public static void diagLogClear(String source, int fboId, int mask, float r, float g, float b, float a, float depth) {
        if (!diagWorldSeen) return;
        boolean clrColor = (mask & MClearMask.COLOR) != 0;
        if (clrColor && fboId == 0) diagFrameColorClears++;
        if (clrColor && (fboId == 0 || "GL->RT".equals(source)) && diagWorldClearLogs < 12) {
            diagWorldClearLogs++;
            MetalMCMod.LOGGER.info(
                "[MetalMC-WorldDiag] clear[{}] frame={} gui={} fbo={} mask=0x{} rgba=({},{},{},{}) depth={} caller={}",
                source, frameCounter, guiRenderPass, fboId, Integer.toHexString(mask),
                r, g, b, a, depth, diagCaller()
            );
        }
    }

    public static void diagLogOffscreenBlit(int fboId, int w, int h, boolean disableBlend) {
        if (!diagWorldSeen) return;
        diagFrameOffscreenBlits++;
        if (diagWorldBlitLogs < 10) {
            diagWorldBlitLogs++;
            MetalMCMod.LOGGER.info(
                "[MetalMC-WorldDiag] blitToScreen frame={} gui={} fbo={} size={}x{} disableBlend={} caller={}",
                frameCounter, guiRenderPass, fboId, w, h, disableBlend, diagCaller()
            );
        }
    }

    public static boolean diagAllowPostPassLog() {
        if (!diagWorldSeen || diagPostPassLogs >= 6) return false;
        diagPostPassLogs++;
        return true;
    }

    public static String diagCaller() {
        StackTraceElement[] st = Thread.currentThread().getStackTrace();
        StringBuilder sb = new StringBuilder();
        int added = 0;
        for (int i = 2; i < st.length && added < 3; i++) {
            String cls = st[i].getClassName();
            if (cls.startsWith("com.metalmc.")) continue;
            if (added > 0) sb.append(" <- ");
            sb.append(cls).append('.').append(st[i].getMethodName()).append(':').append(st[i].getLineNumber());
            added++;
        }
        return sb.length() > 0 ? sb.toString() : "unknown";
    }

    public static boolean diagHasSeenWorld() { return diagWorldSeen; }
    public static int diagWorldFramesLogged() { return diagWorldFramesLogged; }
    public static int diagLastVpW() { return diagLastVpW; }
    public static int diagLastVpH() { return diagLastVpH; }

    private static long parseAutoExitFrames() {
        String val = System.getProperty("metalmc.autoExitFrames", System.getenv("METALMC_AUTO_EXIT_FRAMES"));
        if (val == null || val.isBlank()) return 0L;
        try { return Long.parseLong(val.trim()); } catch (NumberFormatException e) { return 0L; }
    }

    private static float parseRenderScale() {
        return MetalConfig.get().renderScale;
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
        screenSize.putFloat(0, (float) scaledW);
        screenSize.putFloat(4, (float) scaledH);
        ctx = MetalNative.init(cocoaPtr, scaledW, scaledH, shaderSrc);
        if (ctx == 0L) {
            throw new IllegalStateException("[MetalMC] Failed to initialize Apple Metal device/layer.");
        }
        MetalConfig cfg = MetalConfig.get();
        cfg.detectHardwareProfile(MetalNative.getDeviceName(ctx));
        MetalNative.setPresentPacing(ctx, cfg.framePacing);
        MetalNative.setBufferRenaming(ctx, cfg.bufferRenaming);
        MetalNative.setPostFxConfig(ctx, cfg.fsrUpscaling, cfg.casSharpness, cfg.subtleEnhancements);
        boolean diag = "true".equalsIgnoreCase(System.getProperty("metalmc.diag"))
            || "1".equals(System.getenv("METALMC_DIAG"));
        String dumpDir = System.getProperty("metalmc.dumpDir", System.getenv("METALMC_DUMP_DIR"));
        if (diag || (dumpDir != null && !dumpDir.isBlank())) {
            MetalNative.setDiagnosticConfig(ctx, diag, dumpDir != null ? dumpDir : "");
        }
        String cachePath = resolveArchivePath();
        MetalNative.initPipelineArchive(ctx, cachePath);
        warmupCommonPipelines();
        MetalMCMod.LOGGER.info("[MetalMC] Apple Metal context initialized (fb={}x{}, drawable={}x{}, renderScale={}).",
            currentWidth, currentHeight, scaledW, scaledH, RENDER_SCALE);
        beginFrame();
    }

    private static String resolveArchivePath() {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.gameDirectory != null) {
                return mc.gameDirectory.toPath().resolve("metalmc_pso_archive.bin").toAbsolutePath().toString();
            }
        } catch (Throwable ignored) {}
        return Path.of("metalmc_pso_archive.bin").toAbsolutePath().toString();
    }

    private static void warmupCommonPipelines() {
        if (ctx == 0L) return;
        int alphaBlend = 1 | (BF_SRC_ALPHA << 1) | (BF_ONE_MINUS_SRC_ALPHA << 5) | (BF_ONE << 9) | (BF_ONE_MINUS_SRC_ALPHA << 13);
        int noBlend = 0;

        int fmtPosTexCol = MDrawer.getOrRegisterVertexFormat(ctx, DefaultVertexFormat.POSITION_TEX_COLOR);
        int fmtPosCol    = MDrawer.getOrRegisterVertexFormat(ctx, DefaultVertexFormat.POSITION_COLOR);
        int fmtPosTex    = MDrawer.getOrRegisterVertexFormat(ctx, DefaultVertexFormat.POSITION_TEX);
        int fmtPos       = MDrawer.getOrRegisterVertexFormat(ctx, DefaultVertexFormat.POSITION);
        int fmtBlock     = MDrawer.getOrRegisterVertexFormat(ctx, DefaultVertexFormat.BLOCK);
        int fmtEntity    = MDrawer.getOrRegisterVertexFormat(ctx, DefaultVertexFormat.NEW_ENTITY);
        int fmtParticle  = MDrawer.getOrRegisterVertexFormat(ctx, DefaultVertexFormat.PARTICLE);
        int fmtLines     = MDrawer.getOrRegisterVertexFormat(ctx, DefaultVertexFormat.POSITION_COLOR_NORMAL);
        int fmtText      = MDrawer.getOrRegisterVertexFormat(ctx, DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP);
        int fmtCompact   = com.metalmc.world.TerrainVertexFormat.getOrRegister(ctx);

        int bgra = MPipelineCache.FMT_BGRA8_UNORM;
        int rgba = MPipelineCache.FMT_RGBA8_UNORM;
        int d32  = MPipelineCache.DEPTH_32_FLOAT;

        // 16+ common pipelines across swapchain & FBO1
        MPipelineCache.getOrCreate(ctx, MShaderProgram.POSITION_TEX_COLOR.id, fmtPosTexCol, alphaBlend, 0xF, bgra, d32);
        MPipelineCache.getOrCreate(ctx, MShaderProgram.POSITION_TEX_COLOR.id, fmtPosTexCol, noBlend,    0xF, bgra, d32);
        MPipelineCache.getOrCreate(ctx, MShaderProgram.POSITION_TEX_COLOR.id, fmtPosTexCol, alphaBlend, 0xF, rgba, d32);
        MPipelineCache.getOrCreate(ctx, MShaderProgram.POSITION_COLOR.id,     fmtPosCol,    alphaBlend, 0xF, bgra, d32);
        MPipelineCache.getOrCreate(ctx, MShaderProgram.POSITION_COLOR.id,     fmtPosCol,    noBlend,    0xF, bgra, d32);
        MPipelineCache.getOrCreate(ctx, MShaderProgram.POSITION_TEX.id,       fmtPosTex,    noBlend,    0xF, bgra, d32);
        MPipelineCache.getOrCreate(ctx, MShaderProgram.POSITION.id,           fmtPos,       noBlend,    0xF, rgba, d32);
        MPipelineCache.getOrCreate(ctx, MShaderProgram.TERRAIN.id,            fmtBlock,     noBlend,    0xF, rgba, d32);
        MPipelineCache.getOrCreate(ctx, MShaderProgram.TERRAIN.id,            fmtBlock,     alphaBlend, 0xF, rgba, d32);
        MPipelineCache.getOrCreate(ctx, MShaderProgram.TERRAIN_COMPACT.id,    fmtCompact,   noBlend,    0xF, rgba, d32);
        MPipelineCache.getOrCreate(ctx, MShaderProgram.TERRAIN_COMPACT.id,    fmtCompact,   alphaBlend, 0xF, rgba, d32);
        MPipelineCache.getOrCreate(ctx, MShaderProgram.ENTITY_LIT.id,         fmtEntity,    noBlend,    0xF, rgba, d32);
        MPipelineCache.getOrCreate(ctx, MShaderProgram.ENTITY_LIT.id,         fmtEntity,    alphaBlend, 0xF, rgba, d32);
        MPipelineCache.getOrCreate(ctx, MShaderProgram.PARTICLE.id,           fmtParticle,  alphaBlend, 0xF, rgba, d32);
        MPipelineCache.getOrCreate(ctx, MShaderProgram.TEXT.id,               fmtText,      alphaBlend, 0xF, bgra, d32);
        MPipelineCache.getOrCreate(ctx, MShaderProgram.TEXT.id,               fmtText,      alphaBlend, 0xF, rgba, d32);
        MPipelineCache.getOrCreate(ctx, MShaderProgram.CLOUDS.id,             fmtPosTexCol, alphaBlend, 0xF, rgba, d32);
        MPipelineCache.getOrCreate(ctx, MShaderProgram.LINES.id,              fmtLines,     alphaBlend, 0xF, rgba, d32);
    }

    public static void onResize(int width, int height) {
        if (ctx == 0L) return;
        currentWidth = Math.max(1, width);
        currentHeight = Math.max(1, height);
        int scaledW = getScaledWidth();
        int scaledH = getScaledHeight();
        screenSize.putFloat(0, (float) scaledW);
        screenSize.putFloat(4, (float) scaledH);
        globalUniformDirty = true;
        MetalNative.resize(ctx, scaledW, scaledH);
    }

    private static Runnable pendingScreenshotTask = null;

    public static boolean hasReadableDrawable() {
        return ctx != 0L && frameActive && MetalNative.isDrawableReadable(ctx);
    }

    public static void scheduleNextFrameScreenshot(Runnable task) {
        if (ctx != 0L && task != null) {
            pendingScreenshotTask = task;
            MetalNative.requestDrawableReadback(ctx);
        }
    }

    public static void beginFrame() {
        if (ctx == 0L || frameActive) return;
        MetalNative.beginFrame(ctx, 0.0f, 0.0f, 0.0f, 1.0f);
        boundFboId = 0;
        MDrawer.onBeginFrame(ctx);
        MUploadManager.flush(ctx);
        MUniformManager.invalidate();
        MCommandEncoder.invalidatePipelineState();
        frameActive = true;
    }

    public static void endFrame() {
        if (ctx == 0L || !frameActive) return;
        MCommandEncoder.flush(ctx);
        if (pendingScreenshotTask != null) {
            Runnable task = pendingScreenshotTask;
            pendingScreenshotTask = null;
            try {
                task.run();
            } finally {
                MetalNative.clearDrawableReadback(ctx);
            }
        }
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
        MDrawer.destroySharedIbos(ctx);
        MDrawer.resetState();
        com.metalmc.world.MWorldRenderer.shutdown(ctx);
        com.metalmc.world.TerrainVertexFormat.reset();
        FBO_DEPTH.clear();
        com.metalmc.texture.MTextureManager.clear();
        boundFboId = 0;
        boundPipeline = null;
        frameActive = false;
        if (ctx != 0L) {
            MetalNative.savePipelineArchive(ctx);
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

    // --- Direct Off-Heap Uniform Setters (called by Mixins) ---

    public static void setModelViewMatrix(Matrix4f mv) {
        if (mv != null) {
            modelViewMatrix.putMatrix4f(mv);
            drawUniformDirty = true;
            mvpDirty = true;
        }
    }

    public static void setProjectionMatrix(Matrix4f proj) {
        if (proj != null) {
            projectionMatrix.putMatrix4f(proj);
            globalUniformDirty = true;
            mvpDirty = true;
        }
    }

    public static void setTextureMatrix(Matrix4f texMat) {
        if (texMat != null) {
            textureMatrix.putMatrix4f(texMat);
            drawUniformDirty = true;
        }
    }

    public static void setInverseViewRotationMatrix(Matrix3f inv) {
        if (inv != null) {
            inverseViewRotMatrix.putMatrix3f(inv);
        }
    }

    public static void setModelOffset(float x, float y, float z) {
        modelOffset.putFloats(0, x, y, z, 0.0f);
    }

    public static void setShaderLights(Vector3f l0, Vector3f l1) {
        if (l0 != null) lightDirection0.putFloats(0, l0.x, l0.y, l0.z, 0.0f);
        if (l1 != null) lightDirection1.putFloats(0, l1.x, l1.y, l1.z, 0.0f);
        globalUniformDirty = true;
    }

    public static void setShaderColor(float r, float g, float b, float a) {
        shaderColor.putFloats(0, r, g, b, a);
        drawUniformDirty = true;
    }

    public static void setShaderFogColor(float r, float g, float b, float a) {
        shaderFogColor.putFloats(0, r, g, b, a);
        globalUniformDirty = true;
    }

    public static void setShaderFogStart(float start) {
        fogStart = start;
        globalUniformDirty = true;
    }

    public static void setShaderFogEnd(float end) {
        fogEnd = end;
        globalUniformDirty = true;
    }

    public static void setShaderFogShape(int shape) {
        fogShape = shape;
        globalUniformDirty = true;
    }

    public static void setShaderGameTime(float time) {
        gameTime = time;
        globalUniformDirty = true;
    }

    public static void setShaderGlintAlpha(float alpha) {
        glintAlpha = alpha;
        globalUniformDirty = true;
    }

    public static void setShaderLineWidth(float width) {
        lineWidth = Math.max(1.0f, width);
        globalUniformDirty = true;
    }

    public static float getShaderLineWidth() { return lineWidth; }

    public static void setAlphaCutout(float cutoff) {
        alphaCutout = cutoff;
        drawUniformDirty = true;
    }

    public static void setWorldDarken(float darken) {
        worldDarken = darken;
        drawUniformDirty = true;
    }

    public static void setGuiRenderPass(boolean gui) {
        guiRenderPass = gui;
    }

    public static boolean isGuiRenderPass() { return guiRenderPass; }
    public static float getAlphaCutout() { return alphaCutout; }
    public static float getWorldDarken() { return worldDarken; }
    public static float getGlintAlpha() { return glintAlpha; }

    public static MappedBuffer getMvpMatrix() {
        if (mvpDirty) {
            projectionMatrix.getMatrix4f(SCRATCH_PROJ);
            modelViewMatrix.getMatrix4f(SCRATCH_MV);
            SCRATCH_PROJ.mul(SCRATCH_MV, SCRATCH_MVP);
            mvpMatrix.putMatrix4f(SCRATCH_MVP);
            mvpDirty = false;
        }
        return mvpMatrix;
    }

    // --- Pipeline & Render State ---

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

    public static void registerFboDepth(int fboId, boolean useDepth) {
        if (fboId > 0) FBO_DEPTH.put(fboId, useDepth);
    }

    public static void unregisterFbo(int fboId) {
        if (fboId > 0) FBO_DEPTH.remove(fboId);
    }

    public static void setBoundFboId(int id) { boundFboId = id; }
    public static int getBoundFboId() { return boundFboId; }

    public static int currentColorFormat() {
        return (boundFboId == 0) ? MPipelineCache.FMT_BGRA8_UNORM : MPipelineCache.FMT_RGBA8_UNORM;
    }

    public static int currentDepthFormat() {
        if (boundFboId == 0) return MPipelineCache.DEPTH_32_FLOAT;
        return FBO_DEPTH.get(boundFboId) ? MPipelineCache.DEPTH_32_FLOAT : MPipelineCache.DEPTH_NONE;
    }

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

    public static void bindPipelineAndStateQueued(int shaderId, int vertexFormatId) {
        if (ctx == 0L) return;
        long pso = MPipelineCache.getOrCreate(
            ctx, shaderId, vertexFormatId, packBlendBits(), colorMask, currentColorFormat(), currentDepthFormat()
        );
        long ds = MDepthStencilCache.getOrCreate(ctx, depthTest, depthWrite, depthFunc);
        MCommandEncoder.recordBindPipeline(ctx, pso, ds, cullEnabled, polyOffsetEnabled, polyFactor, polyUnits);
    }

    private static void populateUniforms(
        Matrix4f modelView, Matrix4f projection, ShaderInstance shader,
        MPipeline pipeline, boolean useShaderUniformMatrices, int screenW, int screenH
    ) {
        boolean customMv = (modelView != null) || (useShaderUniformMatrices && shader != null && shader.MODEL_VIEW_MATRIX != null);
        boolean customProj = (projection != null) || (useShaderUniformMatrices && shader != null && shader.PROJECTION_MATRIX != null);

        if (!customMv && !customProj) {
            MUniformManager.setDrawModelViewMapped(modelViewMatrix);
            MUniformManager.setProjectionMapped(projectionMatrix);
            MUniformManager.setDrawMvpMapped(getMvpMatrix());
        } else {
            if (modelView != null) {
                MUniformManager.setDrawModelView(modelView);
                SCRATCH_MV.set(modelView);
            } else if (useShaderUniformMatrices && shader != null && shader.MODEL_VIEW_MATRIX != null) {
                FloatBuffer mvBuf = shader.MODEL_VIEW_MATRIX.getFloatBuffer();
                MUniformManager.setDrawModelViewBuffer(mvBuf);
                SCRATCH_MV.set(mvBuf);
            } else {
                MUniformManager.setDrawModelViewMapped(modelViewMatrix);
                modelViewMatrix.getMatrix4f(SCRATCH_MV);
            }

            if (projection != null) {
                MUniformManager.setProjectionMatrix(projection);
                SCRATCH_PROJ.set(projection);
            } else if (useShaderUniformMatrices && shader != null && shader.PROJECTION_MATRIX != null) {
                FloatBuffer pBuf = shader.PROJECTION_MATRIX.getFloatBuffer();
                MUniformManager.setProjectionBuffer(pBuf);
                SCRATCH_PROJ.set(pBuf);
            } else {
                MUniformManager.setProjectionMapped(projectionMatrix);
                projectionMatrix.getMatrix4f(SCRATCH_PROJ);
            }

            SCRATCH_PROJ.mul(SCRATCH_MV, SCRATCH_MVP);
            MUniformManager.setDrawMvpMatrix(SCRATCH_MVP);
        }

        float cutoff = (pipeline != null) ? pipeline.alphaCutoff() : alphaCutout;
        int rawFlags = (pipeline != null) ? pipeline.shaderFlags() : 0;
        if (guiRenderPass) {
            rawFlags &= ~MShaderProgram.FLAG_FOG;
        }
        MUniformManager.setDrawColorMappedAndParams(shaderColor, cutoff, (float) rawFlags, glintAlpha, worldDarken);
        MUniformManager.setDrawTextureMapped(textureMatrix);
        MUniformManager.setFogMapped(shaderFogColor, fogStart, fogEnd, fogShape, lineWidth);
        MUniformManager.setLightsMapped(lightDirection0, lightDirection1);
        MUniformManager.setScreenAndTime((float) screenW, (float) screenH, gameTime, glintAlpha);
        globalUniformDirty = false;
        drawUniformDirty = false;
    }

    public static void syncDrawState(
        Matrix4f modelView, Matrix4f projection, ShaderInstance shader,
        MPipeline pipeline, boolean useShaderUniformMatrices, int screenW, int screenH
    ) {
        if (ctx == 0L) return;
        populateUniforms(modelView, projection, shader, pipeline, useShaderUniformMatrices, screenW, screenH);
        MUniformManager.flush(ctx);
        MTextureSelector.flush(ctx);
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
    }

    public static void resetFrameCache() {
        MCommandEncoder.reset();
        MUniformManager.invalidate();
        MTextureSelector.reset();
        globalUniformDirty = true;
        drawUniformDirty = true;
        mvpDirty = true;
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
