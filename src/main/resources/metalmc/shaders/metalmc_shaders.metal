#include <metal_stdlib>
using namespace metal;

constant int FLAG_FOG      = 1 << 0;
constant int FLAG_LIGHTMAP = 1 << 1;

struct GlobalUniforms {
    float4x4 projMat;       // 64B
    float4 fogColor;        // 16B
    float4 fogParams;       // 16B (x: fogStart, y: fogEnd, z: fogShape, w: lineWidth)
    float4 light0Dir;       // 16B
    float4 light1Dir;       // 16B
    float4 screenAndTime;   // 16B (x: width, y: height, z: gameTime, w: glintAlpha)
    float4 _pad[7];         // 112B -> 256B total
};

struct DrawUniforms {
    float4x4 mvpMat;        // 64B (precomputed projMat * modelViewMat)
    float4x4 modelViewMat;  // 64B
    float4x4 textureMat;    // 64B
    float4 colorModulator;  // 16B
    float4 drawParams;      // 16B (x: alphaCutoff, y: shaderFlags, z: glintAlpha, w: worldDarken)
    float4 _pad[2];         // 32B -> 256B total
};

struct MCVertexIn {
    float3 position [[attribute(0)]];
    float4 color    [[attribute(1)]];
    float2 uv0      [[attribute(2)]];
    short2 uv1      [[attribute(3)]];
    short2 uv2      [[attribute(4)]];
    float3 normal   [[attribute(5)]];
};

struct MCVertexOut {
    float4 position [[position]];
    float4 color;
    float2 uv0;
    float2 uv1;
    float2 uv2;
    float vertexDistance;
    float3 normal;
    float4 texProj0;
};

static inline float fogDistance(float3 pos, int fogShape) {
    if (fogShape == 0) {
        return length(pos);
    }
    return max(length(pos.xz), abs(pos.y));
}

static inline float linearFogFactor(float dist, constant GlobalUniforms& g) {
    if (g.fogParams.y > g.fogParams.x) {
        return clamp((dist - g.fogParams.x) / (g.fogParams.y - g.fogParams.x), 0.0, 1.0);
    }
    return 0.0;
}

static inline float4 applyLinearFog(float4 col, float dist, constant GlobalUniforms& g) {
    float fogVal = linearFogFactor(dist, g);
    col.rgb = mix(col.rgb, g.fogColor.rgb, fogVal * g.fogColor.a);
    return col;
}

static inline float3 transformNormalView(float4x4 mv, float3 n) {
    float3 c0 = mv[0].xyz;
    float3 c1 = mv[1].xyz;
    float3 c2 = mv[2].xyz;
    float3x3 cof = float3x3(cross(c1, c2), cross(c2, c0), cross(c0, c1));
    float det = dot(c0, cof[0]);
    float3 vn = cof * n;
    if (det < 0.0f) vn = -vn;
    return length_squared(vn) > 1e-12f ? normalize(vn) : float3(0.0, 1.0, 0.0);
}

static inline float2 lightmapUV(short2 uv2) {
    return clamp(float2(uv2) / 256.0 + (0.5 / 16.0), 0.5 / 16.0, 15.5 / 16.0);
}

static inline float2 overlayUV(short2 uv1) {
    return clamp((float2(uv1) + 0.5) / 16.0, 0.5 / 16.0, 15.5 / 16.0);
}

static inline float4 toMetalClip(float4 p) {
    return float4(p.x, p.y, p.z * 0.5f + p.w * 0.5f, p.w);
}

// ---------------------------------------------------------------------------
// 0 & 1. Position only (0: fogged sky/horizon, 1: unfogged stars/silhouette)
// ---------------------------------------------------------------------------
vertex MCVertexOut vs_position(
    MCVertexIn in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]]
) {
    MCVertexOut out;
    float4 viewPos = d.modelViewMat * float4(in.position, 1.0);
    out.position = toMetalClip(d.mvpMat * float4(in.position, 1.0));
    out.color = d.colorModulator;
    out.uv0 = float2(0.0);
    out.uv1 = float2(0.0);
    out.uv2 = float2(1.0);
    out.vertexDistance = fogDistance(viewPos.xyz, int(g.fogParams.z));
    out.normal = float3(0.0, 1.0, 0.0);
    out.texProj0 = float4(0.0);
    return out;
}

fragment float4 fs_position(
    MCVertexOut in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]]
) {
    float4 col = in.color;
    if (d.drawParams.x > 0.0 && col.a < d.drawParams.x) discard_fragment();
    return applyLinearFog(col, in.vertexDistance, g);
}

fragment float4 fs_position_nofog(
    MCVertexOut in [[stage_in]],
    constant DrawUniforms& d [[buffer(2)]]
) {
    float4 col = in.color;
    if (d.drawParams.x > 0.0 && col.a < d.drawParams.x) discard_fragment();
    return col;
}

// ---------------------------------------------------------------------------
// 2. Position + Color (GUI quads, flat colored UI, sunrise/sky dome)
// ---------------------------------------------------------------------------
vertex MCVertexOut vs_position_color(
    MCVertexIn in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]]
) {
    MCVertexOut out;
    float4 viewPos = d.modelViewMat * float4(in.position, 1.0);
    out.position = toMetalClip(d.mvpMat * float4(in.position, 1.0));
    out.color = in.color * d.colorModulator;
    out.uv0 = float2(0.0);
    out.uv1 = float2(0.0);
    out.uv2 = float2(1.0);
    out.vertexDistance = fogDistance(viewPos.xyz, int(g.fogParams.z));
    out.normal = float3(0.0, 1.0, 0.0);
    out.texProj0 = float4(0.0);
    return out;
}

fragment float4 fs_position_color(
    MCVertexOut in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]]
) {
    float4 col = in.color;
    if (d.drawParams.x > 0.0 && col.a < d.drawParams.x) discard_fragment();
    if ((int(d.drawParams.y) & FLAG_FOG) != 0) {
        col = applyLinearFog(col, in.vertexDistance, g);
    }
    return col;
}

// ---------------------------------------------------------------------------
// 3. Position + Tex (panorama, blit, textured UI without vertex color)
// ---------------------------------------------------------------------------
vertex MCVertexOut vs_position_tex(
    MCVertexIn in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]]
) {
    MCVertexOut out;
    float4 viewPos = d.modelViewMat * float4(in.position, 1.0);
    out.position = toMetalClip(d.mvpMat * float4(in.position, 1.0));
    out.color = d.colorModulator;
    out.uv0 = (d.textureMat * float4(in.uv0, 0.0, 1.0)).xy;
    out.uv1 = float2(0.0);
    out.uv2 = float2(1.0);
    out.vertexDistance = fogDistance(viewPos.xyz, int(g.fogParams.z));
    out.normal = float3(0.0, 1.0, 0.0);
    out.texProj0 = float4(0.0);
    return out;
}

fragment float4 fs_position_tex(
    MCVertexOut in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]],
    texture2d<float> tex0 [[texture(0)]],
    sampler samp0 [[sampler(0)]]
) {
    float4 col = tex0.sample(samp0, in.uv0) * in.color;
    if (d.drawParams.x > 0.0 && col.a < d.drawParams.x) discard_fragment();
    if ((int(d.drawParams.y) & FLAG_FOG) != 0) {
        col = applyLinearFog(col, in.vertexDistance, g);
    }
    return col;
}

// ---------------------------------------------------------------------------
// 4. Position + Color + Tex (GUI sprites, menus, icons)
// ---------------------------------------------------------------------------
vertex MCVertexOut vs_position_tex_color(
    MCVertexIn in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]]
) {
    MCVertexOut out;
    float4 viewPos = d.modelViewMat * float4(in.position, 1.0);
    out.position = toMetalClip(d.mvpMat * float4(in.position, 1.0));
    out.color = in.color * d.colorModulator;
    out.uv0 = (d.textureMat * float4(in.uv0, 0.0, 1.0)).xy;
    out.uv1 = float2(0.0);
    out.uv2 = lightmapUV(in.uv2);
    out.vertexDistance = fogDistance(viewPos.xyz, int(g.fogParams.z));
    out.normal = float3(0.0, 1.0, 0.0);
    out.texProj0 = float4(0.0);
    return out;
}

fragment float4 fs_position_tex_color(
    MCVertexOut in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]],
    texture2d<float> tex0 [[texture(0)]],
    texture2d<float> tex2 [[texture(2)]],
    sampler samp0 [[sampler(0)]],
    sampler samp2 [[sampler(2)]]
) {
    float4 col = tex0.sample(samp0, in.uv0) * in.color;
    if (col.a <= 0.0 || (d.drawParams.x > 0.0 && col.a < d.drawParams.x)) discard_fragment();
    if ((int(d.drawParams.y) & FLAG_LIGHTMAP) != 0) {
        col *= tex2.sample(samp2, in.uv2);
    }
    if ((int(d.drawParams.y) & FLAG_FOG) != 0) {
        col = applyLinearFog(col, in.vertexDistance, g);
    }
    return col;
}

// ---------------------------------------------------------------------------
// 5 & 6. Terrain / Chunks (5: standard 32B fallback, 6: compact 20B)
// ---------------------------------------------------------------------------
vertex MCVertexOut vs_terrain(
    MCVertexIn in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]],
    device const float4* chunkOffsets [[buffer(3)]],
    uint iid [[instance_id]]
) {
    MCVertexOut out;
    float3 worldPos = in.position + chunkOffsets[iid].xyz;
    float4 viewPos = d.modelViewMat * float4(worldPos, 1.0);
    out.position = toMetalClip(d.mvpMat * float4(worldPos, 1.0));
    out.color = in.color * d.colorModulator;
    out.uv0 = in.uv0;
    out.uv1 = float2(0.0);
    out.uv2 = lightmapUV(in.uv2);
    out.vertexDistance = fogDistance(viewPos.xyz, int(g.fogParams.z));
    out.normal = in.normal;
    out.texProj0 = float4(0.0);
    return out;
}

vertex MCVertexOut vs_terrain_compact(
    MCVertexIn in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]],
    device const float4* chunkOffsets [[buffer(3)]],
    uint iid [[instance_id]]
) {
    MCVertexOut out;
    float3 localPos = in.position * (32767.0 / 1024.0);
    float3 worldPos = localPos + chunkOffsets[iid].xyz;
    float4 viewPos = d.modelViewMat * float4(worldPos, 1.0);
    out.position = toMetalClip(d.mvpMat * float4(worldPos, 1.0));
    out.color = in.color * d.colorModulator;
    out.uv0 = in.uv0;
    out.uv1 = float2(0.0);
    out.uv2 = lightmapUV(in.uv2);
    out.vertexDistance = fogDistance(viewPos.xyz, int(g.fogParams.z));
    out.normal = float3(0.0, 1.0, 0.0);
    out.texProj0 = float4(0.0);
    return out;
}

fragment float4 fs_terrain(
    MCVertexOut in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]],
    texture2d<float> tex0 [[texture(0)]],
    texture2d<float> tex2 [[texture(2)]],
    sampler samp0 [[sampler(0)]],
    sampler samp2 [[sampler(2)]]
) {
    float4 texColor = tex0.sample(samp0, in.uv0);
    if (d.drawParams.x > 0.0 && texColor.a < d.drawParams.x) discard_fragment();
    float4 lightColor = tex2.sample(samp2, in.uv2);
    float4 color = texColor * in.color * lightColor;
    if ((int(d.drawParams.y) & FLAG_FOG) != 0) {
        color = applyLinearFog(color, in.vertexDistance, g);
    }
    return color;
}

// ---------------------------------------------------------------------------
// 7. Entities Lit (Directional diffuse via cofactor inverse-transpose + overlay + lightmap)
// ---------------------------------------------------------------------------
vertex MCVertexOut vs_entity(
    MCVertexIn in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]]
) {
    MCVertexOut out;
    float4 viewPos = d.modelViewMat * float4(in.position, 1.0);
    out.position = toMetalClip(d.mvpMat * float4(in.position, 1.0));

    float3 n = length_squared(in.normal) > 1e-12f ? normalize(in.normal) : float3(0.0, 1.0, 0.0);
    float3 l0 = length_squared(g.light0Dir.xyz) > 1e-12f ? normalize(g.light0Dir.xyz) : float3(0.2, 1.0, -0.7);
    float3 l1 = length_squared(g.light1Dir.xyz) > 1e-12f ? normalize(g.light1Dir.xyz) : float3(-0.2, 1.0, 0.7);
    float light0 = max(0.0, dot(l0, n));
    float light1 = max(0.0, dot(l1, n));
    float lightAccum = min(1.0, (light0 + light1) * 0.6 + 0.4);

    out.color = float4(in.color.rgb * lightAccum, in.color.a) * d.colorModulator;
    out.uv0 = (d.textureMat * float4(in.uv0, 0.0, 1.0)).xy;
    out.uv1 = overlayUV(in.uv1);
    out.uv2 = lightmapUV(in.uv2);
    out.vertexDistance = fogDistance(viewPos.xyz, int(g.fogParams.z));
    out.normal = n;
    out.texProj0 = float4(0.0);
    return out;
}

fragment float4 fs_entity(
    MCVertexOut in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]],
    texture2d<float> tex0 [[texture(0)]],
    texture2d<float> tex1 [[texture(1)]],
    texture2d<float> tex2 [[texture(2)]],
    sampler samp0 [[sampler(0)]],
    sampler samp1 [[sampler(1)]],
    sampler samp2 [[sampler(2)]]
) {
    float4 texColor = tex0.sample(samp0, in.uv0);
    if (d.drawParams.x > 0.0 && texColor.a < d.drawParams.x) discard_fragment();
    float4 color = texColor * in.color;
    float4 overlayColor = tex1.sample(samp1, in.uv1);
    color.rgb = mix(overlayColor.rgb, color.rgb, overlayColor.a);
    float4 lightColor = tex2.sample(samp2, in.uv2);
    color *= lightColor;
    if ((int(d.drawParams.y) & FLAG_FOG) != 0) {
        color = applyLinearFog(color, in.vertexDistance, g);
    }
    return color;
}

// ---------------------------------------------------------------------------
// 8. Entity Emissive (eyes, beacon_beam, energy_swirl, leash)
// ---------------------------------------------------------------------------
vertex MCVertexOut vs_entity_emissive(
    MCVertexIn in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]]
) {
    MCVertexOut out;
    float4 viewPos = d.modelViewMat * float4(in.position, 1.0);
    out.position = toMetalClip(d.mvpMat * float4(in.position, 1.0));
    out.color = in.color * d.colorModulator;
    out.uv0 = (d.textureMat * float4(in.uv0, 0.0, 1.0)).xy;
    out.uv1 = overlayUV(in.uv1);
    out.uv2 = lightmapUV(in.uv2);
    out.vertexDistance = fogDistance(viewPos.xyz, int(g.fogParams.z));
    out.normal = in.normal;
    out.texProj0 = float4(0.0);
    return out;
}

fragment float4 fs_entity_emissive(
    MCVertexOut in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]],
    texture2d<float> tex0 [[texture(0)]],
    texture2d<float> tex2 [[texture(2)]],
    sampler samp0 [[sampler(0)]],
    sampler samp2 [[sampler(2)]]
) {
    float4 col = tex0.sample(samp0, in.uv0) * in.color;
    if (d.drawParams.x > 0.0 && col.a < d.drawParams.x) discard_fragment();
    if ((int(d.drawParams.y) & FLAG_LIGHTMAP) != 0) {
        col *= tex2.sample(samp2, in.uv2);
    }
    if ((int(d.drawParams.y) & FLAG_FOG) != 0) {
        col = applyLinearFog(col, in.vertexDistance, g);
    }
    return col;
}

// ---------------------------------------------------------------------------
// 9. Enchantment Glint (textureMat UV scroll + glintAlpha + fog fade)
// ---------------------------------------------------------------------------
vertex MCVertexOut vs_glint(
    MCVertexIn in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]]
) {
    MCVertexOut out;
    float4 viewPos = d.modelViewMat * float4(in.position, 1.0);
    out.position = toMetalClip(d.mvpMat * float4(in.position, 1.0));
    out.color = d.colorModulator;
    out.uv0 = (d.textureMat * float4(in.uv0, 0.0, 1.0)).xy;
    out.uv1 = float2(0.0);
    out.uv2 = float2(1.0);
    out.vertexDistance = fogDistance(viewPos.xyz, int(g.fogParams.z));
    out.normal = float3(0.0, 1.0, 0.0);
    out.texProj0 = float4(0.0);
    return out;
}

fragment float4 fs_glint(
    MCVertexOut in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]],
    texture2d<float> tex0 [[texture(0)]],
    sampler samp0 [[sampler(0)]]
) {
    float4 col = tex0.sample(samp0, in.uv0) * in.color;
    float cutoff = d.drawParams.x > 0.0 ? d.drawParams.x : 0.1;
    if (col.a < cutoff) discard_fragment();
    float fade = (1.0 - linearFogFactor(in.vertexDistance, g) * g.fogColor.a) * d.drawParams.z;
    col.rgb *= fade;
    return col;
}

// ---------------------------------------------------------------------------
// 10. Particles (tex0 + tex2 lightmap + vertex color + alphaCutoff + fog)
// ---------------------------------------------------------------------------
vertex MCVertexOut vs_particle(
    MCVertexIn in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]]
) {
    MCVertexOut out;
    float4 viewPos = d.modelViewMat * float4(in.position, 1.0);
    out.position = toMetalClip(d.mvpMat * float4(in.position, 1.0));
    out.color = in.color * d.colorModulator;
    out.uv0 = (d.textureMat * float4(in.uv0, 0.0, 1.0)).xy;
    out.uv1 = float2(0.0);
    out.uv2 = lightmapUV(in.uv2);
    out.vertexDistance = fogDistance(viewPos.xyz, int(g.fogParams.z));
    out.normal = float3(0.0, 1.0, 0.0);
    out.texProj0 = float4(0.0);
    return out;
}

fragment float4 fs_particle(
    MCVertexOut in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]],
    texture2d<float> tex0 [[texture(0)]],
    texture2d<float> tex2 [[texture(2)]],
    sampler samp0 [[sampler(0)]],
    sampler samp2 [[sampler(2)]]
) {
    float4 col = tex0.sample(samp0, in.uv0) * in.color * tex2.sample(samp2, in.uv2);
    float cutoff = d.drawParams.x > 0.0 ? d.drawParams.x : 0.1;
    if (col.a < cutoff) discard_fragment();
    if ((int(d.drawParams.y) & FLAG_FOG) != 0) {
        col = applyLinearFog(col, in.vertexDistance, g);
    }
    return col;
}

// ---------------------------------------------------------------------------
// 11 & 12. Text & Text Intensity (GUI text, signs, nametags, R8 font atlas)
// ---------------------------------------------------------------------------
vertex MCVertexOut vs_text(
    MCVertexIn in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]]
) {
    MCVertexOut out;
    float4 viewPos = d.modelViewMat * float4(in.position, 1.0);
    out.position = toMetalClip(d.mvpMat * float4(in.position, 1.0));
    out.color = in.color * d.colorModulator;
    out.uv0 = (d.textureMat * float4(in.uv0, 0.0, 1.0)).xy;
    out.uv1 = float2(0.0);
    out.uv2 = lightmapUV(in.uv2);
    out.vertexDistance = fogDistance(viewPos.xyz, int(g.fogParams.z));
    out.normal = float3(0.0, 1.0, 0.0);
    out.texProj0 = float4(0.0);
    return out;
}

fragment float4 fs_text(
    MCVertexOut in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]],
    texture2d<float> tex0 [[texture(0)]],
    texture2d<float> tex2 [[texture(2)]],
    sampler samp0 [[sampler(0)]],
    sampler samp2 [[sampler(2)]]
) {
    float4 col = tex0.sample(samp0, in.uv0) * in.color;
    float cutoff = d.drawParams.x > 0.0 ? d.drawParams.x : 0.1;
    if (col.a < cutoff) discard_fragment();
    if ((int(d.drawParams.y) & FLAG_LIGHTMAP) != 0) {
        col *= tex2.sample(samp2, in.uv2);
    }
    if ((int(d.drawParams.y) & FLAG_FOG) != 0) {
        col = applyLinearFog(col, in.vertexDistance, g);
    }
    return col;
}

fragment float4 fs_text_intensity(
    MCVertexOut in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]],
    texture2d<float> tex0 [[texture(0)]],
    texture2d<float> tex2 [[texture(2)]],
    sampler samp0 [[sampler(0)]],
    sampler samp2 [[sampler(2)]]
) {
    float r = tex0.sample(samp0, in.uv0).a;
    float4 col = float4(1.0, 1.0, 1.0, r) * in.color;
    float cutoff = d.drawParams.x > 0.0 ? d.drawParams.x : 0.1;
    if (col.a < cutoff) discard_fragment();
    if ((int(d.drawParams.y) & FLAG_LIGHTMAP) != 0) {
        col *= tex2.sample(samp2, in.uv2);
    }
    if ((int(d.drawParams.y) & FLAG_FOG) != 0) {
        col = applyLinearFog(col, in.vertexDistance, g);
    }
    return col;
}

// ---------------------------------------------------------------------------
// 13. Clouds (Textured clouds + vertex color + colorModulator + alphaCutoff 0.1 + fog)
// ---------------------------------------------------------------------------
vertex MCVertexOut vs_clouds(
    MCVertexIn in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]]
) {
    MCVertexOut out;
    float4 viewPos = d.modelViewMat * float4(in.position, 1.0);
    out.position = toMetalClip(d.mvpMat * float4(in.position, 1.0));
    out.color = in.color * d.colorModulator;
    out.uv0 = (d.textureMat * float4(in.uv0, 0.0, 1.0)).xy;
    out.uv1 = float2(0.0);
    out.uv2 = float2(1.0);
    out.vertexDistance = fogDistance(viewPos.xyz, int(g.fogParams.z));
    out.normal = in.normal;
    out.texProj0 = float4(0.0);
    return out;
}

fragment float4 fs_clouds(
    MCVertexOut in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]],
    texture2d<float> tex0 [[texture(0)]],
    sampler samp0 [[sampler(0)]]
) {
    float4 col = tex0.sample(samp0, in.uv0) * in.color;
    float cutoff = d.drawParams.x > 0.0 ? d.drawParams.x : 0.1;
    if (col.a < cutoff) discard_fragment();
    if ((int(d.drawParams.y) & FLAG_FOG) != 0) {
        col = applyLinearFog(col, in.vertexDistance, g);
    }
    return col;
}

// ---------------------------------------------------------------------------
// 14. Lines (rendertype_lines with clip-space normal extrusion)
// ---------------------------------------------------------------------------
vertex MCVertexOut vs_lines(
    MCVertexIn in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]],
    uint vid [[vertex_id]]
) {
    MCVertexOut out;
    const float VIEW_SHRINK = 1.0 - (1.0 / 256.0);
    float4 viewStart = d.modelViewMat * float4(in.position, 1.0);
    float4 viewEnd   = d.modelViewMat * float4(in.position + in.normal, 1.0);
    viewStart.xyz *= VIEW_SHRINK;
    viewEnd.xyz   *= VIEW_SHRINK;

    const float NEAR_Z = -0.05f;
    if (viewStart.z > NEAR_Z && viewEnd.z < NEAR_Z) {
        float t = (NEAR_Z - viewStart.z) / (viewEnd.z - viewStart.z);
        viewStart.xyz = mix(viewStart.xyz, viewEnd.xyz, t);
    } else if (viewEnd.z > NEAR_Z && viewStart.z < NEAR_Z) {
        float t = (NEAR_Z - viewEnd.z) / (viewStart.z - viewEnd.z);
        viewEnd.xyz = mix(viewEnd.xyz, viewStart.xyz, t);
    }

    float4 linePosStart = g.projMat * viewStart;
    float4 linePosEnd   = g.projMat * viewEnd;
    float w1 = abs(linePosStart.w) > 1e-4f ? linePosStart.w : (linePosStart.w >= 0.0f ? 1e-4f : -1e-4f);
    float w2 = abs(linePosEnd.w) > 1e-4f ? linePosEnd.w : (linePosEnd.w >= 0.0f ? 1e-4f : -1e-4f);

    float2 screenSize = max(g.screenAndTime.xy, float2(1.0));
    float3 ndc1 = linePosStart.xyz / w1;
    float3 ndc2 = linePosEnd.xyz / w2;

    float2 screenDelta = (ndc2.xy - ndc1.xy) * screenSize;
    float2 lineScreenDirection = length_squared(screenDelta) > 1e-8f
        ? normalize(screenDelta)
        : float2(1.0, 0.0);
    float lineWidth = max(1.0f, g.fogParams.w);
    float2 lineOffset = float2(-lineScreenDirection.y, lineScreenDirection.x) * lineWidth / screenSize;
    if (lineOffset.x < 0.0) {
        lineOffset *= -1.0;
    }

    float4 pos = linePosStart;
    if ((vid & 1u) == 0u) {
        pos.xy += lineOffset * pos.w;
    } else {
        pos.xy -= lineOffset * pos.w;
    }

    out.position = toMetalClip(pos);
    out.color = in.color * d.colorModulator;
    out.uv0 = float2(0.0);
    out.uv1 = float2(0.0);
    out.uv2 = float2(1.0);
    out.vertexDistance = fogDistance(viewStart.xyz, int(g.fogParams.z));
    out.normal = in.normal;
    out.texProj0 = float4(0.0);
    return out;
}

fragment float4 fs_lines(
    MCVertexOut in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]]
) {
    float4 col = in.color;
    if (d.drawParams.x > 0.0 && col.a < d.drawParams.x) discard_fragment();
    if ((int(d.drawParams.y) & FLAG_FOG) != 0) {
        col = applyLinearFog(col, in.vertexDistance, g);
    }
    return col;
}

// ---------------------------------------------------------------------------
// 15. End Portal / End Gateway (15-layer parallax using GameTime)
// ---------------------------------------------------------------------------
constant float3 END_PORTAL_COLORS[16] = {
    float3(0.022087, 0.098399, 0.110818),
    float3(0.011892, 0.095924, 0.089485),
    float3(0.027636, 0.101689, 0.100326),
    float3(0.046564, 0.109883, 0.114838),
    float3(0.064901, 0.117696, 0.097189),
    float3(0.063761, 0.086895, 0.123646),
    float3(0.084817, 0.111994, 0.166380),
    float3(0.097489, 0.154120, 0.091064),
    float3(0.106152, 0.131144, 0.195191),
    float3(0.097721, 0.110188, 0.187229),
    float3(0.133516, 0.138278, 0.148582),
    float3(0.070006, 0.243332, 0.235792),
    float3(0.196766, 0.142899, 0.214696),
    float3(0.047281, 0.315338, 0.321970),
    float3(0.204675, 0.390010, 0.302066),
    float3(0.080955, 0.314821, 0.661491)
};

vertex MCVertexOut vs_end_portal(
    MCVertexIn in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]]
) {
    MCVertexOut out;
    float4 pos = d.mvpMat * float4(in.position, 1.0);
    out.position = toMetalClip(pos);
    out.color = d.colorModulator;
    out.uv0 = in.uv0;
    out.uv1 = float2(0.0);
    out.uv2 = float2(1.0);
    out.vertexDistance = 0.0;
    out.normal = float3(0.0, 1.0, 0.0);
    out.texProj0 = float4(
        (pos.x + pos.w) * 0.5,
        (pos.w - pos.y) * 0.5,
        pos.z,
        pos.w
    );
    return out;
}

fragment float4 fs_end_portal(
    MCVertexOut in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    texture2d<float> tex0 [[texture(0)]],
    texture2d<float> tex1 [[texture(1)]],
    sampler samp0 [[sampler(0)]],
    sampler samp1 [[sampler(1)]]
) {
    float2 baseUv = in.texProj0.xy / max(in.texProj0.w, 1e-5f);
    float gameTime = g.screenAndTime.z;
    float3 color = tex0.sample(samp0, baseUv).rgb * END_PORTAL_COLORS[0];

    for (int i = 1; i < 15; ++i) {
        float fi = float(i + 1);
        float scale = 4.5 - fi / 4.0;
        float angle = (fi * fi * 4321.0 + fi * 9.0) * 2.0 * (3.14159265 / 180.0);
        float c = cos(angle);
        float s = sin(angle);
        float2 offset = float2(17.0 / fi, (2.0 + fi / 1.5) * (gameTime * 1.5));
        float2 uv = baseUv * scale + offset;
        float2 rotUv = float2(c * uv.x - s * uv.y, s * uv.x + c * uv.y) + float2(0.25, 0.25);
        color += tex1.sample(samp1, rotUv).rgb * END_PORTAL_COLORS[i];
    }
    return float4(color, 1.0);
}

// ---------------------------------------------------------------------------
// Blit (Offscreen RenderTarget -> Swapchain Drawable)
// ---------------------------------------------------------------------------
struct BlitOut {
    float4 position [[position]];
    float2 uv;
};

vertex BlitOut vs_blit(uint vid [[vertex_id]]) {
    float2 pos[3] = { float2(-1.0, -1.0), float2(3.0, -1.0), float2(-1.0, 3.0) };
    float2 uv[3]  = { float2(0.0, 1.0),  float2(2.0, 1.0),  float2(0.0, -1.0) };
    BlitOut out;
    out.position = float4(pos[vid], 0.0, 1.0);
    out.uv = uv[vid];
    return out;
}

fragment float4 fs_blit(
    BlitOut in [[stage_in]],
    texture2d<float> tex0 [[texture(0)]],
    sampler samp0 [[sampler(0)]]
) {
    return float4(tex0.sample(samp0, in.uv).rgb, 1.0);
}

fragment float4 fs_blit_blend(
    BlitOut in [[stage_in]],
    texture2d<float> tex0 [[texture(0)]],
    sampler samp0 [[sampler(0)]]
) {
    return tex0.sample(samp0, in.uv);
}

// ---------------------------------------------------------------------------
// Generic Sub-Rect / Flip / Cross-Format FBO Blit (Metal 2.4)
// ---------------------------------------------------------------------------
struct GlBlitRectUniforms {
    float4 uvRect; // xy = src uv at dst (0,0), zw = src uv at dst (1,1)
};

vertex BlitOut vs_gl_blit_rect(
    uint vid [[vertex_id]],
    constant GlBlitRectUniforms& u [[buffer(0)]]
) {
    float2 pos[3] = { float2(-1.0f, -1.0f), float2(3.0f, -1.0f), float2(-1.0f, 3.0f) };
    float2 t[3]   = { float2(0.0f, 1.0f),   float2(2.0f, 1.0f),  float2(0.0f, -1.0f) };
    BlitOut out;
    out.position = float4(pos[vid], 0.0f, 1.0f);
    out.uv = mix(u.uvRect.xy, u.uvRect.zw, t[vid]);
    return out;
}

fragment float4 fs_gl_blit_color(
    BlitOut in [[stage_in]],
    texture2d<float> tex0 [[texture(0)]],
    sampler samp0 [[sampler(0)]]
) {
    return tex0.sample(samp0, in.uv);
}

// ---------------------------------------------------------------------------
// Metal 2.4 Two-Pass AMD FSR 1.0 (EASU + RCAS) & Optional Post-FX
// Pure MSL 2.4 — safe on macOS 12 / Intel iGPU & AMD dGPU (no MetalFX).
// ---------------------------------------------------------------------------
struct PostFxUniforms {
    float4 texelSizeAndSize; // xy = 1/srcW, 1/srcH, zw = srcW, srcH
    float4 params;           // x = sharpness [0..1], y = subtleEnhancements (0/1), z = upscaler (0/1), w = dstW/srcW or 0
    float4 dstInfo;          // xy = dstW, dstH, zw = 1/dstW, 1/dstH
};

static inline float metalmcFsrLuma(float3 c) {
    return 0.5f * c.g + 0.25f * c.r + 0.25f * c.b;
}

static inline void metalmcFsrEasuSet(
    thread float2& dir,
    thread float& len,
    float2 pp,
    bool biS, bool biT, bool biU, bool biV,
    float lA, float lB, float lC, float lD, float lE
) {
    float w = 0.0f;
    if (biS) w = (1.0f - pp.x) * (1.0f - pp.y);
    if (biT) w = pp.x * (1.0f - pp.y);
    if (biU) w = (1.0f - pp.x) * pp.y;
    if (biV) w = pp.x * pp.y;

    float dc = lD - lC;
    float cb = lC - lB;
    float lenX = max(abs(dc), abs(cb));
    lenX = 1.0f / max(lenX, 1e-5f);
    float dirX = lD - lB;
    dir.x += dirX * w;
    lenX = clamp(abs(dirX) * lenX, 0.0f, 1.0f);
    lenX *= lenX;
    len += lenX * w;

    float ec = lE - lC;
    float ca = lC - lA;
    float lenY = max(abs(ec), abs(ca));
    lenY = 1.0f / max(lenY, 1e-5f);
    float dirY = lE - lA;
    dir.y += dirY * w;
    lenY = clamp(abs(dirY) * lenY, 0.0f, 1.0f);
    lenY *= lenY;
    len += lenY * w;
}

static inline void metalmcFsrEasuTap(
    thread float3& aC,
    thread float& aW,
    float2 off,
    float2 dir,
    float2 len,
    float lob,
    float clp,
    float3 c
) {
    float2 v;
    v.x = (off.x * dir.x) + (off.y * dir.y);
    v.y = (off.x * (-dir.y)) + (off.y * dir.x);
    v *= len;
    float d2 = min(v.x * v.x + v.y * v.y, clp);
    // Lanczos2-like windowed approximation from AMD FSR 1.0
    float wB = (2.0f / 5.0f) * d2 - 1.0f;
    float wA = lob * d2 - 1.0f;
    wB *= wB;
    wA *= wA;
    wB = (25.0f / 16.0f) * wB - (25.0f / 16.0f - 1.0f);
    float w = wB * wA;
    aC += c * w;
    aW += w;
}

static inline float3 metalmcFsrTap(
    texture2d<float> tex0,
    sampler samp0,
    float2 fp,
    float2 invSrc,
    float ox,
    float oy
) {
    float2 uv = (fp + float2(ox + 0.5f, oy + 0.5f)) * invSrc;
    return tex0.sample(samp0, clamp(uv, float2(0.0f), float2(1.0f))).rgb;
}

fragment float4 fs_blit_fsr_easu(
    BlitOut in [[stage_in]],
    texture2d<float> tex0 [[texture(0)]],
    sampler samp0 [[sampler(0)]],
    constant PostFxUniforms& pfx [[buffer(0)]]
) {
    float2 srcSize = max(pfx.texelSizeAndSize.zw, float2(1.0f));
    float2 invSrc = pfx.texelSizeAndSize.xy;
    // Map output UV to source pixel space (top-left origin matching Metal textures)
    float2 pp = in.uv * srcSize - 0.5f;
    float2 fp = floor(pp);
    pp -= fp;

    // 12-tap FSR 1.0 cross neighborhood:
    //     b c
    //   e f g h
    //   i j k l
    //     n o
    float3 b = metalmcFsrTap(tex0, samp0, fp, invSrc,  0.0f, -1.0f);
    float3 c = metalmcFsrTap(tex0, samp0, fp, invSrc,  1.0f, -1.0f);
    float3 e = metalmcFsrTap(tex0, samp0, fp, invSrc, -1.0f,  0.0f);
    float3 f = metalmcFsrTap(tex0, samp0, fp, invSrc,  0.0f,  0.0f);
    float3 g = metalmcFsrTap(tex0, samp0, fp, invSrc,  1.0f,  0.0f);
    float3 h = metalmcFsrTap(tex0, samp0, fp, invSrc,  2.0f,  0.0f);
    float3 i = metalmcFsrTap(tex0, samp0, fp, invSrc, -1.0f,  1.0f);
    float3 j = metalmcFsrTap(tex0, samp0, fp, invSrc,  0.0f,  1.0f);
    float3 k = metalmcFsrTap(tex0, samp0, fp, invSrc,  1.0f,  1.0f);
    float3 l = metalmcFsrTap(tex0, samp0, fp, invSrc,  2.0f,  1.0f);
    float3 n = metalmcFsrTap(tex0, samp0, fp, invSrc,  0.0f,  2.0f);
    float3 o = metalmcFsrTap(tex0, samp0, fp, invSrc,  1.0f,  2.0f);

    float bL = metalmcFsrLuma(b), cL = metalmcFsrLuma(c);
    float eL = metalmcFsrLuma(e), fL = metalmcFsrLuma(f), gL = metalmcFsrLuma(g), hL = metalmcFsrLuma(h);
    float iL = metalmcFsrLuma(i), jL = metalmcFsrLuma(j), kL = metalmcFsrLuma(k), lL = metalmcFsrLuma(l);
    float nL = metalmcFsrLuma(n), oL = metalmcFsrLuma(o);

    float2 dir = float2(0.0f);
    float len = 0.0f;
    metalmcFsrEasuSet(dir, len, pp, true,  false, false, false, bL, eL, fL, gL, jL);
    metalmcFsrEasuSet(dir, len, pp, false, true,  false, false, cL, fL, gL, hL, kL);
    metalmcFsrEasuSet(dir, len, pp, false, false, true,  false, fL, iL, jL, kL, nL);
    metalmcFsrEasuSet(dir, len, pp, false, false, false, true,  gL, jL, kL, lL, oL);

    float2 dir2 = dir * dir;
    float dirR = dir2.x + dir2.y;
    bool zro = dirR < (1.0f / 32768.0f);
    dirR = rsqrt(max(dirR, 1e-8f));
    dir = zro ? float2(1.0f, 0.0f) : dir * dirR;

    len = len * 0.5f;
    len *= len;
    float stretch = (dir.x * dir.x + dir.y * dir.y) / max(abs(dir.x), max(abs(dir.y), 1e-5f));
    float2 len2 = float2(1.0f + (stretch - 1.0f) * len, 1.0f - 0.5f * len);
    float lob = 0.5f + ((1.0f / 4.0f - 0.04f) - 0.5f) * len;
    float clp = 1.0f / max(lob, 1e-5f);

    float3 min4 = min(min(f, g), min(j, k));
    float3 max4 = max(max(f, g), max(j, k));

    float3 aC = float3(0.0f);
    float aW = 0.0f;
    metalmcFsrEasuTap(aC, aW, float2( 0.0f, -1.0f) - pp, dir, len2, lob, clp, b);
    metalmcFsrEasuTap(aC, aW, float2( 1.0f, -1.0f) - pp, dir, len2, lob, clp, c);
    metalmcFsrEasuTap(aC, aW, float2(-1.0f,  1.0f) - pp, dir, len2, lob, clp, i);
    metalmcFsrEasuTap(aC, aW, float2( 0.0f,  1.0f) - pp, dir, len2, lob, clp, j);
    metalmcFsrEasuTap(aC, aW, float2( 0.0f,  0.0f) - pp, dir, len2, lob, clp, f);
    metalmcFsrEasuTap(aC, aW, float2(-1.0f,  0.0f) - pp, dir, len2, lob, clp, e);
    metalmcFsrEasuTap(aC, aW, float2( 1.0f,  1.0f) - pp, dir, len2, lob, clp, k);
    metalmcFsrEasuTap(aC, aW, float2( 2.0f,  1.0f) - pp, dir, len2, lob, clp, l);
    metalmcFsrEasuTap(aC, aW, float2( 2.0f,  0.0f) - pp, dir, len2, lob, clp, h);
    metalmcFsrEasuTap(aC, aW, float2( 1.0f,  0.0f) - pp, dir, len2, lob, clp, g);
    metalmcFsrEasuTap(aC, aW, float2( 1.0f,  2.0f) - pp, dir, len2, lob, clp, o);
    metalmcFsrEasuTap(aC, aW, float2( 0.0f,  2.0f) - pp, dir, len2, lob, clp, n);

    float3 outColor = clamp(aC / max(aW, 1e-5f), min4, max4);
    float a = tex0.sample(samp0, in.uv).a;
    return float4(outColor, a);
}

static inline float3 metalmcApplyPostFx(
    texture2d<float> tex0,
    sampler samp0,
    float2 uv,
    constant PostFxUniforms& pfx
) {
    float2 ts = pfx.texelSizeAndSize.xy;
    float3 e = tex0.sample(samp0, uv).rgb;
    float3 c = e;
    if (pfx.params.z > 0.5f && pfx.params.x > 0.01f) {
        // AMD FSR 1.0 RCAS (5-tap cross with noise-attenuating lobe & anti-ringing limit)
        float3 b = tex0.sample(samp0, clamp(uv + float2( 0.0f, -ts.y), float2(0.0f), float2(1.0f))).rgb;
        float3 d = tex0.sample(samp0, clamp(uv + float2(-ts.x,  0.0f), float2(0.0f), float2(1.0f))).rgb;
        float3 f = tex0.sample(samp0, clamp(uv + float2( ts.x,  0.0f), float2(0.0f), float2(1.0f))).rgb;
        float3 h = tex0.sample(samp0, clamp(uv + float2( 0.0f,  ts.y), float2(0.0f), float2(1.0f))).rgb;

        float bL = metalmcFsrLuma(b);
        float dL = metalmcFsrLuma(d);
        float eL = metalmcFsrLuma(e);
        float fL = metalmcFsrLuma(f);
        float hL = metalmcFsrLuma(h);

        // Noise detection (AMD FSR 1.0 RCAS)
        float nz = 0.25f * (bL + dL + fL + hL) - eL;
        float rangeL = max(max(bL, dL), max(eL, max(fL, hL))) - min(min(bL, dL), min(eL, min(fL, hL)));
        nz = clamp(abs(nz) / max(rangeL, 1e-5f), 0.0f, 1.0f);
        nz = -0.5f * nz + 1.0f;

        float3 mn4 = min(min(b, d), min(f, h));
        float3 mx4 = max(max(b, d), max(f, h));
        float3 hitMin = mn4 / max(4.0f * mx4, float3(1e-5f));
        float3 hitMax = (1.0f - mx4) / min(4.0f * mn4 - 4.0f, float3(-1e-5f));
        float3 lobeRGB = max(-hitMin, hitMax);
        float rcasLimit = 0.25f - (1.0f / 16.0f);
        float sharpStops = mix(2.0f, 0.0f, clamp(pfx.params.x, 0.0f, 1.0f));
        float sharpScale = exp2(-sharpStops);
        float lobe = max(-rcasLimit, min(max(lobeRGB.r, max(lobeRGB.g, lobeRGB.b)), 0.0f)) * sharpScale;
        lobe *= nz;

        float rcpL = 1.0f / (4.0f * lobe + 1.0f);
        c = clamp((lobe * (b + d + f + h) + e) * rcpL, 0.0f, 1.0f);
    }
    if (pfx.params.y > 0.5f) {
        // Subtle optional Metal 2.4 vibrance & contrast curve
        float luma = dot(c, float3(0.2126f, 0.7152f, 0.0722f));
        float satBoost = mix(1.08f, 1.0f, clamp(luma, 0.0f, 1.0f));
        c = mix(float3(luma), c, satBoost);
        c = clamp((c - 0.5f) * 1.03f + 0.5f, 0.0f, 1.0f);
    }
    return c;
}

fragment float4 fs_blit_fsr(
    BlitOut in [[stage_in]],
    texture2d<float> tex0 [[texture(0)]],
    sampler samp0 [[sampler(0)]],
    constant PostFxUniforms& pfx [[buffer(0)]]
) {
    return float4(metalmcApplyPostFx(tex0, samp0, in.uv, pfx), 1.0f);
}

fragment float4 fs_blit_fsr_blend(
    BlitOut in [[stage_in]],
    texture2d<float> tex0 [[texture(0)]],
    sampler samp0 [[sampler(0)]],
    constant PostFxUniforms& pfx [[buffer(0)]]
) {
    float a = tex0.sample(samp0, in.uv).a;
    return float4(metalmcApplyPostFx(tex0, samp0, in.uv, pfx), a);
}

