MetalMC → Direct Metal 2.4 Architecture Refactor Spec (Goal File)

Target Platform: macOS 12.7.6 (Intel x86_64), Intel Iris Plus Graphics 640
(Metal 2.4, MTLGPUFamilyMac2, unified memory)
Target Stack: Minecraft 1.20.1 Forge + Mixin + JNI (metalmc.mm +
metalmc_shaders.metal)
Reference Architecture: VulkanMod 1.20.1 (VRenderSystem, Vulkan, WorldRenderer,
SectionGrid, SectionGraph, ChunkArea, DrawBuffers, TaskDispatcher,
VertexBufferM, MainTargetMixin)

1. Forensic Gap Analysis: Current MetalMC vs. VulkanMod

Before writing code, understand every structural deficiency and bug in the
current MetalMC implementation compared to VulkanMod:

A. Native Metal Bugs & Bottlenecks (metalmc.mm & MetalNative.java)

1.  Ring Buffer Memory Corruption Hazard: MetalNative.getRingBufferSlice(slot)
    hands the full 16 MB ringBuffers[slot] to Java (MRingBuffer), while
    metalmc_draw_immediate writes to the exact same ringBuffers[slot] via
    allocRingBytes starting at ringOffsets[slot] = 0. Both paths clobber each
    other if invoked in the same frame.
2.  Double-Copy Uniform Overhead: OP_GLOBAL_UNIFORM and OP_DRAW_UNIFORM
    read 256B structs back out of ringBuffers[slot] via memcmp+memcpy into CPU
    ctx->globalUniforms/ctx->drawUniforms, and bindActiveTexturesAndState()
    copies them a third time via setVertexBytes/setFragmentBytes. Because
    ringBuffers[slot] is already an id<MTLBuffer>, Metal should bind it directly
    with setVertexBuffer:ring offset:off atIndex:1/2 (and
    setVertexBufferOffset:off).
3.  Swapchain Depth Wipe Bug: MetalContext::mainDepthCleared is reset in
    beginFrame but never checked or set in ensureEncoder(). Every render pass
    restart on FBO 0 hardcodes MTLLoadActionClear + MTLStoreActionDontCare,
    wiping depth whenever an FBO switch or blit occurs mid-frame.
4.  Mid-Frame Render Pass Splits & Staging Buffer Churn:
    uploadPrivateTextureBlit() and uploadAreaSubRange() allocate a fresh
    MTLBuffer on every upload and call ensureBlitEncoder(ctx), which ends the
    active MTLRenderCommandEncoder. On Iris Plus 640, splitting render passes
    forces full framebuffer store/reload and stalls animated terrain sprites
    (TextureAtlas.cycleAnimationFrames).
5.  Unbounded Buffer ID Leak: queueBufferDelete() pushes freed IDs to
    ctx->freeBufferIds, but createOrUpdateBuffer() and createAreaBuffer() never
    pop from freeBufferIds—nextBufId and bufferVec grow monotonically forever.
6.  Per-Draw State Re-Hashing: createPipeline and bindPipelineState exist in
    MetalNative, yet OP_DRAW_RING, OP_DRAW_INDEXED, and OP_DRAW_CHUNK_AREA still
    unpack state bits, hash PipelineStateParams, and query std::unordered_map
    inside bindActiveTexturesAndState() on every single draw.
7.  Translucent Chunk Index Type Bug: OP_DRAW_CHUNK_AREA hardcodes
    indexType:(cmd.iboHandle > 0 ? MTLIndexTypeUInt16 : MTLIndexTypeUInt32). Any
    sorted translucent section with >16,384 quads (>65,535 vertices) corrupts
    geometry, and MetalAreaDrawCmd lacks iboByteOffset for sub-allocated
    translucent area index buffers.
8.  Dead Legacy GL-Translation Surface: MetalNative and metalmc.mm still retain
    texImage2D, texSubImage2DPtr, setTextureParam (switching on
    GL_TEXTURE_MAG_FILTER/GL_CLAMP_TO_EDGE), createTexture, updateTexture,
    setTextureFilter, deleteTexture, bindTexture, metalmc_draw_immediate,
    drawIndexed, drawRing, drawChunkArea, plus GL clear masks (0x4000, 0x0100)
    and GL primitive modes (1, 3, 4, 5, 7).
9.  Offscreen MainTarget Fullscreen Blit Waste: Currently every frame renders
    into an offscreen RGBA8Unorm FBO 1 and runs a fullscreen
    blitRenderTargetToScreen pass to CAMetalLayer (BGRA8Unorm). VulkanMod
    renders directly to the swapchain unless a post-processing chain requires an
    offscreen target—critical for Iris Plus 640's limited memory bandwidth.

B. Java RenderSystem & Pipeline Gaps (MRenderSystem.java)

1.  Per-Draw Polling Instead of Owned State: MRenderSystem.populateUniforms()
    queries RenderSystem.getModelViewMatrix(), getProjectionMatrix(),
    getShaderColor(), getShaderFogColor(), getShaderTexture(unit) on every draw,
    allocating/copying state repeatedly. VulkanMod's VRenderSystem owns direct
    off-heap MappedBuffers (Unsafe-backed) mutated directly by Mixin hooks
    (RenderSystemMixin, FogRendererMixin, GameRendererMixin).
2.  No PSO Warmup / Binary Archive: Iris Plus 640's Metal shader compiler
    causes 5–30 ms micro-stutters on first draw of each pipeline variant.
    Metal 2.4 (macOS 12) supports MTLBinaryArchive for disk-cached compiled
    PSOs.
3.  Rigid Vertex Descriptors: registerVertexFormat() passes only byte offsets
    and assumes fixed types (Float3 pos, UChar4Normalized color, etc.),
    preventing accurate handling of arbitrary formats or future modded formats.

C. Shader Parity Gaps (metalmc_shaders.metal)

1.  Clouds (vs_clouds/fs_clouds): Ignores tex0 completely (vanilla MC 1.20.1
    clouds are textured with normal shading + fog).
2.  Particles: Routed to position_tex_color, which drops lightmap (tex2) and
    fog.
3.  Entities (vs_entity/fs_entity): Applies directional diffuse + overlay
    unconditionally (breaks emissive/eyes/beacon beam/glint); transforms normals
    by modelViewMat instead of proper normal/light space; screenAndTime.w
    (glintAlpha) is never read.
4.  Text / Fonts: No dedicated rendertype_text / rendertype_text_intensity
    shader handling R8 font alpha + lightmap + fog.
5.  End Portal / Sky / Stars: Missing parallax end_portal shader and fog vs.
    no-fog distinction between sky and stars.
6.  Redundant Per-Vertex Matrix Multiply: Every vertex shader computes g.projMat
    * (d.modelViewMat * pos) instead of using a CPU-precomputed mvpMat in
    DrawUniforms for shaders that don't need view-space coordinates.

D. World / Chunk Engine Gaps (LevelRendererMixin.java vs. VulkanMod WorldRenderer)

1.  Still Coupled to Vanilla ChunkRenderDispatcher: LevelRendererMixin still
    lets vanilla LevelRenderer.setupRender run CPU occlusion culling, uses Java
    reflection (metalmc$extractChunk) on renderChunksInFrustum every frame,
    allocates new ArrayList<>() per render layer per frame, and builds chunks
    into vanilla 32-byte BufferBuilders before converting/re-uploading them
    inside VertexBufferMixin.
2.  No Native SectionGrid / SectionGraph / ChunkArea / TaskDispatcher: Missing
    toroidal SectionGrid, ChunkArea (8×4×8 sections sharing private GPU vertex +
    translucent index MAreaBuffer pools), allocation-free SectionGraph BFS with
    custom FrustumMixin & VisibilitySetMixin, background TaskDispatcher
    compiling straight into the 20-byte TerrainVertexFormat, and
    TerrainRenderType opaque-layer merging (uniqueOpaqueLayer).
3.  Block Entities Not Owned by MWorldRenderer: Once setupRender is replaced,
    vanilla's renderChunksInFrustum is empty, so
    MWorldRenderer.renderBlockEntities() must iterate
    SectionGraph.getBlockEntitiesSections() + globalBlockEntities (just like
    VulkanMod's WorldRenderer).

2. Hard Platform Invariants (DO NOT VIOLATE)

Every milestone MUST obey these macOS 12.7.6 / Intel Iris Plus Graphics 640 /
Metal 2.4 rules:

1.  No MTLStorageModeShared on MTLTexture: macOS Intel Metal 2.4 forbids
    MTLStorageModeShared on textures. Use:
      - MTLStorageModePrivate + MTLBlitCommandEncoder from a shared staging
        buffer for static/atlas/render-target textures.
      - MTLStorageModeManaged + replaceRegion: for small, frequently updated CPU
        textures (e.g., LightTexture 16×16, map textures).
2.  256-Byte Constant Buffer Offset Alignment: Every offset passed to
    setVertexBuffer:offset:atIndex: or setFragmentBuffer:offset:atIndex: for
    uniform buffers MUST be a multiple of 256 bytes ((off + 255) & ~255).
3.  Zero Render-Pass Splits for Uploads: All buffer/texture blit copies for
    frame N MUST execute in a single pre-render blit phase before the first
    MTLRenderCommandEncoder of frame N begins (or on a dedicated upload command
    buffer committed before the render command buffer).
4.  No OpenGL Calls on macOS: Zero LWJGL GL11–GL30 calls may reach macOS's
    OpenGL driver. All GL entrypoints must be intercepted or no-opped cleanly.
5.  Triple-Buffered Frame Lifetime Safety: Any GPU buffer/texture destroyed
    while in flight MUST be placed in pendingDeletes[frameIndex % 3] and
    released only after the corresponding inFlightSemaphore slot wraps around.
6.  Clean Compile & Boot Per Milestone: Every milestone must build both
    libmetalmc.dylib (clang++ -arch x86_64 -mmacosx-version-min=12.0 -std=c++17
    -fobjc-arc -framework Metal -framework QuartzCore -framework Cocoa) and the
    Forge 1.20.1 mod JAR (./gradlew build), boot to the title screen, load
    TEST_WORLD, and exit cleanly with zero Metal validation errors or JVM
    crashes.

3. Step-by-Step Implementation Milestones

Milestone 1: Native Metal Hygiene, Zero-Copy Uniform Binding, Persistent Staging Buffer & GL-Constant Removal

Objective: Fix all native bugs in metalmc.mm, eliminate double-copied uniforms
and per-upload staging allocations, separate blit uploads from render passes,
and purge legacy GL constants/methods from MetalNative.

1.1 Files to Modify / Create

  - Create: com.metalmc.render.MClearMask (constants: COLOR = 1, DEPTH = 2,
    STENCIL = 4)
  - Create: com.metalmc.render.MPrimitiveMode (constants: LINES = 0, LINE_STRIP
    = 1, TRIANGLES = 2, TRIANGLE_STRIP = 3, QUADS = 4)
  - Create: com.metalmc.render.MIndexType (constants: NONE = 0, UINT16 = 1,
    UINT32 = 2)
  - Modify: com.metalmc.nativebridge.MetalNative
  - Modify: com.metalmc.render.MCommandEncoder
  - Modify: com.metalmc.render.MRenderSystem
  - Modify: com.metalmc.memory.MRingBuffer
  - Modify: native/metalmc.mm

1.2 Exact Native Changes (metalmc.mm)

1.  Add Persistent Staging Buffers (kStagingBufferBytes = 16 * 1024 * 1024 per
    slot):
      - In MetalContext, add:
        id<MTLBuffer> stagingBuffers[kMaxFramesInFlight] = {nil, nil, nil};
        size_t stagingOffsets[kMaxFramesInFlight] = {0, 0, 0};
        std::vector<id<MTLBuffer>> stagingOverflow[kMaxFramesInFlight];
      - Allocate each with MTLResourceStorageModeShared |
        MTLResourceCPUCacheModeWriteCombined in metalmc_init.
      - Reset stagingOffsets[slot] = 0 and stagingOverflow[slot].clear() in
        metalmc_begin_frame.
      - Write helper id<MTLBuffer> allocStagingBytes(MetalContext *ctx, const
        void *src, size_t bytes, size_t align, NSUInteger *outOff) and replace
        all per-upload [ctx->device newBufferWithLength:...] calls in
        uploadPrivateTextureBlit, uploadAreaSubRange, and createOrUpdateBuffer
        with allocStagingBytes.
      - Delete allocRingBytes and metalmc_draw_immediate completely so Java
        MRingBuffer has exclusive ownership of ringBuffers[slot].
2.  Add Pre-Render Upload Command Buffer (uploadCommandBuffer):
      - In MetalContext, maintain a separate id<MTLCommandBuffer> uploadCmdBuf +
        id<MTLBlitCommandEncoder> uploadBlitEncoder for frame N, OR enforce a
        strict flushUploads JNI call before rendering.
      - Specifically: whenever uploadAreaSubRange or uploadPrivateTextureBlit is
        called while ctx->activeEncoder != nil (mid-render-pass), do NOT call
        endActiveEncoder(ctx). Instead, copy into stagingBuffers[slot] and
        append a lightweight PendingBlitOp struct (BUFFER_COPY or TEXTURE_COPY)
        into ctx->deferredBlits, or execute immediately on a separate
        uploadCmdBuf committed before ctx->commandBuffer at frame start!
      - Better yet (matching VulkanMod's UploadManager): add
        MetalNative.flushUploads(long ctx) called at the start of each frame
        before the first render pass. Any upload arriving before activeEncoder
        is created records directly onto activeBlitEncoder (which ends once when
        the first render pass starts). Any upload arriving mid-pass appends to
        deferredBlits and runs at the start of the next frame (or flushes only
        if a texture is read this frame via a dedicated uploadCmdBuf before
        encoding).
3.  Zero-Copy Ring Uniform Binding:
      - Remove GlobalUniforms globalUniforms; and DrawUniforms drawUniforms; CPU
        mirror copies from OP_GLOBAL_UNIFORM / OP_DRAW_UNIFORM.
      - Track in MetalContext:
        int activeGlobalUniformSlot = -1;
        NSUInteger activeGlobalUniformOff = NSUIntegerMax;
        int activeDrawUniformSlot = -1;
        NSUInteger activeDrawUniformOff = NSUIntegerMax;
        bool globalUniformBoundInEncoder = false;
        bool drawUniformBoundInEncoder = false;
      - On OP_GLOBAL_UNIFORM(slot, off): store pendingGlobalSlot = slot;
        pendingGlobalOff = off;.
      - On OP_DRAW_UNIFORM(slot, off): store pendingDrawSlot = slot;
        pendingDrawOff = off;.
      - In bindActiveTexturesAndState():
          - Assert (off & 255) == 0.
          - If !globalUniformBoundInEncoder || activeGlobalUniformSlot !=
            pendingGlobalSlot: call [enc setVertexBuffer:ring offset:off
            atIndex:1] and [enc setFragmentBuffer:ring offset:off atIndex:1].
          - Else if activeGlobalUniformOff != pendingGlobalOff: call [enc
            setVertexBufferOffset:off atIndex:1] and [enc
            setFragmentBufferOffset:off atIndex:1].
          - Same for DrawUniforms at atIndex:2.
      - In MRingBuffer.java, guarantee allocUniform(256) always aligns offsets
        to 256 bytes.
4.  Fix mainDepthCleared Tracking:
      - In ensureEncoder() for boundFboId == 0:
        if (ctx->mainDepthTex != nil) {
            rpd.depthAttachment.texture = ctx->mainDepthTex;
            rpd.depthAttachment.storeAction = MTLStoreActionStore;
            if (!ctx->mainDepthCleared) {
                rpd.depthAttachment.loadAction = MTLLoadActionClear;
                rpd.depthAttachment.clearDepth = ctx->mainClearDepth;
                ctx->mainDepthCleared = true;
            } else {
                rpd.depthAttachment.loadAction = MTLLoadActionLoad;
            }
        }
      - In metalmc_clear_fbo() for fboId == 0: when (mask & 2 /*DEPTH*/) != 0,
        set ctx->mainClearDepth = depth; ctx->mainDepthCleared = false;.
5.  Fix freeBufferIds Reuse & Clean Shutdown:
      - Add helper int allocBufId(MetalContext *ctx): pop from
        ctx->freeBufferIds if non-empty, else ctx->nextBufId++ (ensuring
        bufferVec capacity). Use allocBufId in both createOrUpdateBuffer and
        createAreaBuffer.
      - In queueBufferDelete and deleteTexture, defer texture release via
        pendingTextureDeletes[slot] too so destroying a texture mid-frame cannot
        race with GPU sampling.
      - In metalmc_shutdown, commit/wait on any pending command buffer and wait
        up to 2000ms per semaphore slot so delete ctx always runs cleanly.
6.  Purge GL Constants & Dead Legacy JNI Methods:
      - Change mcModeToMetal to accept MPrimitiveMode (0..4), clearRenderTarget
        to accept MClearMask (1=COLOR, 2=DEPTH, 4=STENCIL), and indexType to
        accept MIndexType (0=NONE, 1=U16, 2=U32).
      - Remove unused legacy JNI methods from MetalNative.java and metalmc.mm:
        texImage2D, texSubImage2DPtr, setTextureParam, createTexture,
        updateTexture, setTextureFilter, deleteTexture, bindTexture, drawRing,
        drawIndexed, drawChunkArea (all draws go through flushCommands).

1.3 Verification Gate (M1)

  - Native build compiles with -Wall -Wextra and zero warnings on metalmc.mm.
  - ./gradlew build succeeds.
  - Boot Forge 1.20.1 with METALMC_DIAG=1 and METALMC_TEST_WORLD=m1_verify:
      - Verify title screen + 3D world render identically or cleaner than
        before.
      - Verify bufferVec.size() stabilizes (no unbounded growth over 500
        frames).
      - Verify zero MTLDebugRenderCommandEncoder validation errors when run with
        METAL_DEVICE_WRAPPER_TYPE=1 (Metal API Validation enabled).

Milestone 2: Direct Off-Heap MRenderSystem, O(1) MPipeline Binding & MTLBinaryArchive PSO Cache

Objective: Refactor MRenderSystem to match VulkanMod's VRenderSystem (direct
off-heap MappedBuffer state, zero per-draw RenderSystem.get*() polling), move
PSO/DepthStencil resolution into explicit OP_BIND_PIPELINE commands, and add
MTLBinaryArchive disk caching + startup warmup.

2.1 Files to Create / Modify

  - Create: com.metalmc.memory.MappedBuffer (direct ByteBuffer + raw long ptr
    using MemoryUtil.memAlloc / memPutFloat / memCopy)
  - Create: com.metalmc.render.MVertexFormat (explicit per-attribute
    MVertexAttrFormat: FLOAT3, FLOAT2, UBYTE4_NORM, SHORT2, SHORT4_NORM,
    USHORT2_NORM, BYTE3_NORM, NONE)
  - Modify: com.metalmc.render.MRenderSystem
  - Modify: com.metalmc.render.MUniformManager
  - Modify: com.metalmc.render.MPipeline, MPipelineCache, MDepthStencilCache
  - Modify: com.metalmc.render.MCommandEncoder
  - Modify: com.metalmc.mixin.RenderSystemMixin, FogRendererMixin,
    GameRendererMixin, GlStateManagerMixin
  - Modify: com.metalmc.nativebridge.MetalNative & native/metalmc.mm

2.2 Exact Specifications

1.  Off-Heap MRenderSystem State (mirroring VRenderSystem):
      - Allocate static MappedBuffer instances in MRenderSystem:
          - modelViewMatrix (64B), projectionMatrix (64B), textureMatrix (64B),
            mvpMatrix (64B), inverseViewRotMatrix (36B/48B), modelOffset (16B),
            lightDirection0 (16B), lightDirection1 (16B), shaderColor (16B),
            shaderFogColor (16B), screenSize (8B).
      - Scalars: fogStart, fogEnd, fogShape, gameTime, glintAlpha, alphaCutout,
        worldDarken, guiRenderPass.
      - Maintain dirty flags: globalUniformDirty, drawUniformDirty, mvpDirty.
      - Precompute mvpMatrix = projectionMatrix * modelViewMatrix lazily when
        mvpDirty is true (using a reusable scratch Matrix4f on the render
        thread—zero heap allocation!).
      - Inject into RenderSystem (RenderSystemMixin) and GlStateManager
        (GlStateManagerMixin) so setters (setShaderColor,
        setShaderFogStart/End/Color/Shape, setShaderLights, setTextureMatrix,
        applyModelViewMatrix, setProjectionMatrix, setShaderGameTime,
        setShaderTexture) write directly into MRenderSystem's MappedBuffers and
        dirty flags.
      - Remove all RenderSystem.get*() polling calls from
        MRenderSystem.populateUniforms().
2.  Explicit OP_BIND_PIPELINE Command (Eliminating Per-Draw C++ Map Lookups):
      - Add opcode OP_BIND_PIPELINE = 10 to MCommandEncoder & metalmc.mm:
          - Payload: (long psoHandle, long dsHandle, int cullEnabled, int
            polyOffsetEnabled, float polyFactor, float polyUnits).
      - In Java, MPipelineCache.getOrCreate(...) packs (shaderId,
        vertexFormatId, blendBits, colorMask, colorFmt, depthFmt) into a
        primitive long key in a FastUtil Long2LongOpenHashMap (zero boxing!).
        Only on cache miss does it call MetalNative.createPipeline(...).
      - MDepthStencilCache.getOrCreate(depthTest, depthWrite, depthFunc) uses a
        flat long[32] lookup array indexed by (depthTest ? 1 : 0) | (depthWrite
        ? 2 : 0) | (depthFunc << 2)—zero hashing!
      - Track lastPsoHandle, lastDsHandle, lastCull, lastPolyOffset in
        MCommandEncoder; emit OP_BIND_PIPELINE only when any value changes.
      - In metalmc.mm, OP_BIND_PIPELINE stores ctx->pendingPso, ctx->pendingDs,
        ctx->pendingCull, ctx->pendingPoly*; bindActiveTexturesAndState() binds
        those pointers directly without hashing or unordered_map lookups!
3.  Explicit Vertex Attribute Types in registerVertexFormat:
      - Replace registerVertexFormat(ctx, stride, posOff, ...) with:
        public static native int registerVertexFormat(
            long ctx, int stride,
            int[] attrOffsets, // length 6: pos, color, uv0, uv1, uv2, normal (-1 if absent)
            int[] attrFormats  // length 6: MVertexAttrFormat enum values
        );
      - Map MVertexAttrFormat directly to MTLVertexFormat in metalmc.mm
        (removing the magic vf.stride == -20 hack).
4.  MTLBinaryArchive Disk Cache + Startup Warmup:
      - Add MetalNative.initPipelineArchive(long ctx, String cachePath) and
        MetalNative.savePipelineArchive(long ctx) called from
        MRenderSystem.initializeForWindow() and MRenderSystem.shutdown().
      - In metalmc.mm (guarded by @available(macOS 11.0, *)):
          - On init, load MTLBinaryArchive from cachePath if present (if load
            fails due to macOS/driver update, create empty archive).
          - Attach desc.binaryArchives = @[ctx->binaryArchive] before
            newRenderPipelineStateWithDescriptor: and call [ctx->binaryArchive
            addRenderPipelineFunctionsWithDescriptor:desc error:&err] on miss.
          - On shutdown (if dirty), call [ctx->binaryArchive serializeToURL:url
            error:&err].
      - Pre-warm the ~12 most common PSOs (GUI position_tex_color alpha-blend,
        GUI position_color, terrain SOLID/CUTOUT/TRANSLUCENT, entity
        cutout/translucent, sky, clouds, lines) immediately after
        initPipelineArchive.

2.3 Verification Gate (M2)

  - Build dylib + Forge JAR cleanly.
  - Run twice consecutively with METALMC_TEST_WORLD=m2_verify:
      - Run 1 logs Saved MTLBinaryArchive (...) with >10 cached PSOs.
      - Run 2 logs Loaded MTLBinaryArchive (...) and shows measurably lower
        first-frame/world-load hitching.
      - Zero RenderSystem.getShader*() calls remain inside MRenderSystem.java.

Milestone 3: Full Minecraft 1.20.1 MSL Shader Suite (metalmc_shaders.metal)

Objective: Close every visual parity gap in metalmc_shaders.metal and
MPipeline.java (clouds, particles, entities/emissive/glint, fonts/text, end
portal, sky/stars) and add precomputed mvpMat in DrawUniforms.

3.1 Files to Modify

  - src/main/resources/metalmc/shaders/metalmc_shaders.metal
  - com.metalmc.render.MShaderProgram (enum of shader IDs 0..15)
  - com.metalmc.render.MPipeline (exact mapping from MC ShaderInstance name +
    VertexFormat to MShaderProgram, alphaCutoff, and flags)
  - com.metalmc.render.MUniformManager (update DrawUniforms to include mvpMat)
  - native/metalmc.mm (expand vsFuncs/fsFuncs array from 9 to 16)

3.2 Exact Shader & Uniform Layout Specifications

1.  Updated DrawUniforms (256B, alignas(256)):
      - float4x4 mvpMat; (64B — precomputed projMat * modelViewMat)
      - float4x4 modelViewMat; (64B — for fog distance & normals)
      - float4x4 textureMat; (64B — UV transform / enchantment glint scroll)
      - float4 colorModulator; (16B)
      - float4 drawParams; (16B: x = alphaCutoff, y = shaderFlags bitmask, z =
        glintAlpha, w = worldDarken)
      - float4 _pad[2]; (32B → 256B exact; verify with
        static_assert(sizeof(DrawUniforms) == 256)).
2.  Shader Program Table (MShaderProgram 0..15):
    | ID | Name                 | VS / FS                                           | Key Behavior                                                                                                                                                                 |
    | -- | -------------------- | ------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
    | 0  | `POSITION`           | `vs_position` / `fs_position`                     | Sky/horizon: `mvpMat`, `colorModulator`, linear fog                                                                                                                          |
    | 1  | `POSITION_NO_FOG`    | `vs_position` / `fs_position_nofog`               | Stars / silhouettes: no fog                                                                                                                                                  |
    | 2  | `POSITION_COLOR`     | `vs_position_color` / `fs_position_color`         | Flat UI / sunrise / debug quads (`mvpMat`, vertex color)                                                                                                                     |
    | 3  | `POSITION_TEX`       | `vs_position_tex` / `fs_position_tex`             | Panorama / blit / textured UI (`textureMat * uv0`)                                                                                                                           |
    | 4  | `POSITION_TEX_COLOR` | `vs_position_tex_color` / `fs_position_tex_color` | GUI sprites, menus (`textureMat * uv0`, vertex color)                                                                                                                        |
    | 5  | `TERRAIN`            | `vs_terrain` / `fs_terrain`                       | Standard 32B terrain fallback (chunkOffsets, lightmap `tex2`, fog, `alphaCutoff`)                                                                                            |
    | 6  | `TERRAIN_COMPACT`    | `vs_terrain_compact` / `fs_terrain`               | 20B compact `TerrainVertexFormat` (`Short4Normalized` pos \* `32767.0/1024.0`, `UShort2Normalized` uv0, `Short2` uv2, `chunkOffsets[iid]`)                                   |
    | 7  | `ENTITY_LIT`         | `vs_entity` / `fs_entity`                         | Directional diffuse (`light0Dir`/`light1Dir` on normal in correct light space matching MC 1.20.1 `minecraft_mix_light`), overlay `tex1`, lightmap `tex2`, fog, `alphaCutoff` |
    | 8  | `ENTITY_EMISSIVE`    | `vs_entity_emissive` / `fs_entity_emissive`       | Spider/enderman eyes, beacon beam, leash: NO directional diffuse, NO overlay, optional fog (`tex0 * color`)                                                                  |
    | 9  | `GLINT`              | `vs_glint` / `fs_glint`                           | Enchantment glint (`textureMat * uv0`, `glintAlpha` modulation, fog fade)                                                                                                    |
    | 10 | `PARTICLE`           | `vs_particle` / `fs_particle`                     | Particles (`tex0` + `tex2` lightmap + vertex color + `alphaCutoff` + fog)                                                                                                    |
    | 11 | `TEXT`               | `vs_text` / `fs_text`                             | `rendertype_text`, `rendertype_text_see_through` (`tex0` RGBA + `tex2` lightmap + vertex color + fog)                                                                        |
    | 12 | `TEXT_INTENSITY`     | `vs_text` / `fs_text_intensity`                   | R8 intensity font glyphs (swizzled `(1,1,1,R)` + `tex2` lightmap + vertex color + fog)                                                                                       |
    | 13 | `CLOUDS`             | `vs_clouds` / `fs_clouds`                         | Textured clouds (`tex0.sample(uv0)` \* vertex color \* `colorModulator`, `alphaCutoff = 0.1`, fog)                                                                           |
    | 14 | `LINES`              | `vs_lines` / `fs_lines`                           | Clip-space screen-aligned line extrusion (`VIEW_SHRINK`, `screenSize`, fog)                                                                                                  |
    | 15 | `END_PORTAL`         | `vs_end_portal` / `fs_end_portal`                 | 15-layer parallax End Portal / End Gateway using `g.screenAndTime.z` (`GameTime`) and `tex0`/`tex1`                                                                          |

3.  Fix Entity Normal Lighting:
      - In MUniformManager.setLights(), store
        RenderSystem.shaderLightDirections[0] and [1] (which Minecraft already
        transforms into view space in Lighting.setupLevel / setupFor3DItems /
        setupForFlatItems).
      - In vs_entity, transform in.normal using the inverse-transpose of the
        upper 3×3 of modelViewMat (or normalize(float3x3(...) * in.normal) for
        uniform scale, with cofactor matrix fallback for non-uniform scaled
        entities like slimes/items) so lighting matches vanilla identically.

3.3 Verification Gate (M3)

  - Compile metalmc_shaders.metal offline during build using xcrun -sdk macosx
    metal -c metalmc_shaders.metal -o /tmp/test.air as a Gradle/script pre-check
    (fails fast on any MSL syntax error!).
  - Boot into 3D world and inspect snapshots (METALMC_DUMP_DIR) verifying:
      - Clouds are textured and fog-blended.
      - Particles are properly lit by lightmap and fade in fog.
      - Signs/nametags (TEXT) and GUI text render crisply.
      - Entities (mobs, player hand, held enchanted item with glint, hurt red
        overlay) match vanilla lighting.

Milestone 4: Direct Swapchain Rendering, Lazy Offscreen Targets & Window/Screenshot Polish

Objective: Eliminate the full-resolution offscreen MainTarget FBO + fullscreen
blit pass during normal gameplay (matching VulkanMod's MainTargetMixin +
MainPass), saving ~25–35% memory bandwidth on Intel Iris Plus 640.

4.1 Files to Create / Modify

  - Create / Modify: com.metalmc.mixin.render.target.MainTargetMixin (target:
    com.mojang.blaze3d.pipeline.MainTarget)
  - Create / Modify: com.metalmc.mixin.render.target.RenderTargetMixin (target:
    com.mojang.blaze3d.pipeline.RenderTarget)
  - Create / Modify: com.metalmc.mixin.window.WindowMixin (target:
    com.mojang.blaze3d.platform.Window)
  - Create / Modify: com.metalmc.mixin.util.ScreenshotMixin (target:
    net.minecraft.client.Screenshot)
  - Modify: com.metalmc.render.MRenderSystem & native/metalmc.mm

4.2 Exact Specifications

1.  Direct-to-Swapchain MainTargetMixin:
      - Override MainTarget.createFrameBuffer(int w, int h) (or createBuffers):
          - Do not allocate an offscreen Metal FBO for MainTarget. Set
            this.frameBufferId = 0 (swapchain sentinel), this.width = w,
            this.height = h, this.viewWidth = w, this.viewHeight = h.
      - Override MainTarget.blitToScreen(int w, int h, boolean disableBlend):
          - When frameBufferId == 0, this is a no-op (the scene was already
            rendered directly to CAMetalLayer's currentDrawable.texture!).
      - Keep RenderTargetMixin allocating real offscreen MetalFBOs (RGBA8Unorm +
        optional Depth32Float) for all non-MainTarget framebuffers (entity
        outline target, Fabulous transparency targets, PostChain ping-pong
        targets, mod FBOs).
      - Ensure MRenderSystem.currentColorFormat() returns 0 (BGRA8Unorm) when
        boundFboId == 0 and 1 (RGBA8Unorm) when boundFboId > 0, so
        MPipelineCache selects the matching PSO pixel format automatically!
2.  Swapchain framebufferOnly & Fast F2 Screenshot Readback:
      - Default metalLayer.framebufferOnly = YES for Intel Iris Plus 640
        lossless framebuffer compression (CCS).
      - Add MetalNative.requestDrawableReadback(long ctx) or temporarily set
        framebufferOnly = NO only when dumpDir is non-empty OR for the single
        frame when ScreenshotMixin captures a screenshot:
          - On F2 screenshot (Screenshot.takeScreenshot): request a synchronous
            readback of the next frame (or if framebufferOnly == NO, read
            currentDrawable.texture directly via
            MetalNative.readTargetPixels(ctx, 0, pixelsPtr, w, h) before
            [commandBuffer presentDrawable:], swizzling BGRA → RGBA with
            top-left origin matching NativeImage).
3.  WindowMixin Clean macOS Lifecycle:
      - Before glfwCreateWindow, ensure glfwWindowHint(GLFW_CLIENT_API,
        GLFW_NO_API) (if no Forge early-window GL dependency blocks it; if
        Forge's ImmediateWindowHandler creates the GLFW window first, cleanly
        detach/hide the NSOpenGLContext and replace the view's layer with
        CAMetalLayer without touching GL).
      - Hook Window.updateVsync(boolean) → MetalNative.setVsync(ctx, enabled).
      - Hook Window.onFramebufferResize → MRenderSystem.onResize(w, h) and
        ensure MainTarget dimensions stay synced with CAMetalLayer.drawableSize.
      - Hook Window.updateDisplay() → MRenderSystem.presentFrame() (cancelling
        glfwSwapBuffers).

4.3 Verification Gate (M4)

  - Boot to title screen + 3D world with METALMC_DIAG=1:
      - Verify fbos=0 (or only outline FBO when needed) and blit=0 in
        [MetalMC-Diag] logs during normal gameplay!
      - Resize window dynamically → zero black border, zero aspect distortion,
        zero Metal validation errors.
      - Press F2 (or trigger screenshot API) → valid, non-inverted, correctly
        colored PNG saved.
      - Verify measurable FPS/frame-time improvement on Iris Plus 640 compared
        to M3.

Milestone 5: Zero-Copy Texture, Mipmap & Sampler Architecture

Objective: Replace ad-hoc texture uploads with VulkanMod-style texture mixins
(MTexture, MTextureSelector, MSamplerCache, MUploadManager) that keep static
atlases in MTLStorageModePrivate, dynamic textures in MTLStorageModeManaged, and
batch all animated sprite blits into the pre-render upload phase.

5.1 Files to Create / Modify

  - Create: com.metalmc.texture.MTexture (wrapper around native texId, width,
    height, mipLevels, pixelFormat, storageMode, samplerFlags)
  - Create: com.metalmc.texture.MTextureManager (maps MC texture IDs ↔ MTexture)
  - Create: com.metalmc.render.MUploadManager (queues pre-render texture &
    buffer uploads and flushes once per frame before the main render pass)
  - Create / Modify Mixins:
      - com.metalmc.mixin.texture.AbstractTextureMixin (AbstractTexture)
      - com.metalmc.mixin.texture.TextureUtilMixin (TextureUtil)
      - com.metalmc.mixin.texture.NativeImageMixin (NativeImage — replaces
        _upload directly)
      - com.metalmc.mixin.texture.LightTextureMixin (LightTexture — marks
        lightmap as DYNAMIC_MANAGED 16×16)
      - com.metalmc.mixin.texture.TextureManagerMixin (TextureManager)
  - Modify: com.metalmc.nativebridge.MetalNative & native/metalmc.mm

5.2 Exact Specifications

1.  Explicit Storage Policy:
      - prepareTexture2D(ctx, texId, w, h, mipLevels, pixelFormat, storageMode):
          - storageMode = 0 (PRIVATE): Terrain/item atlases, GUI textures, mob
            skins, font sheets.
          - storageMode = 1 (MANAGED): LightTexture (16×16), DynamicTexture
            (maps, screenshots, animated HUDs).
      - For PRIVATE textures, uploadTextureRegion writes into the persistent
        stagingBuffers[slot] and records a blit copy onto the frame's pre-render
        upload pass (MUploadManager), never breaking an active render encoder.
      - For MANAGED textures, uploadTextureRegion calls [mt->texture
        replaceRegion:...] directly.
2.  Complete Sampler Matrix in metalmc.mm:
      - Currently metalmc.mm only has 4 samplers (all with mipFilter enabled).
        Expand to an 8-entry sampler table indexed by (linear ? 1 : 0) | (clamp
        ? 2 : 0) | (mipmapped ? 4 : 0):
          - mipmapped = false → MTLSamplerMipFilterNotMipmapped
          - mipmapped = true → MTLSamplerMipFilterLinear (when linear) or
            MTLSamplerMipFilterNearest (when nearest), plus maxAnisotropy = 1
            (configurable up to 4 on Iris 640).
      - Expose MetalNative.setTextureSampler(long ctx, int texId, boolean
        linear, boolean clamp, boolean mipmapped) and hook
        AbstractTexture.setFilter(blur, mipmap).
3.  Zero-Copy NativeImageMixin:
      - Override NativeImage._upload(int level, int xOff, int yOff, int
        unpackSkipPixels, int unpackSkipRows, int width, int height, boolean
        blur, boolean clamp, boolean mipmap, boolean autoClose):
          - Call MetalNative.setTextureSampler(ctx, boundTex0, blur, clamp,
            mipmap).
          - Call MetalNative.uploadTextureRegion(ctx, boundTex0, level, xOff,
            yOff, width, height, this.width, unpackSkipPixels, unpackSkipRows,
            this.pixels, this.format.components()).
          - Close image if autoClose.
          - Zero GlStateManager._pixelStore or GL11.glTexSubImage2D calls!

5.3 Verification Gate (M5)

  - Boot to 3D world with water/lava/fire/torch animated textures in view:
      - Verify animated water/lava/portal sprites animate smoothly at 20 TPS
        with zero mid-frame render encoder restarts.
      - Verify mipmapped distant terrain has zero aliasing shimmer and
        non-mipmapped GUI/text has zero mip bleed.
      - Verify lightmap updates smoothly between day/night/torchlight without
        stalling.

Milestone 6: Native MWorldRenderer — Custom SectionGrid, SectionGraph & TaskDispatcher (Replacing Vanilla Chunk Engine)

Objective: Replace vanilla Minecraft's ChunkRenderDispatcher, ViewArea,
LevelRenderer.setupRender, and reflection-based LevelRendererMixin with a direct
VulkanMod-modeled chunk engine (MWorldRenderer, SectionGrid, SectionGraph,
ChunkArea, TaskDispatcher, RenderRegionBuilder, ChunkTask).

6.1 Files to Create / Modify

  - Create in com.metalmc.world:
      - TerrainRenderType.java (SOLID, CUTOUT_MIPPED, CUTOUT, TRANSLUCENT,
        TRIPWIRE; supports uniqueOpaqueLayer merging SOLID/CUTOUT_MIPPED →
        CUTOUT_MIPPED with alphaCutout uniform 0.0f / 0.5f)
      - RenderSection.java (section coords x, y, z, ChunkArea back-pointer,
        CompiledSection, DrawParameters[5], dirty/priority flags, VisibilitySet,
        neighbor links)
      - CompiledSection.java (compiled render-type bitmask, List<BlockEntity>,
        VisibilitySet, translucent sort state)
      - ChunkArea.java (8×4×8 = 256 sections, StaticQueue<RenderSection>
        sectionQueue, MDrawBuffers drawBuffers, frustum AABB)
      - ChunkAreaManager.java (toroidal array of ChunkAreas covering render
        distance, area allocation & release)
      - SectionGrid.java (toroidal RenderSection[] array, repositionCamera(camX,
        camZ), setDirty(sx, sy, sz, priority), getSectionAtBlockPos)
      - graph/SectionGraph.java (allocation-free BFS occlusion traversal using
        ResettableQueue<RenderSection>, AreaSetQueue, blockEntitiesSections
        queue, Frustum culling, VisibilitySet face-to-face propagation)
      - util/StaticQueue.java, util/ResettableQueue.java, util/AreaSetQueue.java
      - build/RenderRegionBuilder.java + build/RenderRegion.java
        (thread-safe 3×3×3 section snapshot of BlockState, FluidState, biomes,
        and light for worker threads—zero main-thread chunk lock contention!)
      - build/task/TaskDispatcher.java, ChunkTask.java, CompileTask.java,
        SortTask.java, BuildBuffers.java (multi-threaded worker pool compiling
        directly into 20-byte TerrainVertexFormat buffers—skipping vanilla
        DefaultVertexFormat.BLOCK completely!)
  - Rewrite: com.metalmc.world.MWorldRenderer (mirroring VulkanMod's
    WorldRenderer: init, setLevel, allChanged, setupRenderer, uploadSections,
    renderSectionLayer, sortTranslucentSections, renderBlockEntities,
    setSectionDirty, isSectionCompiled, getChunkStatistics,
    getVisibleSectionsCount, graphNeedsUpdate, cleanUp)
  - Rewrite: com.metalmc.mixin.LevelRendererMixin (mirroring VulkanMod's
    LevelRendererMixin 1:1—ZERO reflection, ZERO renderChunksInFrustum
    iteration, ZERO ArrayList allocations!)
  - Create Mixins (mirroring vulkanmod.mixins.json chunk.*):
      - com.metalmc.mixin.chunk.FrustumMixin (exposes fast AABB test / frustum
        planes for SectionGraph)
      - com.metalmc.mixin.chunk.VisibilitySetMixin (exposes packed 64-bit long
        visibility bitmask for O(1) BFS face checks)
      - com.metalmc.mixin.chunk.ClientChunkCacheMixin & LevelChunkMixin
        (notifies MWorldRenderer / ChunkStatusMap on chunk load/unload)
      - com.metalmc.mixin.chunk.ChunkRenderDispatcherMixin (no-ops vanilla
        ChunkRenderDispatcher worker thread creation so CPU cores aren't wasted
        on two chunk builders!)

6.2 Exact LevelRendererMixin Injection Map (Forge 1.20.1)

1.  <init>(...) @At("RETURN"): this.worldRenderer =
    MWorldRenderer.init(entityRenderDispatcher, blockEntityRenderDispatcher,
    renderBuffers);
2.  setLevel(ClientLevel) @At("TAIL"): this.worldRenderer.setLevel(level);
3.  allChanged() @At("TAIL"): this.worldRenderer.allChanged();
4.  renderLevel(...) @At("HEAD"): MRenderSystem.setGuiRenderPass(false);
    this.worldRenderer.setPartialTick(partialTick);
5.  setupRender(Camera, Frustum, boolean, boolean) @At("HEAD") cancellable =
    true: delegate to this.worldRenderer.setupRenderer(camera, frustum,
    hasCapturedFrustum, isSpectator); ci.cancel();
6.  compileChunks(Camera) @At("HEAD") cancellable = true: delegate to
    this.worldRenderer.uploadSections(); ci.cancel();
7.  renderChunkLayer(RenderType, PoseStack, double, double, double, Matrix4f)
    @At("HEAD") cancellable = true: map TerrainRenderType.get(renderType) and
    call this.worldRenderer.renderSectionLayer(...); ci.cancel();
8.  Block entity rendering inside renderLevel: @Redirect vanilla
    BlockEntityRenderDispatcher.render calls inside the vanilla chunk loop to
    no-op, and @Inject right after to call
    this.worldRenderer.renderBlockEntities(poseStack, camera.getPosition(),
    this.destructionProgress);
9.  setSectionDirty(int, int, int, boolean) / setSectionDirtyWithNeighbors(int,
    int, int) / isSectionCompiled(BlockPos) / getChunkStatistics() /
    countRenderedChunks() / hasRenderedAllChunks(): route directly to
    this.worldRenderer.

6.3 Exact TerrainVertexFormat Packing (20 bytes/vertex)

Ensure CompileTask / BuildBuffers packs vertices identically to
vs_terrain_compact:

  - Offset 0 (8B): int16_t x, y, z, pad (short(clamp(round(pos * 1024.0f),
    -32768, 32767))) → MTLVertexFormatShort4Normalized, decoded in MSL as
    in.position * (32767.0 / 1024.0).
  - Offset 8 (4B): uint32_t abgr (RGBA8 color + AO shade) →
    MTLVertexFormatUChar4Normalized.
  - Offset 12 (4B): uint16_t u, v (round(uv * 65535.0f)) →
    MTLVertexFormatUShort2Normalized.
  - Offset 16 (4B): int16_t blockLight, skyLight (packedLight & 0xFFFF,
    (packedLight >> 16) & 0xFFFF) → MTLVertexFormatShort2.

6.4 Verification Gate (M6)

  - Boot Forge 1.20.1, create/load a world, fly around at render distance 12:
      - Chunks build and appear smoothly on background threads; breaking/placing
        blocks updates sections immediately without stutter.
      - Block entities (chests, signs, banners, beds, beacons) render cleanly
        and disappear immediately when broken.
      - Water/stained glass/ice sort correctly as the camera moves.
      - Zero vanilla ChunkRenderDispatcher worker threads running (verify via
        thread dump/logs).
      - Verify LevelRendererMixin.java contains zero java.lang.reflect imports.

Milestone 7: Sub-Allocated MAreaBuffer Pools, Fixed Translucent Index Buffers & Clean MVBO (VertexBufferMixin)

Objective: Upgrade ChunkArea's GPU memory allocator to manage both vertex pools
and translucent index pools via free-list sub-allocation + GPU-to-GPU blit
growth, fix the UInt16/UInt32 translucent draw bug, and decouple
VertexBufferMixin into a clean VulkanMod-style MVBO wrapper.

7.1 Files to Create / Modify

  - Create / Rewrite: com.metalmc.world.buffer.MAreaBuffer (free-list
    sub-allocator over a single MTLStorageModePrivate MTLBuffer, with
    allocate(bytes), free(segment), resizeAndCopy(ctx, newBytes) using
    GPU-to-GPU blit)
  - Create / Rewrite: com.metalmc.world.buffer.MDrawBuffers (per-ChunkArea
    manager holding MAreaBuffer[5] for vertices + MAreaBuffer for translucent
    sorted indices)
  - Create: com.metalmc.render.MVBO (clean non-terrain VBO wrapper matching
    VulkanMod's VBO: handles sky, stars, clouds, entity/mod VBOs)
  - Rewrite: com.metalmc.mixin.VertexBufferMixin (matching VulkanMod's
    VertexBufferM 1:1 — delegates to MVBO, removes all SectionBufferAccess /
    metalmc$isChunkSection hacks, returns 0 for skipped GL buffer/VAO IDs!)
  - Modify: com.metalmc.nativebridge.MetalNative,
    com.metalmc.render.MCommandEncoder, native/metalmc.mm

7.2 Exact Native & Draw Batch Specifications

1.  GPU-to-GPU Buffer Resize (MetalNative.copyBufferRange):
      - Add MetalNative.copyBufferRange(long ctx, int srcBuf, int srcOff, int
        dstBuf, int dstOff, int sizeBytes).
      - Executes inside the pre-render MTLBlitCommandEncoder via [blit
        copyFromBuffer:src sourceOffset:srcOff toBuffer:dst
        destinationOffset:dstOff size:sizeBytes].
      - When an MAreaBuffer fills up, allocate a 1.5×–2× larger
        MTLStorageModePrivate buffer, GPU-copy live ranges, and
        queueBufferDelete the old buffer.
2.  Upgraded MetalAreaDrawCmd (24 bytes, tightly packed in ringBuffers[slot]):
    struct MetalAreaDrawCmd {
        uint32_t indexCount;
        int32_t  baseVertex;
        uint32_t baseInstance;
        int32_t  iboHandle;      // 0 = sharedQuadIbo; >0 = ChunkArea's translucent MAreaBuffer
        uint32_t iboByteOffset;  // byte offset inside translucent MAreaBuffer (0 for sharedQuadIbo)
        uint32_t indexType;      // 1 = MTLIndexTypeUInt16, 2 = MTLIndexTypeUInt32
    };
      - Update OP_DRAW_CHUNK_AREA in metalmc.mm to read cmd.iboByteOffset and
        cmd.indexType:
        id<MTLBuffer> ibo = (cmd.iboHandle > 0) ? getBufferFast(ctx, cmd.iboHandle) : ctx->sharedQuadIbo;
        MTLIndexType mt = (cmd.indexType == 1) ? MTLIndexTypeUInt16 : MTLIndexTypeUInt32;
        NSUInteger iboOff = (cmd.iboHandle > 0) ? static_cast<NSUInteger>(cmd.iboByteOffset) : 0;
        [ctx->activeEncoder drawIndexedPrimitives:MTLPrimitiveTypeTriangle
                                      indexCount:static_cast<NSUInteger>(cmd.indexCount)
                                       indexType:mt
                                     indexBuffer:ibo
                               indexBufferOffset:iboOff
                                   instanceCount:1
                                      baseVertex:static_cast<NSInteger>(cmd.baseVertex)
                                    baseInstance:static_cast<NSUInteger>(cmd.baseInstance)];
      - Platform Note for Iris Plus 640 (Metal 2.4): Keep the tight native C++
        draw loop in OP_DRAW_CHUNK_AREA as the primary path (1
        setVertexBuffer:areaVbo + 1 setVertexBuffer:chunkOffsets per ChunkArea,
        then tight drawIndexedPrimitives loop). Do NOT force
        MTLIndirectCommandBuffer on Iris 640 because ICBs on Metal 2.4 require
        supportIndirectCommandBuffers = YES on PSOs (disabling certain driver
        optimizations) and incur extra CPU encoding cost when ChunkAreas change
        visibility.
3.  Clean VertexBufferMixin:
      - Remove implements MWorldRenderer.SectionBufferAccess and all
        metalmc$section* fields.
      - Use @Redirect on GlStateManager._glGenBuffers / _glGenVertexArrays in
        <init> to return 0 (mirroring VertexBufferM.vulkanmod$skipGlBufferIds).
      - Delegate upload, draw, _drawWithShader, and close directly to MVBO.

7.3 Verification Gate (M7)

  - Build and test in a dense translucent test area (large ocean / stained glass
    tower / ice biome):
      - Zero corrupted triangles even on sections exceeding 16,384 translucent
        quads.
      - Flying continuously across 50+ chunks shows MAreaBuffer recycling memory
        with bounded GPU buffer count and zero leaks.
      - Sky, sun/moon, stars, clouds, and world border (all MVBO-backed) render
        identically.

Milestone 8: Hot-Path CPU Submission, F3 Diagnostics, Compatibility Shims & Leak Census

Objective: Eliminate remaining Java CPU overhead in immediate-mode geometry
(entities, particles, GUI), add full F3 Metal diagnostics, harden Forge mod GL
compatibility, and verify zero native resource leaks on shutdown.

8.1 Files to Create / Modify

  - Create / Modify Mixins:
      - com.metalmc.mixin.render.vertex.BufferUploaderMixin (BufferUploader —
        writes directly into MRingBuffer via MDrawer, cancelling all GL VAO/VBO
        paths)
      - com.metalmc.mixin.render.vertex.BufferBuilderMixin (BufferBuilder — fast
        direct-memory vertex put path)
      - com.metalmc.mixin.render.entity.model.ModelPartMixin &
        ModelPartCubeMixin (fast pre-transformed quad emission for entities,
        matching VulkanMod)
      - com.metalmc.mixin.render.particle.SingleQuadParticleMixin (fast particle
        quad emission)
      - com.metalmc.mixin.debug.DebugScreenOverlayMixin (DebugScreenOverlay —
        adds Metal 2.4 device name, PSO count, ring buffer MB used/16MB, live
        GPU buffers/textures, and MWorldRenderer chunk stats to F3)
      - com.metalmc.mixin.debug.SystemReportMixin (SystemReport — reports Apple
        Metal 2.4 backend & GPU name in crash reports)
      - com.metalmc.mixin.compatibility.gl.GL11Mixin, GL15Mixin, GL30Mixin (safe
        no-op/warning guardrails if third-party Forge mods invoke raw LWJGL GL
        methods)
  - Modify: native/metalmc.mm & com.metalmc.nativebridge.MetalNative

8.2 Exact Specifications

1.  Native Diagnostics & Shutdown Leak Census:
      - Add MetalNative.getStats(long ctx, long[] outStats) returning:
          - [0] live GPU buffer count
          - [1] live GPU texture count
          - [2] live FBO count
          - [3] cached PSO count
          - [4] last frame ring buffer bytes used
          - [5] last frame staging buffer bytes used
          - [6] last frame draw call count
      - Add MetalNative.getDeviceName(long ctx) returning [ctx->device name]
        (e.g., "Intel(R) Iris(TM) Plus Graphics 640").
      - In metalmc_shutdown(), after waiting for all 3 in-flight frames to
        finish and draining pendingBufferDeletes / pendingTextureDeletes, log:
        [MetalMC] FINAL_RESOURCE_CENSUS buffers=<N> textures=<N> fbos=<N>
        psos=<N> (verifying all transient resources are cleanly freed).
2.  Zero-Allocation BufferUploaderMixin:
      - Intercept BufferUploader._drawWithShader and _draw:
          - Copy vertex bytes directly into MRingBuffer (via
            MemoryUtil.memCopy), bind sharedQuadIbo for sequential QUADS/LINES
            or copy index bytes into MRingBuffer for explicit index buffers,
            emit OP_BIND_PIPELINE + OP_GLOBAL_UNIFORM / OP_DRAW_UNIFORM (only
            when dirty) + OP_DRAW_RING.
          - Always call renderedBuffer.release() in a finally block.

8.3 Verification Gate (M8)

  - Full 3-minute stress test on macOS 12.7.6 / Intel Iris Plus Graphics 640:
      - Press F3: Metal device name (Intel(R) Iris(TM) Plus Graphics 640),
        Metal 2.4, PSO count, ring usage, and MWorldRenderer section stats
        display cleanly.
      - Spawn 100+ entities + heavy particles: verify smooth frame pacing and
        zero GC spikes from per-draw allocations.
      - Cleanly quit game (Quit Game button): verify FINAL_RESOURCE_CENSUS
        prints cleanly and JVM exits with code 0 (no SIGSEGV, no hung
        semaphore).
      - Run with METAL_DEVICE_WRAPPER_TYPE=1 (Metal API Validation): 0
        validation errors across title screen, world creation, 3D exploration,
        resize, F2 screenshot, and clean shutdown.

4. Execution Order & Rollback Rules for Agent

1.  Execute strictly in order M1 → M2 → M3 → M4 → M5 → M6 → M7 → M8. Never start
    milestone N+1 until milestone N's Verification Gate passes.
2.  Compile Check After Every Edit:
      - Native dylib: compile metalmc.mm into
        src/main/resources/natives/macos/x86_64/libmetalmc.dylib.
      - Shader offline check: xcrun -sdk macosx metal -c
        src/main/resources/metalmc/shaders/metalmc_shaders.metal -o
        /tmp/metalmc_shaders.air.
      - Java/Forge mod: ./gradlew build.
3.  Never Reintroduce GL Constants: Any new JNI method or MCommandEncoder opcode
    must use Metal-native enums (MClearMask, MPrimitiveMode, MIndexType,
    MVertexAttrFormat, MShaderProgram, MStorageMode).
4.  Preserve Diagnostic Dump Support: Keep METALMC_DIAG, METALMC_DUMP_DIR,
    METALMC_TEST_WORLD, and METALMC_AUTO_EXIT_FRAMES working across all 8
    milestones so automated visual regression checks work at every step.

---

5. Session Checkpoint & Pause Note (2026-12-15 23:38 IST)

5.1 The Goal
Execute the 8-milestone MetalMC refactor (M1 -> M8) strictly in order,
passing each Verification Gate before advancing, and deploy the final verified
JAR to:
/Users/Chris David/Library/Application Support/minecraft/versions/Forge 1.20.1 Metal/mods/metalmc-1.0.0.jar

5.2 Current State (62.5% Complete + M6 Scaffolding Created)
- M1 through M5: COMPLETE and PASSED with METAL_DEVICE_WRAPPER_TYPE=1 (--metal-debug --strict, Exit code=0, 0 Metal validation errors):
  - M1: Metal-native enums, 3x16 MB stagingBuffers, PendingBlitOp, freeBufferIds reuse, clean shutdown.
  - M2: MRingBuffer + MappedBuffer JOML NIO fix, cached MTLBinaryArchive PSOs (36 cached), zero RenderSystem.get*().
  - M3: 16 MSL shader programs (MShaderProgram 0..15) + DrawUniforms layout + ShaderInstance/EffectInstance parity.
  - M4: MainTarget permanently bound to swapchain fbo=0 (blit=0 on menus), fs_blit_blend for entityTarget overlay, framebufferOnly=YES default, 1-frame deferred F2 screenshot readback.
  - M5: MTextureManager, MUploadManager, 8-entry MTLSamplerState matrix, ResourceLocation unit-0 binding fix, deferred OP_BIND_TEXTURES flush order, LightTextureMixin unit-0 preservation, R8Unorm alpha fix in fs_text_intensity.
  - Note: One small post-M5 shader fix is sitting uncompiled on disk in src/main/resources/metalmc/shaders/metalmc_shaders.metal (lines 188, 225: `col.a <= 0.0` discard in fs_position_tex / fs_position_tex_color to remove inverted white crosshair box); will compile and verify in M6.
- M6 (IN PROGRESS — Paused before build/worker-task files):
  - Completed javap bytecode verification of Forge 1.20.1 LevelRenderer (renderLevel, renderChunkLayer, blockEntityRenderDispatcher call sites, ForgeHooksClient.dispatchRenderStage), ChunkRenderDispatcher, VisibilitySet, VisGraph, RenderChunkRegion, ModelBlockRenderer.putQuadData, LiquidBlockRenderer.tesselate (uses pos & 15 local chunk coords), VertexConsumer.putBulkData, ModelDataManager, and LevelChunkSection.
  - Created M6 core data structures, frustum graph, and snapshot builder (uncompiled on disk, pending M6 completion).
  - Remaining in M6: build/task/ files (TerrainBufferBuilder, BuildBuffers, ChunkTask, CompileTask, SortTask, TaskDispatcher), MWorldRenderer.java rewrite, ChunkRenderDispatcherMixin, VisibilitySetMixin, FrustumMixin upgrade (add metalmc$intersectAab), LevelRendererMixin rewrite (zero java.lang.reflect), cleanup of MChunkArea/SectionBuilder/legacy RenderRegion/ViewAreaMixin, metalmc.mixins.json registration, and M6 Verification Gate.
- M7 & M8: Pending (not started).

5.3 Active Files
- Uncompiled M6 files created on disk (not yet wired into MWorldRenderer or built):
  - src/main/java/com/metalmc/world/util/StaticQueue.java
  - src/main/java/com/metalmc/world/util/ResettableQueue.java
  - src/main/java/com/metalmc/world/util/AreaSetQueue.java
  - src/main/java/com/metalmc/world/TerrainRenderType.java
  - src/main/java/com/metalmc/world/CompiledSection.java
  - src/main/java/com/metalmc/world/DrawParameters.java
  - src/main/java/com/metalmc/world/RenderSection.java
  - src/main/java/com/metalmc/world/ChunkArea.java
  - src/main/java/com/metalmc/world/ChunkAreaManager.java
  - src/main/java/com/metalmc/world/SectionGrid.java
  - src/main/java/com/metalmc/world/graph/SectionGraph.java
  - src/main/java/com/metalmc/world/build/RenderRegion.java
  - src/main/java/com/metalmc/world/build/RenderRegionBuilder.java
- Pending uncompiled shader tweak from end of M5:
  - src/main/resources/metalmc/shaders/metalmc_shaders.metal (lines 188, 225)
- Legacy M5 files still present and scheduled to be replaced/removed cleanly when M6 completes:
  - src/main/java/com/metalmc/world/MChunkArea.java (superseded by ChunkArea.java)
  - src/main/java/com/metalmc/world/RenderRegion.java (superseded by build/RenderRegion.java)
  - src/main/java/com/metalmc/world/SectionBuilder.java (superseded by build/task/TaskDispatcher.java)
  - src/main/java/com/metalmc/world/MWorldRenderer.java (needs full M6 rewrite)
  - src/main/java/com/metalmc/mixin/LevelRendererMixin.java (needs zero-reflection M6 rewrite)
  - src/main/java/com/metalmc/mixin/VertexBufferMixin.java (remove chunk-section special casing or adapt cleanly until M7 MVBO)
  - src/main/java/com/metalmc/mixin/chunk/ViewAreaMixin.java (superseded once MWorldRenderer owns SectionGrid)
  - src/main/java/com/metalmc/render/MRenderSystem.java (line 355 still calls SectionBuilder.clearPending(); switch to MWorldRenderer shutdown hook)

5.4 Changes Made During Current M6 Pause Session
- Created com.metalmc.world.util.{StaticQueue, ResettableQueue, AreaSetQueue}.java.
- Created com.metalmc.world.{TerrainRenderType, CompiledSection, DrawParameters, RenderSection, ChunkArea, ChunkAreaManager, SectionGrid}.java (updated RenderSection with 6-bit entryDirs bitmask for multi-path cave pocket traversal).
- Created com.metalmc.world.graph.SectionGraph.java (allocation-free BFS with AreaSetQueue stamp deduplication, coarse ChunkArea frustum INSIDE/INTERSECT/OUTSIDE early-out, and 6-bit entryDirs visibility mask check).
- Created com.metalmc.world.build.{RenderRegion, RenderRegionBuilder}.java (thread-safe 3x3x3 PalettedContainer<BlockState> + block/sky DataLayer + BlockEntity + Forge ModelData snapshots).
- No native C++ files, Gradle build artifacts, or existing mixins were modified during this M6 step yet, so the workspace has NOT been recompiled since M5 verification.

5.5 What Failed + Why (Verified Findings / Ruled-Out Assumptions)
- Do NOT implement FrustumMixin without adding `metalmc$intersectAab` -> ChunkArea/SectionGraph currently calls `frustum.metalmc$intersectAab(...)`, which does not yet exist on `MWorldRenderer.FrustumAccess` or `FrustumMixin.java` (will fail to compile until added).
- Ruled out calling `uploadAreaSubRange` while `ctx->activeEncoder != nil`: inspecting `metalmc.mm:2201-2209` and `616-642` confirmed `deferredBlits` only flushes when `activeEncoder == nil` (`endEncoding` / frame boundary). Keeping `MWorldRenderer.uploadSections()` inside `LevelRenderer.compileChunks` (before world render passes start, OR flushing blit encoder before `OP_DRAW_CHUNK_AREA`) guarantees vertex uploads complete BEFORE draw calls read them.
- Ruled out assuming Forge `renderChunkLayer` stops after drawing geometry: `javap` on `LevelRenderer.renderChunkLayer` (offset 766) proved Forge injects `ForgeHooksClient.dispatchRenderStage(renderType, ...)` between rendering the layer and `renderType.clearRenderState()`. `LevelRendererMixin.renderChunkLayer` must call `setupRenderState()`, `MWorldRenderer.renderSectionLayer()`, `ForgeHooksClient.dispatchRenderStage(...)`, and `clearRenderState()`.
- Ruled out skipping `globalBlockEntities`: `LevelRenderer.renderLevel` renders per-chunk BEs in loop 1 (offset 1528) and `globalBlockEntities` (beacons, etc.) in loop 2 (offset 1675). Because vanilla `ChunkRenderDispatcher` is disabled in M6, `CompileTask` must track both `blockEntities` and `globalBlockEntities` (`shouldRenderOffScreen(be) == true`).
- Confirmed via `javap` on `ModelBlockRenderer.putQuadData` and `VertexConsumer.putBulkData`: quads emit through `putBulkData(Pose, BakedQuad, float[], r, g, b, a, int[], overlay, readExistingColor)` where `BakedQuad.getVertices()` color byte offsets are little-endian `[R,G,B,A]` and `BakedQuad` stride is 8 ints; `LiquidBlockRenderer.tesselate` emits local chunk coordinates (`pos & 15`).

5.6 Next Step (Exact Resume Point for M6 -> M7 -> M8)
1. Create `src/main/java/com/metalmc/world/build/task/`:
   - `TerrainBufferBuilder.java` (direct 20-byte `TerrainVertexFormat` `VertexConsumer` + fast `putBulkData` override + translucent quad centroid array)
   - `BuildBuffers.java`, `ChunkTask.java`, `CompileTask.java` (using `RenderRegion` + `VisGraph` + `ModelBlockRenderer.enableCaching()` + `LiquidBlockRenderer` + Forge `ModelData`), `SortTask.java` (UInt16 index sort for <=16,383 translucent quads), `TaskDispatcher.java`.
2. Add `metalmc$intersectAab(float,float,float,float,float,float)` to `FrustumMixin.java` & `MWorldRenderer.FrustumAccess`.
3. Create `chunk/VisibilitySetMixin.java` (64-bit `metalmc$visMask`) and `chunk/ChunkRenderDispatcherMixin.java` (0 vanilla buffer packs, cancel `schedule`/`runTask`/`rebuildChunkSync`).
4. Rewrite `MWorldRenderer.java` and `LevelRendererMixin.java` (zero `java.lang.reflect`), update `MRenderSystem.shutdown()` line 355, clean up `VertexBufferMixin.java` chunk-section hooks, remove obsolete `MChunkArea.java`/`SectionBuilder.java`/old `world/RenderRegion.java`/`ViewAreaMixin.java`, and update `src/main/resources/metalmc.mixins.json`.
5. Run `./gradlew build` + offline shader check (`xcrun -sdk macosx metal -c`) + M6 Verification Gate (`METAL_DEVICE_WRAPPER_TYPE=1 ... --world MetalTest --frames 1500 --metal-debug --strict`), check 0 vanilla `ChunkBuilder` worker threads, check `LevelRendererMixin.java` has zero `java.lang.reflect`, visually inspect crosshair & chunks, then proceed sequentially to M7 and M8.

