#include <metal_stdlib>
using namespace metal;

struct GlobalUniforms {
    float4x4 projMat;       // 64B
    float4 fogColor;        // 16B
    float4 fogParams;       // 16B (x: fogStart, y: fogEnd, z: fogShape, w: unused)
    float4 light0Dir;       // 16B
    float4 light1Dir;       // 16B
    float4 screenAndTime;   // 16B (x: width, y: height, z: gameTime, w: glintAlpha)
    float4 _pad[7];         // 112B -> 256B total
};

struct DrawUniforms {
    float4x4 modelViewMat;  // 64B
    float4 colorModulator;  // 16B
    float4 drawParams;      // 16B (x: alphaCutoff)
    float4x4 textureMat;    // 64B
    float4 _pad[6];         // 96B -> 256B total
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
};

static inline float4 mcRemapZ(float4 clipPos) {
    // Matrix4fMixin produces native Metal [0, 1] NDC depth directly.
    return clipPos;
}

static inline float fogDistance(float3 pos, int fogShape) {
    if (fogShape == 0) {
        return length(pos);
    }
    return max(length(pos.xz), abs(pos.y));
}

static inline float4 applyLinearFog(float4 col, float dist, constant GlobalUniforms& g) {
    if (g.fogParams.y > g.fogParams.x) {
        float fogVal = clamp((dist - g.fogParams.x) / (g.fogParams.y - g.fogParams.x), 0.0, 1.0);
        col.rgb = mix(col.rgb, g.fogColor.rgb, fogVal * g.fogColor.a);
    }
    return col;
}

// ---------------------------------------------------------------------------
// 0. Position only (sky / silhouette / solid fill)
// ---------------------------------------------------------------------------
vertex MCVertexOut vs_position(
    MCVertexIn in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]]
) {
    MCVertexOut out;
    float4 viewPos = d.modelViewMat * float4(in.position, 1.0);
    out.position = mcRemapZ(g.projMat * viewPos);
    out.color = d.colorModulator;
    out.uv0 = float2(0.0);
    out.uv1 = float2(0.0);
    out.uv2 = float2(1.0);
    out.vertexDistance = fogDistance(viewPos.xyz, int(g.fogParams.z));
    out.normal = float3(0.0, 1.0, 0.0);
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

// ---------------------------------------------------------------------------
// 1. Position + Color (GUI quads, flat colored UI)
// ---------------------------------------------------------------------------
vertex MCVertexOut vs_position_color(
    MCVertexIn in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]]
) {
    MCVertexOut out;
    float4 viewPos = d.modelViewMat * float4(in.position, 1.0);
    out.position = mcRemapZ(g.projMat * viewPos);
    out.color = in.color * d.colorModulator;
    out.uv0 = float2(0.0);
    out.uv1 = float2(0.0);
    out.uv2 = float2(1.0);
    out.vertexDistance = fogDistance(viewPos.xyz, int(g.fogParams.z));
    out.normal = float3(0.0, 1.0, 0.0);
    return out;
}

fragment float4 fs_position_color(
    MCVertexOut in [[stage_in]],
    constant DrawUniforms& d [[buffer(2)]]
) {
    float4 col = in.color;
    if (d.drawParams.x > 0.0 && col.a < d.drawParams.x) discard_fragment();
    return col;
}

// ---------------------------------------------------------------------------
// 2. Position + Tex (panorama, blit, textured UI without vertex color)
// ---------------------------------------------------------------------------
vertex MCVertexOut vs_position_tex(
    MCVertexIn in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]]
) {
    MCVertexOut out;
    float4 viewPos = d.modelViewMat * float4(in.position, 1.0);
    out.position = mcRemapZ(g.projMat * viewPos);
    out.color = d.colorModulator;
    out.uv0 = (d.textureMat * float4(in.uv0, 0.0, 1.0)).xy;
    out.uv1 = float2(0.0);
    out.uv2 = float2(1.0);
    out.vertexDistance = fogDistance(viewPos.xyz, int(g.fogParams.z));
    out.normal = float3(0.0, 1.0, 0.0);
    return out;
}

fragment float4 fs_position_tex(
    MCVertexOut in [[stage_in]],
    constant DrawUniforms& d [[buffer(2)]],
    texture2d<float> tex0 [[texture(0)]],
    sampler samp0 [[sampler(0)]]
) {
    float4 col = tex0.sample(samp0, in.uv0) * in.color;
    if (d.drawParams.x > 0.0 && col.a < d.drawParams.x) discard_fragment();
    return col;
}

// ---------------------------------------------------------------------------
// 3. Position + Color + Tex (GUI sprites, fonts, text, particles)
// ---------------------------------------------------------------------------
vertex MCVertexOut vs_position_tex_color(
    MCVertexIn in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]]
) {
    MCVertexOut out;
    float4 viewPos = d.modelViewMat * float4(in.position, 1.0);
    out.position = mcRemapZ(g.projMat * viewPos);
    out.color = in.color * d.colorModulator;
    out.uv0 = (d.textureMat * float4(in.uv0, 0.0, 1.0)).xy;
    out.uv1 = float2(0.0);
    out.uv2 = float2(1.0);
    out.vertexDistance = fogDistance(viewPos.xyz, int(g.fogParams.z));
    out.normal = float3(0.0, 1.0, 0.0);
    return out;
}

fragment float4 fs_position_tex_color(
    MCVertexOut in [[stage_in]],
    constant DrawUniforms& d [[buffer(2)]],
    texture2d<float> tex0 [[texture(0)]],
    sampler samp0 [[sampler(0)]]
) {
    float4 col = tex0.sample(samp0, in.uv0) * in.color;
    if (d.drawParams.x > 0.0 && col.a < d.drawParams.x) discard_fragment();
    return col;
}

// ---------------------------------------------------------------------------
// 4. Terrain / Chunks (Solid, Cutout, CutoutMipped, Translucent)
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
    out.position = mcRemapZ(g.projMat * viewPos);
    out.color = in.color * d.colorModulator;
    out.uv0 = in.uv0;
    out.uv1 = float2(0.0);
    out.uv2 = clamp(float2(in.uv2) / 256.0 + (0.5 / 16.0), 0.5 / 16.0, 15.5 / 16.0);
    out.vertexDistance = fogDistance(viewPos.xyz, int(g.fogParams.z));
    out.normal = in.normal;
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
    return applyLinearFog(color, in.vertexDistance, g);
}

// Compact 20-byte TerrainVertexFormat (shaderKind == 8)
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
    out.position = g.projMat * viewPos;
    out.color = in.color * d.colorModulator;
    out.uv0 = in.uv0;
    out.uv1 = float2(0.0);
    out.uv2 = clamp(float2(in.uv2) / 256.0 + (0.5 / 16.0), 0.5 / 16.0, 15.5 / 16.0);
    out.vertexDistance = fogDistance(viewPos.xyz, int(g.fogParams.z));
    out.normal = float3(0.0, 1.0, 0.0);
    return out;
}

// ---------------------------------------------------------------------------
// 5. Entities / Items / Text with Lightmap + Directional Diffuse
// ---------------------------------------------------------------------------
vertex MCVertexOut vs_entity(
    MCVertexIn in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]]
) {
    MCVertexOut out;
    float4 viewPos = d.modelViewMat * float4(in.position, 1.0);
    out.position = mcRemapZ(g.projMat * viewPos);

    float3 viewNormal = float3x3(d.modelViewMat[0].xyz, d.modelViewMat[1].xyz, d.modelViewMat[2].xyz) * in.normal;
    float3 n = length_squared(viewNormal) > 1e-6f ? normalize(viewNormal) : float3(0.0, 1.0, 0.0);
    float light0 = max(0.0, dot(g.light0Dir.xyz, n));
    float light1 = max(0.0, dot(g.light1Dir.xyz, n));
    float lightAccum = min(1.0, (light0 + light1) * 0.6 + 0.4);

    out.color = float4(in.color.rgb * lightAccum, in.color.a) * d.colorModulator;
    out.uv0 = (d.textureMat * float4(in.uv0, 0.0, 1.0)).xy;
    out.uv1 = clamp((float2(in.uv1) + 0.5) / 16.0, 0.5 / 16.0, 15.5 / 16.0);
    out.uv2 = clamp(float2(in.uv2) / 256.0 + (0.5 / 16.0), 0.5 / 16.0, 15.5 / 16.0);
    out.vertexDistance = fogDistance(viewPos.xyz, int(g.fogParams.z));
    out.normal = float3(in.normal);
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
    float4 lightColor = tex2.sample(samp2, in.uv2);
    float4 overlayColor = tex1.sample(samp1, in.uv1);
    float4 color = texColor * in.color * lightColor;
    color.rgb = mix(overlayColor.rgb, color.rgb, overlayColor.a);
    return applyLinearFog(color, in.vertexDistance, g);
}

// ---------------------------------------------------------------------------
// 6. Lines (rendertype_lines with clip-space normal extrusion)
// ---------------------------------------------------------------------------
vertex MCVertexOut vs_lines(
    MCVertexIn in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]],
    uint vid [[vertex_id]]
) {
    MCVertexOut out;
    const float VIEW_SHRINK = 1.0 - (1.0 / 256.0);
    float4 linePosStart = g.projMat * (d.modelViewMat * float4(in.position, 1.0));
    float4 linePosEnd   = g.projMat * (d.modelViewMat * float4(in.position + in.normal, 1.0));

    float2 screenSize = max(g.screenAndTime.xy, float2(1.0));
    float3 ndc1 = linePosStart.xyz / linePosStart.w;
    float3 ndc2 = linePosEnd.xyz / linePosEnd.w;

    float2 lineScreenDirection = normalize((ndc2.xy - ndc1.xy) * screenSize);
    float2 lineOffset = float2(-lineScreenDirection.y, lineScreenDirection.x) * 2.0 / screenSize;
    if (lineOffset.x < 0.0) {
        lineOffset *= -1.0;
    }

    float4 pos = linePosStart;
    if ((vid & 1u) == 0u) {
        pos.xy += lineOffset * pos.w;
    } else {
        pos.xy -= lineOffset * pos.w;
    }
    pos.xyz *= VIEW_SHRINK;

    out.position = mcRemapZ(pos);
    out.color = in.color * d.colorModulator;
    out.uv0 = float2(0.0);
    out.uv1 = float2(0.0);
    out.uv2 = float2(1.0);
    out.vertexDistance = fogDistance((d.modelViewMat * float4(in.position, 1.0)).xyz, int(g.fogParams.z));
    out.normal = in.normal;
    return out;
}

fragment float4 fs_lines(
    MCVertexOut in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]]
) {
    float4 col = in.color;
    if (d.drawParams.x > 0.0 && col.a < d.drawParams.x) discard_fragment();
    return applyLinearFog(col, in.vertexDistance, g);
}

// ---------------------------------------------------------------------------
// 7. Clouds (Position + Color + Fog)
// ---------------------------------------------------------------------------
vertex MCVertexOut vs_clouds(
    MCVertexIn in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]]
) {
    MCVertexOut out;
    float4 viewPos = d.modelViewMat * float4(in.position, 1.0);
    out.position = mcRemapZ(g.projMat * viewPos);
    out.color = in.color * d.colorModulator;
    out.uv0 = float2(0.0);
    out.uv1 = float2(0.0);
    out.uv2 = float2(1.0);
    out.vertexDistance = fogDistance(viewPos.xyz, int(g.fogParams.z));
    out.normal = in.normal;
    return out;
}

fragment float4 fs_clouds(
    MCVertexOut in [[stage_in]],
    constant GlobalUniforms& g [[buffer(1)]],
    constant DrawUniforms& d [[buffer(2)]]
) {
    float4 col = in.color;
    if (d.drawParams.x > 0.0 && col.a < d.drawParams.x) discard_fragment();
    return applyLinearFog(col, in.vertexDistance, g);
}

// ---------------------------------------------------------------------------
// 8. Fullscreen Blit (Offscreen RenderTarget -> Swapchain Drawable)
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
