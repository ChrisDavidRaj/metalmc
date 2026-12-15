# MetalMC 1.0.0 Visual Parity & Known Gaps

Verified on `Forge 1.20.1 (47.4.20)` / `MetalTest` world (`1850x1060` drawable, `renderScale=1.0`, inspected via `temp/frame_1707_drawable.png`).

| Visual Feature | Status | Notes / Evidence |
| :--- | :--- | :--- |
| Sky & Horizon Gradient | **OK** | Verified in `frame_1707_drawable.png` (`pixel(10,10)=(172,204,250,255)`). |
| Clouds | **OK** | Verified in `frame_1707_drawable.png` (crisp gray/white cloud layer in top-left). |
| Opaque Terrain & Foliage Cutout | **OK** | Acacia logs, leaves (alpha-tested cutout), and tall grass render cleanly in `frame_1707_drawable.png`. |
| HUD, Hotbar & Tutorial Toasts | **OK** | Crosshair, hotbar, and tutorial toast text/icons render cleanly in `frame_1707_drawable.png`. |
| Held Item / First-Person Arm | **OK** | First-person arm renders in bottom-right of `frame_1707_drawable.png`. |
| Fog | **UNVERIFIED** | Fog uniforms are routed via `MetalShaderManager`; distant horizon fog not yet visually checked in a high-render-distance/Nether scene. |
| Water / Glass Transparency | **UNVERIFIED** | Blend state (`_blendFuncSeparate`) is routed to Metal PSOs; water/stained-glass sorting not yet visually captured in `MetalTest`. |
| Entity Hurt Flash & Enchantment Glint | **UNVERIFIED** | `uv1` overlay and texture matrix uniforms are routed; not yet triggered in headless `MetalTest` capture. |
| Lightning & Beacon Beam | **UNVERIFIED** | Position-color / beacon shaders routed; not yet triggered in headless `MetalTest` capture. |
| Nether & End Dimensions | **UNVERIFIED** | Not yet entered interactively. |
| 30-Minute Interactive Soak & Resize/Fullscreen/F3+T | **PARTIAL** | Automated `1800`-frame and `2400+`-frame `MetalTest` runs passed with `Exit code=0` and zero GL/Metal errors; full 30-minute interactive soak (inventory, F3, resize, fullscreen, F3+T, Nether/End) requires live user session. |
