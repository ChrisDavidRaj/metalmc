# Concept Brief: MetalMC — Apple Metal Rendering Backend Mod for Vanilla Minecraft 1.20.1 Forge

> **Status**: READY FOR SPEC DRAFT  
> **Methodology**: Spec-Driven Development (SDD) / Elephant-Goldfish Model + Ponytail v5 (full)  
> **Generated**: 2026-12-08T11:17:00+0530  

---

## 1. Core Problem & User Objective
* **Problem Statement**: On macOS Monterey 12.7.6 (2017 MacBook Pro 13-inch, Dual-Core Intel i5, 8 GB RAM, Intel Iris Plus Graphics 640), Minecraft 1.20.1 falls back to Apple's deprecated OpenGL 4.1 (`INTEL-18.8.16`), yielding ~30 FPS vs ~120 FPS on native Windows OpenGL 4.6 on identical hardware.
* **Primary Objective**: Build **MetalMC**, a Forge 1.20.1 (`47.4.0`, Mixin `0.8.5`, Java 17) client-side mod that replaces Minecraft's Blaze3D OpenGL backend with native **Apple Metal** (`MTLDevice`, `CAMetalLayer`, `MTLRenderCommandEncoder`, Metal Shading Language `.metal` shaders) via a bundled `x86_64` Objective-C++ JNI library (`libmetalmc.dylib`), packaged into a standalone mod `.jar` in `mods/`.
* **Target Audience / Caller**: Vanilla Minecraft 1.20.1 (Forge client) running on macOS `x86_64`.

---

## 2. Non-Goals (Strict Scope Boundaries)
* **OUT OF SCOPE (v1)**: Third-party rendering mods (Embeddium, Iris/Oculus, OptiFine, *Book of Dragons* / FaunaEngine compatibility). Vanilla 1.20.1 comes first.
* **OUT OF SCOPE (v1)**: Custom GLSL-to-MSL runtime shader compiler/transpiler (use Ponytail Rung 1/3: ship curated `.metal` shaders covering Minecraft 1.20.1's core Blaze3D vertex formats and render types, with a generic fallback shader).
* **OUT OF SCOPE (v1)**: Modifying `/Users/Chris David/Library/Application Support/minecraft/versions/` or launcher configs. All dev work stays strictly inside `antigravity/metalmc/`, and only the built `.jar` is placed into `mods/`.

---

## 3. Hard Technical Constraints
* **Compute & Hardware Profile**: MacBook Pro 2017 Dual-Core Intel Core i5 2.3 GHz, 8 GB LPDDR3 unified RAM, Intel Iris Plus Graphics 640 (Metal family macOS 2 / GPUFamilyMac2), macOS Monterey 12.7.6 (`x86_64`).
* **Build Toolchain**: Eclipse Adoptium OpenJDK `17.0.19` (`/Library/Java/JavaVirtualMachines/temurin-17.jdk/Contents/Home`), ForgeGradle 6 (`1.20.1-47.4.0`, official mappings), Apple `clang++` `14.0.0` (`-std=c++17 -ObjC++ -framework Metal -framework QuartzCore -framework Cocoa`).
* **Forge Early Window Constraint**: `ImmediateWindowHandler.setupMinecraftWindow` creates an OpenGL GLFW window before Mixins run if `earlyWindowControl` is enabled. `WindowMixin` MUST detect `GLFW_OPENGL_API` on the returned handle, destroy the OpenGL window, and recreate a clean `GLFW_NO_API` GLFW window before binding callbacks and attaching `CAMetalLayer`.
* **No Unsatisfied GL Calls**: Once `GL.createCapabilities()` is bypassed, ANY un-intercepted `GL11`/`GL15`/`GL20`/`GL30` call will crash LWJGL (`No GLContext current`). Every active Blaze3D GL surface (`Window`, `GLX`, `GlStateManager`, `BufferUploader`, `VertexBuffer`, `ShaderInstance`, `RenderTarget`, `NativeImage`, `TextureUtil`) MUST be intercepted or cleanly routed to `MetalBackend`.

---

## 4. Key Failure Modes & Edge Boundaries
* **Missing Native `.dylib` or Non-macOS Host**: Extract `libmetalmc.dylib` from mod JAR resources to a deterministic temp/cache path (`metalmc-natives/`) and verify load before `Window.<init>`. Fail fast with a clear diagnostic message if Metal device creation fails.
* **Window Resize / Retina Scaling**: Cocoa `CAMetalLayer.drawableSize` MUST stay synchronized with `Window.onFramebufferResize` (`framebufferWidth x framebufferHeight`) and `contentsScale`.
* **Buffer Overruns / Per-Frame Ring Overflow**: Dynamic `BufferBuilder` draws MUST use triple-buffered ring `MTLBuffer`s with semaphore synchronization (`dispatch_semaphore_t` of 3 in-flight frames) so GPU reads never race CPU writes.
* **Unmapped Shaders / Vertex Formats**: If a draw uses an unknown `ShaderInstance` name, fall back gracefully to a matching `VertexFormat`-keyed `.metal` pipeline (`Position`, `PositionColor`, `PositionTex`, `PositionColorTex`, `PositionTexColorNormal`, `Block`, `NewEntity`, `Particle`).

---

## 5. Next Step Gate
- [x] Brief populated from verified `javap` inspection of `forge-1.20.1-47.4.0_mapped_official_1.20.1.jar`.
- [ ] Execute `spec_engine.py draft` → `review` → `resolve` to lock `metalmc_spec.md` before writing code.
