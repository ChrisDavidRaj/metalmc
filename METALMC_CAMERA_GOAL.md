# GOAL: Metal terrain follows the camera correctly, matches GL, and does not tear

## Why this goal exists
The Metal backend runs, but the rendered scene is wrong. Any FPS comparison against GL is invalid until the image is correct. BENCH.md and the +7% result must be treated as void until this goal is complete, and the benchmark must be re-run afterward.

## Reported symptoms (user, Metal build, same jar)
1. Turning the camera: sky and clouds move with the view, terrain stays fixed to the screen.
2. Pressing W moves the player to the left instead of forward.
3. Screen tearing while moving.

These are user observations. They are not yet reproduced in captured frames by an agent. Reproduce them first.

## Reference
GL 4.1 on the same build (`-Dmetalmc.disabled=true`) is the ground truth for correct output. Every acceptance check compares Metal to GL at identical camera poses.

## Hypotheses (unverified, test them, do not assume)
- H1: Terrain uses a different model-view or chunk-offset matrix than sky, or receives identity, so it ignores camera rotation.
- H2: Matrix layout mismatch (row-major vs column-major, or a missing/extra transpose) on one or more uniforms. Forward/strafe axes swapped would fit symptom 2.
- H3: Uniform diff cache compares references or stale values and skips updates for terrain pipelines.
- H4: Terrain vertex/chunk offset applied in the wrong space, or wrong buffer bound per draw.
- H5: Tearing from presentation: command buffer not committed/waited before present, wrong display-sync or drawable count, or the blit not synchronized with the frame.

## Step 0: Freeze the baseline
- Record the current jar hash, the Minecraft/Forge launch args, and the window/drawable size.
- Do not change code until the reproduction in work item 1 is captured and saved.

## Work items (in order)

### 1. Reproduction harness
- Add or extend a scripted camera-pose sequence so the same poses run on GL and Metal. Use `/tp` and rotation with fixed coordinates, or a dev-only pose file. Check first whether `scripts/forge_test_runner.py` already supports poses; extend it if not.
- Poses (same world, same spot, same settings):
  - P0: spawn, facing north
  - P1: P0 rotated 90 degrees yaw, no movement
  - P2: P0 with W held for 2 seconds
  - P3: P0 with A held for 2 seconds
- Capture a screenshot at each pose on GL and Metal. Save to `temp/camera/{gl,metal}/P{n}.png`.
- Also save a 3-second, 60-fps sequence of frames while turning and while walking, for the tearing check.

### 2. Matrix and uniform audit
- Add a dev-only dump (behind `-Dmetalmc.dumpMatrices=true`) that logs, for the first N frames of each pose:
  - ModelViewMat, ProjMat, ChunkOffset (if used), and the sampler bindings
  - Per pipeline: sky, clouds, terrain (solid, cutout, translucent), entities, HUD
  - Whether each uniform was uploaded or skipped by the diff cache
  - Whether each matrix was transposed before upload
- Compare terrain against sky element by element. Compare Metal against GL for the same pose.
- Write findings to `docs/CAMERA_AUDIT.md`. Each finding needs file, line, observed value, and expected value.
- Confirm or reject H1 through H4 with evidence. Mark rejected hypotheses as rejected.

### 3. Fix the root cause
- Fix the cause identified in work item 2. Do not work around it (for example, do not force identity matrices, do not disable the cache globally without showing why it is wrong).
- If the fix touches shared code, verify the GL path is unchanged (see work item 6).

### 4. Tearing
- Record the command buffer order in the native layer: encode, commit, present, and wait. Confirm the present happens after the frame is committed.
- Record the CAMetalLayer settings: `displaySyncEnabled`, `maximumDrawableCount`, and the drawable acquisition point.
- Record the GL run's vsync state too. Compare like with like. If GL has vsync off, set Metal to match before judging tearing.
- Verify with the frame sequence from work item 1. Tearing is a visible band across the frame during motion. Check it in the captured frames, not only in the log.

### 5. Draw order and depth
- Confirm sky, clouds, terrain, and translucent passes have correct depth func, depth write, and clear state. Compare to GL.
- Confirm translucent terrain (water, glass) still sorts after opaque terrain.

### 6. Regression
- GL run with `-Dmetalmc.disabled=true` must show the same screenshots as before any change in this goal (pixel diff below threshold).
- Strict mode (`-Dmetalmc.strict=true`) must show no new unrouted-call warnings.

## Acceptance criteria
A. P1 (turn 90 degrees): terrain edges and block positions in Metal match GL within 2 pixels of shift at the same pose.
B. P2 (walk forward): block faces move toward the view center on Metal, the same direction as GL. Pixel diff vs GL under the defined threshold (state the threshold and metric in the report).
C. P3 (strafe A): movement direction matches GL.
D. Sky, clouds, terrain, entities, and HUD all match GL at P0 through P3 under the same threshold.
E. Tearing: no visible horizontal tear band in the 60-fps sequence during turning and walking. Report what was checked and how.
F. GL regression: screenshots unchanged from the pre-goal baseline.
G. `docs/CAMERA_AUDIT.md` exists and marks H1 through H5 as confirmed or rejected, with evidence.
H. BENCH.md is re-run only after A through G pass. Old BENCH.md numbers are marked invalid.

## Constraints
- Work only in `antigravity/metalmc/`. Copy the built jar into `mods/` only at the end of a passing run.
- Build with Temurin 17 and ForgeGradle 6.
- No new features, no performance work, no benchmark claims in this goal.
- Do not mark the goal complete unless every acceptance criterion A through H is verified with saved evidence.

## Stop and report if
- Matrices match GL but terrain still does not move correctly. Report the next evidence needed (vertex data, buffer binding, or shader) and stop.
- The fix would change the vertex format contract or the GL path behavior. Stop and show the diff first.
- Screenshots cannot be captured on Metal in the harness. Report the capture failure and do not substitute screenshots from another backend.

## Evidence to produce
- `temp/camera/gl/P0..P3.png` and `temp/camera/metal/P0..P3.png`
- `temp/camera/diff/` with pixel-diff results and threshold
- `docs/CAMERA_AUDIT.md`
- Native command-buffer and layer settings, copied from source with file and line
- Frame sequence for tearing check
- Final `logs/latest.log` excerpts for each run, including the backend line and drawable size
