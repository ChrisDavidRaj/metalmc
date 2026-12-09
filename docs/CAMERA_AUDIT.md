# MetalMC Camera, Matrix, and Tearing Audit (`docs/CAMERA_AUDIT.md`)

## Baseline (Step 0)
- **JAR SHA-256**: `1b3627a20b058fa64e58380d474ef26db395906b0c258962cf737a7929f6b31a`
- **Launch args**: `--width 925 --height 530 --quickPlaySingleplayer MetalTest`
- **Window / Drawable size**: `925x530` logical, `1850x1060` Retina framebuffer (`renderScale=1.0`)

## Matrix & Uniform Audit (`-Dmetalmc.dumpMatrices=true`)

| Hypothesis | Status | File & Line | Observed Value | Expected Value |
| :--- | :--- | :--- | :--- | :--- |
| **H1**: Terrain uses a different model-view or chunk-offset matrix than sky, or receives identity | **CONFIRMED** (at `yaw=0, pitch=0` in `MetalTest` frame 1500; note: `metal/P1.png` mouse input was not focused) | `MetalBackend.java:257-260`, `run/logs/latest.log:83,86` | `shader=position` (sky): `mv=[0.596,0.802,-0.034,0.000 \| 0.000,0.042,0.999,0.000 \| 0.803,-0.596,0.025,0.000 \| 0.000,0.000,0.000,1.000]`. `shader=rendertype_solid` (terrain): `mv=[1.000,0.000,0.000,0.000 \| 0.000,1.000,0.000,0.000 \| 0.000,0.000,1.000,0.000 \| 0.000,0.000,0.000,1.000]`, `chunk=(-1.15,-5.62,-8.49)` | At `yaw=0, pitch=0`, terrain `modelViewMat` is identity while sky `PoseStack` is rotated by time-of-day. `VertexBufferMixin._drawWithShader` passes `modelView` directly to `MetalBackend.syncUniformsAndState`. |
| **H2**: Matrix layout mismatch (row-major vs column-major, missing/extra transpose) | **REJECTED** | `MetalBackend.java:259-260`, `metalmc_shaders.metal:160-161` | JOML `Matrix4f.get(0, UNIFORM_FLOATS)` writes column-major; Metal `float4x4` is column-major; `u.modelViewMat * float4(worldPos, 1.0)` | Column-major matches Metal `float4x4` with no transpose needed. |
| **H3**: Uniform diff cache compares references or stale values and skips updates | **REJECTED** | `metalmc.mm:1188-1191` | `std::memcmp(&ctx->uniforms, src, sizeof(MetalUniforms)) != 0` compares full byte struct and sets `ctx->uniformsDirty = true` | Byte-exact comparison updates whenever any matrix, `chunkOffset`, or color changes. |
| **H4**: Terrain vertex/chunk offset applied in wrong space, or wrong buffer bound | **REJECTED** | `metalmc_shaders.metal:159-160` | `float3 worldPos = in.position + u.chunkOffset.xyz; float4 viewPos = u.modelViewMat * float4(worldPos, 1.0);` | Matches Vanilla `rendertype_solid.vsh` (`Position + ChunkOffset`, then `ModelViewMat * vec4(pos, 1.0)`). |
| **H5**: Tearing from presentation (command buffer order, `displaySyncEnabled`, `maximumDrawableCount`) | **CONFIRMED** | `metalmc.mm:744` (`displaySyncEnabled = NO`), `metalmc.mm:865,882,885` (`endActiveEncoder` -> `presentDrawable` -> `commit`) | `layer.displaySyncEnabled = NO` (unsynchronized immediate presentation); `maximumDrawableCount` = default (3); command buffer order is `endActiveEncoder` -> `presentDrawable` -> `commit` | `layer.displaySyncEnabled = YES` to eliminate horizontal tearing during camera motion. |
