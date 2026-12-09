// MetalMC Native Objective-C++ / Apple Metal Backend (macOS x86_64)
// Spec: antigravity/metalmc/docs/metalmc_locked.md

#import <Cocoa/Cocoa.h>
#import <Metal/Metal.h>
#import <QuartzCore/QuartzCore.h>
#include <jni.h>

#include <algorithm>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <string>
#include <unordered_map>
#include <vector>

namespace {

constexpr int kMaxFramesInFlight = 3;
constexpr size_t kRingBufferBytes = 16 * 1024 * 1024; // 16 MB per frame slot

struct alignas(16) MetalUniforms {
    float modelViewMat[16];
    float projMat[16];
    float colorModulator[4];
    float fogColor[4];
    float fogParams[4];
    float light0Dir[4];
    float light1Dir[4];
    float screenAndTime[4];
    float chunkOffset[4];
    float textureMat[16];
};

struct VertexFormatDesc {
    int stride;
    int posOff;
    int colorOff;
    int uv0Off;
    int uv1Off;
    int uv2Off;
    int normalOff;
};

struct MetalTex {
    id<MTLTexture> texture = nil;
    id<MTLSamplerState> sampler = nil;
    int width = 0;
    int height = 0;
    int maxMipLevel = 0;
    MTLPixelFormat pixelFormat = MTLPixelFormatRGBA8Unorm;
    bool linearFilter = false;
    bool clampEdge = false;
};

struct MetalFBO {
    id<MTLTexture> colorTex = nil;
    id<MTLTexture> depthTex = nil;
    int colorTexId = 0;
    int width = 0;
    int height = 0;
    bool useDepth = true;
    float clearColor[4] = {0.0f, 0.0f, 0.0f, 1.0f};
    float clearDepth = 1.0f;
    bool colorCleared = false;
    bool depthCleared = false;
};

struct PipelineStateParams {
    int shaderKind = 3; // default position_tex_color
    int vertexFormatId = 0;
    int blendSrcRgb = 0x0302;   // GL_SRC_ALPHA
    int blendDstRgb = 0x0303;   // GL_ONE_MINUS_SRC_ALPHA
    int blendSrcAlpha = 1;      // GL_ONE
    int blendDstAlpha = 0x0303; // GL_ONE_MINUS_SRC_ALPHA
    int blendOp = 0x8006;       // GL_FUNC_ADD
    bool blendEnabled = false;
    bool depthTest = false;
    bool depthWrite = true;
    int depthFunc = 0x0203;     // GL_LEQUAL
    bool cullEnabled = true;
    int colorMask = 0xF;
    bool polyOffset = false;
    float polyFactor = 0.0f;
    float polyUnits = 0.0f;
};

struct MetalContext {
    NSWindow *nsWindow = nil;
    CAMetalLayer *metalLayer = nil;
    id<MTLDevice> device = nil;
    id<MTLCommandQueue> commandQueue = nil;
    id<MTLLibrary> shaderLib = nil;
    id<MTLFunction> vsFuncs[6] = {nil};
    id<MTLFunction> fsFuncs[6] = {nil};

    dispatch_semaphore_t inFlightSemaphore = nullptr;
    uint64_t frameIndex = 0;

    id<MTLBuffer> ringBuffers[kMaxFramesInFlight] = {nil, nil, nil};
    size_t ringOffsets[kMaxFramesInFlight] = {0, 0, 0};
    std::vector<id<MTLBuffer>> overflowBuffers[kMaxFramesInFlight];

    id<MTLTexture> mainDepthTex = nil;
    id<MTLTexture> fallbackWhiteTex = nil;
    id<MTLBuffer> dummyAttrBuffer = nil;
    id<MTLSamplerState> samplerNearestRepeat = nil;
    id<MTLSamplerState> samplerLinearClamp = nil;
    id<MTLSamplerState> samplerLinearRepeat = nil;
    id<MTLSamplerState> samplerNearestClamp = nil;

    id<MTLCommandBuffer> commandBuffer = nil;
    id<CAMetalDrawable> currentDrawable = nil;
    id<MTLRenderCommandEncoder> activeEncoder = nil;

    // Transient per-encoder state cache (eliminates redundant Metal API bindings)
    id<MTLRenderPipelineState> activePso = nil;
    id<MTLDepthStencilState> activeDepthState = nil;
    int activeCull = -1;
    float activePolyUnits = -9999.0f;
    float activePolyFactor = -9999.0f;
    id<MTLTexture> activeTexPtrs[3] = {nil, nil, nil};
    id<MTLSamplerState> activeSamps[3] = {nil, nil, nil};
    bool activeDummyBound = false;
    bool uniformsDirty = true;

    int drawableWidth = 1;
    int drawableHeight = 1;
    bool drawableClearedThisFrame = false;
    float mainClearColor[4] = {0.0f, 0.0f, 0.0f, 1.0f};
    float mainClearDepth = 1.0f;

    int boundFboId = 0;
    int viewport[4] = {0, 0, 1, 1};
    bool scissorEnabled = false;
    int scissor[4] = {0, 0, 1, 1};

    int diagDrawImmediate = 0;
    int diagDrawIndexed = 0;
    int diagBlit = 0;
    int diagClear = 0;
    int prevImmCount = 0;
    int transitionFramesLeft = 0;
    uint64_t firstWorldDrawFrame = 0;
    bool diagTrace = false;
    std::string dumpDir;

    PipelineStateParams state;
    MetalUniforms uniforms;

    int nextTexId = 100000;
    int nextBufId = 1;
    int nextFboId = 1;
    int boundTextures[16] = {0};

    std::vector<VertexFormatDesc> vertexFormats;
    std::unordered_map<int, MetalTex> textures;
    std::unordered_map<int, id<MTLBuffer>> buffers;
    std::unordered_map<int, MetalFBO> fbos;
    std::unordered_map<uint64_t, id<MTLRenderPipelineState>> pipelineCache;
    std::unordered_map<uint32_t, id<MTLDepthStencilState>> depthCache;
    id<MTLRenderPipelineState> blitPipeline = nil;
};

static MTLBlendFactor glToMetalBlend(int glFactor) {
    switch (glFactor) {
        case 0:      return MTLBlendFactorZero;
        case 1:      return MTLBlendFactorOne;
        case 0x0300: return MTLBlendFactorSourceColor;
        case 0x0301: return MTLBlendFactorOneMinusSourceColor;
        case 0x0302: return MTLBlendFactorSourceAlpha;
        case 0x0303: return MTLBlendFactorOneMinusSourceAlpha;
        case 0x0304: return MTLBlendFactorDestinationAlpha;
        case 0x0305: return MTLBlendFactorOneMinusDestinationAlpha;
        case 0x0306: return MTLBlendFactorDestinationColor;
        case 0x0307: return MTLBlendFactorOneMinusDestinationColor;
        case 0x0308: return MTLBlendFactorSourceAlphaSaturated;
        default:     return MTLBlendFactorOne;
    }
}

static MTLBlendOperation glToMetalBlendOp(int glOp) {
    switch (glOp) {
        case 0x800A: return MTLBlendOperationSubtract;
        case 0x800B: return MTLBlendOperationReverseSubtract;
        case 0x8007: return MTLBlendOperationMin;
        case 0x8008: return MTLBlendOperationMax;
        default:     return MTLBlendOperationAdd;
    }
}

static MTLCompareFunction glToMetalCompare(int glFunc) {
    switch (glFunc) {
        case 0x0200: return MTLCompareFunctionNever;
        case 0x0201: return MTLCompareFunctionLess;
        case 0x0202: return MTLCompareFunctionEqual;
        case 0x0203: return MTLCompareFunctionLessEqual;
        case 0x0204: return MTLCompareFunctionGreater;
        case 0x0205: return MTLCompareFunctionNotEqual;
        case 0x0206: return MTLCompareFunctionGreaterEqual;
        case 0x0207: return MTLCompareFunctionAlways;
        default:     return MTLCompareFunctionLessEqual;
    }
}

static MTLPrimitiveType mcModeToMetal(int glMode) {
    switch (glMode) {
        case 1:  return MTLPrimitiveTypeLine;
        case 3:  return MTLPrimitiveTypeLineStrip;
        case 4:  return MTLPrimitiveTypeTriangle;
        case 5:  return MTLPrimitiveTypeTriangleStrip;
        case 7:  return MTLPrimitiveTypeTriangle; // QUADS rendered via sequential quad index buffer
        default: return MTLPrimitiveTypeTriangle;
    }
}

static uint64_t hashPipeline(const PipelineStateParams &p, MTLPixelFormat colorFmt, MTLPixelFormat depthFmt) {
    uint64_t h = 14695981039346656037ULL;
    auto mix = [&](uint64_t v) {
        h ^= v;
        h *= 1099511628211ULL;
    };
    mix(static_cast<uint64_t>(p.shaderKind));
    mix(static_cast<uint64_t>(p.vertexFormatId));
    mix(static_cast<uint64_t>(p.blendEnabled ? 1 : 0));
    mix(static_cast<uint64_t>(p.blendSrcRgb));
    mix(static_cast<uint64_t>(p.blendDstRgb));
    mix(static_cast<uint64_t>(p.blendSrcAlpha));
    mix(static_cast<uint64_t>(p.blendDstAlpha));
    mix(static_cast<uint64_t>(p.blendOp));
    mix(static_cast<uint64_t>(p.colorMask));
    mix(static_cast<uint64_t>(colorFmt));
    mix(static_cast<uint64_t>(depthFmt));
    return h;
}

static void createDepthTexture(MetalContext *ctx, int w, int h) {
    if (w <= 0 || h <= 0) return;
    MTLTextureDescriptor *desc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatDepth32Float
                                                                                    width:static_cast<NSUInteger>(w)
                                                                                   height:static_cast<NSUInteger>(h)
                                                                                mipmapped:NO];
    desc.usage = MTLTextureUsageRenderTarget;
    desc.storageMode = MTLStorageModePrivate;
    ctx->mainDepthTex = [ctx->device newTextureWithDescriptor:desc];
}

static void endActiveEncoder(MetalContext *ctx) {
    if (ctx->activeEncoder != nil) {
        [ctx->activeEncoder endEncoding];
        ctx->activeEncoder = nil;
    }
}

static id<MTLRenderPipelineState> getOrCreatePipeline(MetalContext *ctx, MTLPixelFormat colorFmt, MTLPixelFormat depthFmt) {
    uint64_t key = hashPipeline(ctx->state, colorFmt, depthFmt);
    auto it = ctx->pipelineCache.find(key);
    if (it != ctx->pipelineCache.end()) {
        return it->second;
    }

    int k = (ctx->state.shaderKind >= 0 && ctx->state.shaderKind <= 5) ? ctx->state.shaderKind : 3;
    id<MTLFunction> vsFunc = ctx->vsFuncs[k];
    id<MTLFunction> fsFunc = ctx->fsFuncs[k];
    if (!vsFunc || !fsFunc) return nil;

    MTLRenderPipelineDescriptor *desc = [[MTLRenderPipelineDescriptor alloc] init];
    desc.vertexFunction = vsFunc;
    desc.fragmentFunction = fsFunc;
    desc.colorAttachments[0].pixelFormat = colorFmt;
    desc.depthAttachmentPixelFormat = depthFmt;

    MTLColorWriteMask mask = MTLColorWriteMaskNone;
    if (ctx->state.colorMask & 1) mask |= MTLColorWriteMaskRed;
    if (ctx->state.colorMask & 2) mask |= MTLColorWriteMaskGreen;
    if (ctx->state.colorMask & 4) mask |= MTLColorWriteMaskBlue;
    if (ctx->state.colorMask & 8) mask |= MTLColorWriteMaskAlpha;
    desc.colorAttachments[0].writeMask = mask;

    if (ctx->state.blendEnabled) {
        MTLBlendOperation bop = glToMetalBlendOp(ctx->state.blendOp);
        desc.colorAttachments[0].blendingEnabled = YES;
        desc.colorAttachments[0].rgbBlendOperation = bop;
        desc.colorAttachments[0].alphaBlendOperation = bop;
        desc.colorAttachments[0].sourceRGBBlendFactor = glToMetalBlend(ctx->state.blendSrcRgb);
        desc.colorAttachments[0].destinationRGBBlendFactor = glToMetalBlend(ctx->state.blendDstRgb);
        desc.colorAttachments[0].sourceAlphaBlendFactor = glToMetalBlend(ctx->state.blendSrcAlpha);
        desc.colorAttachments[0].destinationAlphaBlendFactor = glToMetalBlend(ctx->state.blendDstAlpha);
    }

    int fmtIdx = ctx->state.vertexFormatId;
    if (fmtIdx >= 0 && fmtIdx < static_cast<int>(ctx->vertexFormats.size())) {
        const VertexFormatDesc &vf = ctx->vertexFormats[fmtIdx];
        MTLVertexDescriptor *vd = [MTLVertexDescriptor vertexDescriptor];
        if (vf.posOff >= 0) {
            vd.attributes[0].format = MTLVertexFormatFloat3;
            vd.attributes[0].offset = static_cast<NSUInteger>(vf.posOff);
            vd.attributes[0].bufferIndex = 0;
        }
        vd.attributes[1].format = MTLVertexFormatUChar4Normalized;
        vd.attributes[1].offset = (vf.colorOff >= 0) ? static_cast<NSUInteger>(vf.colorOff) : 0;
        vd.attributes[1].bufferIndex = (vf.colorOff >= 0) ? 0 : 2;

        vd.attributes[2].format = MTLVertexFormatFloat2;
        vd.attributes[2].offset = (vf.uv0Off >= 0) ? static_cast<NSUInteger>(vf.uv0Off) : 4;
        vd.attributes[2].bufferIndex = (vf.uv0Off >= 0) ? 0 : 2;

        vd.attributes[3].format = MTLVertexFormatShort2;
        vd.attributes[3].offset = (vf.uv1Off >= 0) ? static_cast<NSUInteger>(vf.uv1Off) : 12;
        vd.attributes[3].bufferIndex = (vf.uv1Off >= 0) ? 0 : 2;

        vd.attributes[4].format = MTLVertexFormatShort2;
        vd.attributes[4].offset = (vf.uv2Off >= 0) ? static_cast<NSUInteger>(vf.uv2Off) : 16;
        vd.attributes[4].bufferIndex = (vf.uv2Off >= 0) ? 0 : 2;

        vd.attributes[5].format = MTLVertexFormatChar3Normalized;
        vd.attributes[5].offset = (vf.normalOff >= 0) ? static_cast<NSUInteger>(vf.normalOff) : 20;
        vd.attributes[5].bufferIndex = (vf.normalOff >= 0) ? 0 : 2;

        vd.layouts[0].stride = static_cast<NSUInteger>(std::max(4, vf.stride));
        vd.layouts[0].stepFunction = MTLVertexStepFunctionPerVertex;

        vd.layouts[2].stride = 64;
        vd.layouts[2].stepFunction = MTLVertexStepFunctionConstant;
        vd.layouts[2].stepRate = 0;
        desc.vertexDescriptor = vd;
    }

    NSError *err = nil;
    id<MTLRenderPipelineState> pso = [ctx->device newRenderPipelineStateWithDescriptor:desc error:&err];
    if (err || !pso) {
        NSLog(@"[MetalMC] Pipeline creation failed: %@", err);
        return nil;
    }
    ctx->pipelineCache[key] = pso;
    return pso;
}

static id<MTLDepthStencilState> getOrCreateDepthState(MetalContext *ctx) {
    uint32_t key = (ctx->state.depthTest ? 1U : 0U)
                 | ((ctx->state.depthWrite ? 1U : 0U) << 1)
                 | (static_cast<uint32_t>(ctx->state.depthFunc & 0xFFFF) << 2);
    auto it = ctx->depthCache.find(key);
    if (it != ctx->depthCache.end()) return it->second;

    MTLDepthStencilDescriptor *dd = [[MTLDepthStencilDescriptor alloc] init];
    dd.depthCompareFunction = ctx->state.depthTest ? glToMetalCompare(ctx->state.depthFunc) : MTLCompareFunctionAlways;
    dd.depthWriteEnabled = ctx->state.depthWrite ? YES : NO;
    id<MTLDepthStencilState> ds = [ctx->device newDepthStencilStateWithDescriptor:dd];
    ctx->depthCache[key] = ds;
    return ds;
}

static bool ensureEncoder(MetalContext *ctx) {
    if (ctx->activeEncoder != nil) return true;
    if (ctx->commandBuffer == nil) return false;
    if (ctx->drawableWidth <= 0 || ctx->drawableHeight <= 0) return false;

    MTLRenderPassDescriptor *rpd = [MTLRenderPassDescriptor renderPassDescriptor];
    int targetW = ctx->drawableWidth;
    int targetH = ctx->drawableHeight;

    if (ctx->boundFboId != 0) {
        auto it = ctx->fbos.find(ctx->boundFboId);
        if (it == ctx->fbos.end() || it->second.colorTex == nil) return false;
        MetalFBO &fbo = it->second;
        targetW = fbo.width;
        targetH = fbo.height;

        rpd.colorAttachments[0].texture = fbo.colorTex;
        rpd.colorAttachments[0].storeAction = MTLStoreActionStore;
        if (!fbo.colorCleared) {
            rpd.colorAttachments[0].loadAction = MTLLoadActionClear;
            rpd.colorAttachments[0].clearColor = MTLClearColorMake(fbo.clearColor[0], fbo.clearColor[1], fbo.clearColor[2], fbo.clearColor[3]);
            fbo.colorCleared = true;
        } else {
            rpd.colorAttachments[0].loadAction = MTLLoadActionLoad;
        }

        if (fbo.useDepth && fbo.depthTex != nil) {
            rpd.depthAttachment.texture = fbo.depthTex;
            rpd.depthAttachment.storeAction = MTLStoreActionStore;
            if (!fbo.depthCleared) {
                rpd.depthAttachment.loadAction = MTLLoadActionClear;
                rpd.depthAttachment.clearDepth = fbo.clearDepth;
                fbo.depthCleared = true;
            } else {
                rpd.depthAttachment.loadAction = MTLLoadActionLoad;
            }
        }
    } else {
        if (ctx->metalLayer == nil) return false;
        if (ctx->currentDrawable == nil) {
            ctx->currentDrawable = [ctx->metalLayer nextDrawable];
            if (ctx->currentDrawable == nil) return false;
        }
        rpd.colorAttachments[0].texture = ctx->currentDrawable.texture;
        rpd.colorAttachments[0].storeAction = MTLStoreActionStore;
        if (!ctx->drawableClearedThisFrame) {
            rpd.colorAttachments[0].loadAction = MTLLoadActionClear;
            rpd.colorAttachments[0].clearColor = MTLClearColorMake(ctx->mainClearColor[0], ctx->mainClearColor[1], ctx->mainClearColor[2], ctx->mainClearColor[3]);
            ctx->drawableClearedThisFrame = true;
        } else {
            rpd.colorAttachments[0].loadAction = MTLLoadActionLoad;
        }

        if (ctx->mainDepthTex != nil) {
            rpd.depthAttachment.texture = ctx->mainDepthTex;
            rpd.depthAttachment.storeAction = MTLStoreActionDontCare;
            rpd.depthAttachment.loadAction = MTLLoadActionClear;
            rpd.depthAttachment.clearDepth = ctx->mainClearDepth;
        }
    }

    ctx->activeEncoder = [ctx->commandBuffer renderCommandEncoderWithDescriptor:rpd];
    if (ctx->activeEncoder == nil) return false;

    ctx->activePso = nil;
    ctx->activeDepthState = nil;
    ctx->activeCull = -1;
    ctx->activePolyUnits = -9999.0f;
    ctx->activePolyFactor = -9999.0f;
    ctx->activeTexPtrs[0] = ctx->activeTexPtrs[1] = ctx->activeTexPtrs[2] = nil;
    ctx->activeSamps[0] = ctx->activeSamps[1] = ctx->activeSamps[2] = nil;
    ctx->activeDummyBound = false;
    ctx->uniformsDirty = true;

    // Apply current viewport
    int vx = std::max(0, ctx->viewport[0]);
    int vy = std::max(0, ctx->viewport[1]);
    int vw = std::max(1, std::min(ctx->viewport[2], targetW));
    int vh = std::max(1, std::min(ctx->viewport[3], targetH));
    // OpenGL viewport origin is bottom-left; Metal is top-left
    int metalY = std::max(0, targetH - (vy + vh));
    MTLViewport vp{static_cast<double>(vx), static_cast<double>(metalY), static_cast<double>(vw), static_cast<double>(vh), 0.0, 1.0};
    [ctx->activeEncoder setViewport:vp];

    if (ctx->scissorEnabled) {
        int sx = std::max(0, ctx->scissor[0]);
        int sy = std::max(0, targetH - (ctx->scissor[1] + ctx->scissor[3]));
        int sw = std::max(0, std::min(ctx->scissor[2], targetW - sx));
        int sh = std::max(0, std::min(ctx->scissor[3], targetH - sy));
        MTLScissorRect sr{static_cast<NSUInteger>(sx), static_cast<NSUInteger>(sy), static_cast<NSUInteger>(sw), static_cast<NSUInteger>(sh)};
        [ctx->activeEncoder setScissorRect:sr];
    }
    return true;
}

static id<MTLBuffer> allocRingBytes(MetalContext *ctx, const void *src, size_t bytes, NSUInteger *outOffset) {
    size_t aligned = (bytes + 255) & ~size_t(255);
    int slot = static_cast<int>(ctx->frameIndex % kMaxFramesInFlight);
    if (ctx->ringOffsets[slot] + aligned <= kRingBufferBytes) {
        id<MTLBuffer> buf = ctx->ringBuffers[slot];
        size_t off = ctx->ringOffsets[slot];
        std::memcpy(static_cast<uint8_t *>([buf contents]) + off, src, bytes);
        ctx->ringOffsets[slot] += aligned;
        *outOffset = static_cast<NSUInteger>(off);
        return buf;
    }
    // Overflow fallback (never crash on huge frame)
    id<MTLBuffer> extra = [ctx->device newBufferWithBytes:src length:std::max<size_t>(4, bytes) options:MTLResourceStorageModeShared];
    ctx->overflowBuffers[slot].push_back(extra);
    *outOffset = 0;
    return extra;
}

static void bindActiveTexturesAndState(MetalContext *ctx) {
    MTLPixelFormat colorFmt = MTLPixelFormatBGRA8Unorm;
    MTLPixelFormat depthFmt = MTLPixelFormatDepth32Float;
    if (ctx->boundFboId != 0) {
        auto it = ctx->fbos.find(ctx->boundFboId);
        if (it != ctx->fbos.end()) {
            colorFmt = MTLPixelFormatRGBA8Unorm;
            depthFmt = it->second.useDepth ? MTLPixelFormatDepth32Float : MTLPixelFormatInvalid;
        }
    }

    id<MTLRenderPipelineState> pso = getOrCreatePipeline(ctx, colorFmt, depthFmt);
    if (pso && pso != ctx->activePso) {
        [ctx->activeEncoder setRenderPipelineState:pso];
        ctx->activePso = pso;
    }
    if (depthFmt != MTLPixelFormatInvalid) {
        id<MTLDepthStencilState> ds = getOrCreateDepthState(ctx);
        if (ds != ctx->activeDepthState) {
            [ctx->activeEncoder setDepthStencilState:ds];
            ctx->activeDepthState = ds;
        }
    }
    int wantCull = ctx->state.cullEnabled ? 1 : 0;
    if (wantCull != ctx->activeCull) {
        [ctx->activeEncoder setCullMode:ctx->state.cullEnabled ? MTLCullModeBack : MTLCullModeNone];
        [ctx->activeEncoder setFrontFacingWinding:MTLWindingCounterClockwise];
        ctx->activeCull = wantCull;
    }
    float wantUnits = ctx->state.polyOffset ? ctx->state.polyUnits : 0.0f;
    float wantFactor = ctx->state.polyOffset ? ctx->state.polyFactor : 0.0f;
    if (wantUnits != ctx->activePolyUnits || wantFactor != ctx->activePolyFactor) {
        [ctx->activeEncoder setDepthBias:wantUnits slopeScale:wantFactor clamp:0.0f];
        ctx->activePolyUnits = wantUnits;
        ctx->activePolyFactor = wantFactor;
    }

    if (ctx->uniformsDirty) {
        [ctx->activeEncoder setVertexBytes:&ctx->uniforms length:sizeof(MetalUniforms) atIndex:1];
        [ctx->activeEncoder setFragmentBytes:&ctx->uniforms length:sizeof(MetalUniforms) atIndex:1];
        ctx->uniformsDirty = false;
    }
    if (!ctx->activeDummyBound) {
        [ctx->activeEncoder setVertexBuffer:ctx->dummyAttrBuffer offset:0 atIndex:2];
        ctx->activeDummyBound = true;
    }

    // Bind texture units 0, 1, and 2 (color + overlay + lightmap) with state diffing
    for (int unit : {0, 1, 2}) {
        int texId = ctx->boundTextures[unit];
        auto it = ctx->textures.find(texId);
        id<MTLTexture> targetTex = ctx->fallbackWhiteTex;
        id<MTLSamplerState> targetSamp = ctx->samplerNearestRepeat;
        if (it != ctx->textures.end() && it->second.texture != nil) {
            targetTex = it->second.texture;
            targetSamp = it->second.linearFilter
                ? (it->second.clampEdge ? ctx->samplerLinearClamp : ctx->samplerLinearRepeat)
                : (it->second.clampEdge ? ctx->samplerNearestClamp : ctx->samplerNearestRepeat);
        }
        if (targetTex != ctx->activeTexPtrs[unit]) {
            [ctx->activeEncoder setFragmentTexture:targetTex atIndex:static_cast<NSUInteger>(unit)];
            ctx->activeTexPtrs[unit] = targetTex;
        }
        if (targetSamp != ctx->activeSamps[unit]) {
            [ctx->activeEncoder setFragmentSamplerState:targetSamp atIndex:static_cast<NSUInteger>(unit)];
            ctx->activeSamps[unit] = targetSamp;
        }
    }
}

static id<MTLSamplerState> makeSampler(id<MTLDevice> dev, MTLSamplerMinMagFilter f, MTLSamplerAddressMode addr) {
    MTLSamplerDescriptor *sd = [[MTLSamplerDescriptor alloc] init];
    sd.minFilter = f;
    sd.magFilter = f;
    sd.mipFilter = (f == MTLSamplerMinMagFilterLinear) ? MTLSamplerMipFilterLinear : MTLSamplerMipFilterNearest;
    sd.sAddressMode = addr;
    sd.tAddressMode = addr;
    return [dev newSamplerStateWithDescriptor:sd];
}

static bool shouldTraceFrame(const MetalContext *ctx) {
    if (!ctx->diagTrace) return false;
    if (ctx->firstWorldDrawFrame > 0 &&
        (ctx->frameIndex == ctx->firstWorldDrawFrame ||
         ctx->frameIndex == ctx->firstWorldDrawFrame + 30 ||
         ctx->frameIndex == ctx->firstWorldDrawFrame + 90 ||
         ctx->frameIndex == ctx->firstWorldDrawFrame + 150)) {
        return true;
    }
    return ctx->frameIndex == 20 || ctx->frameIndex == 430 || ctx->frameIndex == 540 || ctx->frameIndex == 800 || ctx->transitionFramesLeft > 0;
}

static bool shouldDumpFrame(const MetalContext *ctx) {
    if (ctx->dumpDir.empty()) return false;
    if (ctx->firstWorldDrawFrame > 0 &&
        (ctx->frameIndex == ctx->firstWorldDrawFrame ||
         ctx->frameIndex == ctx->firstWorldDrawFrame + 30 ||
         ctx->frameIndex == ctx->firstWorldDrawFrame + 90 ||
         ctx->frameIndex == ctx->firstWorldDrawFrame + 150)) {
        return true;
    }
    return ctx->frameIndex == 20 || ctx->frameIndex == 430 || ctx->frameIndex == 540 || ctx->frameIndex == 600 || ctx->frameIndex == 800 || ctx->frameIndex == 1000 || ctx->transitionFramesLeft == 1;
}

struct PendingDump {
    id<MTLBuffer> staging = nil;
    int width = 0;
    int height = 0;
    size_t bpr = 0;
    bool isBgra = false;
    std::string path;
};

static PendingDump queueTextureDump(MetalContext *ctx, id<MTLTexture> tex, bool isBgra, const std::string &path) {
    PendingDump d;
    if (!tex || !ctx->commandBuffer) return d;
    int w = static_cast<int>([tex width]);
    int h = static_cast<int>([tex height]);
    if (w <= 0 || h <= 0) return d;
    size_t bpr = ((static_cast<size_t>(w) * 4) + 255) & ~size_t(255);
    id<MTLBuffer> buf = [ctx->device newBufferWithLength:bpr * static_cast<size_t>(h) options:MTLResourceStorageModeShared];
    id<MTLBlitCommandEncoder> blit = [ctx->commandBuffer blitCommandEncoder];
    [blit copyFromTexture:tex
              sourceSlice:0
              sourceLevel:0
             sourceOrigin:MTLOriginMake(0, 0, 0)
               sourceSize:MTLSizeMake(static_cast<NSUInteger>(w), static_cast<NSUInteger>(h), 1)
                 toBuffer:buf
        destinationOffset:0
   destinationBytesPerRow:bpr
 destinationBytesPerImage:bpr * static_cast<size_t>(h)];
    [blit endEncoding];
    d.staging = buf;
    d.width = w;
    d.height = h;
    d.bpr = bpr;
    d.isBgra = isBgra;
    d.path = path;
    return d;
}

static void savePendingDump(const PendingDump &d) {
    if (!d.staging || d.width <= 0 || d.height <= 0) return;
    const uint8_t *src = static_cast<const uint8_t *>([d.staging contents]);
    if (d.width > 10 && d.height > 10) {
        const uint8_t *p = src + static_cast<size_t>(10) * d.bpr + 40;
        uint8_t pr = d.isBgra ? p[2] : p[0], pg = p[1], pb = d.isBgra ? p[0] : p[2], pa = p[3];
        NSLog(@"[MetalMC-Dump] %s pixel(10,10)=(%u,%u,%u,%u)", d.path.c_str(), pr, pg, pb, pa);
    }
    NSBitmapImageRep *rep = [[NSBitmapImageRep alloc]
        initWithBitmapDataPlanes:NULL
                      pixelsWide:d.width
                      pixelsHigh:d.height
                   bitsPerSample:8
                 samplesPerPixel:4
                        hasAlpha:YES
                        isPlanar:NO
                  colorSpaceName:NSCalibratedRGBColorSpace
                    bitmapFormat:NSBitmapFormatAlphaNonpremultiplied
                     bytesPerRow:d.width * 4
                    bitsPerPixel:32];
    uint8_t *dst = [rep bitmapData];
    for (int y = 0; y < d.height; ++y) {
        const uint8_t *rowSrc = src + static_cast<size_t>(y) * d.bpr;
        uint8_t *rowDst = dst + static_cast<size_t>(y) * static_cast<size_t>(d.width) * 4;
        if (d.isBgra) {
            for (int x = 0; x < d.width; ++x) {
                rowDst[x * 4 + 0] = rowSrc[x * 4 + 2];
                rowDst[x * 4 + 1] = rowSrc[x * 4 + 1];
                rowDst[x * 4 + 2] = rowSrc[x * 4 + 0];
                rowDst[x * 4 + 3] = rowSrc[x * 4 + 3];
            }
        } else {
            std::memcpy(rowDst, rowSrc, static_cast<size_t>(d.width) * 4);
        }
    }
    NSData *png = [rep representationUsingType:NSBitmapImageFileTypePNG properties:@{}];
    NSString *nsPath = [NSString stringWithUTF8String:d.path.c_str()];
    [[NSFileManager defaultManager] createDirectoryAtPath:[nsPath stringByDeletingLastPathComponent]
                              withIntermediateDirectories:YES
                                               attributes:nil
                                                    error:nil];
    [png writeToFile:nsPath atomically:YES];
}

} // namespace

// ---------------------------------------------------------------------------
// C/C++ Core API (callable by both JNI and standalone smoke_test)
// ---------------------------------------------------------------------------
extern "C" {

long metalmc_init(long cocoaWindowPtr, int width, int height, const char *shaderSrcUtf8) {
    @autoreleasepool {
        id<MTLDevice> dev = MTLCreateSystemDefaultDevice();
        if (!dev) return 0;

        auto *ctx = new MetalContext();
        ctx->device = dev;
        ctx->commandQueue = [dev newCommandQueue];
        ctx->inFlightSemaphore = dispatch_semaphore_create(kMaxFramesInFlight);
        ctx->drawableWidth = std::max(1, width);
        ctx->drawableHeight = std::max(1, height);
        ctx->viewport[2] = ctx->drawableWidth;
        ctx->viewport[3] = ctx->drawableHeight;

        std::memset(&ctx->uniforms, 0, sizeof(MetalUniforms));
        ctx->uniforms.colorModulator[0] = 1.0f;
        ctx->uniforms.colorModulator[1] = 1.0f;
        ctx->uniforms.colorModulator[2] = 1.0f;
        ctx->uniforms.colorModulator[3] = 1.0f;
        // Identity matrices by default
        ctx->uniforms.modelViewMat[0] = ctx->uniforms.modelViewMat[5] = ctx->uniforms.modelViewMat[10] = ctx->uniforms.modelViewMat[15] = 1.0f;
        ctx->uniforms.projMat[0] = ctx->uniforms.projMat[5] = ctx->uniforms.projMat[10] = ctx->uniforms.projMat[15] = 1.0f;
        ctx->uniforms.textureMat[0] = ctx->uniforms.textureMat[5] = ctx->uniforms.textureMat[10] = ctx->uniforms.textureMat[15] = 1.0f;

        for (int i = 0; i < kMaxFramesInFlight; ++i) {
            ctx->ringBuffers[i] = [dev newBufferWithLength:kRingBufferBytes options:MTLResourceStorageModeShared];
        }

        // Compile Metal shader library & cache function handles
        if (shaderSrcUtf8 && shaderSrcUtf8[0] != '\0') {
            NSError *err = nil;
            NSString *src = [NSString stringWithUTF8String:shaderSrcUtf8];
            ctx->shaderLib = [dev newLibraryWithSource:src options:nil error:&err];
            if (err || !ctx->shaderLib) {
                NSLog(@"[MetalMC] Shader compilation error: %@", err);
                delete ctx;
                return 0;
            }
            NSString *vsNames[6] = {@"vs_position", @"vs_position_color", @"vs_position_tex", @"vs_position_tex_color", @"vs_terrain", @"vs_entity"};
            NSString *fsNames[6] = {@"fs_position", @"fs_position_color", @"fs_position_tex", @"fs_position_tex_color", @"fs_terrain", @"fs_entity"};
            for (int i = 0; i < 6; ++i) {
                ctx->vsFuncs[i] = [ctx->shaderLib newFunctionWithName:vsNames[i]];
                ctx->fsFuncs[i] = [ctx->shaderLib newFunctionWithName:fsNames[i]];
            }
        }

        // Fallback 1x1 white texture + 64-byte constant dummy vertex attribute buffer
        uint32_t white = 0xFFFFFFFF;
        MTLTextureDescriptor *wd = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatRGBA8Unorm width:1 height:1 mipmapped:NO];
        ctx->fallbackWhiteTex = [dev newTextureWithDescriptor:wd];
        [ctx->fallbackWhiteTex replaceRegion:MTLRegionMake2D(0, 0, 1, 1) mipmapLevel:0 withBytes:&white bytesPerRow:4];

        uint8_t dummyBytes[64] = {0};
        dummyBytes[0] = 255; dummyBytes[1] = 255; dummyBytes[2] = 255; dummyBytes[3] = 255; // white RGBA8
        int16_t uv1NoOverlay[2] = {0, 10};
        std::memcpy(dummyBytes + 12, uv1NoOverlay, sizeof(uv1NoOverlay));
        int16_t uv2Fullbright[2] = {240, 240};
        std::memcpy(dummyBytes + 16, uv2Fullbright, sizeof(uv2Fullbright));
        dummyBytes[20] = 0; dummyBytes[21] = 127; dummyBytes[22] = 0; dummyBytes[23] = 0;   // up normal
        ctx->dummyAttrBuffer = [dev newBufferWithBytes:dummyBytes length:sizeof(dummyBytes) options:MTLResourceStorageModeShared];

        ctx->samplerNearestRepeat = makeSampler(dev, MTLSamplerMinMagFilterNearest, MTLSamplerAddressModeRepeat);
        ctx->samplerNearestClamp  = makeSampler(dev, MTLSamplerMinMagFilterNearest, MTLSamplerAddressModeClampToEdge);
        ctx->samplerLinearRepeat  = makeSampler(dev, MTLSamplerMinMagFilterLinear, MTLSamplerAddressModeRepeat);
        ctx->samplerLinearClamp   = makeSampler(dev, MTLSamplerMinMagFilterLinear, MTLSamplerAddressModeClampToEdge);

        // Blit pipeline
        if (ctx->shaderLib) {
            MTLRenderPipelineDescriptor *bpd = [[MTLRenderPipelineDescriptor alloc] init];
            bpd.vertexFunction = [ctx->shaderLib newFunctionWithName:@"vs_blit"];
            bpd.fragmentFunction = [ctx->shaderLib newFunctionWithName:@"fs_blit"];
            bpd.colorAttachments[0].pixelFormat = MTLPixelFormatBGRA8Unorm;
            bpd.depthAttachmentPixelFormat = MTLPixelFormatDepth32Float;
            NSError *berr = nil;
            ctx->blitPipeline = [dev newRenderPipelineStateWithDescriptor:bpd error:&berr];
        }

        if (cocoaWindowPtr != 0) {
            ctx->nsWindow = (__bridge NSWindow *)reinterpret_cast<void *>(cocoaWindowPtr);
            NSView *contentView = [ctx->nsWindow contentView];
            CAMetalLayer *layer = [CAMetalLayer layer];
            layer.device = dev;
            layer.pixelFormat = MTLPixelFormatBGRA8Unorm;
            layer.opaque = YES;
            layer.framebufferOnly = NO;
            layer.displaySyncEnabled = YES;
            layer.frame = contentView ? contentView.bounds : CGRectMake(0, 0, ctx->drawableWidth, ctx->drawableHeight);
            layer.autoresizingMask = kCALayerWidthSizable | kCALayerHeightSizable;
            CGFloat backingScale = [ctx->nsWindow backingScaleFactor];
            CGFloat viewW = (contentView && contentView.bounds.size.width > 0.0) ? contentView.bounds.size.width : 0.0;
            layer.contentsScale = (viewW > 0.0) ? ((CGFloat)ctx->drawableWidth / viewW) : (backingScale > 0.0 ? backingScale : 1.0);
            layer.drawableSize = CGSizeMake(ctx->drawableWidth, ctx->drawableHeight);
            [contentView setWantsLayer:YES];
            [contentView setLayer:layer];
            ctx->metalLayer = layer;
        }

        createDepthTexture(ctx, ctx->drawableWidth, ctx->drawableHeight);
        if (const char *d = std::getenv("METALMC_DIAG")) {
            ctx->diagTrace = (std::strcmp(d, "1") == 0 || std::strcmp(d, "true") == 0);
        }
        if (const char *dir = std::getenv("METALMC_DUMP_DIR")) {
            ctx->dumpDir = dir;
        }
        NSLog(@"[MetalMC] Initialized Metal device: %@", [dev name]);
        return reinterpret_cast<long>(ctx);
    }
}

void metalmc_resize(long ptr, int width, int height) {
    if (!ptr) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        ctx->drawableWidth = std::max(1, width);
        ctx->drawableHeight = std::max(1, height);
        if (ctx->metalLayer) {
            NSView *contentView = ctx->nsWindow ? [ctx->nsWindow contentView] : nil;
            if (contentView) {
                ctx->metalLayer.frame = contentView.bounds;
                CGFloat viewW = contentView.bounds.size.width;
                if (viewW > 0.0) {
                    ctx->metalLayer.contentsScale = (CGFloat)ctx->drawableWidth / viewW;
                }
            }
            ctx->metalLayer.drawableSize = CGSizeMake(ctx->drawableWidth, ctx->drawableHeight);
        }
        createDepthTexture(ctx, ctx->drawableWidth, ctx->drawableHeight);
    }
}

void metalmc_shutdown(long ptr) {
    if (!ptr) return;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    for (int i = 0; i < kMaxFramesInFlight; ++i) {
        dispatch_semaphore_wait(ctx->inFlightSemaphore, DISPATCH_TIME_FOREVER);
    }
    for (int i = 0; i < kMaxFramesInFlight; ++i) {
        dispatch_semaphore_signal(ctx->inFlightSemaphore);
    }
    delete ctx;
}

void metalmc_begin_frame(long ptr, float r, float g, float b, float a) {
    if (!ptr) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        dispatch_semaphore_wait(ctx->inFlightSemaphore, DISPATCH_TIME_FOREVER);

        ctx->frameIndex++;
        int slot = static_cast<int>(ctx->frameIndex % kMaxFramesInFlight);
        ctx->ringOffsets[slot] = 0;
        ctx->overflowBuffers[slot].clear();

        ctx->mainClearColor[0] = r;
        ctx->mainClearColor[1] = g;
        ctx->mainClearColor[2] = b;
        ctx->mainClearColor[3] = a;
        ctx->drawableClearedThisFrame = false;
        ctx->currentDrawable = nil;
        ctx->activeEncoder = nil;
        ctx->boundFboId = 0;
        ctx->diagDrawImmediate = 0;
        ctx->diagDrawIndexed = 0;
        ctx->diagBlit = 0;
        ctx->diagClear = 0;
        for (auto &kv : ctx->fbos) {
            kv.second.colorCleared = false;
            kv.second.depthCleared = false;
        }

        ctx->commandBuffer = [ctx->commandQueue commandBuffer];
        dispatch_semaphore_t sema = ctx->inFlightSemaphore;
        [ctx->commandBuffer addCompletedHandler:^(id<MTLCommandBuffer> _Nonnull) {
            dispatch_semaphore_signal(sema);
        }];
    }
}

void metalmc_end_frame(long ptr) {
    if (!ptr) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        if (ctx->commandBuffer == nil) return;
        if ((ctx->prevImmCount <= 15 && ctx->diagDrawImmediate > 15) ||
            (ctx->prevImmCount > 15 && ctx->diagDrawImmediate <= 15)) {
            ctx->transitionFramesLeft = 4;
            NSLog(@"[MetalMC-Diag] Transition detected at frame=%llu imm %d -> %d", ctx->frameIndex, ctx->prevImmCount, ctx->diagDrawImmediate);
        }
        if (ctx->diagDrawIndexed > 0 && ctx->firstWorldDrawFrame == 0) {
            ctx->firstWorldDrawFrame = ctx->frameIndex;
            NSLog(@"[MetalMC-Diag] First 3D indexed draw (Terrain/VBO) at frame=%llu imm=%d idx=%d", ctx->frameIndex, ctx->diagDrawImmediate, ctx->diagDrawIndexed);
        }
        ctx->prevImmCount = ctx->diagDrawImmediate;

        if (ctx->frameIndex == 10 || ctx->frameIndex == 60 || (ctx->frameIndex % 300 == 0) || shouldTraceFrame(ctx)) {
            NSLog(@"[MetalMC-Diag] frame=%llu size=%dx%d imm=%d idx=%d blit=%d clr=%d fbos=%zu texs=%zu pso=%zu blitPSO=%d",
                  ctx->frameIndex, ctx->drawableWidth, ctx->drawableHeight,
                  ctx->diagDrawImmediate, ctx->diagDrawIndexed, ctx->diagBlit, ctx->diagClear,
                  ctx->fbos.size(), ctx->textures.size(), ctx->pipelineCache.size(),
                  ctx->blitPipeline != nil ? 1 : 0);
        }
        // Ensure at least a clear pass runs on swapchain if nothing was drawn directly to screen
        if (ctx->metalLayer != nil && ctx->currentDrawable == nil && ctx->drawableWidth > 0 && ctx->drawableHeight > 0) {
            ctx->boundFboId = 0;
            ensureEncoder(ctx);
        }
        endActiveEncoder(ctx);

        std::vector<PendingDump> pendingDumps;
        if (shouldDumpFrame(ctx)) {
            char buf[512];
            auto fboIt = ctx->fbos.find(1);
            if (fboIt != ctx->fbos.end() && fboIt->second.colorTex != nil) {
                std::snprintf(buf, sizeof(buf), "%s/frame_%04llu_fbo1.png", ctx->dumpDir.c_str(), ctx->frameIndex);
                pendingDumps.push_back(queueTextureDump(ctx, fboIt->second.colorTex, false, buf));
            }
            if (ctx->currentDrawable != nil && ctx->currentDrawable.texture != nil) {
                std::snprintf(buf, sizeof(buf), "%s/frame_%04llu_drawable.png", ctx->dumpDir.c_str(), ctx->frameIndex);
                pendingDumps.push_back(queueTextureDump(ctx, ctx->currentDrawable.texture, true, buf));
            }
        }

        if (ctx->currentDrawable != nil) {
            [ctx->commandBuffer presentDrawable:ctx->currentDrawable];
        }
        id<MTLCommandBuffer> cb = ctx->commandBuffer;
        [cb commit];
        if (!pendingDumps.empty()) {
            [cb waitUntilCompleted];
            for (const auto &d : pendingDumps) {
                savePendingDump(d);
            }
            NSLog(@"[MetalMC-Diag] Saved %zu PNG snapshot(s) at frame=%llu", pendingDumps.size(), ctx->frameIndex);
        }
        if (ctx->transitionFramesLeft > 0) ctx->transitionFramesLeft--;
        ctx->commandBuffer = nil;
        ctx->currentDrawable = nil;
    }
}

int metalmc_register_vertex_format(long ptr, int stride, int posOff, int colorOff, int uv0Off, int uv1Off, int uv2Off, int normalOff) {
    if (!ptr) return -1;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    VertexFormatDesc d{stride, posOff, colorOff, uv0Off, uv1Off, uv2Off, normalOff};
    ctx->vertexFormats.push_back(d);
    return static_cast<int>(ctx->vertexFormats.size() - 1);
}

void metalmc_set_viewport(long ptr, int x, int y, int w, int h) {
    if (!ptr) return;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    ctx->viewport[0] = x; ctx->viewport[1] = y; ctx->viewport[2] = w; ctx->viewport[3] = h;
    if (ctx->activeEncoder) {
        int targetH = (ctx->boundFboId != 0 && ctx->fbos.count(ctx->boundFboId)) ? ctx->fbos[ctx->boundFboId].height : ctx->drawableHeight;
        int targetW = (ctx->boundFboId != 0 && ctx->fbos.count(ctx->boundFboId)) ? ctx->fbos[ctx->boundFboId].width : ctx->drawableWidth;
        int vx = std::max(0, x);
        int vw = std::max(1, std::min(w, targetW));
        int vh = std::max(1, std::min(h, targetH));
        int metalY = std::max(0, targetH - (y + vh));
        [ctx->activeEncoder setViewport:MTLViewport{double(vx), double(metalY), double(vw), double(vh), 0.0, 1.0}];
    }
}

void metalmc_set_scissor(long ptr, bool enabled, int x, int y, int w, int h) {
    if (!ptr) return;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    ctx->scissorEnabled = enabled;
    ctx->scissor[0] = x; ctx->scissor[1] = y; ctx->scissor[2] = w; ctx->scissor[3] = h;
    if (ctx->activeEncoder) {
        int targetH = (ctx->boundFboId != 0 && ctx->fbos.count(ctx->boundFboId)) ? ctx->fbos[ctx->boundFboId].height : ctx->drawableHeight;
        int targetW = (ctx->boundFboId != 0 && ctx->fbos.count(ctx->boundFboId)) ? ctx->fbos[ctx->boundFboId].width : ctx->drawableWidth;
        if (enabled) {
            int sx = std::max(0, x);
            int sy = std::max(0, targetH - (y + h));
            int sw = std::max(0, std::min(w, targetW - sx));
            int sh = std::max(0, std::min(h, targetH - sy));
            [ctx->activeEncoder setScissorRect:MTLScissorRect{NSUInteger(sx), NSUInteger(sy), NSUInteger(sw), NSUInteger(sh)}];
        } else {
            [ctx->activeEncoder setScissorRect:MTLScissorRect{0, 0, NSUInteger(std::max(1, targetW)), NSUInteger(std::max(1, targetH))}];
        }
    }
}

void metalmc_draw_immediate(long ptr, const void *vData, int vBytes, const void *iData, int iBytes, int indexCount, int indexType, int primitiveMode, int shaderKind, int vertexFormatId) {
    if (!ptr || !vData || vBytes <= 0 || indexCount <= 0) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        ctx->diagDrawImmediate++;
        ctx->state.shaderKind = shaderKind;
        ctx->state.vertexFormatId = vertexFormatId;
        if (shouldTraceFrame(ctx)) {
            NSLog(@"[MetalMC-Trace] frame=%llu imm#%d fbo=%d mode=%d shader=%d fmt=%d idx=%d blend=%d(%x,%x,%x,%x,op=%x) depth=(%d,%d,%x) cull=%d mask=%x tex0=%d tex2=%d col=(%.2f,%.2f,%.2f,%.2f)",
                  ctx->frameIndex, ctx->diagDrawImmediate, ctx->boundFboId, primitiveMode, shaderKind, vertexFormatId, indexCount,
                  ctx->state.blendEnabled ? 1 : 0, ctx->state.blendSrcRgb, ctx->state.blendDstRgb,
                  ctx->state.blendSrcAlpha, ctx->state.blendDstAlpha, ctx->state.blendOp,
                  ctx->state.depthTest ? 1 : 0, ctx->state.depthWrite ? 1 : 0, ctx->state.depthFunc,
                  ctx->state.cullEnabled ? 1 : 0, ctx->state.colorMask,
                  ctx->boundTextures[0], ctx->boundTextures[2],
                  ctx->uniforms.colorModulator[0], ctx->uniforms.colorModulator[1], ctx->uniforms.colorModulator[2], ctx->uniforms.colorModulator[3]);
        }
        if (!ensureEncoder(ctx)) return;

        NSUInteger vOff = 0;
        id<MTLBuffer> vBuf = allocRingBytes(ctx, vData, static_cast<size_t>(vBytes), &vOff);
        bindActiveTexturesAndState(ctx);
        [ctx->activeEncoder setVertexBuffer:vBuf offset:vOff atIndex:0];

        if (iData && iBytes > 0) {
            NSUInteger iOff = 0;
            id<MTLBuffer> iBuf = allocRingBytes(ctx, iData, static_cast<size_t>(iBytes), &iOff);
            MTLIndexType mt = (indexType == 4) ? MTLIndexTypeUInt32 : MTLIndexTypeUInt16;
            [ctx->activeEncoder drawIndexedPrimitives:mcModeToMetal(primitiveMode)
                                          indexCount:static_cast<NSUInteger>(indexCount)
                                           indexType:mt
                                         indexBuffer:iBuf
                                   indexBufferOffset:iOff];
        } else {
            [ctx->activeEncoder drawPrimitives:mcModeToMetal(primitiveMode)
                                  vertexStart:0
                                  vertexCount:static_cast<NSUInteger>(indexCount)];
        }
    }
}

int metalmc_create_fbo(long ptr, int w, int h, bool useDepth) {
    if (!ptr || w <= 0 || h <= 0) return 0;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        MetalFBO fbo;
        fbo.width = w;
        fbo.height = h;
        fbo.useDepth = useDepth;
        MTLTextureDescriptor *cd = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatRGBA8Unorm width:NSUInteger(w) height:NSUInteger(h) mipmapped:NO];
        cd.usage = MTLTextureUsageRenderTarget | MTLTextureUsageShaderRead;
        cd.storageMode = MTLStorageModePrivate;
        fbo.colorTex = [ctx->device newTextureWithDescriptor:cd];
        if (useDepth) {
            MTLTextureDescriptor *dd = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatDepth32Float width:NSUInteger(w) height:NSUInteger(h) mipmapped:NO];
            dd.usage = MTLTextureUsageRenderTarget;
            dd.storageMode = MTLStorageModePrivate;
            fbo.depthTex = [ctx->device newTextureWithDescriptor:dd];
        }
        int colorTexId = ctx->nextTexId++;
        MetalTex mt;
        mt.texture = fbo.colorTex;
        mt.width = w; mt.height = h; mt.pixelFormat = MTLPixelFormatRGBA8Unorm;
        mt.linearFilter = false; mt.clampEdge = true;
        ctx->textures[colorTexId] = mt;
        int id = ctx->nextFboId++;
        fbo.colorTexId = colorTexId;
        ctx->fbos[id] = fbo;
        return id;
    }
}

void metalmc_bind_fbo(long ptr, int fboId) {
    if (!ptr) return;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    if (ctx->boundFboId != fboId) {
        endActiveEncoder(ctx);
        ctx->boundFboId = fboId;
    }
}

void metalmc_clear_fbo(long ptr, int fboId, float r, float g, float b, float a, float depth, int mask) {
    if (!ptr) return;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    ctx->diagClear++;
    if (ctx->boundFboId == fboId) {
        endActiveEncoder(ctx);
    }
    bool clrColor = (mask & 0x4000) != 0;
    bool clrDepth = (mask & 0x0100) != 0;
    if (shouldTraceFrame(ctx)) {
        NSLog(@"[MetalMC-Trace] frame=%llu clear fbo=%d mask=0x%x rgba=(%.3f,%.3f,%.3f,%.3f) depth=%.3f",
              ctx->frameIndex, fboId, mask, r, g, b, a, depth);
    }
    if (fboId == 0) {
        if (clrColor) {
            ctx->mainClearColor[0] = r; ctx->mainClearColor[1] = g; ctx->mainClearColor[2] = b; ctx->mainClearColor[3] = a;
            ctx->drawableClearedThisFrame = false;
        }
        if (clrDepth) ctx->mainClearDepth = depth;
    } else if (ctx->fbos.count(fboId)) {
        auto &f = ctx->fbos[fboId];
        if (clrColor) {
            f.clearColor[0] = r; f.clearColor[1] = g; f.clearColor[2] = b; f.clearColor[3] = a;
            f.colorCleared = false;
        }
        if (clrDepth) {
            f.clearDepth = depth;
            f.depthCleared = false;
        }
    }
}

bool metalmc_read_fbo_rgba(long ptr, int fboId, uint8_t *outRgba, int maxBytes) {
    if (!ptr || !outRgba) return false;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        auto it = ctx->fbos.find(fboId);
        if (it == ctx->fbos.end() || it->second.colorTex == nil) return false;
        int w = it->second.width;
        int h = it->second.height;
        if (maxBytes < w * h * 4) return false;
        size_t bpr = ((static_cast<size_t>(w) * 4) + 255) & ~size_t(255);
        id<MTLBuffer> buf = [ctx->device newBufferWithLength:bpr * static_cast<size_t>(h) options:MTLResourceStorageModeShared];
        id<MTLCommandBuffer> cb = [ctx->commandQueue commandBuffer];
        id<MTLBlitCommandEncoder> blit = [cb blitCommandEncoder];
        [blit copyFromTexture:it->second.colorTex
                  sourceSlice:0
                  sourceLevel:0
                 sourceOrigin:MTLOriginMake(0, 0, 0)
                   sourceSize:MTLSizeMake(static_cast<NSUInteger>(w), static_cast<NSUInteger>(h), 1)
                     toBuffer:buf
            destinationOffset:0
       destinationBytesPerRow:bpr
     destinationBytesPerImage:bpr * static_cast<size_t>(h)];
        [blit endEncoding];
        [cb commit];
        [cb waitUntilCompleted];
        const uint8_t *src = static_cast<const uint8_t *>([buf contents]);
        for (int y = 0; y < h; ++y) {
            std::memcpy(outRgba + static_cast<size_t>(y) * w * 4, src + static_cast<size_t>(y) * bpr, static_cast<size_t>(w) * 4);
        }
        return true;
    }
}

} // extern "C"

// ---------------------------------------------------------------------------
// JNI Entrypoints for com.metalmc.nativebridge.MetalNative
// ---------------------------------------------------------------------------
static const void *getBufPtr(JNIEnv *env, jobject byteBuf) {
    if (!byteBuf) return nullptr;
    return env->GetDirectBufferAddress(byteBuf);
}

extern "C" {

JNIEXPORT jlong JNICALL Java_com_metalmc_nativebridge_MetalNative_init(JNIEnv *env, jclass, jlong cocoaWindowPtr, jint width, jint height, jstring shaderSrc) {
    const char *src = shaderSrc ? env->GetStringUTFChars(shaderSrc, nullptr) : "";
    long res = metalmc_init(static_cast<long>(cocoaWindowPtr), width, height, src);
    if (shaderSrc) env->ReleaseStringUTFChars(shaderSrc, src);
    return static_cast<jlong>(res);
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_resize(JNIEnv *, jclass, jlong ctx, jint w, jint h) {
    metalmc_resize(static_cast<long>(ctx), w, h);
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_shutdown(JNIEnv *, jclass, jlong ctx) {
    metalmc_shutdown(static_cast<long>(ctx));
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_beginFrame(JNIEnv *, jclass, jlong ctx, jfloat r, jfloat g, jfloat b, jfloat a) {
    metalmc_begin_frame(static_cast<long>(ctx), r, g, b, a);
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_endFrame(JNIEnv *, jclass, jlong ctx) {
    metalmc_end_frame(static_cast<long>(ctx));
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_setDiagnosticConfig(JNIEnv *env, jclass, jlong ptr, jboolean diagTrace, jstring dumpDir) {
    if (!ptr) return;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    ctx->diagTrace = (diagTrace == JNI_TRUE);
    if (dumpDir) {
        const char *s = env->GetStringUTFChars(dumpDir, nullptr);
        if (s) {
            ctx->dumpDir = s;
            env->ReleaseStringUTFChars(dumpDir, s);
        }
    }
}

JNIEXPORT jint JNICALL Java_com_metalmc_nativebridge_MetalNative_registerVertexFormat(JNIEnv *, jclass, jlong ctx, jint stride, jint posOff, jint colorOff, jint uv0Off, jint uv1Off, jint uv2Off, jint normalOff) {
    return static_cast<jint>(metalmc_register_vertex_format(static_cast<long>(ctx), stride, posOff, colorOff, uv0Off, uv1Off, uv2Off, normalOff));
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_setViewport(JNIEnv *, jclass, jlong ctx, jint x, jint y, jint w, jint h) {
    metalmc_set_viewport(static_cast<long>(ctx), x, y, w, h);
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_setScissor(JNIEnv *, jclass, jlong ctx, jboolean enabled, jint x, jint y, jint w, jint h) {
    metalmc_set_scissor(static_cast<long>(ctx), enabled == JNI_TRUE, x, y, w, h);
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_setScissorEnabled(JNIEnv *, jclass, jlong ptr, jboolean enabled) {
    if (!ptr) return;
    auto *c = reinterpret_cast<MetalContext *>(ptr);
    metalmc_set_scissor(static_cast<long>(ptr), enabled == JNI_TRUE, c->scissor[0], c->scissor[1], c->scissor[2], c->scissor[3]);
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_setPipelineState(
    JNIEnv *, jclass, jlong ptr, jint shaderKind, jint blendSrcRgb, jint blendDstRgb, jint blendSrcAlpha, jint blendDstAlpha,
    jboolean blendEnabled, jboolean depthTest, jboolean depthWrite, jint depthFunc, jboolean cullEnabled, jint colorMask
) {
    if (!ptr) return;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    ctx->state.shaderKind = shaderKind;
    ctx->state.blendSrcRgb = blendSrcRgb;
    ctx->state.blendDstRgb = blendDstRgb;
    ctx->state.blendSrcAlpha = blendSrcAlpha;
    ctx->state.blendDstAlpha = blendDstAlpha;
    ctx->state.blendEnabled = (blendEnabled == JNI_TRUE);
    ctx->state.depthTest = (depthTest == JNI_TRUE);
    ctx->state.depthWrite = (depthWrite == JNI_TRUE);
    ctx->state.depthFunc = depthFunc;
    ctx->state.cullEnabled = (cullEnabled == JNI_TRUE);
    ctx->state.colorMask = colorMask;
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_setExtraRenderState(
    JNIEnv *, jclass, jlong ptr, jint blendOp, jboolean polyOffset, jfloat polyFactor, jfloat polyUnits
) {
    if (!ptr) return;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    ctx->state.blendOp = blendOp;
    ctx->state.polyOffset = (polyOffset == JNI_TRUE);
    ctx->state.polyFactor = polyFactor;
    ctx->state.polyUnits = polyUnits;
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_setUniforms(JNIEnv *env, jclass, jlong ptr, jobject uniformBuf) {
    if (!ptr || !uniformBuf) return;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    const void *src = getBufPtr(env, uniformBuf);
    if (src && std::memcmp(&ctx->uniforms, src, sizeof(MetalUniforms)) != 0) {
        std::memcpy(&ctx->uniforms, src, sizeof(MetalUniforms));
        ctx->uniformsDirty = true;
    }
}

static void convertToRgba8(const uint8_t *src, int w, int h, int rowPixels, int skipX, int skipY, int glFormat, std::vector<uint8_t> &out) {
    out.resize(static_cast<size_t>(w) * static_cast<size_t>(h) * 4);
    int comps = 4;
    bool isBgra = (glFormat == 0x80E1 /*GL_BGRA*/);
    if (glFormat == 0x1907 /*GL_RGB*/) comps = 3;
    else if (glFormat == 0x1903 /*GL_RED*/ || glFormat == 0x1906 /*GL_ALPHA*/ || glFormat == 0x1909 /*GL_LUMINANCE*/) comps = 1;
    else if (glFormat == 0x190A /*GL_LUMINANCE_ALPHA*/ || glFormat == 0x8227 /*GL_RG*/) comps = 2;

    int stridePixels = (rowPixels > 0) ? rowPixels : w;
    for (int y = 0; y < h; ++y) {
        const uint8_t *row = src + (static_cast<size_t>(skipY + y) * stridePixels + skipX) * comps;
        uint8_t *dst = out.data() + static_cast<size_t>(y) * w * 4;
        for (int x = 0; x < w; ++x) {
            if (comps == 4) {
                dst[x * 4 + 0] = row[x * 4 + (isBgra ? 2 : 0)];
                dst[x * 4 + 1] = row[x * 4 + 1];
                dst[x * 4 + 2] = row[x * 4 + (isBgra ? 0 : 2)];
                dst[x * 4 + 3] = row[x * 4 + 3];
            } else if (comps == 3) {
                dst[x * 4 + 0] = row[x * 3 + 0];
                dst[x * 4 + 1] = row[x * 3 + 1];
                dst[x * 4 + 2] = row[x * 3 + 2];
                dst[x * 4 + 3] = 255;
            } else if (comps == 2) {
                dst[x * 4 + 0] = row[x * 2 + 0];
                dst[x * 4 + 1] = row[x * 2 + 0];
                dst[x * 4 + 2] = row[x * 2 + 0];
                dst[x * 4 + 3] = row[x * 2 + 1];
            } else {
                uint8_t v = row[x];
                dst[x * 4 + 0] = (glFormat == 0x1906) ? 255 : v;
                dst[x * 4 + 1] = (glFormat == 0x1906) ? 255 : v;
                dst[x * 4 + 2] = (glFormat == 0x1906) ? 255 : v;
                dst[x * 4 + 3] = v;
            }
        }
    }
}

static int maxPossibleMipLevels(int w, int h) {
    int lvls = 1;
    int s = std::max(w, h);
    while (s > 1) {
        s >>= 1;
        lvls++;
    }
    return lvls;
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_texImage2D(
    JNIEnv *env, jclass, jlong ptr, jint texId, jint level, jint w, jint h, jint glFormat, jobject pixels
) {
    if (!ptr || texId <= 0 || w <= 0 || h <= 0) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        auto &mt = ctx->textures[texId];
        if (level == 0) {
            NSUInteger wantLevels = (mt.maxMipLevel > 0)
                ? static_cast<NSUInteger>(std::min(mt.maxMipLevel + 1, maxPossibleMipLevels(w, h)))
                : 1;
            if (mt.texture == nil || mt.width != w || mt.height != h || [mt.texture mipmapLevelCount] != wantLevels) {
                MTLTextureDescriptor *td = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatRGBA8Unorm
                                                                                            width:static_cast<NSUInteger>(w)
                                                                                           height:static_cast<NSUInteger>(h)
                                                                                        mipmapped:(wantLevels > 1 ? YES : NO)];
                td.mipmapLevelCount = wantLevels;
                td.usage = MTLTextureUsageShaderRead | MTLTextureUsageRenderTarget;
                mt.texture = [ctx->device newTextureWithDescriptor:td];
                mt.width = w;
                mt.height = h;
                mt.pixelFormat = MTLPixelFormatRGBA8Unorm;
            }
        }
        const void *px = getBufPtr(env, pixels);
        if (px && mt.texture != nil && level >= 0 && level < static_cast<int>([mt.texture mipmapLevelCount])) {
            int lw = std::max(1, mt.width >> level);
            int lh = std::max(1, mt.height >> level);
            if (w == lw && h == lh) {
                std::vector<uint8_t> rgba;
                convertToRgba8(static_cast<const uint8_t *>(px), w, h, w, 0, 0, glFormat, rgba);
                [mt.texture replaceRegion:MTLRegionMake2D(0, 0, NSUInteger(w), NSUInteger(h))
                              mipmapLevel:static_cast<NSUInteger>(level)
                                withBytes:rgba.data()
                              bytesPerRow:NSUInteger(w * 4)];
            }
        }
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_texSubImage2DPtr(
    JNIEnv *, jclass, jlong ptr, jint texId, jint level, jint x, jint y, jint w, jint h,
    jint glFormat, jint rowPixels, jint skipX, jint skipY, jlong pixelsPtr
) {
    if (!ptr || texId <= 0 || w <= 0 || h <= 0 || pixelsPtr == 0 || level < 0) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        auto it = ctx->textures.find(texId);
        if (it == ctx->textures.end() || it->second.texture == nil) return;
        if (level >= static_cast<int>([it->second.texture mipmapLevelCount])) return;
        const uint8_t *src = reinterpret_cast<const uint8_t *>(pixelsPtr);
        std::vector<uint8_t> rgba;
        convertToRgba8(src, w, h, rowPixels, skipX, skipY, glFormat, rgba);
        int lw = std::max(1, it->second.width >> level);
        int lh = std::max(1, it->second.height >> level);
        int clampedW = std::min(w, std::max(0, lw - x));
        int clampedH = std::min(h, std::max(0, lh - y));
        if (clampedW <= 0 || clampedH <= 0) return;
        [it->second.texture replaceRegion:MTLRegionMake2D(NSUInteger(x), NSUInteger(y), NSUInteger(clampedW), NSUInteger(clampedH))
                              mipmapLevel:static_cast<NSUInteger>(level)
                                withBytes:rgba.data()
                              bytesPerRow:NSUInteger(w * 4)];
    }
}

JNIEXPORT jint JNICALL Java_com_metalmc_nativebridge_MetalNative_createTexture(JNIEnv *env, jclass, jlong ptr, jint w, jint h, jint format, jobject pixels) {
    if (!ptr || w <= 0 || h <= 0) return 0;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        MTLPixelFormat pf = MTLPixelFormatRGBA8Unorm;
        MTLTextureDescriptor *td = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:pf
                                                                                    width:static_cast<NSUInteger>(w)
                                                                                   height:static_cast<NSUInteger>(h)
                                                                                mipmapped:NO];
        td.usage = MTLTextureUsageShaderRead | MTLTextureUsageRenderTarget;
        id<MTLTexture> tex = [ctx->device newTextureWithDescriptor:td];
        const void *px = getBufPtr(env, pixels);
        if (px && tex) {
            if (format == 1) {
                std::vector<uint8_t> rgba;
                convertToRgba8(static_cast<const uint8_t *>(px), w, h, w, 0, 0, 0x1903, rgba);
                [tex replaceRegion:MTLRegionMake2D(0, 0, NSUInteger(w), NSUInteger(h)) mipmapLevel:0 withBytes:rgba.data() bytesPerRow:NSUInteger(w * 4)];
            } else {
                [tex replaceRegion:MTLRegionMake2D(0, 0, NSUInteger(w), NSUInteger(h)) mipmapLevel:0 withBytes:px bytesPerRow:NSUInteger(w * 4)];
            }
        }
        int id = ctx->nextTexId++;
        MetalTex mt;
        mt.texture = tex;
        mt.width = w;
        mt.height = h;
        mt.pixelFormat = pf;
        ctx->textures[id] = mt;
        return id;
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_updateTexture(JNIEnv *env, jclass, jlong ptr, jint texId, jint level, jint x, jint y, jint w, jint h, jint strideBytes, jobject pixels) {
    if (!ptr || w <= 0 || h <= 0 || level < 0) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        auto it = ctx->textures.find(texId);
        if (it == ctx->textures.end() || it->second.texture == nil) return;
        if (level >= static_cast<int>([it->second.texture mipmapLevelCount])) return;
        const void *px = getBufPtr(env, pixels);
        if (!px) return;
        [it->second.texture replaceRegion:MTLRegionMake2D(NSUInteger(x), NSUInteger(y), NSUInteger(w), NSUInteger(h))
                              mipmapLevel:static_cast<NSUInteger>(level)
                                withBytes:px
                              bytesPerRow:static_cast<NSUInteger>(strideBytes)];
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_setTextureFilter(JNIEnv *, jclass, jlong ptr, jint texId, jboolean linear, jboolean clamp) {
    if (!ptr) return;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    auto it = ctx->textures.find(texId);
    if (it != ctx->textures.end()) {
        it->second.linearFilter = (linear == JNI_TRUE);
        it->second.clampEdge = (clamp == JNI_TRUE);
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_setTextureParam(JNIEnv *, jclass, jlong ptr, jint texId, jint pname, jint param) {
    if (!ptr || texId <= 0) return;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    auto &mt = ctx->textures[texId];
    if (pname == 10240 || pname == 10241) { // GL_TEXTURE_MAG_FILTER / GL_TEXTURE_MIN_FILTER
        mt.linearFilter = (param == 9729 || param == 9985 || param == 9987);
    } else if (pname == 10242 || pname == 10243) { // GL_TEXTURE_WRAP_S / GL_TEXTURE_WRAP_T
        mt.clampEdge = (param == 33071); // GL_CLAMP_TO_EDGE
    } else if (pname == 33085) { // GL_TEXTURE_MAX_LEVEL
        mt.maxMipLevel = std::max(0, param);
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_deleteTexture(JNIEnv *, jclass, jlong ptr, jint texId) {
    if (!ptr) return;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    ctx->textures.erase(texId);
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_bindTexture(JNIEnv *, jclass, jlong ptr, jint unit, jint texId) {
    if (!ptr || unit < 0 || unit >= 16) return;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    ctx->boundTextures[unit] = texId;
}

JNIEXPORT jint JNICALL Java_com_metalmc_nativebridge_MetalNative_createOrUpdateBuffer(JNIEnv *env, jclass, jlong ptr, jint existingId, jobject data, jint sizeBytes) {
    if (!ptr || sizeBytes <= 0) return 0;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        const void *src = getBufPtr(env, data);
        if (!src) return 0;
        id<MTLBuffer> buf = nil;
        if (sizeBytes >= 1024 && ctx->activeEncoder == nil && ctx->commandBuffer != nil) {
            // Stage static chunk geometry into GPU-private memory without breaking an active render pass
            id<MTLBuffer> staging = [ctx->device newBufferWithBytes:src length:static_cast<NSUInteger>(sizeBytes) options:MTLResourceStorageModeShared];
            buf = [ctx->device newBufferWithLength:static_cast<NSUInteger>(sizeBytes) options:MTLResourceStorageModePrivate];
            if (staging && buf) {
                id<MTLBlitCommandEncoder> blit = [ctx->commandBuffer blitCommandEncoder];
                [blit copyFromBuffer:staging sourceOffset:0 toBuffer:buf destinationOffset:0 size:static_cast<NSUInteger>(sizeBytes)];
                [blit endEncoding];
            } else {
                buf = staging;
            }
        } else {
            // Allocate a fresh Shared MTLBuffer so in-flight GPU frames retain the previous buffer safely via ARC
            buf = [ctx->device newBufferWithBytes:src length:static_cast<NSUInteger>(sizeBytes) options:MTLResourceStorageModeShared];
        }
        int id = (existingId > 0) ? existingId : ctx->nextBufId++;
        ctx->buffers[id] = buf;
        return id;
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_deleteBuffer(JNIEnv *, jclass, jlong ptr, jint bufId) {
    if (!ptr) return;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    ctx->buffers.erase(bufId);
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_drawIndexed(JNIEnv *, jclass, jlong ptr, jint vboId, jint iboId, jint indexCount, jint indexType, jint primitiveMode, jint shaderKind, jint vertexFormatId) {
    if (!ptr || indexCount <= 0) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        ctx->diagDrawIndexed++;
        auto vit = ctx->buffers.find(vboId);
        if (vit == ctx->buffers.end()) return;
        ctx->state.shaderKind = shaderKind;
        ctx->state.vertexFormatId = vertexFormatId;
        if (!ensureEncoder(ctx)) return;

        bindActiveTexturesAndState(ctx);
        [ctx->activeEncoder setVertexBuffer:vit->second offset:0 atIndex:0];

        auto iit = ctx->buffers.find(iboId);
        if (iit != ctx->buffers.end()) {
            MTLIndexType mt = (indexType == 4) ? MTLIndexTypeUInt32 : MTLIndexTypeUInt16;
            [ctx->activeEncoder drawIndexedPrimitives:mcModeToMetal(primitiveMode)
                                          indexCount:static_cast<NSUInteger>(indexCount)
                                           indexType:mt
                                         indexBuffer:iit->second
                                   indexBufferOffset:0];
        } else {
            [ctx->activeEncoder drawPrimitives:mcModeToMetal(primitiveMode)
                                  vertexStart:0
                                  vertexCount:static_cast<NSUInteger>(indexCount)];
        }
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_drawImmediate(
    JNIEnv *env, jclass, jlong ptr, jobject vData, jint vBytes, jobject iData, jint iBytes,
    jint indexCount, jint indexType, jint primitiveMode, jint shaderKind, jint vertexFormatId
) {
    const void *vp = getBufPtr(env, vData);
    const void *ip = getBufPtr(env, iData);
    metalmc_draw_immediate(static_cast<long>(ptr), vp, vBytes, ip, iBytes, indexCount, indexType, primitiveMode, shaderKind, vertexFormatId);
}

JNIEXPORT jint JNICALL Java_com_metalmc_nativebridge_MetalNative_createRenderTarget(JNIEnv *, jclass, jlong ptr, jint w, jint h, jboolean useDepth) {
    return static_cast<jint>(metalmc_create_fbo(static_cast<long>(ptr), w, h, useDepth == JNI_TRUE));
}

JNIEXPORT jint JNICALL Java_com_metalmc_nativebridge_MetalNative_getRenderTargetColorTexId(JNIEnv *, jclass, jlong ptr, jint fboId) {
    if (!ptr || fboId <= 0) return 0;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    auto it = ctx->fbos.find(fboId);
    return (it != ctx->fbos.end()) ? it->second.colorTexId : 0;
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_bindRenderTarget(JNIEnv *, jclass, jlong ptr, jint fboId) {
    metalmc_bind_fbo(static_cast<long>(ptr), fboId);
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_clearRenderTarget(JNIEnv *, jclass, jlong ptr, jint fboId, jfloat r, jfloat g, jfloat b, jfloat a, jfloat depth, jint mask) {
    metalmc_clear_fbo(static_cast<long>(ptr), fboId, r, g, b, a, depth, mask);
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_blitRenderTargetToScreen(JNIEnv *, jclass, jlong ptr, jint fboId, jint width, jint height) {
    if (!ptr) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        ctx->diagBlit++;
        auto it = ctx->fbos.find(fboId);
        if (it == ctx->fbos.end() || it->second.colorTex == nil || ctx->blitPipeline == nil) return;
        endActiveEncoder(ctx);
        ctx->boundFboId = 0;
        bool prevScissor = ctx->scissorEnabled;
        ctx->scissorEnabled = false;
        if (!ensureEncoder(ctx)) {
            ctx->scissorEnabled = prevScissor;
            return;
        }
        ctx->scissorEnabled = prevScissor;

        int vw = std::max(1, width);
        int vh = std::max(1, height);
        [ctx->activeEncoder setViewport:MTLViewport{0.0, 0.0, double(vw), double(vh), 0.0, 1.0}];
        [ctx->activeEncoder setScissorRect:MTLScissorRect{0, 0, NSUInteger(std::min(vw, ctx->drawableWidth)), NSUInteger(std::min(vh, ctx->drawableHeight))}];
        [ctx->activeEncoder setRenderPipelineState:ctx->blitPipeline];
        [ctx->activeEncoder setCullMode:MTLCullModeNone];
        [ctx->activeEncoder setFragmentTexture:it->second.colorTex atIndex:0];
        [ctx->activeEncoder setFragmentSamplerState:ctx->samplerNearestClamp atIndex:0];
        [ctx->activeEncoder drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_copyTexSubImage2D(
    JNIEnv *, jclass, jlong ptr, jint fboId, jint texId, jint level, jint xOff, jint yOff, jint rx, jint ry, jint w, jint h
) {
    if (!ptr || w <= 0 || h <= 0 || level != 0) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        auto fit = ctx->fbos.find(fboId);
        auto tit = ctx->textures.find(texId);
        if (fit == ctx->fbos.end() || tit == ctx->textures.end()) return;
        id<MTLTexture> src = fit->second.colorTex;
        id<MTLTexture> dst = tit->second.texture;
        if (!src || !dst || !ctx->commandBuffer) return;
        endActiveEncoder(ctx);
        int srcY = std::max(0, fit->second.height - (ry + h));
        int cw = std::min({w, fit->second.width - rx, tit->second.width - xOff});
        int ch = std::min({h, fit->second.height - srcY, tit->second.height - yOff});
        if (cw <= 0 || ch <= 0 || rx < 0 || xOff < 0 || yOff < 0) return;
        id<MTLBlitCommandEncoder> blit = [ctx->commandBuffer blitCommandEncoder];
        [blit copyFromTexture:src sourceSlice:0 sourceLevel:0
                 sourceOrigin:MTLOriginMake(NSUInteger(rx), NSUInteger(srcY), 0)
                   sourceSize:MTLSizeMake(NSUInteger(cw), NSUInteger(ch), 1)
                    toTexture:dst destinationSlice:0 destinationLevel:0
            destinationOrigin:MTLOriginMake(NSUInteger(xOff), NSUInteger(yOff), 0)];
        [blit endEncoding];
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_blitFramebuffer(
    JNIEnv *, jclass, jlong ptr, jint srcFboId, jint dstFboId, jint sx0, jint sy0, jint sx1, jint sy1,
    jint dx0, jint dy0, jint dx1, jint dy1, jint mask, jboolean
) {
    if (!ptr || srcFboId <= 0 || dstFboId <= 0) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        auto sit = ctx->fbos.find(srcFboId);
        auto dit = ctx->fbos.find(dstFboId);
        if (sit == ctx->fbos.end() || dit == ctx->fbos.end() || !ctx->commandBuffer) return;
        endActiveEncoder(ctx);
        int sw = std::min(std::abs(sx1 - sx0), dit->second.width);
        int sh = std::min(std::abs(sy1 - sy0), dit->second.height);
        sw = std::min(sw, sit->second.width);
        sh = std::min(sh, sit->second.height);
        if (sw <= 0 || sh <= 0) return;
        id<MTLBlitCommandEncoder> blit = [ctx->commandBuffer blitCommandEncoder];
        if ((mask & 0x4000) && sit->second.colorTex && dit->second.colorTex) {
            [blit copyFromTexture:sit->second.colorTex sourceSlice:0 sourceLevel:0
                     sourceOrigin:MTLOriginMake(0, 0, 0) sourceSize:MTLSizeMake(NSUInteger(sw), NSUInteger(sh), 1)
                        toTexture:dit->second.colorTex destinationSlice:0 destinationLevel:0
                destinationOrigin:MTLOriginMake(0, 0, 0)];
            dit->second.colorCleared = true;
        }
        if ((mask & 0x0100) && sit->second.depthTex && dit->second.depthTex) {
            [blit copyFromTexture:sit->second.depthTex sourceSlice:0 sourceLevel:0
                     sourceOrigin:MTLOriginMake(0, 0, 0) sourceSize:MTLSizeMake(NSUInteger(sw), NSUInteger(sh), 1)
                        toTexture:dit->second.depthTex destinationSlice:0 destinationLevel:0
                destinationOrigin:MTLOriginMake(0, 0, 0)];
            dit->second.depthCleared = true;
        }
        [blit endEncoding];
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_deleteRenderTarget(JNIEnv *, jclass, jlong ptr, jint fboId) {
    if (!ptr) return;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    auto it = ctx->fbos.find(fboId);
    if (it != ctx->fbos.end()) {
        if (it->second.colorTexId > 0) ctx->textures.erase(it->second.colorTexId);
        ctx->fbos.erase(it);
    }
}

} // extern "C"
