# MetalMC Architecture Notes (Intel Mac / Metal 2.4 / Forge 1.20.1)

This document summarizes the Metal 2.4 backend fixes, Intel Mac constraints, configuration keys, and optional SPIR-V / SPIRV-Cross integration notes.

## Implemented Metal 2.4 Fixes & Enhancements

1. **OpenGL → Metal NDC depth remap (`GlslToMslTranslator.java`)**
   - Remaps `_gl_out._gl_pos.z = _gl_out._gl_pos.z * 0.5f + _gl_out._gl_pos.w * 0.5f;` at the end of `vs_main` (and before any early `return;`), after Transform Feedback capture so TF records unmodified OpenGL clip-space values.

2. **Transform Feedback multi-buffer & emission order (`GlslReflection.java`, `GlslToMslTranslator.java`, `metalmc.mm`)**
   - Supports up to 4 separate TF output buffers (`GL_SEPARATE_ATTRIBS`) mapped to `[[buffer(28)]]`, `[[buffer(12)]]`, `[[buffer(13)]]`, `[[buffer(14)]]` with `GlTfMeta` at `[[buffer(29)]]`.
   - De-indexes indexed draws (`glDrawElements`) in sequential primitive emission order when TF is active, including `GL_QUADS` and `GL_TRIANGLE_FAN`, `UNSIGNED_BYTE`/`SHORT`/`INT`, and `baseVertex`.

3. **Intel `MTLStorageModeManaged` sync & FBO/readback paths (`metalmc.mm`, `GlMetalBackend.java`, `GlCallsiteDispatch.java`)**
   - Emits `[blit synchronizeResource:srcTex]` before CPU readback (`metalmc_read_fbo_rgba`, `readTargetPixels`, `glReadFboPixels`, `glGetTexImage`) on managed textures.
   - Uses `MTLStorageModePrivate` for depth/stencil textures and guards against `replaceRegion:` uploads onto depth/stencil formats.
   - Implements `glBlitFramebuffer`, `glFramebufferRenderbuffer`, `glBindRenderbuffer`, `glDeleteRenderbuffers`, `glRenderbufferStorage`, `glReadPixels`, `glGetTexImage`, `glCopyTexSubImage2D`, `glClear`, `glClearColor`, `glClearDepth`, and `glClearStencil`.

4. **MRT & Stencil attachments (`metalmc.mm`, `GlMetalBackend.java`, `GlslToMslTranslator.java`)**
   - Supports `colorAttachments[0..7]`, `gl_FragData[0..7]`, and `glDrawBuffers`.
   - Selects `MTLPixelFormatDepth24Unorm_Stencil8` when `[device isDepth24Stencil8PixelFormatSupported]` is true, falling back to `MTLPixelFormatDepth32Float_Stencil8`.
   - Implements `GL_STENCIL_TEST`, `glStencilFunc`, `glStencilOp`, and `glStencilMask` backed by cached `MTLDepthStencilState` objects.

5. **Custom Blaze3D/Forge core shaders (`MPipeline.java`)**
   - Adds fallback heuristics for modded core shaders (e.g., `instanced`, `cubes`, `fauna`, `creature`, `mob`, `skinned`) and one-time diagnostic logging gated by `shaderDiagLogs`.

6. **Cross-project Metal 2.4 enhancements**
   - **Display-paced presentation** (`mcopt`): uses `presentDrawable:atTime:` when VSync and `framePacing` are enabled, based on `NSScreen.maximumFramesPerSecond` (macOS 12+).
   - **Dynamic buffer renaming** (`MetalRender`): renames small (`<= 256 KB`) dynamic GL buffers rewritten while in flight to avoid CPU/GPU hazards.
   - **Spatial upscaling & optional post-FX** (`Pure Metal` / `Ciderlight`): Metal 2.4-safe 4-tap RCAS contrast-adaptive sharpening (`fs_blit_fsr` / `fs_blit_fsr_blend`) plus optional subtle vibrance/contrast enhancement (no MetalFX required).
   - **F3 telemetry** (`MetalMine`): displays effective hardware profile, render scale, FSR/CAS status, refresh rate, and active depth-stencil format.

## Configuration (`config/metalmc.properties`)

Generated automatically on first launch:

| Key | Default | Description |
|-----|---------|-------------|
| `profile` | `AUTO` | `AUTO`, `INTEL_IGPU`, `AMD_DGPU`, or `APPLE_SILICON` |
| `renderScale` | `1.0` | Internal render scale (`0.25`–`2.0`). Overridable via `-Dmetalmc.renderScale=...` |
| `fsrUpscaling` | `true` | Enable RCAS-inspired spatial upscaling blit. Overridable via `-Dmetalmc.fsr=true|false` |
| `casSharpness` | `0.45` | Sharpening strength (`0.0`–`1.0`) |
| `framePacing` | `true` | Use `presentDrawable:atTime:` when VSync is active |
| `bufferRenaming` | `true` | Rename small (`<= 256 KB`) dynamic GL buffers rewritten in flight |
| `subtleEnhancements` | `false` | Optional subtle vibrance/contrast pass. Overridable via `-Dmetalmc.enhancements=true|false` |
| `shaderDiagLogs` | `true` | Log one-time fallback diagnostics for custom modded core shaders |
| `chunkUploadBudgetPerFrame` | `8` | Auto-tuned to `6` (Intel iGPU), `12` (AMD dGPU), or `16` (Apple Silicon) when `profile=AUTO` |

## Optional SPIR-V / SPIRV-Cross Forge Jar-in-Jar Snippet

MetalMC intentionally keeps its default `build.gradle` offline-safe without adding external shader-compiler jars. If you later want to replace or augment `GlslToMslTranslator` with LWJGL's `shaderc` + `spvc` (SPIRV-Cross) targeting MSL 2.4:

```gradle
dependencies {
    def lwjglVersion = "3.3.1"
    def lwjglNatives = "natives-macos" // x86_64 Intel Mac

    implementation "org.lwjgl:lwjgl-shaderc:${lwjglVersion}"
    implementation "org.lwjgl:lwjgl-spvc:${lwjglVersion}"
    runtimeOnly "org.lwjgl:lwjgl-shaderc:${lwjglVersion}:${lwjglNatives}"
    runtimeOnly "org.lwjgl:lwjgl-spvc:${lwjglVersion}:${lwjglNatives}"

    // Optional Forge Jar-in-Jar bundling (only after enabling jarJar in build.gradle):
    jarJar("org.lwjgl:lwjgl-shaderc:${lwjglVersion}") {
        jarJar.ranged(it, "[3.3.1,3.4)")
    }
    jarJar("org.lwjgl:lwjgl-spvc:${lwjglVersion}") {
        jarJar.ranged(it, "[3.3.1,3.4)")
    }
}
```

When compiling via `spvc`, configure `SPVC_COMPILER_OPTION_MSL_VERSION` to `20400` (`Metal 2.4`) and ensure vertex `gl_Position.z` is remapped to `[0, 1]` via `SPVC_COMPILER_OPTION_MSL_ENABLE_POINT_SIZE_BUILTIN` / vertex fixups.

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
