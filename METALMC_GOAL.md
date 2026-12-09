# GOAL: MetalMC 1.0.0 runs a stable session and beats GL 4.1 on measured numbers

## Status
- Metal device init: OK (Intel Iris Plus Graphics 640)
- Title screen, world load, spawn, and first 3D draws: OK
- Blocker: client crash ~50 s into play, render thread, `No GLCapabilities instance set for the current thread`
- Performance: unmeasured with the Metal backend. The GL baseline is peak 35 FPS, 1% low 6.

## Root cause (confirmed from crash-2026-12-09_00.33.25-client.txt)
- Path: `Minecraft.runTick` → `TimerQuery.getInstance()` → `TimerQueryLazyLoader.<clinit>` → `GL.getCapabilities()`
- Vanilla queries GL timer-query capabilities on the render thread. MetalMC bypasses `GL.createCapabilities()`, so LWJGL has no context and throws.
- The class initializer fails once. Every later access throws `NoClassDefFoundError`.
- This is one missed GL call site. The brief already says every GL surface must be intercepted (section 3, "No Unsatisfied GL Calls"). That is the rule that failed here.

## Other observations (not the crash)
- Framebuffer grew from 1850x1060 at init to 3360x2044 by frame 900, about 3.6x the pixels. Find the cause before any benchmark. This is a fillrate confound.
- Integrated server logged "Can't keep up … 289 ticks behind" during chunk generation on a dual-core. Benchmarks must use a preloaded world, or server lag will be counted as render cost.
- Metal diag: about 41 frames/s measured during load (frame 3600 → 5700 over ~51 s). Rough only, since the server was stalling.
- `401 /player/attributes` from TLauncher auth is unrelated to rendering.
- TLSkinCape is flagged "(incompatible)" in data packs. Test with it disabled once to rule it out.

## Acceptance criteria
1. No `No GLCapabilities`, `NoClassDefFoundError`, or unhandled GL exception in `logs/latest.log` across a 30-minute session.
2. Session covers: title screen, world load, walking and flying (chunk streaming), block place and break, inventory open/close, F3, window resize, fullscreen toggle, pause/unpause, exit to title and re-enter the world, F3+T reload, Nether and End.
3. Visual parity checklist with screenshots: fog, water and glass transparency, entity hurt flash, glint, lightning, beacon beam, clouds, sky, held item, HUD. Each marked OK, MISSING, or WRONG.
4. Benchmark on the same preloaded world, spot, facing, render distance, window size, Fancy/Fast setting, for both backends: avg FPS, 1% low, peak, server TPS, Activity Monitor CPU per core. Standing still 60 s, then flying a straight line 60 s. Results go in `BENCH.md`.
5. The Metal result is reported honestly, even if it is worse than GL.

## Work items (in order)
1. **Close the TimerQuery crash.** Mixin into `com.mojang.blaze3d.systems.TimerQuery` (official mappings, verify with `javap`) so `getInstance()` returns empty on the Metal backend. Add a regression test that boots the client headless to the title screen and checks the log.
2. **Sweep for other GL call sites.** Grep the mapped Minecraft 1.20.1 jar for `GL.getCapabilities`, `GL.createCapabilities`, and every `GL11`, `GL13`, `GL15`, `GL20`, `GL30`, `GL32`, `GL42`, `GL43`, and `GL45` call. Build a table: call site, route (Metal implementation, safe no-op, or throw), status. Fix every "unrouted" entry before running the soak.
3. **Add a loud guard, not a silent one.** A dev-mode flag (`metalmc.strict=true`) that logs once per unique call site when an unrouted GL call reaches the LWJGL stub. Use it to find leftovers during testing. Default off in release.
4. **Fix drawable sizing.** Find why the drawable changes from 1850x1060 to 3360x2044. Keep `CAMetalLayer.drawableSize` and `contentsScale` in sync with `Window` framebuffer size. Add a `renderScale` option (default 1.0).
5. **Run the soak test** (criteria 1 and 2) and fix crashes as they appear.
6. **Run the visual parity checklist** (criterion 3). Anything MISSING gets a line in `KNOWN_GAPS.md`.
7. **Benchmark** (criterion 4). Run GL first, then Metal, with the same steps. Note the render scale used.

## Constraints
- Work only in `antigravity/metalmc/`. Copy the built jar into `mods/`, and don't edit the Minecraft folder otherwise.
- Build with Temurin 17 and ForgeGradle 6. The client runs on Java 21 under TLauncher, but the mod itself compiles for 17.
- Do not claim a performance win without the numbers in `BENCH.md`.
- Do not change the `Window` early-window approach without a log proving it is needed.

## Non-goals
- Shaders outside the curated set (no GLSL to MSL transpiler)
- Embeddium, Iris, OptiFine compatibility
- Apple Silicon or x86 Mac support beyond what this Intel machine can test

## Evidence
- `crash-reports/crash-2026-12-09_00.33.25-client.txt`
- `logs/latest.log` (Metal diag lines `[MetalMC-Diag]`)
- `BENCH.md` (to be created)
- `KNOWN_GAPS.md` (to be created)

## Stop and report if
- The TimerQuery mixin does not stop the crash. Report the next stack trace before changing anything else.
- Metal average FPS is below GL average FPS at the same settings. Report it, then profile before any further feature work.
