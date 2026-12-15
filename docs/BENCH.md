# MetalMC 1.0.0 A/B Benchmark (`BENCH.md`)

## Test Environment
- **Host**: MacBook Pro (13-inch, 2017), macOS 12.7.6 (x86_64), Intel Core i5 2.3 GHz, 8 GB RAM, Intel Iris Plus Graphics 640 (1536 MB)
- **Minecraft / Forge**: Minecraft 1.20.1, Forge 47.4.20 (`Forge 1.20.1 Metal`, `-Xmx2G`)
- **World & Camera**: Preloaded `MetalTest` singleplayer world, standing still at spawn (`(-30.85, 68.0, 56.49)`), identical settings
- **Window & Scale**: `925x530` logical (`1850x1060` Retina framebuffer), `renderScale=1.0`
- **Measurement Protocol**: `MetalBenchRecorder` (`-Dmetalmc.benchSeconds=30`), 180-frame post-load warmup excluded, then 30.0s continuous frame-time sampling

## Measured Results (30s Standing Still, Direct Metal 2.4 Refactor)

| Metric | OpenGL 4.1 (`-Dmetalmc.disabled=true`) | Pre-Refactor MetalMC (GL Translation) | Direct Metal 2.4 (`MRenderSystem` + `MAreaBuffer`) | Delta (Direct Metal vs GL) |
| :--- | :---: | :---: | :---: | :---: |
| **Average FPS** | `30.3` | `59.4` | **`98.9`** | **+226.4% (+68.6 FPS)** |
| **1% Low FPS** | `5.8` | `26.0` | **`34.4`** | **+493.1% (5.9×)** |
| **Peak FPS (1st pct)** | `109.3` | `76.3` | **`380.2`** | **+247.8%** |
| **Average Frame Time** | `33.01 ms` | `16.84 ms` | **`10.11 ms`** | **-69.4% (-22.90 ms)** |
| **Frames Rendered (30s)** | `909` | `1782` | **`2967`** | **+2058 frames** |
| **Server TPS** | `20.00` | `20.00` | **`20.00`** | Equal (20.00) |

## Notes
- Direct Metal 2.4 (`MRenderSystem`, `MPipeline`, split `GlobalUniforms`/`DrawUniforms`/`ChunkOffsets`, `MRingBuffer`, `MTexture`/`MTextureSelector`, `MWorldRenderer`/`MChunkArea`/`MAreaBuffer`) beats the `59.4 avg FPS / 26.0 1% low` baseline by **+66.5% avg FPS** and **+32.3% 1% low FPS**.
- Verified with `MTL_DEBUG_LAYER=1`, `MTL_SHADER_VALIDATION=1`, and `-Dmetalmc.strict=true` (`forge_test_runner.py`, `MetalTest`, `1850x1060`, `renderScale=1.0`) — `imm=0`, `Exit code=0`, zero Metal validation warnings, zero unrouted GL calls.
