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
    public static native int registerVertexFormat(long ctx, int stride, int[] attrOffsets, int[] attrFormats);
    public static native void initPipelineArchive(long ctx, String cachePath);
    public static native void savePipelineArchive(long ctx);
    public static native void setViewport(long ctx, int x, int y, int w, int h);
    public static native void setScissor(long ctx, boolean enabled, int x, int y, int w, int h);
    public static native void setScissorEnabled(long ctx, boolean enabled);
    public static native void setVsync(long ctx, boolean enabled);
    public static native ByteBuffer getRingBufferSlice(long ctx, int slot);
    public static native int getCurrentFrameSlot(long ctx);
    public static native void flushUploads(long ctx);
    public static native void queueBufferDelete(long ctx, int bufId);
    public static native int createAreaBuffer(long ctx, int sizeBytes);
    public static native void uploadAreaSubRange(long ctx, int bufHandle, int byteOffset, ByteBuffer src, int sizeBytes);
    public static native void copyBufferRange(long ctx, int srcBuf, int srcOff, int dstBuf, int dstOff, int sizeBytes);
    public static native void getStats(long ctx, long[] outStats);
    public static native String getDeviceName(long ctx);
    public static native long createPipeline(long ctx, int shaderId, int vertexFormatId, int blendBits, int colorMask, int colorFmt, int depthFmt);
    public static native long getDepthStencilState(long ctx, boolean depthTest, boolean depthWrite, int compareFunc);
    public static native void bindPipelineState(long ctx, long psoHandle, long depthStencilHandle, boolean cullEnabled, boolean polyOffsetEnabled, float polyFactor, float polyUnits);
    public static native void updateGlobalUniforms(long ctx, ByteBuffer globalBuf);
    public static native void updateDrawUniforms(long ctx, ByteBuffer drawBuf);
    public static native void flushCommands(long ctx, long cmdBufPtr, int byteLength);
    public static native boolean readTargetPixels(long ctx, int fboId, long dstRgbaPtr, int width, int height);
    public static native void requestDrawableReadback(long ctx);
    public static native void clearDrawableReadback(long ctx);
    public static native boolean isDrawableReadable(long ctx);
    public static native int createTexture2D(long ctx, int w, int h, int mipLevels, int pixelFormat);
    public static native void prepareTexture2D(long ctx, int texId, int w, int h, int mipLevels, int pixelFormat, int storageMode);
    public static native void uploadTextureRegion(long ctx, int texId, int level, int x, int y, int w, int h, int stridePixels, int skipX, int skipY, long pixelsPtr, int components);
    public static native void setTextureSampler(long ctx, int texId, boolean linear, boolean clamp, boolean mipmapped);
    public static native void destroyTexture(long ctx, int texId);
    public static native void bindTextures(long ctx, int tex0, int tex1, int tex2);
    public static native void copyTexSubImage2D(long ctx, int fboId, int texId, int level, int xOff, int yOff, int rx, int ry, int w, int h);
    public static native int createOrUpdateBuffer(long ctx, int existingId, ByteBuffer data, int sizeBytes);
    public static native void deleteBuffer(long ctx, int bufId);
    public static native int createRenderTarget(long ctx, int w, int h, boolean useDepth);
    public static native int getRenderTargetColorTexId(long ctx, int fboId);
    public static native void bindRenderTarget(long ctx, int fboId);
    public static native void clearRenderTarget(long ctx, int fboId, float r, float g, float b, float a, float depth, int mask);
    public static native void blitRenderTargetToScreen(long ctx, int fboId, int width, int height, boolean disableBlend);
    public static native void blitFramebuffer(long ctx, int srcFboId, int dstFboId, int sx0, int sy0, int sx1, int sy1, int dx0, int dy0, int dx1, int dy1, int mask, boolean linear);
    public static native void deleteRenderTarget(long ctx, int fboId);

    // Generic OpenGL-on-Metal compatibility backend
    public static native int glCompileDynamicProgram(long ctx, String mslSource, boolean hasFragment, boolean hasCompute);
    public static native String glGetLastDynamicError(long ctx);
    public static native void glDestroyDynamicProgram(long ctx, int progId);
    public static native void glCreateOrUpdateBuffer(long ctx, int bufId, long dataPtr, int sizeBytes);
    public static native void glUpdateBufferSubData(long ctx, int bufId, long offset, long dataPtr, int sizeBytes);
    public static native void glReadBufferSubData(long ctx, int bufId, long offset, long dstPtr, int sizeBytes);
    public static native void glCopyBufferSubData(long ctx, int srcBufId, int dstBufId, long srcOffset, long dstOffset, int sizeBytes);
    public static native void glDeleteBuffer(long ctx, int bufId);
    public static native void glUploadTexture2D(long ctx, int texId, int target, int level, int x, int y, int w, int h, int internalFmt, int glFmt, int glType, long pixelsPtr, int fullAlloc, int fullW, int fullH);
    public static native void glUploadTexture3D(long ctx, int texId, int target, int level, int x, int y, int z, int w, int h, int d, int internalFmt, int glFmt, int glType, long pixelsPtr, int fullAlloc, int fullW, int fullH, int fullD);
    public static native void glSetTextureSampler(long ctx, int texId, boolean linear, boolean clampS, boolean clampT, boolean clampR, boolean mipmapped);
    public static native void glGenerateMipmap(long ctx, int texId);
    public static native void glDestroyTexture(long ctx, int texId);
    public static native void glRegisterFboAttachment(long ctx, int fboId, int colorTexId, int depthTexId);
    public static native void glRegisterFboAttachmentEx(long ctx, int fboId, int attachmentSlot, int texId, int level);
    public static native void glSetFboDrawBuffers(long ctx, int fboId, int[] colorSlots, int count);
    public static native void glClearCustomFbo(long ctx, int fboId, float r, float g, float b, float a, float depth, int stencil, int mask);
    public static native void glBlitCustomFbo(long ctx, int srcFboId, int dstFboId, int sx0, int sy0, int sx1, int sy1, int dx0, int dy0, int dx1, int dy1, int mask, boolean linear);
    public static native boolean glReadFboPixels(long ctx, int fboId, int x, int y, int width, int height, int glFormat, int glType, long dstPtr, int dstBytes);
    public static native boolean glGetTexImage(long ctx, int texId, int level, int glFormat, int glType, long dstPtr, int dstBytes);
    public static native void glCopyTexSubImage2D(long ctx, int fboId, int texId, int level, int xOff, int yOff, int rx, int ry, int w, int h);
    public static native void glDeleteFbo(long ctx, int fboId);
    public static native boolean glDrawGeneric(
        long ctx, int progId, int fboId, int glMode,
        int firstOrBaseVertex, int count, int instanceCount,
        int indexType, int indexBufId, long indexByteOffset,
        long attribsPtr, int attribCount,
        long uniformPtr, int uniformLen,
        int[] texIds, int[] texTypes,
        int[] tboBufIds, long[] tboOffsets,
        int[] stateInts, float[] stateFloats,
        int tfActive, int rasterizerDiscard,
        int[] tfBufIds, long[] tfBufOffsets, int[] tfStrides, int tfSeparate,
        int[] drawBuffers
    );
    public static native boolean glDispatchComputeGeneric(
        long ctx, int progId, int gx, int gy, int gz,
        int lx, int ly, int lz,
        long uniformPtr, int uniformLen,
        int[] texIds, int[] texTypes,
        int[] tboBufIds, long[] tboOffsets
    );
    public static native void glSyncGpu(long ctx);

    // Metal 2.4 pacing, buffer renaming, FSR/CAS post-FX, and hardware queries
    public static native void setPresentPacing(long ctx, boolean enabled);
    public static native void setBufferRenaming(long ctx, boolean enabled);
    public static native void setPostFxConfig(long ctx, boolean fsrEnabled, float casSharpness, boolean subtleEnhancements);
    public static native String getDepthStencilFormatName(long ctx);
    public static native double getRefreshRateHz(long ctx);
}
