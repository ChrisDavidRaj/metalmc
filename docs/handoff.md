# Session Handoff — MetalMC Direct Metal 2.4 Refactor

## 1. The Goal
Refactor **MetalMC** from an OpenGL-state-translation layer into a zero-GL-translation, **Direct Metal 2.4** backend for Minecraft Forge 1.20.1 on macOS 12.7.6 (Intel x86_64, Intel Iris Plus Graphics 640, `MTLGPUFamilyMac2`, unified memory), modeled after VulkanMod 1.20.1, following the 8-milestone specification in [GOAL.md](file:///Users/Chris%20David/Library/Application%20Support/minecraft/antigravity/metalmc/docs/GOAL.md).

## 2. Current State
- **Previous 5-milestone refactor** was completed earlier, including item/entity view-space normal lighting fixes in `metalmc_shaders.metal`, deployment of `metalmc-1.0.0.jar` to `/Users/Chris David/Library/Application Support/minecraft/versions/Forge 1.20.1 Metal/mods/metalmc-1.0.0.jar`, and population of `metalmc-neon/` and `vulkan-neon/`.
- **New 8-milestone specification** (M1–M8, forensic gap analysis, hard platform invariants, and execution/rollback rules) has now replaced the old goal file in [GOAL.md](file:///Users/Chris%20David/Library/Application%20Support/minecraft/antigravity/metalmc/docs/GOAL.md).
- **Pending**: Implementation of the new 8-milestone refactor (M1–M8) has not started yet.

## 3. Active Files
- [GOAL.md](file:///Users/Chris%20David/Library/Application%20Support/minecraft/antigravity/metalmc/docs/GOAL.md) — Complete 8-milestone MetalMC → Direct Metal 2.4 Architecture Refactor Spec.
- [neon's response.txt](file:///Users/Chris%20David/Library/Application%20Support/minecraft/antigravity/metalmc/neon's%20response.txt) — Source text for the updated `GOAL.md`.

## 4. Changes Made
- Replaced [GOAL.md](file:///Users/Chris%20David/Library/Application%20Support/minecraft/antigravity/metalmc/docs/GOAL.md) with the complete contents of [neon's response.txt](file:///Users/Chris%20David/Library/Application%20Support/minecraft/antigravity/metalmc/neon's%20response.txt).

## 5. What Failed + Why *(Wrong Assumption: Ruled Out)*
- None in this session; `docs/GOAL.md` replacement succeeded cleanly.

## 6. Next Step
Read [GOAL.md](file:///Users/Chris%20David/Library/Application%20Support/minecraft/antigravity/metalmc/docs/GOAL.md) and begin **Milestone 1 (M1)** of the new Direct Metal 2.4 Architecture Refactor Spec when instructed.
