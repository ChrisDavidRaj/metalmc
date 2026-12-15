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
    public static native void setVsync(long ctx, boolean enabled);
    public static native void setRenderState(long ctx, long packedStateKey, float polyFactor, float polyUnits);
    public static native ByteBuffer getRingBufferSlice(long ctx, int slot);
    public static native int getCurrentFrameSlot(long ctx);
    public static native void drawRing(
        long ctx, int slot, int vOffset, int iOffset, int sharedIboHandle,
        int indexCount, int indexType, int primitiveMode, int shaderKind, int vertexFormatId
    );
    public static native void queueBufferDelete(long ctx, int bufId);
    public static native int createAreaBuffer(long ctx, int sizeBytes);
    public static native void uploadAreaSubRange(long ctx, int bufHandle, int byteOffset, ByteBuffer src, int sizeBytes);
    public static native void drawChunkArea(
        long ctx, int areaVboHandle, int sharedQuadIboU16, int sharedQuadIboU32,
        int ringSlot, int offsetsByteOffset, int cmdsByteOffset, int drawCount,
        int shaderKind, int vertexFormatId
    );
    public static native int registerPipelineProgram(long ctx, String name);
    public static native long createPipeline(long ctx, int shaderId, int vertexFormatId, int blendBits, int colorMask, int colorFmt, int depthFmt);
    public static native long getDepthStencilState(long ctx, boolean depthTest, boolean depthWrite, int compareFunc);
    public static native void bindPipelineState(long ctx, long psoHandle, long depthStencilHandle, boolean cullEnabled, boolean polyOffsetEnabled, float polyFactor, float polyUnits);
    public static native void updateGlobalUniforms(long ctx, ByteBuffer globalBuf);
    public static native void updateDrawUniforms(long ctx, ByteBuffer drawBuf);
    public static native void flushCommands(long ctx, long cmdBufPtr, int byteLength);
    public static native boolean readTargetPixels(long ctx, int fboId, long dstRgbaPtr, int width, int height);
    public static native int createTexture2D(long ctx, int w, int h, int mipLevels, int pixelFormat);
    public static native void prepareTexture2D(long ctx, int texId, int w, int h, int mipLevels, int pixelFormat);
    public static native void prepareTexture2DWithStorage(long ctx, int texId, int w, int h, int mipLevels, int pixelFormat, boolean sharedStorage);
    public static native void uploadTextureRegion(long ctx, int texId, int level, int x, int y, int w, int h, int stridePixels, int skipX, int skipY, long pixelsPtr, int components);
    public static native void setTextureSampler(long ctx, int texId, boolean linear, boolean clamp);
    public static native void destroyTexture(long ctx, int texId);
    public static native void bindTextures(long ctx, int tex0, int tex1, int tex2);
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
    public static native int createRenderTarget(long ctx, int w, int h, boolean useDepth);
    public static native int getRenderTargetColorTexId(long ctx, int fboId);
    public static native void bindRenderTarget(long ctx, int fboId);
    public static native void clearRenderTarget(long ctx, int fboId, float r, float g, float b, float a, float depth, int mask);
    public static native void blitRenderTargetToScreen(long ctx, int fboId, int width, int height);
    public static native void blitFramebuffer(long ctx, int srcFboId, int dstFboId, int sx0, int sy0, int sx1, int sy1, int dx0, int dy0, int dx1, int dy1, int mask, boolean linear);
    public static native void deleteRenderTarget(long ctx, int fboId);
}
