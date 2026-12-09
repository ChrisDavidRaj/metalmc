#include <metal_stdlib>
using namespace metal;

struct MetalUniforms {
    float4x4 modelViewMat;
    float4x4 projMat;
    float4 colorModulator;
    float4 fogColor;
    float4 fogParams;      // x: fogStart, y: fogEnd, z: fogShape (0=sphere,1=cyl), w: alphaCutoff
    float4 light0Dir;
    float4 light1Dir;
    float4 screenAndTime;  // x: width, y: height, z: gameTime, w: glintAlpha
    float4 chunkOffset;    // xyz: chunk offset
    float4x4 textureMat;   // texture UV transform (glint / animated GUI)
};

// Unified Vertex Input covering all Minecraft Blaze3D attributes via MTLVertexDescriptor defaults.
// Attributes not present in a VertexFormat default to (0,0,0,1) in Metal when unbound,
// or we supply per-shader defaults in vertex stage via shaderKind flags.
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
    // OpenGL NDC z in [-w, w] -> Metal NDC z in [0, w]
    clipPos.z = 0.5 * (clipPos.z + clipPos.w);
    return clipPos;
}

static inline float fogDistance(float3 pos, int fogShape) {
    if (fogShape == 0) {
        return length(pos);
    }
    return max(length(pos.xz), abs(pos.y));
}

// ---------------------------------------------------------------------------
// 1. Position only (sky / silhouette / solid fill)
// ---------------------------------------------------------------------------
vertex MCVertexOut vs_position(MCVertexIn in [[stage_in]], constant MetalUniforms& u [[buffer(1)]]) {
    MCVertexOut out;
    float4 viewPos = u.modelViewMat * float4(in.position, 1.0);
    out.position = mcRemapZ(u.projMat * viewPos);
    out.color = u.colorModulator;
    out.uv0 = float2(0.0);
    out.uv1 = float2(0.0);
    out.uv2 = float2(1.0);
    out.vertexDistance = fogDistance(viewPos.xyz, int(u.fogParams.z));
    out.normal = float3(0.0, 1.0, 0.0);
    return out;
}

fragment float4 fs_position(MCVertexOut in [[stage_in]], constant MetalUniforms& u [[buffer(1)]]) {
    float4 col = in.color;
    if (u.fogParams.w > 0.0 && col.a < u.fogParams.w) discard_fragment();
    if (u.fogParams.y > u.fogParams.x) {
        float fogVal = clamp((in.vertexDistance - u.fogParams.x) / (u.fogParams.y - u.fogParams.x), 0.0, 1.0);
        col.rgb = mix(col.rgb, u.fogColor.rgb, fogVal * u.fogColor.a);
    }
    return col;
}

// ---------------------------------------------------------------------------
// 2. Position + Color (GUI quads, debug lines, flat colored UI)
// ---------------------------------------------------------------------------
vertex MCVertexOut vs_position_color(MCVertexIn in [[stage_in]], constant MetalUniforms& u [[buffer(1)]]) {
    MCVertexOut out;
    float4 viewPos = u.modelViewMat * float4(in.position, 1.0);
    out.position = mcRemapZ(u.projMat * viewPos);
    out.color = in.color * u.colorModulator;
    out.uv0 = float2(0.0);
    out.uv1 = float2(0.0);
    out.uv2 = float2(1.0);
    out.vertexDistance = fogDistance(viewPos.xyz, int(u.fogParams.z));
    out.normal = float3(0.0, 1.0, 0.0);
    return out;
}

fragment float4 fs_position_color(MCVertexOut in [[stage_in]], constant MetalUniforms& u [[buffer(1)]]) {
    float4 col = in.color;
    if (u.fogParams.w > 0.0 && col.a < u.fogParams.w) discard_fragment();
    return col;
}

// ---------------------------------------------------------------------------
// 3. Position + Tex (panorama, blit, textured UI without vertex color)
// ---------------------------------------------------------------------------
vertex MCVertexOut vs_position_tex(MCVertexIn in [[stage_in]], constant MetalUniforms& u [[buffer(1)]]) {
    MCVertexOut out;
    float4 viewPos = u.modelViewMat * float4(in.position, 1.0);
    out.position = mcRemapZ(u.projMat * viewPos);
    out.color = u.colorModulator;
    out.uv0 = (u.textureMat * float4(in.uv0, 0.0, 1.0)).xy;
    out.uv1 = float2(0.0);
    out.uv2 = float2(1.0);
    out.vertexDistance = fogDistance(viewPos.xyz, int(u.fogParams.z));
    out.normal = float3(0.0, 1.0, 0.0);
    return out;
}

fragment float4 fs_position_tex(
    MCVertexOut in [[stage_in]],
    constant MetalUniforms& u [[buffer(1)]],
    texture2d<float> tex0 [[texture(0)]],
    sampler samp0 [[sampler(0)]]
) {
    float4 col = tex0.sample(samp0, in.uv0) * in.color;
    if (u.fogParams.w > 0.0 && col.a < u.fogParams.w) discard_fragment();
    return col;
}

// ---------------------------------------------------------------------------
// 4. Position + Color + Tex (GUI sprites, fonts, text, particles)
// ---------------------------------------------------------------------------
vertex MCVertexOut vs_position_tex_color(MCVertexIn in [[stage_in]], constant MetalUniforms& u [[buffer(1)]]) {
    MCVertexOut out;
    float4 viewPos = u.modelViewMat * float4(in.position, 1.0);
    out.position = mcRemapZ(u.projMat * viewPos);
    out.color = in.color * u.colorModulator;
    out.uv0 = (u.textureMat * float4(in.uv0, 0.0, 1.0)).xy;
    out.uv1 = float2(0.0);
    out.uv2 = float2(1.0);
    out.vertexDistance = fogDistance(viewPos.xyz, int(u.fogParams.z));
    out.normal = float3(0.0, 1.0, 0.0);
    return out;
}

fragment float4 fs_position_tex_color(
    MCVertexOut in [[stage_in]],
    constant MetalUniforms& u [[buffer(1)]],
    texture2d<float> tex0 [[texture(0)]],
    sampler samp0 [[sampler(0)]]
) {
    float4 col = tex0.sample(samp0, in.uv0) * in.color;
    if (u.fogParams.w > 0.0 && col.a < u.fogParams.w) discard_fragment();
    return col;
}

// ---------------------------------------------------------------------------
// 5. Terrain / Chunks (Solid, Cutout, CutoutMipped, Translucent)
// ---------------------------------------------------------------------------
vertex MCVertexOut vs_terrain(MCVertexIn in [[stage_in]], constant MetalUniforms& u [[buffer(1)]]) {
    MCVertexOut out;
    float3 worldPos = in.position + u.chunkOffset.xyz;
    float4 viewPos = u.modelViewMat * float4(worldPos, 1.0);
    out.position = mcRemapZ(u.projMat * viewPos);
    out.color = in.color * u.colorModulator;
    out.uv0 = in.uv0;
    out.uv1 = float2(0.0);
    // Minecraft lightmap short2 (0..240) mapped into [0.03125 .. 0.96875]
    out.uv2 = clamp(float2(in.uv2) / 256.0 + (0.5 / 16.0), 0.5 / 16.0, 15.5 / 16.0);
    out.vertexDistance = fogDistance(viewPos.xyz, int(u.fogParams.z));
    out.normal = in.normal;
    return out;
}

fragment float4 fs_terrain(
    MCVertexOut in [[stage_in]],
    constant MetalUniforms& u [[buffer(1)]],
    texture2d<float> tex0 [[texture(0)]],
    texture2d<float> tex2 [[texture(2)]],
    sampler samp0 [[sampler(0)]],
    sampler samp2 [[sampler(2)]]
) {
    float4 texColor = tex0.sample(samp0, in.uv0);
    if (u.fogParams.w > 0.0 && texColor.a < u.fogParams.w) discard_fragment();
    float4 lightColor = tex2.sample(samp2, in.uv2);
    float4 color = texColor * in.color * lightColor;
    // Linear fog blend
    if (u.fogParams.y > u.fogParams.x) {
        float fogVal = clamp((in.vertexDistance - u.fogParams.x) / (u.fogParams.y - u.fogParams.x), 0.0, 1.0);
        color.rgb = mix(color.rgb, u.fogColor.rgb, fogVal * u.fogColor.a);
    }
    return color;
}

// ---------------------------------------------------------------------------
// 6. Entities / Items / Text with Lightmap + Directional Diffuse
// ---------------------------------------------------------------------------
vertex MCVertexOut vs_entity(MCVertexIn in [[stage_in]], constant MetalUniforms& u [[buffer(1)]]) {
    MCVertexOut out;
    float4 viewPos = u.modelViewMat * float4(in.position, 1.0);
    out.position = mcRemapZ(u.projMat * viewPos);

    float3 n = normalize(in.normal);
    float light0 = max(0.0, dot(u.light0Dir.xyz, n));
    float light1 = max(0.0, dot(u.light1Dir.xyz, n));
    float lightAccum = min(1.0, (light0 + light1) * 0.6 + 0.4);

    out.color = float4(in.color.rgb * lightAccum, in.color.a) * u.colorModulator;
    out.uv0 = (u.textureMat * float4(in.uv0, 0.0, 1.0)).xy;
    out.uv1 = clamp((float2(in.uv1) + 0.5) / 16.0, 0.5 / 16.0, 15.5 / 16.0);
    out.uv2 = clamp(float2(in.uv2) / 256.0 + (0.5 / 16.0), 0.5 / 16.0, 15.5 / 16.0);
    out.vertexDistance = fogDistance(viewPos.xyz, int(u.fogParams.z));
    out.normal = float3(in.normal);
    return out;
}

fragment float4 fs_entity(
    MCVertexOut in [[stage_in]],
    constant MetalUniforms& u [[buffer(1)]],
    texture2d<float> tex0 [[texture(0)]],
    texture2d<float> tex1 [[texture(1)]],
    texture2d<float> tex2 [[texture(2)]],
    sampler samp0 [[sampler(0)]],
    sampler samp1 [[sampler(1)]],
    sampler samp2 [[sampler(2)]]
) {
    float4 texColor = tex0.sample(samp0, in.uv0);
    if (u.fogParams.w > 0.0 && texColor.a < u.fogParams.w) discard_fragment();
    float4 lightColor = tex2.sample(samp2, in.uv2);
    float4 overlayColor = tex1.sample(samp1, in.uv1);
    float4 color = texColor * in.color * lightColor;
    color.rgb = mix(overlayColor.rgb, color.rgb, overlayColor.a);
    if (u.fogParams.y > u.fogParams.x) {
        float fogVal = clamp((in.vertexDistance - u.fogParams.x) / (u.fogParams.y - u.fogParams.x), 0.0, 1.0);
        color.rgb = mix(color.rgb, u.fogColor.rgb, fogVal * u.fogColor.a);
    }
    return color;
}

// ---------------------------------------------------------------------------
// 7. Fullscreen Blit (Offscreen RenderTarget -> Swapchain Drawable)
// ---------------------------------------------------------------------------
struct BlitOut {
    float4 position [[position]];
    float2 uv;
};

vertex BlitOut vs_blit(uint vid [[vertex_id]]) {
    // Fullscreen triangle covering [-1, 3]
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
