package com.metalmc.render;

import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.renderer.ShaderInstance;

/**
 * Immutable Direct Metal pipeline handle resolved once per ShaderInstance.
 */
public final class MPipeline {
    public interface Provider {
        MPipeline metalmc$getPipeline();
    }

    public static MPipeline from(ShaderInstance shader, VertexFormat format) {
        if (shader instanceof Provider p) {
            MPipeline cached = p.metalmc$getPipeline();
            if (cached != null) return cached;
        }
        MPipeline bound = MRenderSystem.boundPipeline();
        if (bound != null && shader == null) return bound;
        return resolve(shader != null ? shader.getName() : null, format);
    }

    private final int shaderProgramId;
    private final String name;
    private final float alphaCutoff;
    private final boolean usesLightmap;
    private final boolean usesOverlay;
    private final boolean usesFog;
    private final int shaderFlags;

    public MPipeline(int shaderProgramId, String name, float alphaCutoff,
                     boolean usesLightmap, boolean usesOverlay, boolean usesFog) {
        this.shaderProgramId = shaderProgramId;
        this.name = name;
        this.alphaCutoff = alphaCutoff;
        this.usesLightmap = usesLightmap;
        this.usesOverlay = usesOverlay;
        this.usesFog = usesFog;
        int flags = 0;
        if (usesFog) flags |= MShaderProgram.FLAG_FOG;
        if (usesLightmap) flags |= MShaderProgram.FLAG_LIGHTMAP;
        if (usesOverlay) flags |= MShaderProgram.FLAG_OVERLAY;
        if (shaderProgramId == MShaderProgram.GLINT.id) flags |= MShaderProgram.FLAG_GLINT;
        this.shaderFlags = flags;
    }

    public int shaderProgramId() { return shaderProgramId; }
    public String name() { return name; }
    public float alphaCutoff() { return alphaCutoff; }
    public boolean usesLightmap() { return usesLightmap; }
    public boolean usesOverlay() { return usesOverlay; }
    public boolean usesFog() { return usesFog; }
    public int shaderFlags() { return shaderFlags; }

    public static MPipeline resolve(String name, VertexFormat format) {
        MShaderProgram prog = MShaderProgram.POSITION_TEX_COLOR;
        float cutoff = 0.0f;
        boolean lightmap = false;
        boolean overlay = false;
        boolean fog = false;

        if (format != null && !format.hasUV(0)) {
            if (name != null && name.contains("lines")) {
                prog = MShaderProgram.LINES;
                fog = true;
            } else if (name != null && name.contains("end_portal") || (name != null && name.contains("end_gateway"))) {
                prog = MShaderProgram.END_PORTAL;
            } else if (format.hasColor()) {
                prog = MShaderProgram.POSITION_COLOR;
                fog = name != null && !name.contains("gui") && !name.contains("see_through");
            } else {
                prog = (name != null && name.contains("water_mask"))
                    ? MShaderProgram.POSITION_NO_FOG
                    : MShaderProgram.POSITION;
                fog = (prog == MShaderProgram.POSITION);
            }
        } else if (name != null) {
            if (name.equals("position")) {
                prog = MShaderProgram.POSITION;
                fog = true;
            } else if (name.equals("position_color") || name.startsWith("rendertype_gui")
                    || name.equals("position_color_lightmap")) {
                prog = MShaderProgram.POSITION_COLOR;
                fog = !name.startsWith("rendertype_gui") && !name.equals("position_color");
            } else if (name.equals("position_tex")) {
                prog = MShaderProgram.POSITION_TEX;
                cutoff = 1.0f / 255.0f;
            } else if (name.equals("blit_screen")) {
                prog = MShaderProgram.POSITION_TEX;
            } else if (name.equals("position_tex_color_normal")) {
                prog = MShaderProgram.POSITION_TEX_COLOR;
                fog = true;
            } else if (name.contains("end_portal") || name.contains("end_gateway")) {
                prog = MShaderProgram.END_PORTAL;
            } else if (name.contains("lines")) {
                prog = MShaderProgram.LINES;
                fog = true;
            } else if (name.contains("clouds")) {
                prog = MShaderProgram.CLOUDS;
                cutoff = 0.1f;
                fog = true;
            } else if (name.contains("glint")) {
                prog = MShaderProgram.GLINT;
                cutoff = 0.1f;
                fog = true;
            } else if (name.equals("particle")) {
                prog = MShaderProgram.PARTICLE;
                cutoff = 0.1f;
                lightmap = true;
                fog = true;
            } else if (name.contains("text_intensity")) {
                prog = MShaderProgram.TEXT_INTENSITY;
                cutoff = 0.1f;
                lightmap = !name.contains("see_through");
                fog = !name.contains("see_through");
            } else if (name.contains("text")) {
                prog = MShaderProgram.TEXT;
                cutoff = 0.1f;
                lightmap = true;
                fog = !name.contains("see_through");
            } else if (name.contains("entity_shadow")) {
                prog = MShaderProgram.POSITION_TEX_COLOR;
                fog = true;
            } else if (name.contains("eyes") || name.contains("beacon_beam") || name.contains("energy_swirl")
                    || name.contains("leash") || name.contains("entity_alpha") || name.contains("crumbling")
                    || name.contains("emissive")) {
                prog = MShaderProgram.ENTITY_EMISSIVE;
                lightmap = name.contains("leash") || name.contains("crumbling") || name.contains("emissive");
                overlay = name.contains("emissive");
                fog = !name.contains("eyes");
                if (name.contains("entity_alpha") || name.contains("crumbling") || name.contains("energy_swirl") || name.contains("emissive")) {
                    cutoff = 0.1f;
                }
            } else if ((name.contains("entity") && (format == null || format.hasNormal()))
                    || name.contains("armor") || name.contains("outline")) {
                prog = MShaderProgram.ENTITY_LIT;
                lightmap = true;
                overlay = true;
                fog = true;
                if (name.contains("cutout") || name.contains("translucent") || name.contains("no_cull")) {
                    cutoff = 0.1f;
                }
            } else if (name.contains("instanced") || name.contains("cubes")
                    || name.contains("creature") || name.contains("mob") || name.contains("skinned")) {
                // Generic role-based fallback for custom core shaders with instanced/rigged geometry
                prog = (format != null && format.hasNormal()) ? MShaderProgram.ENTITY_LIT : MShaderProgram.POSITION_TEX_COLOR;
                lightmap = (format != null && format.hasUV(2)) || name.contains("lit");
                overlay = prog == MShaderProgram.ENTITY_LIT;
                fog = true;
                if (name.contains("cutout") || name.contains("alpha") || name.contains("translucent")) {
                    cutoff = 0.1f;
                }
            } else if (name.contains("solid") || name.contains("cutout") || name.contains("translucent") || name.contains("tripwire")) {
                prog = MShaderProgram.TERRAIN;
                lightmap = true;
                fog = true;
                if (name.contains("cutout_mipped")) cutoff = 0.5f;
                else if (name.contains("cutout") || name.contains("tripwire")) cutoff = 0.1f;
            } else {
                boolean hasNormal = format != null && format.hasNormal();
                boolean hasUv2 = format != null && format.hasUV(2);
                if (hasNormal) {
                    prog = MShaderProgram.ENTITY_LIT;
                    lightmap = name.contains("lightmap") || hasUv2;
                    overlay = true;
                    fog = true;
                } else {
                    prog = (format != null && !format.hasColor())
                        ? MShaderProgram.POSITION_TEX
                        : MShaderProgram.POSITION_TEX_COLOR;
                    lightmap = name.contains("lightmap") || hasUv2;
                    fog = lightmap;
                }
                if (name.contains(":")) {
                    logCustomShaderFallback(name, prog, format);
                }
            }
        } else if (format != null) {
            if (format.hasPosition() && format.hasNormal()) {
                prog = MShaderProgram.ENTITY_LIT;
                lightmap = true;
                overlay = true;
                fog = true;
            } else if (format.hasPosition() && format.hasUV(2)) {
                prog = MShaderProgram.TERRAIN;
                lightmap = true;
                fog = true;
            } else if (format.hasPosition() && format.hasUV(0) && format.hasColor()) {
                prog = MShaderProgram.POSITION_TEX_COLOR;
            } else if (format.hasPosition() && format.hasUV(0)) {
                prog = MShaderProgram.POSITION_TEX;
            } else if (format.hasPosition() && format.hasColor()) {
                prog = MShaderProgram.POSITION_COLOR;
            } else if (format.hasPosition()) {
                prog = MShaderProgram.POSITION;
                fog = true;
            }
        }
        return new MPipeline(prog.id, name != null ? name : "unknown", cutoff, lightmap, overlay, fog);
    }

    private static final java.util.Set<String> LOGGED_CUSTOM_SHADERS = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static void logCustomShaderFallback(String name, MShaderProgram prog, VertexFormat format) {
        if (LOGGED_CUSTOM_SHADERS.add(name) && com.metalmc.MetalConfig.get().shaderDiagLogs) {
            com.metalmc.MetalMCMod.LOGGER.info(
                "[MetalMC] Modded core shader '{}' mapped to {} (uv0={}, uv2={}, color={}, normal={})",
                name, prog.name(),
                format != null && format.hasUV(0),
                format != null && format.hasUV(2),
                format != null && format.hasColor(),
                format != null && format.hasNormal()
            );
        }
    }
}
