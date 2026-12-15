# MetalMC Performance Optimization Brief (`docs/perf_brief.md`)

## 1. Core Goals
Eliminate the CPU/JNI draw-call overhead and GPU fill-rate bottlenecks on macOS 12.7.6 / Intel Iris Plus Graphics 640 (`22–30 FPS` observed at `3360x2044` Retina) by adopting the highest-impact Embeddium and Chloride optimizations natively for MetalMC:
1. **Java-Side State & Uniform Diff Caching (`MetalBackend`)**: Skip redundant JNI calls for `bindTexture`, `setPipelineState`, `setExtraRenderState`, and `setUniforms` when state/values have not changed.
2. **Batched Chunk Layer Rendering (`LevelRendererChunkBatchMixin` + `MetalNative.drawChunkBatch`)**: Batch all visible non-empty chunks per `RenderType` into a direct `ByteBuffer` and submit each chunk layer in a single JNI call instead of ~7 JNI calls per chunk.
3. **O(1) Native Buffer & Texture Tables (`metalmc.mm`)**: Replace `std::unordered_map` lookups in hot draw loops with flat indexed arrays (`std::vector`), and hoist per-layer texture/PSO/depth/fragment-uniform binding out of the per-chunk draw loop.
4. **Chloride-Style Distance Culling (`EntityDistanceCullingMixin`)**: Cull distant entities and block entities beyond configurable distances (`48` blocks default, `0` = vanilla) on Metal.
5. **True Main RenderTarget Scaling (`renderScale`)**: Scale `RenderTarget` color/depth attachments cleanly alongside `CAMetalLayer.drawableSize` when `renderScale != 1.0`, while keeping `renderScale=1.0` default for fair A/B benchmarking.

## 2. Non-Goals (Scope Limits)
- Do NOT break or alter the OpenGL 4.1 fallback path (`-Dmetalmc.disabled=true`).
- Do NOT break the Blaze3D `VertexFormat` contract or chunk transparency back-to-front sorting.
- Do NOT deploy to the shared root `mods/` folder (deploy exclusively to `versions/Forge 1.20.1 Metal/mods/`).
- Do NOT add background server daemons or external dependencies.

## 3. Hardware & Compatibility Constraints
- Host: MacBook Pro 2017, macOS 12.7.6, Dual-Core i5 2.3 GHz, 8 GB RAM, Intel Iris Plus Graphics 640 (1536 MB, Metal 2.1).
- Java 17 (Temurin 17), Forge 1.20.1 (`47.4.0` / `47.4.20`).

## 4. Failure Modes & Guardrails
- Translucent chunk pass (`RenderType.translucent()`) MUST preserve Vanilla's `resortTransparency` and reverse iteration order.
- Scaled `RenderTarget` viewport MUST clamp cleanly in `metalmc.mm` so Metal API validation never sees out-of-bounds viewports or scissors.
- `VertexBuffer.upload()` / `close()` MUST cleanly notify/clear cached native buffer handles without dangling IDs.
