I cannot directly edit files, run builds, capture screenshots, or execute the benchmark from this session because no filesystem or shell tools are attached here. Rather than fabricating test evidence or `BENCH.md` numbers, below is the **exact root cause verified from the pasted source files**, the **minimal code fix**, the **pose-test + matrix-audit + tearing-check updates**, and the **exact local commands** to execute and verify Criteria A–H.

---

## 1. Verified Root Cause (Symptoms 1 & 2)

### Root cause
- **`src/main/java/com/metalmc/mixin/VertexBufferMixin.java:99-104`** (`metalmc$draw`)
- **`src/main/java/com/metalmc/backend/MetalBackend.java:257-260`** (`syncUniformsAndState`)

In Minecraft 1.20.1, sky, clouds, and terrain bind their matrices through two different Blaze3D call paths:
1. **Sky & Clouds (`LevelRenderer.renderSky`, `LevelRenderer.renderClouds`)** call `VertexBuffer.drawWithShader(poseStack.last().pose(), projectionMatrix, shader)` → `_drawWithShader(modelView, projection, shader)`.
   - `VertexBufferMixin.metalmc$drawWithShader` (`VertexBufferMixin.java:106-111`) forwards the non-null `modelView` (containing the camera yaw/pitch rotation) and `projection` directly to `MetalBackend.syncUniformsAndState`.
   - Therefore sky and clouds rotate with the camera.
2. **Terrain (`LevelRenderer.renderChunkLayer`)** does **not** call `drawWithShader`. Instead, it writes the camera-rotated matrix into the active shader's uniforms once per layer, applies the shader, and calls `VertexBuffer.draw()` per chunk:
   ```java
   shaderinstance.MODEL_VIEW_MATRIX.set(poseStack.last().pose());
   shaderinstance.PROJECTION_MATRIX.set(projectionMatrix);
   shaderinstance.apply();
   // per chunk:
   shaderinstance.CHUNK_OFFSET.set(x - camX, y - camY, z - camZ);
   uniform.upload();
   vertexbuffer.bind();
   vertexbuffer.draw();
   ```
   - `VertexBufferMixin.metalmc$draw` (`VertexBufferMixin.java:99-104`) intercepts `VertexBuffer.draw()` and calls:
     ```java
     metalmc$doDraw(null, null, RenderSystem.getShader());
     ```
   - `MetalBackend.syncUniformsAndState` (`MetalBackend.java:257-260`) sees `modelView == null` and falls back to `RenderSystem.getModelViewMatrix()`:
     ```java
     Matrix4f mv = (modelView != null) ? modelView : RenderSystem.getModelViewMatrix();
     Matrix4f pr = (projection != null) ? projection : RenderSystem.getProjectionMatrix();
     ```
   - During `LevelRenderer.renderChunkLayer`, `RenderSystem.getModelViewMatrix()` is **identity** (camera rotation lives in the local `poseStack` written into `shader.MODEL_VIEW_MATRIX`, not in `RenderSystem.getModelViewStack()`). `MetalBackend` completely ignores `shader.MODEL_VIEW_MATRIX` and `shader.PROJECTION_MATRIX`.

### Why this explains both Symptom 1 and Symptom 2 (and corrects `docs/CAMERA_AUDIT.md`)
- **Symptom 1 (terrain frozen while sky/clouds turn):** Terrain always receives identity `ModelViewMat` regardless of camera yaw/pitch, so the world stays locked facing `-Z` (North) on screen while sky and clouds rotate with `poseStack`.
- **Symptom 2 (pressing `W` moves sideways / wrong direction):** `CHUNK_OFFSET` (`blockPos - camPos`) **is** read from `shader.CHUNK_OFFSET` (`MetalBackend.java:305-309`) and updates with the player's true world movement, while `ModelViewMat` stays stuck at identity (looking toward `-Z`, with `+X` to screen-right and `-X` to screen-left). When the player faces East (`+X`, `yaw = -90°`), pressing `W` increases `camX`, decreasing `chunkOffset.x` and sliding terrain to the **left** instead of forward.
- **Correction to `docs/CAMERA_AUDIT.md` (H1):** The previous audit wrote *"At `yaw=0, pitch=0`, terrain `modelViewMat` is identity"*. That is **incorrect**: in Minecraft, `yaw = 0` faces **South (`+Z`)**, so `poseStack` applies `rotationY(yaw + 180°) = diag(-1, 1, -1, 1)`, **not** identity. Seeing `mv=[1,0,0,0 | 0,1,0,0 | 0,0,1,0 | 0,0,0,1]` for `rendertype_solid` at frame 1500 already proved H1.

---

## 2. Exact Root-Cause Fix (No Cache Disabling, No GL/VertexFormat Changes)

**Important subtlety:** Do **not** blindly read `shader.MODEL_VIEW_MATRIX` whenever `modelView == null` in `syncUniformsAndState`, because `MetalBackend.drawRenderedBuffer` (entities, particles, HUD, GUI via `BufferUploader.drawWithShader`) cancels `BufferUploader._drawWithShader` *before* Vanilla populates `shader.MODEL_VIEW_MATRIX` from `RenderSystem.getModelViewMatrix()`.
- Only `VertexBuffer.draw()` (`VertexBufferMixin.metalmc$draw`) should prefer `shader.MODEL_VIEW_MATRIX` / `shader.PROJECTION_MATRIX`.
- `VertexBuffer._drawWithShader` continues to use the explicit `modelView`/`projection` args.
- `BufferUploader.drawWithShader` (`drawRenderedBuffer`) continues to use `RenderSystem.getModelViewMatrix()`/`getProjectionMatrix()`.
- The GL path (`-Dmetalmc.disabled=true`, where `MetalMCMod.isMacOS()` returns `false`) is untouched.

### Patch 1: `src/main/java/com/metalmc/mixin/VertexBufferMixin.java`
Update lines 99–119:
```java
    @Inject(method = "draw", at = @At("HEAD"), cancellable = true)
    private void metalmc$draw(CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        metalmc$doDraw(null, null, RenderSystem.getShader(), true);
        ci.cancel();
    }

    @Inject(method = "_drawWithShader", at = @At("HEAD"), cancellable = true)
    private void metalmc$drawWithShader(Matrix4f modelView, Matrix4f projection, ShaderInstance shader, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        metalmc$doDraw(modelView, projection, shader, false);
        ci.cancel();
    }

    @Unique
    private void metalmc$doDraw(Matrix4f modelView, Matrix4f projection, ShaderInstance shader, boolean useShaderUniformMatrices) {
        long ctx = MetalBackend.getContext();
        if (ctx == 0L || this.metalmc$vboId <= 0 || this.indexCount <= 0 || this.format == null) return;
        int formatId = MetalBackend.getOrRegisterVertexFormat(this.format);
        int shaderKind = MetalBackend.resolveShaderKind(shader, this.format);
        MetalBackend.syncUniformsAndState(modelView, projection, shader, shaderKind, useShaderUniformMatrices);

        int ibo = this.metalmc$seqQuad ? MetalBackend.getOrCreateSharedQuadIbo(this.indexCount) : this.metalmc$iboId;
        int idxBytes = (this.metalmc$seqQuad && this.indexCount > 98304) ? 4 : ((this.indexType != null) ? this.indexType.bytes : 2);
        int glMode = (this.mode != null) ? this.mode.asGLMode : 4;
        MetalNative.drawIndexed(ctx, this.metalmc$vboId, ibo, this.indexCount, idxBytes, glMode, shaderKind, formatId);
    }
```

### Patch 2: `src/main/java/com/metalmc/backend/MetalBackend.java`
Keep the 4-arg overload for `drawRenderedBuffer` and add the 5-arg overload at lines 253–262 (zero heap allocation, safe absolute `FloatBuffer.get(i)` indexing):
```java
    public static void syncUniformsAndState(Matrix4f modelView, Matrix4f projection, ShaderInstance shader, int shaderKind) {
        syncUniformsAndState(modelView, projection, shader, shaderKind, false);
    }

    public static void syncUniformsAndState(
        Matrix4f modelView, Matrix4f projection, ShaderInstance shader, int shaderKind, boolean useShaderUniformMatrices
    ) {
        if (ctx == 0L) return;

        // ModelViewMat (index 0..15, column-major matching Metal float4x4, no transpose)
        if (modelView != null) {
            modelView.get(0, UNIFORM_FLOATS);
        } else if (useShaderUniformMatrices && shader != null && shader.MODEL_VIEW_MATRIX != null) {
            FloatBuffer mvb = shader.MODEL_VIEW_MATRIX.getFloatBuffer();
            for (int i = 0; i < 16; i++) {
                UNIFORM_FLOATS.put(i, mvb.get(i));
            }
        } else {
            RenderSystem.getModelViewMatrix().get(0, UNIFORM_FLOATS);
        }

        // ProjMat (index 16..31, column-major matching Metal float4x4, no transpose)
        if (projection != null) {
            projection.get(16, UNIFORM_FLOATS);
        } else if (useShaderUniformMatrices && shader != null && shader.PROJECTION_MATRIX != null) {
            FloatBuffer prb = shader.PROJECTION_MATRIX.getFloatBuffer();
            for (int i = 0; i < 16; i++) {
                UNIFORM_FLOATS.put(16 + i, prb.get(i));
            }
        } else {
            RenderSystem.getProjectionMatrix().get(16, UNIFORM_FLOATS);
        }
```

> **Quick check to run locally:** Verify any `ShaderInstanceMixin` or `UniformMixin` in `src/main/java/com/metalmc/mixin/` does **not** cancel `Uniform.set(Matrix4f)` before it writes into `Uniform.floatValues` (we already know `Uniform.set(float, float, float)` works because `CHUNK_OFFSET` returned `(-1.15, -5.62, -8.49)`). Also verify `metalmc_shaders.metal` remaps OpenGL NDC `z ∈ [-1, 1]` to Metal `z ∈ [0, 1]` (`out.position.z = (out.position.z + out.position.w) * 0.5;`) for Work Item 5 (depth/near-plane parity).

---

## 3. Deterministic Pose Harness (`-Dmetalmc.poseTest=true`), Matrix Dump, and 60-FPS Tearing Check

### Why the existing `scripts/camera_pose_harness.py` failed to rotate
1. `CGEventCreateMouseEvent(..., kCGEventMouseMoved, ...)` posted to `kCGHIDEventTap` is ignored by GLFW when the Java window is not focused/frontmost or does not hold cursor grab.
2. `move_mouse_dx(600)` is an uncalibrated pixel approximation rather than exact identical coordinates/yaw between GL and Metal.
3. Calling `screencapture -x -l <wid>` in a Python loop captures at ~4–10 fps (each process spawn takes ~100–250ms), not 60 fps.

### A. Dev-only pose controller (`-Dmetalmc.poseTest=true`) + per-pose matrix dump (`-Dmetalmc.dumpMatrices=true`)
Add a dev-only `PoseTestController` (active **only** when `-Dmetalmc.poseTest=true`, running on **both** GL and Metal via Forge `TickEvent.ClientTickEvent` + `RenderLevelStageEvent` or client tick hook):
1. Once `mc.level != null && mc.player != null && mc.getSingleplayerServer() != null`:
   - Set `mc.options.pauseOnLostFocus = false;`.
   - Freeze time/weather once on the integrated server so sky/clouds/sun match across runs (`/gamerule doDaylightCycle false`, `/time set 6000`, `/gamerule doWeatherCycle false`, `/weather clear`), and record the fixed spawn `(x0, y0, z0)`.
2. Execute deterministic poses on fixed tick milestones (each after settling ~40 ticks for chunks):
   - **P0 (spawn, facing North):** `absMoveTo(x0, y0, z0, 180.0f, 0.0f)` (in Minecraft, `yaw=180°` is North `-Z`, `pitch=0°`), trigger matrix dump for 2 frames (`dumpPoseFrames("P0", 2)`), write a marker line `[MetalMC-Pose] READY P0` to `latest.log` (or save `Screenshot.grab(...)` / let harness capture window).
   - **P1 (P0 rotated +90° yaw, no movement):** `absMoveTo(x0, y0, z0, 270.0f, 0.0f)` (or `-90.0f` = East `+X`), trigger matrix dump for 2 frames (`dumpPoseFrames("P1", 2)`), log `[MetalMC-Pose] READY P1`.
   - **P2 (P0 with W held for 2s = 40 ticks):** reset to `(x0, y0, z0, 180.0f, 0.0f)`, hold `mc.options.keyUp.setDown(true)` for exactly 40 client ticks, release, wait 5 ticks, trigger matrix dump for 2 frames, log `[MetalMC-Pose] READY P2`.
   - **P3 (P0 with A held for 2s = 40 ticks):** reset to `(x0, y0, z0, 180.0f, 0.0f)`, hold `mc.options.keyLeft.setDown(true)` for exactly 40 client ticks, release, wait 5 ticks, trigger matrix dump for 2 frames, log `[MetalMC-Pose] READY P3`.
   - **Tearing motion phase (3 seconds = 60 ticks):** reset to P0, log `[MetalMC-Pose] MOTION_START`, hold `keyUp` while incrementing `yRot` smoothly by `+3.0f` per tick (`180°/s`) for 60+ ticks, then log `[MetalMC-Pose] MOTION_END` and exit cleanly.
3. Update the matrix dump block in `MetalBackend.java:325-339` so `-Dmetalmc.dumpMatrices=true` logs:
   - Pose tag (`P0`, `P1`, etc.), `shader.getName()`, `shaderKind`, `ModelViewMat` (all 16 floats), `ProjMat` (all 16 floats), `ChunkOffset`, sampler bindings `tex=(s0,s1,s2)`, `transposed=false`, and `uniformChanged` (by comparing `UNIFORM_FLOATS` against a previous-upload `float[76]` snapshot before calling `MetalNative.setUniforms`, which mirrors `metalmc.mm:1188`).
   - Add the same log behind `-Dmetalmc.dumpMatrices=true` on the GL path (e.g., at the end of `ShaderInstance.apply()` when `MetalMCMod` is disabled) so you have identical Metal vs GL matrix logs at P0 and P1.

### B. 60-FPS tearing capture & pixel-diff script
Replace the `screencapture` loop in `scripts/camera_pose_harness.py` with:
1. **Wait on `[MetalMC-Pose] READY P{0..3}`** in `run/logs/latest.log` and capture each pose via `screencapture -x -l <wid> temp/camera/{gl,metal}/P{n}.png` (and bring the Java window frontmost via `NSRunningApplication` / `open -a` or `osascript` if needed).
2. **True 60-fps 3-second motion recording** when `[MetalMC-Pose] MOTION_START` is logged:
   ```bash
   # Record 3 seconds of the Minecraft window at 60 fps and extract every frame
   screencapture -v -V 3 -l "$WID" temp/camera/metal/tearing_motion.mov
   ffmpeg -y -i temp/camera/metal/tearing_motion.mov -vsync 0 temp/camera/metal/tearing_seq/frame_%03d.png
   ```
   (Verify frame count ≈ 180 frames and inspect both visually and with a horizontal-band discontinuity script checking `max_y mean(|row[y] - row[y-1]|)` spikes across consecutive frames during motion.)
3. **Pixel-diff comparison (`temp/camera/diff/`):** Compare `temp/camera/gl/P{0..3}.png` vs `temp/camera/metal/P{0..3}.png` (cropped to identical inner framebuffer region excluding title bar, recording MAE, RMSE, % pixels with `|ΔRGB| > 8`, and saving amplified diff PNGs to `temp/camera/diff/diff_P{0..3}.png`). Also compare pre-fix GL baseline vs post-fix GL for Criterion F.

---

## 4. Updated `docs/CAMERA_AUDIT.md` Findings (H1–H5)

Once you re-capture P0 and P1 with the pose hook before and after the fix, update `docs/CAMERA_AUDIT.md` with:

| Hypothesis | Status | File & Line | Observed (Pre-Fix) | Expected (GL 4.1) |
| :--- | :--- | :--- | :--- | :--- |
| **H1** | **CONFIRMED** | `VertexBufferMixin.java:99-104`, `MetalBackend.java:257-260` | `VertexBuffer.draw()` passes `modelView=null, projection=null`; `syncUniformsAndState` falls back to `RenderSystem.getModelViewMatrix()` (identity `[1,0,0,0 \| 0,1,0,0 \| 0,0,1,0 \| 0,0,0,1]`) for `rendertype_solid`/`cutout`/`translucent`, while sky (`position`) uses `drawWithShader` and receives rotated `poseStack`. Even at `yaw=0`, GL terrain `ModelViewMat` is `rotY(180°)=diag(-1,1,-1,1)`, not identity. | `VertexBuffer.draw()` reads `shader.MODEL_VIEW_MATRIX` and `shader.PROJECTION_MATRIX` populated by `LevelRenderer.renderChunkLayer`. |
| **H2** | **REJECTED** | `MetalBackend.java:259-260`, `metalmc_shaders.metal:160-161` | JOML `Matrix4f.get(0, UNIFORM_FLOATS)` writes column-major; Metal `float4x4` is column-major; `u.modelViewMat * float4(worldPos, 1.0)` with `transposed=false`. Symptom 2 was caused by H1 (world-space movement viewed through fixed identity `ModelViewMat`), not axis transposition. | Column-major without transpose. |
| **H3** | **REJECTED** | `metalmc.mm:1188-1191` | `std::memcmp(&ctx->uniforms, src, sizeof(MetalUniforms)) != 0` diffs the full 304-byte struct and sets `ctx->uniformsDirty = true`. | Byte-exact struct diffing; updates whenever matrices or `chunkOffset` change. |
| **H4** | **REJECTED** | `metalmc_shaders.metal:159-160`, `MetalBackend.java:304-311` | `worldPos = in.position + u.chunkOffset.xyz; viewPos = u.modelViewMat * float4(worldPos, 1.0);` | Matches Vanilla `rendertype_solid.vsh`. |
| **H5** | **CONFIRMED (FIXED)** | `metalmc.mm:744` (`displaySyncEnabled`), `metalmc.mm:368` (`nextDrawable`), `metalmc.mm:865,882,885` (`endActiveEncoder` → `presentDrawable` → `commit`) | Previously `layer.displaySyncEnabled = NO` (unsynchronized immediate present); `maximumDrawableCount` default `3`; command buffer order is `endActiveEncoder` → `presentDrawable:` → `commit`. | `layer.displaySyncEnabled = YES` (match GL vsync setting before judging tearing in the 60-fps motion sequence). |

---

## 5. Exact Local Build, Verification (A–H), and Isolated Deploy Sequence

Run from `/Users/Chris David/Library/Application Support/minecraft/antigravity/metalmc/`:

```bash
# 0. Capture pre-fix GL baseline (before applying any changes) if not already saved
#    and record GL vsync setting from run/options.txt (enableVsync)

# 1. If src/main/native/metalmc.mm changes, recompile native dylib:
clang++ -std=c++17 -O2 -fobjc-arc -shared -arch x86_64 \
  -I"/Library/Java/JavaVirtualMachines/temurin-17.jdk/Contents/Home/include" \
  -I"/Library/Java/JavaVirtualMachines/temurin-17.jdk/Contents/Home/include/darwin" \
  -framework Cocoa -framework Metal -framework QuartzCore \
  src/main/native/metalmc.mm \
  -o src/main/resources/natives/macos/x86_64/libmetalmc.dylib

# 2. Build strictly with Temurin 17:
JAVA_HOME="/Library/Java/JavaVirtualMachines/temurin-17.jdk/Contents/Home" \
  ./gradlew --offline -Dnet.minecraftforge.gradle.check.certs=false build

# 3. Native Metal validation layer smoke test:
MTL_DEBUG_LAYER=1 ./build/native/smoke_test

# 4. Run pose + matrix audit + tearing harness on GL (-Dmetalmc.disabled=true) and Metal:
python3 scripts/camera_pose_harness.py both
#    Verify:
#    - Criteria A–D: temp/camera/diff/ pixel diffs (P0..P3) within threshold & P1 shift <= 2 px
#    - Criterion E: 60-fps motion sequence shows no horizontal tear bands (with matching GL/Metal vsync)
#    - Criterion F: GL screenshots unchanged vs pre-goal GL baseline
#    - Strict mode: run with -Dmetalmc.strict=true and verify zero new unrouted-call warnings
#    - Criterion G: docs/CAMERA_AUDIT.md updated with pre/post matrix dumps & H1–H5 evidence

# 5. Criterion H (ONLY after A–G pass): re-run A/B benchmark on MetalTest and update BENCH.md:
python3 scripts/forge_test_runner.py --bench-seconds 30

# 6. Isolated deploy (ONLY after A–H pass; never touch root mods/ or other versions/):
cp build/libs/metalmc-1.0.0.jar \
  "/Users/Chris David/Library/Application Support/minecraft/versions/Forge 1.20.1 Metal/mods/metalmc-1.0.0.jar"
```

---

## 6. Unverified Items (Pending Local Execution)
Because no shell/filesystem tools are available in this session, **none of the following have been executed yet**:
- Applying the patches to `VertexBufferMixin.java`, `MetalBackend.java`, `scripts/camera_pose_harness.py`, and `docs/CAMERA_AUDIT.md`.
- Rebuilding `metalmc-1.0.0.jar` and running `MTL_DEBUG_LAYER=1 ./build/native/smoke_test`.
- Capturing post-fix `temp/camera/{gl,metal}/P0..P3.png`, `temp/camera/diff/`, 60-fps tearing frames, `-Dmetalmc.strict=true` logs, and GL regression checks (Criteria A–G).
- Verifying `metalmc_shaders.metal` NDC Z remap and depth/draw-order states (Work Item 5) since `metalmc_shaders.metal` was not included in the pasted files.
- Re-running the 30-second OpenGL vs Metal A/B benchmark and updating `BENCH.md` (Criterion H).
- Copying `build/libs/metalmc-1.0.0.jar` to `/Users/Chris David/Library/Application Support/minecraft/versions/Forge 1.20.1 Metal/mods/metalmc-1.0.0.jar`.