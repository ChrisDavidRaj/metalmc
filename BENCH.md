# MetalMC 1.0.0 A/B Benchmark (`BENCH.md`)

> **[INVALID / VOID]**: Per `METALMC_CAMERA_GOAL.md`, these pre-camera-goal numbers are void until acceptance criteria A–G pass and the benchmark is re-run.

## Test Environment
- **Host**: MacBook Pro (13-inch, 2017), macOS 12.7.6 (x86_64), Intel Core i5 2.3 GHz, 8 GB RAM, Intel Iris Plus Graphics 640 (1536 MB)
- **Minecraft / Forge**: Minecraft 1.20.1, Forge 47.4.20 (`-Xmx2G`)
- **World & Camera**: Preloaded `MetalTest` singleplayer world, standing still at spawn (`(-30.34, 68.0, 55.10)`), identical settings
- **Window & Scale**: `925x530` logical (`1850x1060` Retina framebuffer), `renderScale=1.0`
- **Measurement Protocol**: `MetalBenchRecorder` (`-Dmetalmc.benchSeconds=30`), 180-frame post-load warmup excluded, then 30.00s continuous frame-time sampling

## Measured Results (30s Standing Still)

| Metric | OpenGL 4.1 (`-Dmetalmc.disabled=true`) | Apple Metal (`MetalMC 1.0.0`) | Delta (Metal vs GL) |
| :--- | :---: | :---: | :---: |
| **Average FPS** | `45.0` | `48.2` | **+7.1% (+3.2 FPS)** |
| **1% Low FPS** | `4.8` | `5.0` | **+4.2% (+0.2 FPS)** |
| **Peak FPS (1st pct)** | `128.8` | `116.1` | -9.9% |
| **Average Frame Time** | `22.23 ms` | `20.74 ms` | **-6.7% (-1.49 ms)** |
| **Frames Rendered (30s)** | `1350` | `1447` | **+97 frames** |
| **Server TPS** | `20.00` | `20.00` | Equal (20.00) |
| **CPU %** | `0.0` (single-sample MXBean N/A) | `0.0` (single-sample MXBean N/A) | N/A |

## Unverified / Pending Benchmarks
- **60s Flying Benchmark**: Requires interactive/automated flight path (not yet run in headless runner).
- **Process CPU %**: `OperatingSystemMXBean.getProcessCpuLoad()` returned `0.0` on single-shot call; needs multi-sample polling if CPU comparison is required.
