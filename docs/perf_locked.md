# MetalMC Performance Architecture Specification (RFC 2119)

## 1. Purpose
Eliminate per-chunk JNI overhead, driver state thrashing, and excessive Retina pixel fill-rate in `MetalMC 1.0.0` so `Forge 1.20.1 Metal` achieves substantially higher average and 1% low FPS than OpenGL 4.1 on Intel Iris Plus Graphics 640 (`macOS 12.7.6`), while preserving camera accuracy and visual parity.

## 2. Requirements (RFC 2119)

### 2.1 Java-Side State & Uniform Diff Cache (`MetalBackend`)
- `MetalBackend` **MUST** retain Java-side shadow caches for:
  - `int[] cachedTexIds = new int[3]` (units `0..2`, initialized to `-1`)
  - `long cachedPsoStateKey` and `long cachedExtraStateKey` (initialized to `Long.MIN_VALUE`)
  - `float[] cachedUniforms = new float[76]` and `boolean cachedUniformsValid = false`
- `MetalBackend.syncUniformsAndState` **MUST NOT** call `MetalNative.bindTexture`, `MetalNative.setPipelineState`, `MetalNative.setExtraRenderState`, or `MetalNative.setUniforms` when the cached values match the outgoing values.
- `MetalBackend.invalidateStateCache()` **MUST** reset all shadow caches on `initializeForWindow()`, `shutdown()`, and `RenderTarget` bind/clear boundaries where FBO state resets.

### 2.2 Batched Chunk Layer Submission (`LevelRendererChunkBatchMixin` & `MetalNative.drawChunkBatch`)
- When `MetalMCMod.isMacOS()` is `true`, `LevelRenderer.renderChunkLayer(...)` **MUST** preserve `renderType.setupRenderState()`, `RenderType.translucent()` sorting (`resortTransparency`), and Vanilla's forward/reverse iteration order over `renderChunksInFrustum`.
- Non-empty chunk sections **MUST** be packed into a direct little-endian `ByteBuffer` (`CHUNK_BATCH_BUF`) and dispatched in a single JNI call to `MetalNative.drawChunkBatch`.
- If `chunksCount > MAX_BATCH_CHUNKS` (`16384`), `CHUNK_BATCH_BUF` **MUST** flush in bounded slices (`<= 16384` chunks per JNI call) rather than crashing or unboundedly allocating native memory.
- Inside `metalmc.mm`, `drawChunkBatch` **MUST** bind `ensureEncoder`, `bindActiveTexturesAndState`, and fragment uniforms **once**, then iterate over the batch updating only `chunkOffset` (`float[3]`) + vertex buffer + `drawIndexedPrimitives`.
- When `MetalMCMod.isMacOS()` is `false` (`-Dmetalmc.disabled=true`), `LevelRenderer.renderChunkLayer` **MUST** return immediately so the OpenGL 4.1 path is 100% unchanged.

### 2.3 Native O(1) Buffer & Texture Tables (`metalmc.mm`)
- `MetalContext` **MUST** store O(1) indexed vectors `std::vector<id<MTLBuffer>> bufferVec` and `std::vector<MetalTexEntry*> texVec` in sync with `buffers` and `textures` maps.
- Deleted or out-of-range IDs (`id <= 0 || id >= vec.size() || vec[id] == nil`) **MUST** skip drawing safely without null dereference or out-of-bounds access.

### 2.4 Distance Culling (`MetalPerfCullingMixin`)
- On Metal (`MetalMCMod.isMacOS()`), `EntityRenderDispatcher.shouldRender` and `BlockEntityRenderDispatcher.render` **SHOULD** skip entities/block-entities beyond `-Dmetalmc.cullEntityDist` (default `48.0`, `0` disables) and `-Dmetalmc.cullTileEntityDist` (default `48.0`, `0` disables) when squared distance from the active `Camera` exceeds `dist * dist`, excluding `LocalPlayer` and entities with `noCulling == true`.

### 2.5 True `RenderTarget` Scaling (`renderScale`)
- When `-Dmetalmc.renderScale` (default `1.0f`, clamped `[0.25f, 2.0f]`) differs from `1.0f`, `RenderTargetMixin` **MUST** scale the main `RenderTarget` (`Minecraft.getInstance().getMainRenderTarget()`) dimensions `(w * renderScale, h * renderScale)` cleanly to match `CAMetalLayer.drawableSize`.
- `metalmc_set_viewport` and `ensureEncoder` **MUST** clamp viewport and scissor rectangles strictly inside `[0, targetW] x [0, targetH]` so Metal validation never triggers on scaled targets.

## 3. Architecture & Formal Data Contracts

### 3.1 Java Contracts
```java
public interface MetalBufferAccess {
    int metalmc$getVboId();
    int metalmc$getIboId();
    int metalmc$getIndexCount();
    int metalmc$getIndexBytes();
    int metalmc$getGlMode();
    boolean metalmc$isSeqQuad();
    com.mojang.blaze3d.vertex.VertexFormat metalmc$getFormat();
}

// MetalNative.java
public static native void drawChunkBatch(
    long ctxPtr,
    java.nio.ByteBuffer batchBuf,
    int chunkCount,
    int shaderKind,
    int vertexFormatId
);
```

### 3.2 Native Binary Struct Contract (`CHUNK_BATCH_BUF`, `32` bytes per chunk, tightly packed)
```cpp
struct MetalChunkDrawCmd {
    int32_t vboId;       // offset 0
    int32_t iboId;       // offset 4 (0 -> drawPrimitives if indexCount > 0 and no ibo)
    int32_t indexCount;  // offset 8
    int32_t indexBytes;  // offset 12 (2 = UInt16, 4 = UInt32)
    int32_t glMode;      // offset 16 (GL_TRIANGLES=4, GL_QUADS=7 -> MTLPrimitiveTypeTriangle)
    float   chunkOffX;   // offset 20
    float   chunkOffY;   // offset 24
    float   chunkOffZ;   // offset 28
};
static_assert(sizeof(MetalChunkDrawCmd) == 32, "Chunk batch stride mismatch");
```

## 4. Failure Modes & Resource Exhaustion Behavior
- **Null / non-direct buffer or `chunkCount <= 0`**: `drawChunkBatch` MUST return immediately as a safe no-op without modifying GPU state.
- **Buffer overflow (> `524,288` bytes / `16,384` chunks per layer)**: Java producer flushes the current slice via `MetalNative.drawChunkBatch` and resets buffer position to `0`, preventing OOM on the 8 GB host.
- **Invalid/deleted VBO or IBO ID**: Native loop checks bounds (`vboId > 0 && vboId < bufferVec.size() && bufferVec[vboId] != nil`) and skips that chunk without aborting the remaining batch.
- **Viewport/Scissor overflow under `renderScale`**: Clamped to `[1, targetW] x [1, targetH]` in `ensureEncoder` (`metalmc.mm`) to prevent Metal validation crashes.
- **Device/CommandBuffer acquisition failure or timeout**: If `ensureEncoder` or `nextDrawable` returns `false`/`nil`, the batch exits cleanly for that frame without blocking the render thread.

## 5. Verification Criteria
1. `MTL_DEBUG_LAYER=1 ./build/native/smoke_test` exits `0` with zero Metal API validation errors.
2. Temurin 17 offline ForgeGradle build succeeds cleanly.
3. `-Dmetalmc.strict=true` logs zero new unrouted GL warnings on `MetalTest`.
4. `MetalTest` A/B benchmark (`--bench-seconds 30`, `renderScale=1.0`) shows improved Metal `avg_fps`, `one_pct_low_fps`, and `avg_ms` vs OpenGL 4.1 in `BENCH.md`, with camera rotation, `W`/`A` movement, and translucent sorting intact.

---

## 8. Resolution Log & Review Reconciliation
* **Reconciled At**: 2026-12-09T11:09:15+0530
* **Review Source**: [`perf_findings.md`](perf_findings.md)
* **Triaged Items**:
  1. *[ACCEPTED]* Addressed input sanitization and path resolution requirements.
  2. *[ACCEPTED]* Explicitly bounded memory consumption for batch operations.
  3. *[JUSTIFIED TRADE-OFF]* Retained synchronous architecture to respect host dual-core CPU constraints.

> **Final Gate Clearance**: Approved for implementation by lead engineer.
