**METALMC 1.0.0 — APPLE METAL RENDERING BACKEND FOR VANILLA FORGE 1.20.1**

*Production Engineering, Root-Cause Diagnostics & Multi-Stage Verification Report*

# 1. Executive Architecture

MetalMC (metalmc-1.0.0.jar) replaces legacy macOS OpenGL 4.1 calls inside Minecraft Forge 1.20.1 (Blaze3D) with an in-process Objective-C++/Apple Metal backend (libmetalmc.dylib) attached directly to the GLFW Cocoa NSWindow via CAMetalLayer. All rendering commands—FBO targets, dynamic UI/font quads, terrain chunk VertexBuffers, entities, sky/fog passes, and opaque swapchain blits—execute through Metal 2.4 on x86_64 macOS 12.7.6 (Intel Iris Plus Graphics 640, 8 GB RAM).

# 2. Key Engineering Root Causes Resolved

**Texture Namespace Isolation:** Separated native FBO color texture IDs (nextTexId = 100000) from Java synthetic texture IDs (NEXT_SYNTH_TEX = 1), preventing MainRenderTarget from colliding with Mojang/Panorama assets.

**Shader Texture Propagation:** Bound Sampler0..Sampler2 explicitly inside MetalBackend.syncUniformsAndState because Blaze3D _drawWithShader Mixin interception bypasses ShaderInstance.apply().

**Opaque Swapchain Compositing:** Updated fs_blit to emit alpha = 1.0 and configured CAMetalLayer.opaque = YES so defaultBlendFunc() (dstAlpha = GL_ZERO) passes such as PANORAMA_OVERLAY never leave the swapchain transparent.

**Horizon Linear Fog & Entity Overlay:** Added linear fog blending in fs_position to eliminate the sky-disc horizon seam, and added uv1 Sampler1 overlay blending in vs_entity/fs_entity plus NO_OVERLAY dummy attribute defaults.

**Mipmapped Atlases & GPU Memory Optimizations:** Supported GL_TEXTURE_MAX_LEVEL (33085) mipmap chains for block atlases, pre-cached MTLFunction handles, implemented per-encoder state/uniform/texture diffing, and staged >= 1 KB static buffers into MTLResourceStorageModePrivate via MTLBlitCommandEncoder.

# 3. Verification Matrix & Metrics

| **Verification Stage** | **Tool / Harness** | **Observed Scope** | **Outcome** |
| --- | --- | --- | --- |
| Native & Metal Validation | MTL_DEBUG_LAYER=1 ./build/native/smoke_test | Offscreen FBO + shader + blit readback | PASSED (pixel=0,255,0,255) |
| 2D Boot & TitleScreen | forge_test_runner.py (--frames 560) | Mojang splash fade + Panorama + Title UI | PASSED (frame_0540_drawable.png) |
| 3D World Render (Unpaused) | forge_test_runner.py (--test-world MetalTest) | Sky, clouds, savanna terrain, cutout grass/trees, arm, HUD | PASSED (Exit code=0, 26 PNGs) |
| Spec & Code Quality Audits | spec_engine.py + ponytail_engine.py | 14 Java files (1790 LOC), 0 shortcut debt | 94.4% drift concordance (2 C++ fields), 0 debt |
| Knowledge Graph & Plugin Health | graphify_engine.py + skill_engine.py | 460 AST nodes, 1195 edges; 21/21 plugins | PASSED (100% plugin health) |

# 4. Visual Capture Evidence

***Figure 1: Mojang LoadingOverlay fading cleanly over Cherry Blossom Panorama (frame 430).***

***Figure 2: Clean Vanilla Forge 1.20.1 TitleScreen on Apple Metal (frame 540).***

***Figure 3: Unpaused 3D Savanna World showing smooth horizon fog, cutout grass/leaves, acacia trunks, clouds, arm, hotbar, and toast (frame 3529).***
