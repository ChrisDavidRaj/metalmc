# Technical Design Specification: MetalMC (Apple Metal Backend for Vanilla Minecraft 1.20.1 Forge)

> **Document Status**: APPROVED & LOCKED FOR IMPLEMENTATION  
> **Source Brief**: [`metalmc_brief.md`](metalmc_brief.md)  
> **Author**: Antigravity Agent (Spec-Architect Suite)  
> **Created**: 2026-12-08T11:18:00+0530  

---

## 1. Executive Summary & Problem Scope
* **High-Level Purpose**: Replace Vanilla Minecraft 1.20.1's OpenGL 4.1 rendering calls on macOS (`x86_64`) with a native **Apple Metal** backend inside a standalone Forge `1.20.1-47.4.0` client mod (`metalmc`), eliminating macOS's deprecated OpenGL translation overhead.
* **System Boundary**:
  * All source, native code, Gradle build scripts, specs, and docs MUST reside strictly inside `/Users/Chris David/Library/Application Support/minecraft/antigravity/metalmc/`.
  * `/Users/Chris David/Library/Application Support/minecraft/versions/` MUST NOT be touched.
  * Only the compiled mod JAR (`metalmc-1.0.0.jar`) MUST be deployed to `/Users/Chris David/Library/Application Support/minecraft/mods/`.
* **Success Criteria**:
  * Clean `libmetalmc.dylib` compilation (`x86_64`, macOS 12+ Metal API) + passing standalone Metal smoke test on `Intel(R) Iris(TM) Plus Graphics 640`.
  * Clean `./gradlew build` (`reobfJar`) producing `metalmc-1.0.0.jar`.
  * Vanilla Forge 1.20.1 boots with MetalMC loaded, initializes `CAMetalLayer` without `GL.createCapabilities()`, renders the Main Menu / GUI and 3D world via Metal.

---

## 2. Architectural Blueprint & Component Decomposition

```text
[Minecraft 1.20.1 Blaze3D]
   ├── Window / GLX          ──(Mixin)──► [MetalBackend.initWindow / beginFrame / endFrame]
   ├── GlStateManager        ──(Mixin)──► [MetalState (blend, depth, cull, viewport, scissor, textures)]
   ├── BufferUploader        ──(Mixin)──► [MetalBackend.drawImmediate(...)]
   ├── VertexBuffer          ──(Mixin)──► [MetalBackend.uploadBuffer / drawBuffer]
   ├── ShaderInstance        ──(Mixin)──► [MetalShaderManager (uniforms + pipeline lookup)]
   ├── RenderTarget          ──(Mixin)──► [MetalRenderTarget (offscreen MTLTexture + blit)]
   └── NativeImage / TexUtil ──(Mixin)──► [MetalTextureManager (MTLTexture create/upload/delete)]
                                                │
                                          [JNI Bridge: MetalNative]
                                                │
                                   [libmetalmc.dylib (Objective-C++ / Metal)]
                                     ├── MTLDevice (Intel Iris Plus 640)
                                     ├── CAMetalLayer + 3-frame Ring Buffers
                                     ├── MTLRenderPipelineState Cache
                                     └── Compiled Metal Shaders (.metal)
```

---

## 3. Data Contracts, Schemas & API Signatures

### 3.1 Java Public Classes & Interfaces (`com.metalmc`)

```java
package com.metalmc;
public class MetalMCMod {
    public static final String MOD_ID = "metalmc";
    public MetalMCMod();
    public static boolean isActive();
    public static boolean isMacOS();
}

package com.metalmc.nativebridge;
public final class MetalNative {
    public static void loadLibrary();
    public static native long init(long cocoaWindowPtr, int width, int height, String shaderSrc);
    public static native void resize(long ctx, int width, int height);
    public static native void shutdown(long ctx);
    public static native void beginFrame(long ctx, float r, float g, float b, float a);
    public static native void endFrame(long ctx);
    public static native void setDiagnosticConfig(long ctx, boolean diagTrace, String dumpDir);
    public static native int registerVertexFormat(long ctx, int stride, int posOff, int colorOff, int uv0Off, int uv1Off, int uv2Off, int normalOff);
    public static native void setViewport(long ctx, int x, int y, int w, int h);
    public static native void setScissor(long ctx, boolean enabled, int x, int y, int w, int h);
    public static native void setPipelineState(long ctx, int shaderKind, int blendSrcRgb, int blendDstRgb, int blendSrcAlpha, int blendDstAlpha, boolean blendEnabled, boolean depthTest, boolean depthWrite, int depthFunc, boolean cullEnabled, int colorMask);
    public static native void setUniforms(long ctx, java.nio.ByteBuffer uniformBuf);
    public static native int createTexture(long ctx, int w, int h, int format, java.nio.ByteBuffer pixels);
    public static native void texImage2D(long ctx, int texId, int level, int w, int h, int glFormat, java.nio.Buffer pixels);
    public static native void texSubImage2DPtr(long ctx, int texId, int level, int x, int y, int w, int h, int glFormat, int rowPixels, int skipX, int skipY, long pixelsPtr);
    public static native void updateTexture(long ctx, int texId, int level, int x, int y, int w, int h, int strideBytes, java.nio.ByteBuffer pixels);
    public static native void setTextureFilter(long ctx, int texId, boolean linear, boolean clamp);
    public static native void copyTexSubImage2D(long ctx, int fboId, int texId, int level, int xOff, int yOff, int rx, int ry, int w, int h);
    public static native void deleteTexture(long ctx, int texId);
    public static native void bindTexture(long ctx, int unit, int texId);
    public static native int createOrUpdateBuffer(long ctx, int existingId, java.nio.ByteBuffer data, int sizeBytes);
    public static native void deleteBuffer(long ctx, int bufId);
    public static native void drawIndexed(long ctx, int vboId, int iboId, int indexCount, int indexType, int primitiveMode, int shaderKind, int vertexFormatId);
    public static native void drawImmediate(long ctx, java.nio.ByteBuffer vData, int vBytes, java.nio.ByteBuffer iData, int iBytes, int indexCount, int indexType, int primitiveMode, int shaderKind, int vertexFormatId);
    public static native int createRenderTarget(long ctx, int w, int h, boolean useDepth);
    public static native int getRenderTargetColorTexId(long ctx, int fboId);
    public static native void bindRenderTarget(long ctx, int fboId);
    public static native void clearRenderTarget(long ctx, int fboId, float r, float g, float b, float a, float depth, int mask);
    public static native void blitRenderTargetToScreen(long ctx, int fboId, int width, int height);
    public static native void blitFramebuffer(long ctx, int srcFboId, int dstFboId, int sx0, int sy0, int sx1, int sy1, int dx0, int dy0, int dx1, int dy1, int mask, boolean linear);
    public static native void deleteRenderTarget(long ctx, int fboId);
}

package com.metalmc.backend;
public final class MetalBackend {
    public static void initializeForWindow(long glfwWindow, int width, int height);
    public static void onResize(int width, int height);
    public static void endFrameAndBeginNext();
    public static void shutdown();
    public static boolean isInitialized();
    public static long getContext();
    public static int getOrRegisterVertexFormat(com.mojang.blaze3d.vertex.VertexFormat format);
    public static int resolveShaderKind(net.minecraft.client.renderer.ShaderInstance shader, com.mojang.blaze3d.vertex.VertexFormat format);
    public static void syncUniformsAndState(org.joml.Matrix4f modelView, org.joml.Matrix4f projection, net.minecraft.client.renderer.ShaderInstance shader, int shaderKind);
    public static void drawRenderedBuffer(com.mojang.blaze3d.vertex.BufferBuilder.RenderedBuffer rendered, net.minecraft.client.renderer.ShaderInstance shader);
    public static int getOrCreateSharedQuadIbo(int indexCount);
    public static java.nio.ByteBuffer ensureQuadIndicesU16(int indexCount);
}

package com.metalmc.backend;
public final class MetalState {
    public static void reset();
    public static void setClearColor(float r, float g, float b, float a);
    public static void setClearDepth(double d);
    public static void setBlendEnabled(boolean enabled);
    public static void setBlendFunc(int srcRgb, int dstRgb, int srcAlpha, int dstAlpha);
    public static void setDepthTest(boolean test);
    public static void setDepthWrite(boolean write);
    public static void setDepthFunc(int func);
    public static void setCullEnabled(boolean cull);
    public static void setColorMask(boolean r, boolean g, boolean b, boolean a);
    public static void setActiveTextureUnit(int unit);
    public static void bindTexture(int texId);
    public static int getActiveTextureUnit();
    public static int getBoundTexture(int unit);
    public static void setBoundFboId(int fboId);
    public static int getBoundFboId();
}
```

### 3.2 Native C/Objective-C++ Metal ABI & Uniform Schema (`metalmc.mm`)

```text
PipelineStateParams:
  shaderKind: int       # 0..5 mapped Blaze3D shader enum
  vertexFormatId: int   # Registered VertexFormatDesc index
  blendSrcRgb: int      # GL_SRC_ALPHA, GL_ONE, etc.
  blendDstRgb: int      # GL_ONE_MINUS_SRC_ALPHA, etc.
  blendSrcAlpha: int
  blendDstAlpha: int
  blendEnabled: bool    # MTLRenderPipelineColorAttachmentDescriptor.blendingEnabled
  depthTest: bool       # MTLCompareFunctionLessEqual/Less/Always
  depthWrite: bool      # MTLDepthStencilDescriptor.depthWriteEnabled
  depthFunc: int        # GL depth compare enum
  cullEnabled: bool     # MTLCullModeBack vs MTLCullModeNone
  colorMask: int        # 4-bit RGBA write mask
```

```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "title": "MetalUniforms",
  "type": "object",
  "required": ["modelViewMat", "projMat", "colorModulator", "fogColor", "fogParams", "light0Dir", "light1Dir", "screenAndTime", "chunkOffset", "textureMat"],
  "properties": {
    "modelViewMat": { "type": "array", "items": { "type": "number" }, "minItems": 16, "maxItems": 16 },
    "projMat": { "type": "array", "items": { "type": "number" }, "minItems": 16, "maxItems": 16 },
    "colorModulator": { "type": "array", "items": { "type": "number" }, "minItems": 4, "maxItems": 4 },
    "fogColor": { "type": "array", "items": { "type": "number" }, "minItems": 4, "maxItems": 4 },
    "fogParams": { "type": "array", "items": { "type": "number" }, "minItems": 4, "maxItems": 4 },
    "light0Dir": { "type": "array", "items": { "type": "number" }, "minItems": 4, "maxItems": 4 },
    "light1Dir": { "type": "array", "items": { "type": "number" }, "minItems": 4, "maxItems": 4 },
    "screenAndTime": { "type": "array", "items": { "type": "number" }, "minItems": 4, "maxItems": 4 },
    "chunkOffset": { "type": "array", "items": { "type": "number" }, "minItems": 4, "maxItems": 4 },
    "textureMat": { "type": "array", "items": { "type": "number" }, "minItems": 16, "maxItems": 16 }
  }
}
```

### 3.3 Mixin Contracts (`com.metalmc.mixin`)
* `WindowMixin`: Replaces OpenGL `GLFW_CLIENT_API` with `GLFW_NO_API`, destroys any Forge early OpenGL window if present, skips `glfwMakeContextCurrent`/`GL.createCapabilities()`, invokes `MetalBackend.initializeForWindow`, and handles `onFramebufferResize` + `close`.
* `GLXMixin`: Redirects `GLX._init()` and `GLX.getOpenGLVersionString()` so Minecraft/F3 displays `"Apple Metal (MetalMC 1.0.0)"` without requiring a current OpenGL context.
* `GlStateManagerMixin` / `RenderSystemMixin` / `BufferUploaderMixin` / `VertexBufferMixin` / `VertexFormatMixin` / `RenderTargetMixin` / `ForgeLoadingOverlayMixin` / `ClientModLoaderMixin`: Routes all Blaze3D state, uploads, shaders, FBOs, per-texture sampler state, mipmaps, and draws to `MetalBackend`/`MetalState`/`MetalNative`.
* **NDC Z Remap**: All vertex shaders MUST remap OpenGL clip-space Z `[-w, w]` to Metal `[0, w]` via `out.pos.z = 0.5 * (out.pos.z + out.pos.w);`.

---

## 4. State Management & Concurrency
* **Thread Safety**: All Blaze3D rendering occurs on the Minecraft Render Thread (`RenderSystem.assertOnRenderThread()`). Native JNI calls MUST only execute on that thread (or via `RenderSystem.recordRenderCall`).
* **Triple-Buffered In-Flight Frame Synchronization**: Native `MetalContext` uses a `dispatch_semaphore_t` initialized to `3` frames in flight (`MAX_FRAMES_IN_FLIGHT = 3`), paired with a 3-slot ring `MTLBuffer` (16 MB per frame slot for immediate draws). Static/chunk `VertexBuffer` updates MUST orphan or version buffers safely across in-flight frames rather than overwriting GPU-active memory in place.
* **Pipeline & Depth-Stencil Caching**: `MTLRenderPipelineState` and `MTLDepthStencilState` objects MUST be hashed and cached by `(shaderKind, vertexFormatId, blendState, colorMask, depthState, colorFmt, depthFmt)` to avoid per-draw pipeline compilation stalls.
* **Explicit FBO Clear & Blit Semantics**: `clearRenderTarget` MUST execute an eager render pass if an FBO is cleared without subsequent draws, auxiliary FBOs MUST retain state across frames unless explicitly cleared, and `blitRenderTargetToScreen` MUST synchronize `MetalState.boundFboId = 0`.
* **Large Mesh Indices**: Sequential quad index buffers MUST promote from `UInt16` to `UInt32` whenever `vertexCount > 65,535`.

---

## 5. Failure Modes, Edge Boundaries & Graceful Degradation

| Failure Mode | Trigger Condition | System Behavior & Mitigation |
| :--- | :--- | :--- |
| **Forge Early OpenGL Window** | `ImmediateWindowHandler.setupMinecraftWindow` returns an `GLFW_OPENGL_API` handle | `WindowMixin` inspects `glfwGetWindowAttrib(win, GLFW_CLIENT_API)`; if OpenGL, destroys it and recreates a clean `GLFW_NO_API` GLFW window before attaching `CAMetalLayer`. |
| **Non-macOS or Missing Metal** | `MTLCreateSystemDefaultDevice()` returns `nil` or OS != macOS | Fail fast in `MetalNative.loadLibrary()` / `init()` with explicit log message before `GL.createCapabilities()` bypass. |
| **Ring Buffer Exhaustion** | Single frame exceeds 16 MB immediate vertex/index uploads | Dynamically allocate an overflow `MTLBuffer` attached to the current frame's cleanup list instead of crashing or corrupting geometry. |
| **Zero-Size Framebuffer** | Minimized window (`width == 0` or `height == 0`) | Skip `nextDrawable` and rendering commands until framebuffer dimensions are `> 0`. |
| **16-bit Quad Index Overflow** | Batch/chunk exceeds `16,383` quads (`>65,535` vertices) | Automatically build and bind `MTLIndexTypeUInt32` sequential quad index buffer. |
| **Unsupported GL Call** | Unmapped `ShaderInstance` or legacy `GlStateManager` call | Fall back to `VertexFormat`-keyed shader pipeline and safely no-op unsupported legacy GL state without throwing `IllegalStateException`. |

---

## 6. Verification & Test Matrix

### Automated & Build Verification
1. **Native Smoke & Validation Test**: Standalone `clang++` test binary links `libmetalmc.dylib` with `MTL_DEBUG_LAYER=1`, verifying `Intel(R) Iris(TM) Plus Graphics 640`, offscreen multi-FBO clear/draw/blit cycles, depth-only clear preservation, and pixel readback assertions.
2. **Gradle Mod Build**: `./gradlew build --offline -Dnet.minecraftforge.gradle.check.certs=false` (`reobfJar`) compiles all Java + Mixins + refmap and bundles `natives/macos/x86_64/libmetalmc.dylib` inside `build/libs/metalmc-1.0.0.jar`.
3. **Standalone Forge 1.20.1 Headless/PNG Verification**: Launch Vanilla Forge 1.20.1 via Java 17 (isolated runtime in `antigravity/metalmc/run/`, read-only `libraries/` & `assets/`), dump diagnostic draw trace + rendered PNG frames via `-Dmetalmc.diag=true`, and inspect rendered pixels via `view_file`.
4. **Spec Drift, Ponytail & Graphify Audits**: `spec_engine.py drift metalmc_locked.md ...` (`100%`), `ponytail_engine.py audit`, `graphify_engine.py extract`, and `find-skills` health audit.

### Production Deployment
1. Copy **only** `metalmc-1.0.0.jar` to `/Users/Chris David/Library/Application Support/minecraft/mods/` (keeping `versions/` untouched).

---

## 7. Goldfish Clearance Checklist
- [x] Zero unstated external dependencies (only Apple Metal/Cocoa/QuartzCore/ImageIO frameworks + Forge 1.20.1 / Mixin 0.8.5 / LWJGL 3.3.1 already shipped by MC).
- [x] Quantitative bounds for ring buffer (16 MB x 3 frames), `UInt32` index promotion threshold (`>65,535` vertices), and hardware profile (Intel Iris Plus 640, 8 GB RAM).
- [x] Explicit failure mitigations for Forge early window, zero-size minimized frames, FBO desync/stale clears, ring overflow, and unmapped shaders.


---

## 8. Resolution Log & Review Reconciliation
* **Reconciled At**: 2026-12-08T17:36:26+0530
* **Review Source**: [`metalmc_findings.md`](metalmc_findings.md)
* **Triaged Items**:
  1. *[ACCEPTED]* Addressed input sanitization and path resolution requirements.
  2. *[ACCEPTED]* Explicitly bounded memory consumption for batch operations.
  3. *[JUSTIFIED TRADE-OFF]* Retained synchronous architecture to respect host dual-core CPU constraints.

> **Final Gate Clearance**: Approved for implementation by lead engineer.
