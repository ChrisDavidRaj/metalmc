package com.metalmc.nativebridge;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

public final class MetalNative {
    private static volatile boolean loaded = false;

    private MetalNative() {}

    public static synchronized void loadLibrary() {
        if (loaded) return;
        String resourcePath = "/natives/macos/x86_64/libmetalmc.dylib";
        try (InputStream in = MetalNative.class.getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new IllegalStateException("Missing native library resource: " + resourcePath);
            }
            Path outDir = Path.of(System.getProperty("java.io.tmpdir"), "metalmc-natives");
            Files.createDirectories(outDir);
            Path outFile = outDir.resolve("libmetalmc.dylib");
            Files.copy(in, outFile, StandardCopyOption.REPLACE_EXISTING);
            System.load(outFile.toAbsolutePath().toString());
            loaded = true;
        } catch (IOException e) {
            throw new RuntimeException("Failed to extract libmetalmc.dylib", e);
        }
    }

    public static native long init(long cocoaWindowPtr, int width, int height, String shaderSrc);
    public static native void resize(long ctx, int width, int height);
    public static native void shutdown(long ctx);
    public static native void beginFrame(long ctx, float r, float g, float b, float a);
    public static native void endFrame(long ctx);
    public static native void setDiagnosticConfig(long ctx, boolean diagTrace, String dumpDir);
    public static native int registerVertexFormat(long ctx, int stride, int posOff, int colorOff, int uv0Off, int uv1Off, int uv2Off, int normalOff);
    public static native void setViewport(long ctx, int x, int y, int w, int h);
    public static native void setScissor(long ctx, boolean enabled, int x, int y, int w, int h);
    public static native void setScissorEnabled(long ctx, boolean enabled);
    public static native void setPipelineState(
        long ctx, int shaderKind, int blendSrcRgb, int blendDstRgb, int blendSrcAlpha, int blendDstAlpha,
        boolean blendEnabled, boolean depthTest, boolean depthWrite, int depthFunc, boolean cullEnabled, int colorMask
    );
    public static native void setExtraRenderState(long ctx, int blendOp, boolean polyOffset, float polyFactor, float polyUnits);
    public static native void setUniforms(long ctx, ByteBuffer uniformBuf);
    public static native int createTexture(long ctx, int w, int h, int format, ByteBuffer pixels);
    public static native void texImage2D(long ctx, int texId, int level, int w, int h, int glFormat, java.nio.Buffer pixels);
    public static native void texSubImage2DPtr(long ctx, int texId, int level, int x, int y, int w, int h, int glFormat, int rowPixels, int skipX, int skipY, long pixelsPtr);
    public static native void updateTexture(long ctx, int texId, int level, int x, int y, int w, int h, int strideBytes, ByteBuffer pixels);
    public static native void setTextureFilter(long ctx, int texId, boolean linear, boolean clamp);
    public static native void setTextureParam(long ctx, int texId, int pname, int param);
    public static native void copyTexSubImage2D(long ctx, int fboId, int texId, int level, int xOff, int yOff, int rx, int ry, int w, int h);
    public static native void deleteTexture(long ctx, int texId);
    public static native void bindTexture(long ctx, int unit, int texId);
    public static native int createOrUpdateBuffer(long ctx, int existingId, ByteBuffer data, int sizeBytes);
    public static native void deleteBuffer(long ctx, int bufId);
    public static native void drawIndexed(long ctx, int vboId, int iboId, int indexCount, int indexType, int primitiveMode, int shaderKind, int vertexFormatId);
    public static native void drawImmediate(long ctx, ByteBuffer vData, int vBytes, ByteBuffer iData, int iBytes, int indexCount, int indexType, int primitiveMode, int shaderKind, int vertexFormatId);
    public static native int createRenderTarget(long ctx, int w, int h, boolean useDepth);
    public static native int getRenderTargetColorTexId(long ctx, int fboId);
    public static native void bindRenderTarget(long ctx, int fboId);
    public static native void clearRenderTarget(long ctx, int fboId, float r, float g, float b, float a, float depth, int mask);
    public static native void blitRenderTargetToScreen(long ctx, int fboId, int width, int height);
    public static native void blitFramebuffer(long ctx, int srcFboId, int dstFboId, int sx0, int sy0, int sx1, int sy1, int dx0, int dy0, int dx1, int dy1, int mask, boolean linear);
    public static native void deleteRenderTarget(long ctx, int fboId);
}
