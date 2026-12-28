# MetalMC Architecture Notes (Intel Mac / Metal 2.4 / Forge 1.20.1)

This document summarizes the Metal 2.4 backend fixes, Intel Mac constraints, configuration keys, and optional SPIR-V / SPIRV-Cross integration.

## Implemented Metal 2.4 Fixes & Enhancements

1. **OpenGL → Metal NDC depth remap (`GlslToMslTranslator.java`)**
   - Remaps `_gl_out._gl_pos.z = _gl_out._gl_pos.z * 0.5f + _gl_out._gl_pos.w * 0.5f;` at the end of `vs_main` (and before any early `return;`), after Transform Feedback capture so TF records unmodified OpenGL clip-space values.

2. **Transform Feedback multi-buffer, emission order, & preserved `gl_VertexID` (`GlslReflection.java`, `GlslToMslTranslator.java`, `metalmc.mm`)**
   - Supports up to 4 separate TF output buffers (`GL_SEPARATE_ATTRIBS`) mapped to `[[buffer(28)]]`, `[[buffer(12)]]`, `[[buffer(13)]]`, `[[buffer(14)]]` with `GlTfMeta` at `[[buffer(29)]]`.
   - De-indexes indexed draws (`glDrawElements`) in sequential primitive emission order for `GL_QUADS`, `GL_TRIANGLE_FAN`, `GL_TRIANGLE_STRIP` (preserving winding parity), `GL_LINE_STRIP`, and `GL_LINE_LOOP`, supporting `UNSIGNED_BYTE`/`SHORT`/`INT` and `baseVertex`.
   - Flushes pending GPU writes before CPU de-indexing when the index buffer or any gathered per-vertex VBO is `gpuDirty` (ping-pong TF), done *before* opening the render pass encoder.
   - Binds original emission vertex IDs at `[[buffer(15)]]` with `GlTfMeta.useOrigVid` so shaders reading `gl_VertexID` still observe the original index rather than the flattened emission index.

3. **Intel `MTLStorageModeManaged` sync, FBO blit, & pixel readback (`metalmc.mm`, `GlMetalBackend.java`, `GlCallsiteDispatch.java`)**
   - Emits `[blit synchronizeResource:srcTex]` before CPU readback (`metalmc_read_fbo_rgba`, `readTargetPixels`, `glReadFboPixels`, `glGetTexImage`) on managed textures.
   - Uses `MTLStorageModePrivate` for depth/stencil textures and guards against `replaceRegion:` uploads onto depth/stencil formats.
   - `glBlitCustomFbo`: fast texture-copy path for same-format/same-size/non-flipped rects; shader render-pass blit (`vs_gl_blit_rect` / `fs_gl_blit_color`) for scaled, flipped, or cross-format color blits honoring `GL_LINEAR`/`GL_NEAREST`; handles `GL_DEPTH_BUFFER_BIT` and `GL_STENCIL_BUFFER_BIT`.
   - `glReadFboPixels` & `glGetTexImage`: full `glFormat`/`glType` row conversion (`GL_UNSIGNED_BYTE`, `GL_FLOAT`, `GL_HALF_FLOAT`, `GL_UNSIGNED_SHORT`, `GL_UNSIGNED_INT`, `GL_INT` across `GL_RGBA`, `GL_BGRA`, `GL_RGB`, `GL_RG`, `GL_RED`, `GL_DEPTH_COMPONENT`, `GL_STENCIL_INDEX`) from `RGBA8`, `BGRA8`, `RG8`, `R8`, `RGBA16F`, `RG16F`, `R16F`, `RGBA32F`, `RG32F`, `R32F`, `Depth32F`, `D24S8`, `D32S8`, and `R32U`/`RGBA32U`.

4. **MRT & Stencil attachments (`metalmc.mm`, `GlMetalBackend.java`, `GlslToMslTranslator.java`)**
   - Supports `colorAttachments[0..7]`, `gl_FragData[0..7]`, and `glDrawBuffers`.
   - Selects `MTLPixelFormatDepth24Unorm_Stencil8` when `[device isDepth24Stencil8PixelFormatSupported]` is true, falling back to `MTLPixelFormatDepth32Float_Stencil8`.
   - Implements `GL_STENCIL_TEST`, `glStencilFunc`, `glStencilOp`, and `glStencilMask` backed by cached `MTLDepthStencilState` objects.

5. **Generic core-shader handling (`MPipeline.java`)**
   - No mod-specific shader names are hardcoded. Unknown custom Forge `ShaderInstance` core shaders resolve generically via `VertexFormat` and common role tokens (`instanced`, `cubes`, `creature`, `mob`, `skinned`) to MetalMC's built-in Metal shaders, with one-time diagnostic logging gated by `shaderDiagLogs`.
   - Raw OpenGL shaders from any mod compile via `GlProgramRuntime` → `GlslToMslTranslator` → Metal.
   - Note: Arbitrary Forge `ShaderInstance` GLSL programs are **not** individually compiled into custom Metal pipelines; only the raw OpenGL path executes custom mod GLSL.

6. **Cross-project Metal 2.4 enhancements**
   - **Display-paced presentation**: uses `presentDrawable:atTime:` when VSync and `framePacing` are enabled, based on `NSScreen.maximumFramesPerSecond` (macOS 12+).
   - **Cross-frame-safe dynamic buffer renaming**: tracks `lastUseFrame` on every GPU draw bind (VBO, IBO, TBO/SSBO, TF output) and renames small (`<= 256 KB`) buffers rewritten while in flight across the 3-frame window (`frameIndex < lastUseFrame + kMaxFramesInFlight`) or when `gpuDirty`.
   - **Chunk build/upload throttling**: `MWorldRenderer` enforces `MetalConfig.chunkUploadBudgetPerFrame` for both normal chunk build scheduling and per-frame `CompileResult` GPU uploads (deferring excess results cleanly and freeing them on reset).
   - **Two-pass AMD FSR 1.0 (EASU + RCAS) & optional post-FX**: pure MSL 2.4 12-tap EASU pass (`fs_blit_fsr_easu`) into an intermediate `RGBA8Unorm` texture when upscaling (`srcW != dstW || srcH != dstH`), followed by AMD FSR 1.0 RCAS (`fs_blit_fsr` / `fs_blit_fsr_blend`) with noise-attenuating lobe limiting and optional subtle vibrance/contrast enhancement.
   - **F3 telemetry**: displays effective hardware profile, render scale, FSR/CAS status, refresh rate, and active depth-stencil format.

## Configuration (`config/metalmc.properties`)

Generated automatically on first launch:

| Key | Default | Description |
|-----|---------|-------------|
| `profile` | `AUTO` | `AUTO`, `INTEL_IGPU`, `AMD_DGPU`, or `APPLE_SILICON` |
| `renderScale` | `1.0` | Internal render scale (`0.25`–`2.0`). Overridable via `-Dmetalmc.renderScale=...` |
| `fsrUpscaling` | `true` | Enable two-pass FSR 1.0 (EASU + RCAS) blit. Overridable via `-Dmetalmc.fsr=true|false` |
| `casSharpness` | `0.45` | RCAS sharpening strength (`0.0`–`1.0`) |
| `framePacing` | `true` | Use `presentDrawable:atTime:` when VSync is active |
| `bufferRenaming` | `true` | Rename small (`<= 256 KB`) dynamic GL buffers rewritten while in flight |
| `subtleEnhancements` | `false` | Optional subtle vibrance/contrast pass. Overridable via `-Dmetalmc.enhancements=true|false` |
| `shaderDiagLogs` | `true` | Log one-time fallback diagnostics for custom modded core shaders |
| `chunkUploadBudgetPerFrame` | `8` | Auto-tuned to `6` (Intel iGPU), `12` (AMD dGPU), or `16` (Apple Silicon) when `profile=AUTO`; enforced by `MWorldRenderer` |

## Optional SPIR-V / SPIRV-Cross Build Flag

`build.gradle` includes an opt-in Gradle property to pull `org.lwjgl:lwjgl-shaderc:3.3.1` and `org.lwjgl:lwjgl-spvc:3.3.1` (plus `natives-macos` for Intel x86_64) without breaking default offline builds:

```bash
./gradlew build -Pmetalmc.enableSpvc=true
```

When using `spvc` at runtime, set `SPVC_COMPILER_OPTION_MSL_VERSION` to `20400` (`Metal 2.4`).

## Explicitly Skipped Features (Hard Platform Boundaries)

- **MetalFX upscaling / frame generation / Metal ray tracing** — requires Apple Silicon and/or Metal 3+ (unavailable on Intel Macs / Metal 2.4).
- **macOS 27 APIs & Java FFM (`java.lang.foreign`)** — requires newer OS / JDK than macOS 12 / Java 17.
- **TBDR tile memory / imageblocks** — Apple Silicon GPU architecture feature, not supported on Intel/AMD GPUs.
- **MC 26.3+ native backend hooks** — Forge 1.20.1 uses Blaze3D/LWJGL GL hooks.
- **`MTLStorageModeShared`-only texture assumptions** — Intel Macs require `MTLStorageModeManaged` with explicit `synchronizeResource:` blits for CPU readback.

## Build & Deployment Reminder

Earlier runtime logs still loaded the stale embedded jar hash **`cb25dcde.jar`**. After pulling these changes, rebuild on macOS (or via `.github/workflows/build.yml`):

```bash
./gradlew build
```

Then remove the old jar from your Minecraft `mods/` directory and copy the freshly built `build/libs/metalmc-1.0.0.jar` in its place.
