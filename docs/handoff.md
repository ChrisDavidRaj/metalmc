# MetalMC Goal Handoff

## 1. The Goal
Execute the approved MetalMC implementation plan (Phases 0 to 5) in [antigravity/metalmc/](file:///Users/Chris%20David/Library/Application%20Support/minecraft/antigravity/metalmc/) to build, autonomously test via standalone Java 17 + Metal framebuffer PNG captures, optimize, audit, and deploy the full production `metalmc-1.0.0.jar` into `mods/` so Vanilla Forge `1.20.1` runs cleanly on Apple Metal (`macOS 12.7.6 x86_64`, `Intel Iris Plus Graphics 640`).

**Strict Boundaries:**
- Keep all source, native, scripts, temp artifacts, and runtime inside `antigravity/metalmc/`.
- NEVER modify `versions/`.
- Deploy ONLY `metalmc-1.0.0.jar` into `mods/` upon Phase 5 completion.

---

## 2. Current State
- **Phase 0 & Phase 1 (Completed & Verified):**
  - Spec locked at [metalmc_locked.md](file:///Users/Chris%20David/Library/Application%20Support/minecraft/antigravity/metalmc/docs/metalmc_locked.md) (`100/100` audit).
  - Standalone test harness [forge_test_runner.py](file:///Users/Chris%20David/Library/Application%20Support/minecraft/antigravity/metalmc/scripts/forge_test_runner.py) verified running Vanilla Forge `1.20.1` (`47.4.20`) cleanly.
- **Phase 2 (2D Screens — Completed & Visually Verified):**
  - `LoadingOverlay` (Mojang red splash + progress bars) and fade-over-panorama verified via PNG dumps.
  - Clean `TitleScreen` verified visually in [frame_0540_drawable.png](file:///Users/Chris%20David/Library/Application%20Support/minecraft/antigravity/metalmc/temp/frame_0540_drawable.png): cherry blossom panorama, Minecraft Java Edition logo, splash text, and interactive buttons render identically to Vanilla after fixing transparent swapchain compositing (`fs_blit` opaque alpha `1.0` + `CAMetalLayer.opaque = YES`).
- **Phase 3 (3D World Rendering — Verified Running, Refinements Compiled & Ready to Re-Test):**
  - First 3D world capture (`--test-world MetalTest`) succeeded (`Exit code=0`, `24` PNGs including [frame_3155_drawable.png](file:///Users/Chris%20David/Library/Application%20Support/minecraft/antigravity/metalmc/temp/frame_3155_drawable.png)): sky, 3D clouds, lit terrain chunks, cutout dead bushes, player first-person arm, hotbar, and crosshair all rendered on Metal.
  - Visual polish & Phase 4 GPU optimizations have just been edited into [metalmc_shaders.metal](file:///Users/Chris%20David/Library/Application%20Support/minecraft/antigravity/metalmc/src/main/resources/metalmc/shaders/metalmc_shaders.metal) and [metalmc.mm](file:///Users/Chris%20David/Library/Application%20Support/minecraft/antigravity/metalmc/src/main/native/metalmc.mm), and **verified compiled + passing `MTL_DEBUG_LAYER=1 ./build/native/smoke_test`** (`pixel=0,255,0,255`).
  - **Pending:** Rebuild `metalmc-1.0.0.jar` (`./gradlew`) with these latest native + shader edits, run `--test-world MetalTest` PNG visual check to confirm horizon fog line & mipmaps look crisp, then execute Phase 5 plugin audits & deploy `metalmc-1.0.0.jar` to `mods/`.

---

## 3. Active Files
- [metalmc.mm](file:///Users/Chris%20David/Library/Application%20Support/minecraft/antigravity/metalmc/src/main/native/metalmc.mm) — Native Cocoa/Metal backend (PSO cache, encoder state diffing, mipmapped textures, `MTLStorageModePrivate` staged buffers, PNG dump harness).
- [metalmc_shaders.metal](file:///Users/Chris%20David/Library/Application%20Support/minecraft/antigravity/metalmc/src/main/resources/metalmc/shaders/metalmc_shaders.metal) — Unified MSL shaders (`position`, `position_color`, `position_tex`, `position_tex_color`, `terrain`, `entity`, `blit`).
- [MetalBackend.java](file:///Users/Chris%20David/Library/Application%20Support/minecraft/antigravity/metalmc/src/main/java/com/metalmc/backend/MetalBackend.java) — Blaze3D-to-Metal dispatcher, uniform sync, world-load test harness (`worldFramesAfterLoad >= 180`).
- [GlStateManagerMixin.java](file:///Users/Chris%20David/Library/Application%20Support/minecraft/antigravity/metalmc/src/main/java/com/metalmc/mixin/GlStateManagerMixin.java) — GL state & texture upload/param redirection.
- [forge_test_runner.py](file:///Users/Chris%20David/Library/Application%20Support/minecraft/antigravity/metalmc/scripts/forge_test_runner.py) — Headless/standalone Forge `1.20.1` launcher.
- [metalmc_locked.md](file:///Users/Chris%20David/Library/Application%20Support/minecraft/antigravity/metalmc/docs/metalmc_locked.md) — Locked RFC 2119 spec for Phase 5 drift audit.

---

## 4. Changes Made
- **Opaque Swapchain Blit & Layer Fix (`TitleScreen` white background fix):**
  - Updated `fs_blit` in [metalmc_shaders.metal](file:///Users/Chris%20David/Library/Application%20Support/minecraft/antigravity/metalmc/src/main/resources/metalmc/shaders/metalmc_shaders.metal) to output `float4(tex0.sample(samp0, in.uv).rgb, 1.0)`.
  - Set `layer.opaque = YES;` in `metalmc_init` ([metalmc.mm](file:///Users/Chris%20David/Library/Application%20Support/minecraft/antigravity/metalmc/src/main/native/metalmc.mm)) and used `NSBitmapFormatAlphaNonpremultiplied` in `savePendingDump`.
- **Deterministic 3D World Capture Triggers:**
  - Updated `endFrameAndBeginNext()` in [MetalBackend.java](file:///Users/Chris%20David/Library/Application%20Support/minecraft/antigravity/metalmc/src/main/java/com/metalmc/backend/MetalBackend.java) to track `worldFramesAfterLoad` (`mc.level != null && mc.screen == null`) and exit cleanly at `180` in-world frames.
  - Updated `shouldDumpFrame` / `shouldTraceFrame` in [metalmc.mm](file:///Users/Chris%20David/Library/Application%20Support/minecraft/antigravity/metalmc/src/main/native/metalmc.mm) to track `firstWorldDrawFrame` (`diagDrawIndexed > 0`) and capture `+30`, `+90`, `+150`.
- **Phase 3 Visual Fixes & Phase 4 GPU Optimizations (compiled & `smoke_test` passed; awaiting Gradle build + world test run):**
  - Added linear horizon fog in `fs_position` to eliminate the hard sky-disc horizon sliver.
  - Added `uv1` attribute propagation (`vs_entity`) and `Sampler1` overlay blending (`fs_entity`) plus `NO_OVERLAY` `(0, 10)` defaults in `dummyAttrBuffer`.
  - Added `GL_TEXTURE_MAX_LEVEL` (`33085`) tracking + multi-level mipmap allocation/uploads in `texImage2D`, `texSubImage2DPtr`, and `updateTexture`.
  - Pre-cached `MTLFunction` shader handles (`vsFuncs`/`fsFuncs`), added per-encoder GPU state/texture/uniform diffing (`activePso`, `activeDepthState`, `activeCull`, `activePolyUnits`, `activeTexPtrs`, `activeSamps`, `uniformsDirty`), and added `MTLResourceStorageModePrivate` + `MTLBlitCommandEncoder` staging for static buffers `>= 1024` bytes when no render encoder is active.

---

## 5. What Failed + Why *(Ruled Out)*
- **Pure-White `TitleScreen` Background:** *Root cause:* Vanilla `PANORAMA_OVERLAY` draws with `blendFuncSeparate(SRC_ALPHA, ONE_MINUS_SRC_ALPHA, ONE, ZERO)` using alpha `0` in center rows, setting `fbo=1` alpha to `0`. `fs_blit` previously forwarded `tex0.a == 0` into `CAMetalLayer`, causing macOS/PNG compositors to render the transparent swapchain as solid white. *Ruled out:* `CubeMap` or `Blend` RGB math bugs — mid-frame `fbo=1` dumps proved cherry blossom RGB pixels were intact the whole time.
- **Fixed Frame Cutoff Missing 3D Chunks (`frame=1050`):** Spawn chunk generation on dual-core Intel i5 takes >15s while `LevelLoadingScreen` renders at ~60 FPS (`Preparing spawn area: 0%` was reached right at frame 1050). *Fix:* Trigger PNG dumps on `firstWorldDrawFrame` (`diagDrawIndexed > 0`) and exit on `worldFramesAfterLoad >= 180` instead of fixed startup frames.
- **Sandbox Java Execution:** Running `./gradlew` inside the sandbox failed with `Unable to locate a Java Runtime`. Always pass `JAVA_HOME="/Library/Java/JavaVirtualMachines/temurin-17.jdk/Contents/Home"` and `BypassSandbox: true`.

---

## 6. Next Step
1. Build the Forge mod JAR with the already-compiled `libmetalmc.dylib` and updated `metalmc_shaders.metal`:
   `JAVA_HOME="/Library/Java/JavaVirtualMachines/temurin-17.jdk/Contents/Home" ./gradlew --offline -Dnet.minecraftforge.gradle.check.certs=false build` (`BypassSandbox: true`).
2. Clean stale saves (`rm -rf run/saves/MetalTest*`), run `forge_test_runner.py` with `--test-world MetalTest --frames 5000 --timeout 180`, and inspect the new `firstWorldDrawFrame + 150` PNG to confirm horizon fog, mipmaps, and 3D performance.
3. Run Phase 5 verification gates: `spec_engine.py drift`, `ponytail_engine.py audit`, `graphify_engine.py extract`, `skill_engine.py audit`, `subagents_engine.py`, `docx-architect` -> `pdf-toolkit` -> `anydoc` round-trip report, `improve_engine.py`, copy ONLY `build/libs/metalmc-1.0.0.jar` into `/Users/Chris David/Library/Application Support/minecraft/mods/metalmc-1.0.0.jar`, run final verification, and conclude with `<!-- GOAL_COMPLETE -->`.
