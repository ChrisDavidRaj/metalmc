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
constexpr size_t kRingBufferBytes = 16 * 1024 * 1024;    // 16 MB per frame slot
constexpr size_t kStagingBufferBytes = 16 * 1024 * 1024; // 16 MB per frame slot

struct alignas(256) GlobalUniforms {
    float projMat[16];
    float fogColor[4];
    float fogParams[4];
    float light0Dir[4];
    float light1Dir[4];
    float screenAndTime[4];
    float _pad[28];
};
static_assert(sizeof(GlobalUniforms) == 256, "GlobalUniforms must be 256 bytes");

struct alignas(256) DrawUniforms {
    float mvpMat[16];
    float modelViewMat[16];
    float textureMat[16];
    float colorModulator[4];
    float drawParams[4];
    float _pad[8];
};
static_assert(sizeof(DrawUniforms) == 256, "DrawUniforms must be 256 bytes");

struct PendingBlitOp {
    enum Kind { BUFFER_COPY, TEXTURE_COPY } kind = BUFFER_COPY;
    id<MTLBuffer> srcBuf = nil;
    NSUInteger srcOffset = 0;
    id<MTLBuffer> dstBuf = nil;
    NSUInteger dstOffset = 0;
    NSUInteger sizeBytes = 0;
    id<MTLTexture> dstTex = nil;
    NSUInteger dstLevel = 0;
    NSUInteger dstX = 0;
    NSUInteger dstY = 0;
    NSUInteger dstW = 0;
    NSUInteger dstH = 0;
    NSUInteger srcBytesPerRow = 0;
    NSUInteger srcBytesPerImage = 0;
};

struct VertexFormatDesc {
    int stride;
    int attrOffsets[6];
    int attrFormats[6];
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
    bool mipmapped = false;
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
    int shaderKind = 4; // default position_tex_color
    int vertexFormatId = 0;
    int blendSrcRgb = 4;    // MTLBlendFactorSourceAlpha
    int blendDstRgb = 5;    // MTLBlendFactorOneMinusSourceAlpha
    int blendSrcAlpha = 1;  // MTLBlendFactorOne
    int blendDstAlpha = 5;  // MTLBlendFactorOneMinusSourceAlpha
    int blendOp = 0;        // MTLBlendOperationAdd
    bool blendEnabled = false;
    bool depthTest = false;
    bool depthWrite = true;
    int depthFunc = 3;      // MTLCompareFunctionLessEqual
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
    id<MTLFunction> vsFuncs[16] = {nil};
    id<MTLFunction> fsFuncs[16] = {nil};

    id<MTLBinaryArchive> binaryArchive API_AVAILABLE(macos(11.0)) = nil;
    std::string archivePath;
    bool archiveDirty = false;
    int archivePsoCount = 0;

    dispatch_semaphore_t inFlightSemaphore = nullptr;
    uint64_t frameIndex = 0;
    bool mainDepthCleared = false;

    id<MTLBuffer> ringBuffers[kMaxFramesInFlight] = {nil, nil, nil};
    id<MTLBuffer> stagingBuffers[kMaxFramesInFlight] = {nil, nil, nil};
    size_t stagingOffsets[kMaxFramesInFlight] = {0, 0, 0};
    std::vector<id<MTLBuffer>> stagingOverflow[kMaxFramesInFlight];
    std::vector<id<MTLBuffer>> overflowBuffers[kMaxFramesInFlight];
    std::vector<id<MTLBuffer>> pendingBufferDeletes[kMaxFramesInFlight];
    std::vector<id<MTLTexture>> pendingTextureDeletes[kMaxFramesInFlight];
    std::vector<PendingBlitOp> deferredBlits;
    std::vector<int> freeBufferIds;

    id<MTLTexture> mainDepthTex = nil;
    id<MTLTexture> fallbackWhiteTex = nil;
    id<MTLBuffer> dummyAttrBuffer = nil;
    id<MTLBuffer> defaultUniformBuf = nil;
    id<MTLBuffer> sharedQuadIbo = nil;
    id<MTLSamplerState> samplers[8] = {nil};

    id<MTLCommandBuffer> commandBuffer = nil;
    id<CAMetalDrawable> currentDrawable = nil;
    id<MTLRenderCommandEncoder> activeEncoder = nil;
    id<MTLBlitCommandEncoder> activeBlitEncoder = nil;

    // Explicit O(1) pending pipeline state (pushed via OP_BIND_PIPELINE)
    id<MTLRenderPipelineState> pendingPso = nil;
    id<MTLDepthStencilState> pendingDs = nil;
    bool pendingCull = true;
    bool pendingPolyOffset = false;
    float pendingPolyFactor = 0.0f;
    float pendingPolyUnits = 0.0f;

    // Transient per-encoder state cache (eliminates redundant Metal API bindings)
    id<MTLRenderPipelineState> activePso = nil;
    id<MTLDepthStencilState> activeDepthState = nil;
    int activeCull = -1;
    float activePolyUnits = -9999.0f;
    float activePolyFactor = -9999.0f;
    id<MTLTexture> activeTexPtrs[3] = {nil, nil, nil};
    id<MTLSamplerState> activeSamps[3] = {nil, nil, nil};
    bool activeDummyBound = false;

    id<MTLBuffer> pendingGlobalBuf = nil;
    NSUInteger pendingGlobalOff = 0;
    id<MTLBuffer> activeGlobalBuf = nil;
    NSUInteger activeGlobalOff = NSUIntegerMax;

    id<MTLBuffer> pendingDrawBuf = nil;
    NSUInteger pendingDrawOff = 0;
    id<MTLBuffer> activeDrawBuf = nil;
    NSUInteger activeDrawOff = NSUIntegerMax;

    bool chunkOffsetDirty = true;

    int drawableWidth = 1;
    int drawableHeight = 1;
    bool drawableClearedThisFrame = false;
    bool currentDrawableFramebufferOnly = true;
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
    size_t lastStagingBytes = 0;
    int lastDrawCount = 0;
    int prevImmCount = 0;
    int transitionFramesLeft = 0;
    uint64_t firstWorldDrawFrame = 0;
    bool diagTrace = false;
    std::string dumpDir;
    bool readbackRequested = false;

    PipelineStateParams state;
    float chunkOffset[4] = {0.0f, 0.0f, 0.0f, 0.0f};

    int nextTexId = 100000;
    int nextBufId = 1;
    int nextFboId = 1;
    int boundTextures[16] = {0};

    std::vector<VertexFormatDesc> vertexFormats;
    std::vector<MetalTex> textureVec{1}; // index 0 reserved
    std::vector<int> freeTexIds;
    std::vector<id<MTLBuffer>> bufferVec;
    std::unordered_map<int, MetalFBO> fbos;
    std::unordered_map<uint64_t, id<MTLRenderPipelineState>> pipelineCache;
    std::unordered_map<uint32_t, id<MTLDepthStencilState>> depthCache;
    id<MTLRenderPipelineState> blitPipeline = nil;
    id<MTLRenderPipelineState> blitBlendPipeline = nil;
    id<MTLRenderPipelineState> blitFsrEasuPipeline = nil;
    id<MTLRenderPipelineState> blitFsrPipeline = nil;
    id<MTLRenderPipelineState> blitFsrBlendPipeline = nil;
    id<MTLTexture> fsrIntermediateTex = nil;
    int fsrIntermediateW = 0;
    int fsrIntermediateH = 0;
    id<MTLFunction> glBlitVsFunc = nil;
    id<MTLFunction> glBlitFsFunc = nil;
    std::unordered_map<uint64_t, id<MTLRenderPipelineState>> glBlitColorPipelines;

    // Metal 2.4 depth-stencil format selection, pacing, buffer renaming, and post-FX state
    MTLPixelFormat depthStencilFormat = MTLPixelFormatDepth32Float_Stencil8;
    bool presentPacingEnabled = true;
    bool vsyncEnabled = true;
    double refreshPeriodSec = 1.0 / 60.0;
    double lastPresentTime = 0.0;
    bool bufferRenamingEnabled = true;
    bool postFxFsrEnabled = true;
    float postFxCasSharpness = 0.45f;
    bool postFxSubtleEnhancements = false;

    // Generic OpenGL-on-Metal compatibility backend storage
    struct GlTextureEntry {
        id<MTLTexture> texture = nil;
        MTLTextureType type = MTLTextureType2D;
        MTLPixelFormat pixelFormat = MTLPixelFormatRGBA8Unorm;
        int width = 0;
        int height = 0;
        int depth = 1;
        int mipLevels = 1;
        bool linear = false;
        bool clampS = false;
        bool clampT = false;
        bool clampR = false;
        bool mipmapped = false;
        bool isInteger = false;
        bool gpuDirty = false;
        bool everUsed = false;
    };
    struct GlBufferEntry {
        id<MTLBuffer> buffer = nil;
        size_t size = 0;
        bool gpuDirty = false;
        uint64_t lastWriteFrame = UINT64_MAX;
        uint64_t lastUseFrame = 0;
    };
    struct DynamicGlProgram {
        id<MTLLibrary> library = nil;
        id<MTLFunction> vsFunc = nil;
        id<MTLFunction> vsDiscardFunc = nil;
        id<MTLFunction> fsFunc = nil;
        id<MTLFunction> csFunc = nil;
        id<MTLComputePipelineState> computePso = nil;
        std::unordered_map<uint64_t, id<MTLRenderPipelineState>> psoCache;
        std::string infoLog;
    };
    struct GlFboEntry {
        int colorTexIds[8] = {0};
        int colorLevels[8] = {0};
        bool colorCleared[8] = {false};
        int depthTexId = 0;
        int depthLevel = 0;
        bool depthCleared = false;
        int stencilTexId = 0;
        int stencilLevel = 0;
        bool stencilCleared = false;
        int drawBuffers[8] = {0, -1, -1, -1, -1, -1, -1, -1};
        int drawBufferCount = 1;
        float clearColor[4] = {0.0f, 0.0f, 0.0f, 0.0f};
        float clearDepth = 1.0f;
        uint8_t clearStencil = 0;
    };

    int nextDynamicProgId = 1;
    bool glAnyGpuWritePending = false;
    std::string lastDynamicError;
    id<MTLTexture> fallback2DArrayTex = nil;
    id<MTLTexture> fallback3DTex = nil;
    id<MTLTexture> fallbackCubeTex = nil;
    id<MTLBuffer> fallbackZeroBuf = nil;
    std::unordered_map<uint32_t, id<MTLSamplerState>> glSamplerCache;
    std::unordered_map<uint64_t, id<MTLDepthStencilState>> glDepthStencilCache;
    std::unordered_map<int, GlTextureEntry> glTextures;
    std::unordered_map<int, GlBufferEntry> glBuffers;
    std::unordered_map<int, DynamicGlProgram> dynamicPrograms;
    std::unordered_map<int, GlFboEntry> glFbos;
};

static MTLBlendFactor metalBlendFactor(int idx) {
    static const MTLBlendFactor kTable[11] = {
        MTLBlendFactorZero,
        MTLBlendFactorOne,
        MTLBlendFactorSourceColor,
        MTLBlendFactorOneMinusSourceColor,
        MTLBlendFactorSourceAlpha,
        MTLBlendFactorOneMinusSourceAlpha,
        MTLBlendFactorDestinationColor,
        MTLBlendFactorOneMinusDestinationColor,
        MTLBlendFactorDestinationAlpha,
        MTLBlendFactorOneMinusDestinationAlpha,
        MTLBlendFactorSourceAlphaSaturated
    };
    return (idx >= 0 && idx <= 10) ? kTable[idx] : MTLBlendFactorOne;
}

static MTLBlendOperation metalBlendOp(int idx) {
    static const MTLBlendOperation kTable[5] = {
        MTLBlendOperationAdd,
        MTLBlendOperationSubtract,
        MTLBlendOperationReverseSubtract,
        MTLBlendOperationMin,
        MTLBlendOperationMax
    };
    return (idx >= 0 && idx <= 4) ? kTable[idx] : MTLBlendOperationAdd;
}

static MTLCompareFunction metalCompareFunc(int idx) {
    static const MTLCompareFunction kTable[8] = {
        MTLCompareFunctionNever,
        MTLCompareFunctionLess,
        MTLCompareFunctionEqual,
        MTLCompareFunctionLessEqual,
        MTLCompareFunctionGreater,
        MTLCompareFunctionNotEqual,
        MTLCompareFunctionGreaterEqual,
        MTLCompareFunctionAlways
    };
    return (idx >= 0 && idx <= 7) ? kTable[idx] : MTLCompareFunctionLessEqual;
}

static MTLPrimitiveType mcModeToMetal(int mMode) {
    switch (mMode) {
        case 0:  return MTLPrimitiveTypeLine;          // MPrimitiveMode.LINES
        case 1:  return MTLPrimitiveTypeLineStrip;     // MPrimitiveMode.LINE_STRIP
        case 2:  return MTLPrimitiveTypeTriangle;      // MPrimitiveMode.TRIANGLES
        case 3:  return MTLPrimitiveTypeTriangleStrip; // MPrimitiveMode.TRIANGLE_STRIP
        case 4:  return MTLPrimitiveTypeTriangle;      // MPrimitiveMode.QUADS
        default: return MTLPrimitiveTypeTriangle;
    }
}

static inline MTLIndexType mcIndexTypeToMetal(int mIndexType) {
    return (mIndexType == 2) ? MTLIndexTypeUInt32 : MTLIndexTypeUInt16;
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
    if (ctx->mainDepthTex != nil) {
        int slot = static_cast<int>(ctx->frameIndex % kMaxFramesInFlight);
        ctx->pendingTextureDeletes[slot].push_back(ctx->mainDepthTex);
        ctx->mainDepthTex = nil;
    }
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

static void endActiveBlitEncoder(MetalContext *ctx) {
    if (ctx->activeBlitEncoder != nil) {
        [ctx->activeBlitEncoder endEncoding];
        ctx->activeBlitEncoder = nil;
    }
}

static id<MTLBlitCommandEncoder> ensureBlitEncoder(MetalContext *ctx) {
    if (ctx->activeBlitEncoder != nil) return ctx->activeBlitEncoder;
    if (ctx->commandBuffer == nil) return nil;
    endActiveEncoder(ctx);
    ctx->activeBlitEncoder = [ctx->commandBuffer blitCommandEncoder];
    return ctx->activeBlitEncoder;
}

static void flushPendingBlits(MetalContext *ctx);

static MTLVertexFormat mAttrFormatToMetal(int fmt) {
    switch (fmt) {
        case 1: return MTLVertexFormatFloat3;            // FLOAT3
        case 2: return MTLVertexFormatFloat2;            // FLOAT2
        case 3: return MTLVertexFormatUChar4Normalized;  // UBYTE4_NORM
        case 4: return MTLVertexFormatShort2;            // SHORT2
        case 5: return MTLVertexFormatShort4Normalized;  // SHORT4_NORM
        case 6: return MTLVertexFormatUShort2Normalized; // USHORT2_NORM
        case 7: return MTLVertexFormatChar3Normalized;   // BYTE3_NORM
        case 8: return MTLVertexFormatUChar4;            // UBYTE4
        default: return MTLVertexFormatInvalid;
    }
}

static id<MTLRenderPipelineState> getOrCreatePipelineForParams(MetalContext *ctx, const PipelineStateParams &p, MTLPixelFormat colorFmt, MTLPixelFormat depthFmt) {
    uint64_t key = hashPipeline(p, colorFmt, depthFmt);
    auto it = ctx->pipelineCache.find(key);
    if (it != ctx->pipelineCache.end()) {
        return it->second;
    }

    int k = (p.shaderKind >= 0 && p.shaderKind < 16) ? p.shaderKind : 4;
    id<MTLFunction> vsFunc = ctx->vsFuncs[k];
    id<MTLFunction> fsFunc = ctx->fsFuncs[k];
    if (!vsFunc || !fsFunc) return nil;

    MTLRenderPipelineDescriptor *desc = [[MTLRenderPipelineDescriptor alloc] init];
    desc.vertexFunction = vsFunc;
    desc.fragmentFunction = fsFunc;
    desc.colorAttachments[0].pixelFormat = colorFmt;
    desc.depthAttachmentPixelFormat = depthFmt;

    MTLColorWriteMask mask = MTLColorWriteMaskNone;
    if (p.colorMask & 1) mask |= MTLColorWriteMaskRed;
    if (p.colorMask & 2) mask |= MTLColorWriteMaskGreen;
    if (p.colorMask & 4) mask |= MTLColorWriteMaskBlue;
    if (p.colorMask & 8) mask |= MTLColorWriteMaskAlpha;
    desc.colorAttachments[0].writeMask = mask;

    if (p.blendEnabled) {
        MTLBlendOperation bop = metalBlendOp(p.blendOp);
        desc.colorAttachments[0].blendingEnabled = YES;
        desc.colorAttachments[0].rgbBlendOperation = bop;
        desc.colorAttachments[0].alphaBlendOperation = bop;
        desc.colorAttachments[0].sourceRGBBlendFactor = metalBlendFactor(p.blendSrcRgb);
        desc.colorAttachments[0].destinationRGBBlendFactor = metalBlendFactor(p.blendDstRgb);
        desc.colorAttachments[0].sourceAlphaBlendFactor = metalBlendFactor(p.blendSrcAlpha);
        desc.colorAttachments[0].destinationAlphaBlendFactor = metalBlendFactor(p.blendDstAlpha);
    }

    int fmtIdx = p.vertexFormatId;
    if (fmtIdx >= 0 && fmtIdx < static_cast<int>(ctx->vertexFormats.size())) {
        const VertexFormatDesc &vf = ctx->vertexFormats[fmtIdx];
        MTLVertexDescriptor *vd = [MTLVertexDescriptor vertexDescriptor];
        static const MTLVertexFormat kDummyFormats[6] = {
            MTLVertexFormatFloat3,
            MTLVertexFormatUChar4Normalized,
            MTLVertexFormatFloat2,
            MTLVertexFormatShort2,
            MTLVertexFormatShort2,
            MTLVertexFormatChar3Normalized
        };
        static const NSUInteger kDummyOffsets[6] = {0, 0, 4, 12, 16, 20};
        bool usesDummy = false;
        for (int a = 0; a < 6; ++a) {
            int off = vf.attrOffsets[a];
            MTLVertexFormat mf = mAttrFormatToMetal(vf.attrFormats[a]);
            if (off >= 0 && mf != MTLVertexFormatInvalid) {
                vd.attributes[a].format = mf;
                vd.attributes[a].offset = static_cast<NSUInteger>(off);
                vd.attributes[a].bufferIndex = 0;
            } else if (a > 0) {
                vd.attributes[a].format = kDummyFormats[a];
                vd.attributes[a].offset = kDummyOffsets[a];
                vd.attributes[a].bufferIndex = 4;
                usesDummy = true;
            }
        }
        vd.layouts[0].stride = static_cast<NSUInteger>(std::max(4, vf.stride));
        vd.layouts[0].stepFunction = MTLVertexStepFunctionPerVertex;
        if (usesDummy) {
            vd.layouts[4].stride = 64;
            vd.layouts[4].stepFunction = MTLVertexStepFunctionConstant;
            vd.layouts[4].stepRate = 0;
        }
        desc.vertexDescriptor = vd;
    }

    if (@available(macOS 11.0, *)) {
        if (ctx->binaryArchive != nil) {
            desc.binaryArchives = @[ctx->binaryArchive];
        }
    }

    NSError *err = nil;
    id<MTLRenderPipelineState> pso = [ctx->device newRenderPipelineStateWithDescriptor:desc error:&err];
    if (err || !pso) {
        NSLog(@"[MetalMC] Pipeline creation failed: %@", err);
        return nil;
    }
    if (@available(macOS 11.0, *)) {
        if (ctx->binaryArchive != nil) {
            NSError *archErr = nil;
            if ([ctx->binaryArchive addRenderPipelineFunctionsWithDescriptor:desc error:&archErr]) {
                ctx->archiveDirty = true;
                ctx->archivePsoCount++;
            }
        }
    }
    ctx->pipelineCache[key] = pso;
    return pso;
}

static id<MTLRenderPipelineState> getOrCreatePipeline(MetalContext *ctx, MTLPixelFormat colorFmt, MTLPixelFormat depthFmt) {
    return getOrCreatePipelineForParams(ctx, ctx->state, colorFmt, depthFmt);
}

static id<MTLDepthStencilState> getOrCreateDepthStateForParams(MetalContext *ctx, bool depthTest, bool depthWrite, int depthFunc) {
    uint32_t key = (depthTest ? 1U : 0U)
                 | ((depthWrite ? 1U : 0U) << 1)
                 | (static_cast<uint32_t>(depthFunc & 0x7) << 2);
    auto it = ctx->depthCache.find(key);
    if (it != ctx->depthCache.end()) return it->second;

    MTLDepthStencilDescriptor *dd = [[MTLDepthStencilDescriptor alloc] init];
    dd.depthCompareFunction = depthTest ? metalCompareFunc(depthFunc) : MTLCompareFunctionAlways;
    dd.depthWriteEnabled = depthWrite ? YES : NO;
    id<MTLDepthStencilState> ds = [ctx->device newDepthStencilStateWithDescriptor:dd];
    ctx->depthCache[key] = ds;
    return ds;
}

static id<MTLDepthStencilState> getOrCreateDepthState(MetalContext *ctx) {
    return getOrCreateDepthStateForParams(ctx, ctx->state.depthTest, ctx->state.depthWrite, ctx->state.depthFunc);
}

static bool ensureEncoder(MetalContext *ctx, std::string *outError = nullptr) {
    if (ctx->activeEncoder != nil) return true;
    flushPendingBlits(ctx);
    endActiveBlitEncoder(ctx);
    if (ctx->commandBuffer == nil) {
        if (outError) *outError = "ensureEncoder: commandBuffer==nil";
        return false;
    }
    if (ctx->drawableWidth <= 0 || ctx->drawableHeight <= 0) {
        if (outError) *outError = "ensureEncoder: drawableSize<=0";
        return false;
    }

    MTLRenderPassDescriptor *rpd = [MTLRenderPassDescriptor renderPassDescriptor];
    int targetW = ctx->drawableWidth;
    int targetH = ctx->drawableHeight;

    if (ctx->boundFboId != 0) {
        auto it = ctx->fbos.find(ctx->boundFboId);
        if (it == ctx->fbos.end() || it->second.colorTex == nil) {
            if (outError) *outError = "ensureEncoder: boundFbo missing or colorTex==nil";
            return false;
        }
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
        if (ctx->metalLayer == nil) {
            if (outError) *outError = "ensureEncoder: metalLayer==nil";
            return false;
        }
        if (ctx->currentDrawable == nil) {
            ctx->currentDrawableFramebufferOnly = (ctx->metalLayer.framebufferOnly == YES);
            ctx->currentDrawable = [ctx->metalLayer nextDrawable];
            if (ctx->currentDrawable == nil) {
                if (outError) *outError = "ensureEncoder: nextDrawable==nil";
                return false;
            }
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
            rpd.depthAttachment.storeAction = MTLStoreActionStore;
            if (!ctx->mainDepthCleared) {
                rpd.depthAttachment.loadAction = MTLLoadActionClear;
                rpd.depthAttachment.clearDepth = ctx->mainClearDepth;
                ctx->mainDepthCleared = true;
            } else {
                rpd.depthAttachment.loadAction = MTLLoadActionLoad;
            }
        }
    }

    ctx->activeEncoder = [ctx->commandBuffer renderCommandEncoderWithDescriptor:rpd];
    if (ctx->activeEncoder == nil) {
        if (outError) *outError = "ensureEncoder: renderCommandEncoder==nil";
        return false;
    }

    ctx->activePso = nil;
    ctx->activeDepthState = nil;
    ctx->activeCull = -1;
    ctx->activePolyUnits = -9999.0f;
    ctx->activePolyFactor = -9999.0f;
    ctx->activeTexPtrs[0] = ctx->activeTexPtrs[1] = ctx->activeTexPtrs[2] = nil;
    ctx->activeSamps[0] = ctx->activeSamps[1] = ctx->activeSamps[2] = nil;
    ctx->activeDummyBound = false;
    ctx->activeGlobalBuf = nil;
    ctx->activeGlobalOff = NSUIntegerMax;
    ctx->activeDrawBuf = nil;
    ctx->activeDrawOff = NSUIntegerMax;
    ctx->chunkOffsetDirty = true;

    // Apply current viewport clamped safely inside attachment bounds
    int vpLeft = std::clamp(ctx->viewport[0], 0, std::max(0, targetW - 1));
    int vpBottom = std::clamp(ctx->viewport[1], 0, std::max(0, targetH - 1));
    int vpRight = std::clamp(ctx->viewport[0] + std::max(1, ctx->viewport[2]), vpLeft + 1, targetW);
    int vpTop = std::clamp(ctx->viewport[1] + std::max(1, ctx->viewport[3]), vpBottom + 1, targetH);
    int vx = vpLeft;
    int vw = std::max(1, vpRight - vpLeft);
    int vh = std::max(1, vpTop - vpBottom);
    // OpenGL viewport origin is bottom-left; Metal is top-left
    int metalY = std::max(0, targetH - vpTop);
    MTLViewport vp{static_cast<double>(vx), static_cast<double>(metalY), static_cast<double>(vw), static_cast<double>(vh), 0.0, 1.0};
    [ctx->activeEncoder setViewport:vp];

    if (ctx->scissorEnabled) {
        int left   = std::clamp(ctx->scissor[0], 0, targetW);
        int right  = std::clamp(ctx->scissor[0] + ctx->scissor[2], 0, targetW);
        int top    = std::clamp(targetH - (ctx->scissor[1] + ctx->scissor[3]), 0, targetH);
        int bottom = std::clamp(targetH - ctx->scissor[1], 0, targetH);
        NSUInteger sx = static_cast<NSUInteger>(left);
        NSUInteger sy = static_cast<NSUInteger>(top);
        NSUInteger sw = static_cast<NSUInteger>(std::max(0, right - left));
        NSUInteger sh = static_cast<NSUInteger>(std::max(0, bottom - top));
        if (sx >= static_cast<NSUInteger>(targetW)) { sx = 0; sw = 0; }
        if (sy >= static_cast<NSUInteger>(targetH)) { sy = 0; sh = 0; }
        MTLScissorRect sr{sx, sy, sw, sh};
        [ctx->activeEncoder setScissorRect:sr];
    }
    return true;
}

static id<MTLBuffer> allocStagingRaw(MetalContext *ctx, size_t bytes, size_t align, NSUInteger *outOff) {
    size_t a = std::max<size_t>(align, 16);
    size_t mask = a - 1;
    int slot = static_cast<int>(ctx->frameIndex % kMaxFramesInFlight);
    size_t alignedOff = (ctx->stagingOffsets[slot] + mask) & ~mask;
    if (ctx->stagingBuffers[slot] != nil && alignedOff + bytes <= kStagingBufferBytes) {
        ctx->stagingOffsets[slot] = alignedOff + bytes;
        *outOff = static_cast<NSUInteger>(alignedOff);
        return ctx->stagingBuffers[slot];
    }
    id<MTLBuffer> extra = [ctx->device newBufferWithLength:std::max<size_t>(256, bytes)
                                                   options:(MTLResourceStorageModeShared | MTLResourceCPUCacheModeWriteCombined)];
    if (extra != nil) {
        ctx->stagingOverflow[slot].push_back(extra);
    }
    *outOff = 0;
    return extra;
}

static id<MTLBuffer> allocStagingBytes(MetalContext *ctx, const void *src, size_t bytes, size_t align, NSUInteger *outOff) {
    id<MTLBuffer> buf = allocStagingRaw(ctx, bytes, align, outOff);
    if (buf != nil && src != nullptr && bytes > 0) {
        std::memcpy(static_cast<uint8_t *>([buf contents]) + *outOff, src, bytes);
    }
    return buf;
}

static int allocBufId(MetalContext *ctx) {
    if (!ctx->freeBufferIds.empty()) {
        int id = ctx->freeBufferIds.back();
        ctx->freeBufferIds.pop_back();
        return id;
    }
    int id = ctx->nextBufId++;
    if (static_cast<size_t>(id) >= ctx->bufferVec.size()) {
        ctx->bufferVec.resize(static_cast<size_t>(id) + 256, nil);
    }
    return id;
}

static void flushPendingBlits(MetalContext *ctx) {
    if (!ctx || ctx->deferredBlits.empty() || ctx->commandBuffer == nil || ctx->activeEncoder != nil) return;
    id<MTLBlitCommandEncoder> blit = ensureBlitEncoder(ctx);
    if (blit == nil) return;
    for (const PendingBlitOp &op : ctx->deferredBlits) {
        if (op.kind == PendingBlitOp::BUFFER_COPY) {
            if (op.srcBuf != nil && op.dstBuf != nil && op.sizeBytes > 0) {
                [blit copyFromBuffer:op.srcBuf
                        sourceOffset:op.srcOffset
                            toBuffer:op.dstBuf
                   destinationOffset:op.dstOffset
                                size:op.sizeBytes];
            }
        } else if (op.kind == PendingBlitOp::TEXTURE_COPY) {
            if (op.srcBuf != nil && op.dstTex != nil && op.dstW > 0 && op.dstH > 0) {
                [blit copyFromBuffer:op.srcBuf
                        sourceOffset:op.srcOffset
                   sourceBytesPerRow:op.srcBytesPerRow
                 sourceBytesPerImage:op.srcBytesPerImage
                          sourceSize:MTLSizeMake(op.dstW, op.dstH, 1)
                           toTexture:op.dstTex
                    destinationSlice:0
                    destinationLevel:op.dstLevel
                   destinationOrigin:MTLOriginMake(op.dstX, op.dstY, 0)];
            }
        }
    }
    ctx->deferredBlits.clear();
}

static void bindActiveTexturesAndState(MetalContext *ctx) {
    if (ctx->pendingPso != nil) {
        if (ctx->pendingPso != ctx->activePso) {
            [ctx->activeEncoder setRenderPipelineState:ctx->pendingPso];
            ctx->activePso = ctx->pendingPso;
        }
        bool hasDepth = true;
        if (ctx->boundFboId != 0) {
            auto it = ctx->fbos.find(ctx->boundFboId);
            if (it != ctx->fbos.end()) hasDepth = it->second.useDepth;
        }
        if (hasDepth && ctx->pendingDs != nil && ctx->pendingDs != ctx->activeDepthState) {
            [ctx->activeEncoder setDepthStencilState:ctx->pendingDs];
            ctx->activeDepthState = ctx->pendingDs;
        }
        int wantCull = ctx->pendingCull ? 1 : 0;
        if (wantCull != ctx->activeCull) {
            [ctx->activeEncoder setCullMode:wantCull ? MTLCullModeBack : MTLCullModeNone];
            [ctx->activeEncoder setFrontFacingWinding:MTLWindingCounterClockwise];
            ctx->activeCull = wantCull;
        }
        float wantUnits = ctx->pendingPolyOffset ? ctx->pendingPolyUnits : 0.0f;
        float wantFactor = ctx->pendingPolyOffset ? ctx->pendingPolyFactor : 0.0f;
        if (wantUnits != ctx->activePolyUnits || wantFactor != ctx->activePolyFactor) {
            [ctx->activeEncoder setDepthBias:wantUnits slopeScale:wantFactor clamp:0.0f];
            ctx->activePolyUnits = wantUnits;
            ctx->activePolyFactor = wantFactor;
        }
    } else {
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
    }

    if (ctx->pendingGlobalBuf != nil && (ctx->pendingGlobalOff & 255) == 0) {
        if (ctx->activeGlobalBuf != ctx->pendingGlobalBuf) {
            [ctx->activeEncoder setVertexBuffer:ctx->pendingGlobalBuf offset:ctx->pendingGlobalOff atIndex:1];
            [ctx->activeEncoder setFragmentBuffer:ctx->pendingGlobalBuf offset:ctx->pendingGlobalOff atIndex:1];
            ctx->activeGlobalBuf = ctx->pendingGlobalBuf;
            ctx->activeGlobalOff = ctx->pendingGlobalOff;
        } else if (ctx->activeGlobalOff != ctx->pendingGlobalOff) {
            [ctx->activeEncoder setVertexBufferOffset:ctx->pendingGlobalOff atIndex:1];
            [ctx->activeEncoder setFragmentBufferOffset:ctx->pendingGlobalOff atIndex:1];
            ctx->activeGlobalOff = ctx->pendingGlobalOff;
        }
    }

    if (ctx->pendingDrawBuf != nil && (ctx->pendingDrawOff & 255) == 0) {
        if (ctx->activeDrawBuf != ctx->pendingDrawBuf) {
            [ctx->activeEncoder setVertexBuffer:ctx->pendingDrawBuf offset:ctx->pendingDrawOff atIndex:2];
            [ctx->activeEncoder setFragmentBuffer:ctx->pendingDrawBuf offset:ctx->pendingDrawOff atIndex:2];
            ctx->activeDrawBuf = ctx->pendingDrawBuf;
            ctx->activeDrawOff = ctx->pendingDrawOff;
        } else if (ctx->activeDrawOff != ctx->pendingDrawOff) {
            [ctx->activeEncoder setVertexBufferOffset:ctx->pendingDrawOff atIndex:2];
            [ctx->activeEncoder setFragmentBufferOffset:ctx->pendingDrawOff atIndex:2];
            ctx->activeDrawOff = ctx->pendingDrawOff;
        }
    }

    if (ctx->chunkOffsetDirty) {
        [ctx->activeEncoder setVertexBytes:ctx->chunkOffset length:16 atIndex:3];
        ctx->chunkOffsetDirty = false;
    }
    if (!ctx->activeDummyBound) {
        [ctx->activeEncoder setVertexBuffer:ctx->dummyAttrBuffer offset:0 atIndex:4];
        ctx->activeDummyBound = true;
    }

    // Bind texture units 0, 1, and 2 (color + overlay + lightmap) with state diffing
    for (int unit : {0, 1, 2}) {
        int texId = ctx->boundTextures[unit];
        const MetalTex *mt = (texId > 0 && static_cast<size_t>(texId) < ctx->textureVec.size())
            ? &ctx->textureVec[static_cast<size_t>(texId)] : nullptr;
        id<MTLTexture> targetTex = ctx->fallbackWhiteTex;
        id<MTLSamplerState> targetSamp = ctx->samplers[0];
        if (mt && mt->texture != nil) {
            targetTex = mt->texture;
            int sampIdx = (mt->linearFilter ? 1 : 0) | (mt->clampEdge ? 2 : 0) | (mt->mipmapped ? 4 : 0);
            targetSamp = ctx->samplers[sampIdx];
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

static int allocTexId(MetalContext *ctx) {
    if (!ctx->freeTexIds.empty()) {
        int id = ctx->freeTexIds.back();
        ctx->freeTexIds.pop_back();
        ctx->textureVec[static_cast<size_t>(id)] = MetalTex{};
        return id;
    }
    int id = static_cast<int>(ctx->textureVec.size());
    ctx->textureVec.emplace_back();
    return id;
}

static MetalTex &ensureTexSlot(MetalContext *ctx, int texId) {
    if (static_cast<size_t>(texId) >= ctx->textureVec.size()) {
        ctx->textureVec.resize(static_cast<size_t>(texId) + 1);
    }
    return ctx->textureVec[static_cast<size_t>(texId)];
}

static MetalTex *getTextureFast(MetalContext *ctx, int texId) {
    if (texId <= 0 || static_cast<size_t>(texId) >= ctx->textureVec.size()) return nullptr;
    return &ctx->textureVec[static_cast<size_t>(texId)];
}

static void freeTexId(MetalContext *ctx, int texId) {
    if (texId > 0 && static_cast<size_t>(texId) < ctx->textureVec.size()) {
        MetalTex &mt = ctx->textureVec[static_cast<size_t>(texId)];
        if (mt.texture != nil || mt.width > 0) {
            if (mt.texture != nil) {
                int slot = static_cast<int>(ctx->frameIndex % kMaxFramesInFlight);
                ctx->pendingTextureDeletes[slot].push_back(mt.texture);
            }
            mt = MetalTex{};
            ctx->freeTexIds.push_back(texId);
        }
    }
}

static id<MTLSamplerState> makeSampler(id<MTLDevice> dev, bool linear, bool clamp, bool mipmapped) {
    MTLSamplerDescriptor *sd = [[MTLSamplerDescriptor alloc] init];
    MTLSamplerMinMagFilter f = linear ? MTLSamplerMinMagFilterLinear : MTLSamplerMinMagFilterNearest;
    MTLSamplerAddressMode addr = clamp ? MTLSamplerAddressModeClampToEdge : MTLSamplerAddressModeRepeat;
    sd.minFilter = f;
    sd.magFilter = f;
    sd.mipFilter = mipmapped
        ? (linear ? MTLSamplerMipFilterLinear : MTLSamplerMipFilterNearest)
        : MTLSamplerMipFilterNotMipmapped;
    sd.sAddressMode = addr;
    sd.tAddressMode = addr;
    sd.maxAnisotropy = 1;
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

        ctx->defaultUniformBuf = [dev newBufferWithLength:512 options:MTLResourceStorageModeShared];
        if (ctx->defaultUniformBuf != nil) {
            uint8_t *ptr512 = static_cast<uint8_t *>([ctx->defaultUniformBuf contents]);
            std::memset(ptr512, 0, 512);
            auto *gDef = reinterpret_cast<GlobalUniforms *>(ptr512);
            gDef->projMat[0] = gDef->projMat[5] = gDef->projMat[10] = gDef->projMat[15] = 1.0f;
            auto *dDef = reinterpret_cast<DrawUniforms *>(ptr512 + 256);
            dDef->modelViewMat[0] = dDef->modelViewMat[5] = dDef->modelViewMat[10] = dDef->modelViewMat[15] = 1.0f;
            dDef->colorModulator[0] = dDef->colorModulator[1] = dDef->colorModulator[2] = dDef->colorModulator[3] = 1.0f;
            dDef->textureMat[0] = dDef->textureMat[5] = dDef->textureMat[10] = dDef->textureMat[15] = 1.0f;
            ctx->pendingGlobalBuf = ctx->defaultUniformBuf;
            ctx->pendingGlobalOff = 0;
            ctx->pendingDrawBuf = ctx->defaultUniformBuf;
            ctx->pendingDrawOff = 256;
        }

        for (int i = 0; i < kMaxFramesInFlight; ++i) {
            ctx->ringBuffers[i] = [dev newBufferWithLength:kRingBufferBytes
                                                   options:(MTLResourceStorageModeShared | MTLResourceCPUCacheModeWriteCombined)];
            ctx->stagingBuffers[i] = [dev newBufferWithLength:kStagingBufferBytes
                                                      options:(MTLResourceStorageModeShared | MTLResourceCPUCacheModeWriteCombined)];
        }

        // Static shared quad index buffer (262,144 quads = 1,572,864 uint32_t indices = 6 MB)
        constexpr int kSharedQuads = 262144;
        ctx->sharedQuadIbo = [dev newBufferWithLength:static_cast<NSUInteger>(kSharedQuads) * 6 * sizeof(uint32_t)
                                            options:(MTLResourceStorageModeShared | MTLResourceCPUCacheModeWriteCombined)];
        if (ctx->sharedQuadIbo != nil) {
            auto *qi = static_cast<uint32_t *>([ctx->sharedQuadIbo contents]);
            for (int q = 0; q < kSharedQuads; ++q) {
                uint32_t v = static_cast<uint32_t>(q) * 4U;
                size_t base = static_cast<size_t>(q) * 6;
                qi[base + 0] = v;
                qi[base + 1] = v + 1;
                qi[base + 2] = v + 2;
                qi[base + 3] = v + 2;
                qi[base + 4] = v + 3;
                qi[base + 5] = v;
            }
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
            NSString *vsNames[16] = {
                @"vs_position", @"vs_position", @"vs_position_color", @"vs_position_tex",
                @"vs_position_tex_color", @"vs_terrain", @"vs_terrain_compact", @"vs_entity",
                @"vs_entity_emissive", @"vs_glint", @"vs_particle", @"vs_text",
                @"vs_text", @"vs_clouds", @"vs_lines", @"vs_end_portal"
            };
            NSString *fsNames[16] = {
                @"fs_position", @"fs_position_nofog", @"fs_position_color", @"fs_position_tex",
                @"fs_position_tex_color", @"fs_terrain", @"fs_terrain", @"fs_entity",
                @"fs_entity_emissive", @"fs_glint", @"fs_particle", @"fs_text",
                @"fs_text_intensity", @"fs_clouds", @"fs_lines", @"fs_end_portal"
            };
            for (int i = 0; i < 16; ++i) {
                ctx->vsFuncs[i] = [ctx->shaderLib newFunctionWithName:vsNames[i]];
                ctx->fsFuncs[i] = [ctx->shaderLib newFunctionWithName:fsNames[i]];
                if (!ctx->vsFuncs[i] || !ctx->fsFuncs[i]) {
                    NSLog(@"[MetalMC] Missing shader function at slot %d (%@ / %@)", i, vsNames[i], fsNames[i]);
                    delete ctx;
                    return 0;
                }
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

        for (int i = 0; i < 8; ++i) {
            ctx->samplers[i] = makeSampler(dev, (i & 1) != 0, (i & 2) != 0, (i & 4) != 0);
        }

        // Blit pipeline
        if (ctx->shaderLib) {
            MTLRenderPipelineDescriptor *bpd = [[MTLRenderPipelineDescriptor alloc] init];
            bpd.vertexFunction = [ctx->shaderLib newFunctionWithName:@"vs_blit"];
            bpd.fragmentFunction = [ctx->shaderLib newFunctionWithName:@"fs_blit"];
            bpd.colorAttachments[0].pixelFormat = MTLPixelFormatBGRA8Unorm;
            bpd.depthAttachmentPixelFormat = MTLPixelFormatDepth32Float;
            NSError *berr = nil;
            ctx->blitPipeline = [dev newRenderPipelineStateWithDescriptor:bpd error:&berr];

            MTLRenderPipelineDescriptor *bbpd = [[MTLRenderPipelineDescriptor alloc] init];
            bbpd.vertexFunction = [ctx->shaderLib newFunctionWithName:@"vs_blit"];
            bbpd.fragmentFunction = [ctx->shaderLib newFunctionWithName:@"fs_blit_blend"];
            bbpd.colorAttachments[0].pixelFormat = MTLPixelFormatBGRA8Unorm;
            bbpd.colorAttachments[0].blendingEnabled = YES;
            bbpd.colorAttachments[0].rgbBlendOperation = MTLBlendOperationAdd;
            bbpd.colorAttachments[0].alphaBlendOperation = MTLBlendOperationAdd;
            bbpd.colorAttachments[0].sourceRGBBlendFactor = MTLBlendFactorSourceAlpha;
            bbpd.colorAttachments[0].destinationRGBBlendFactor = MTLBlendFactorOneMinusSourceAlpha;
            bbpd.colorAttachments[0].sourceAlphaBlendFactor = MTLBlendFactorZero;
            bbpd.colorAttachments[0].destinationAlphaBlendFactor = MTLBlendFactorOne;
            bbpd.depthAttachmentPixelFormat = MTLPixelFormatDepth32Float;
            ctx->blitBlendPipeline = [dev newRenderPipelineStateWithDescriptor:bbpd error:&berr];

            id<MTLFunction> fsFsrEasu = [ctx->shaderLib newFunctionWithName:@"fs_blit_fsr_easu"];
            id<MTLFunction> fsFsr = [ctx->shaderLib newFunctionWithName:@"fs_blit_fsr"];
            id<MTLFunction> fsFsrBlend = [ctx->shaderLib newFunctionWithName:@"fs_blit_fsr_blend"];
            if (fsFsrEasu != nil) {
                MTLRenderPipelineDescriptor *epd = [[MTLRenderPipelineDescriptor alloc] init];
                epd.vertexFunction = [ctx->shaderLib newFunctionWithName:@"vs_blit"];
                epd.fragmentFunction = fsFsrEasu;
                epd.colorAttachments[0].pixelFormat = MTLPixelFormatRGBA8Unorm;
                ctx->blitFsrEasuPipeline = [dev newRenderPipelineStateWithDescriptor:epd error:&berr];
            }
            if (fsFsr != nil) {
                MTLRenderPipelineDescriptor *fpd = [[MTLRenderPipelineDescriptor alloc] init];
                fpd.vertexFunction = [ctx->shaderLib newFunctionWithName:@"vs_blit"];
                fpd.fragmentFunction = fsFsr;
                fpd.colorAttachments[0].pixelFormat = MTLPixelFormatBGRA8Unorm;
                fpd.depthAttachmentPixelFormat = MTLPixelFormatDepth32Float;
                ctx->blitFsrPipeline = [dev newRenderPipelineStateWithDescriptor:fpd error:&berr];
            }
            if (fsFsrBlend != nil) {
                MTLRenderPipelineDescriptor *fbpd = [[MTLRenderPipelineDescriptor alloc] init];
                fbpd.vertexFunction = [ctx->shaderLib newFunctionWithName:@"vs_blit"];
                fbpd.fragmentFunction = fsFsrBlend;
                fbpd.colorAttachments[0].pixelFormat = MTLPixelFormatBGRA8Unorm;
                fbpd.colorAttachments[0].blendingEnabled = YES;
                fbpd.colorAttachments[0].rgbBlendOperation = MTLBlendOperationAdd;
                fbpd.colorAttachments[0].alphaBlendOperation = MTLBlendOperationAdd;
                fbpd.colorAttachments[0].sourceRGBBlendFactor = MTLBlendFactorSourceAlpha;
                fbpd.colorAttachments[0].destinationRGBBlendFactor = MTLBlendFactorOneMinusSourceAlpha;
                fbpd.colorAttachments[0].sourceAlphaBlendFactor = MTLBlendFactorZero;
                fbpd.colorAttachments[0].destinationAlphaBlendFactor = MTLBlendFactorOne;
                fbpd.depthAttachmentPixelFormat = MTLPixelFormatDepth32Float;
                ctx->blitFsrBlendPipeline = [dev newRenderPipelineStateWithDescriptor:fbpd error:&berr];
            }
            ctx->glBlitVsFunc = [ctx->shaderLib newFunctionWithName:@"vs_gl_blit_rect"];
            ctx->glBlitFsFunc = [ctx->shaderLib newFunctionWithName:@"fs_gl_blit_color"];
        }

        // Select best supported packed depth-stencil format on Intel/AMD Metal 2.4
        if ([dev isDepth24Stencil8PixelFormatSupported]) {
            ctx->depthStencilFormat = MTLPixelFormatDepth24Unorm_Stencil8;
        } else {
            ctx->depthStencilFormat = MTLPixelFormatDepth32Float_Stencil8;
        }

        if (const char *d = std::getenv("METALMC_DIAG")) {
            ctx->diagTrace = (std::strcmp(d, "1") == 0 || std::strcmp(d, "true") == 0);
        }
        if (const char *dir = std::getenv("METALMC_DUMP_DIR")) {
            ctx->dumpDir = dir;
        }

        if (cocoaWindowPtr != 0) {
            ctx->nsWindow = (__bridge NSWindow *)reinterpret_cast<void *>(cocoaWindowPtr);
            NSView *contentView = [ctx->nsWindow contentView];
            CAMetalLayer *layer = [CAMetalLayer layer];
            layer.device = dev;
            layer.pixelFormat = MTLPixelFormatBGRA8Unorm;
            layer.opaque = YES;
            layer.framebufferOnly = ctx->dumpDir.empty() ? YES : NO;
            layer.displaySyncEnabled = YES;
            layer.frame = contentView ? contentView.bounds : CGRectMake(0, 0, ctx->drawableWidth, ctx->drawableHeight);
            layer.autoresizingMask = kCALayerWidthSizable | kCALayerHeightSizable;
            CGFloat backingScale = [ctx->nsWindow backingScaleFactor];
            CGFloat viewW = (contentView && contentView.bounds.size.width > 0.0) ? contentView.bounds.size.width : 0.0;
            layer.contentsScale = (viewW > 0.0) ? ((CGFloat)ctx->drawableWidth / viewW) : (backingScale > 0.0 ? backingScale : 1.0);
            layer.drawableSize = CGSizeMake(ctx->drawableWidth, ctx->drawableHeight);
            [contentView setLayer:layer];
            [contentView setWantsLayer:YES];
            ctx->metalLayer = layer;
            if (@available(macOS 12.0, *)) {
                NSScreen *scr = [ctx->nsWindow screen] ?: [NSScreen mainScreen];
                if (scr != nil && scr.maximumFramesPerSecond > 0) {
                    ctx->refreshPeriodSec = 1.0 / static_cast<double>(scr.maximumFramesPerSecond);
                }
            }
        }

        createDepthTexture(ctx, ctx->drawableWidth, ctx->drawableHeight);
        NSLog(@"[MetalMC] Initialized Metal device: %@ (depthStencil=%s, refresh=%.1fHz, fsr=%d)",
              [dev name],
              ctx->depthStencilFormat == MTLPixelFormatDepth24Unorm_Stencil8 ? "D24S8" : "D32S8",
              ctx->refreshPeriodSec > 0.0 ? (1.0 / ctx->refreshPeriodSec) : 60.0,
              ctx->blitFsrPipeline != nil ? 1 : 0);
        return reinterpret_cast<long>(ctx);
    }
}

void metalmc_resize(long ptr, int width, int height) {
    if (!ptr) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        int newW = std::max(1, width);
        int newH = std::max(1, height);
        bool sizeChanged = (newW != ctx->drawableWidth || newH != ctx->drawableHeight);
        ctx->drawableWidth = newW;
        ctx->drawableHeight = newH;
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
        if (sizeChanged || ctx->mainDepthTex == nil) {
            createDepthTexture(ctx, ctx->drawableWidth, ctx->drawableHeight);
            ctx->mainDepthCleared = false;
        }
    }
}

void metalmc_shutdown(long ptr) {
    if (!ptr) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        endActiveBlitEncoder(ctx);
        endActiveEncoder(ctx);
        ctx->deferredBlits.clear();
        if (ctx->commandBuffer != nil) {
            id<MTLCommandBuffer> cb = ctx->commandBuffer;
            ctx->commandBuffer = nil;
            ctx->currentDrawable = nil;
            [cb commit];
            [cb waitUntilCompleted];
        }
        dispatch_time_t timeout = dispatch_time(DISPATCH_TIME_NOW, 2000 * NSEC_PER_MSEC);
        int acquired = 0;
        for (int i = 0; i < kMaxFramesInFlight; ++i) {
            if (dispatch_semaphore_wait(ctx->inFlightSemaphore, timeout) != 0) {
                break;
            }
            acquired++;
        }
        for (int i = 0; i < acquired; ++i) {
            dispatch_semaphore_signal(ctx->inFlightSemaphore);
        }
        for (int i = 0; i < kMaxFramesInFlight; ++i) {
            ctx->overflowBuffers[i].clear();
            ctx->stagingOverflow[i].clear();
            ctx->pendingBufferDeletes[i].clear();
            ctx->pendingTextureDeletes[i].clear();
        }
        size_t liveBuffers = 0;
        for (id<MTLBuffer> b : ctx->bufferVec) {
            if (b != nil) liveBuffers++;
        }
        size_t liveTextures = 0;
        for (const auto &t : ctx->textureVec) {
            if (t.texture != nil) liveTextures++;
        }
        NSLog(@"[MetalMC] FINAL_RESOURCE_CENSUS buffers=%zu textures=%zu fbos=%zu psos=%zu",
              liveBuffers, liveTextures, ctx->fbos.size(), ctx->pipelineCache.size());
        ctx->glTextures.clear();
        ctx->glBuffers.clear();
        ctx->dynamicPrograms.clear();
        ctx->glFbos.clear();
        ctx->glSamplerCache.clear();
        ctx->glDepthStencilCache.clear();
        ctx->glBlitColorPipelines.clear();
        ctx->fsrIntermediateTex = nil;
        if (acquired == kMaxFramesInFlight) {
            delete ctx;
        }
    }
}

void metalmc_begin_frame(long ptr, float r, float g, float b, float a) {
    if (!ptr) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        if (ctx->commandBuffer != nil) return;
        dispatch_semaphore_wait(ctx->inFlightSemaphore, DISPATCH_TIME_FOREVER);

        ctx->frameIndex++;
        int slot = static_cast<int>(ctx->frameIndex % kMaxFramesInFlight);
        ctx->stagingOffsets[slot] = 0;
        ctx->stagingOverflow[slot].clear();
        ctx->overflowBuffers[slot].clear();
        ctx->pendingBufferDeletes[slot].clear();
        ctx->pendingTextureDeletes[slot].clear();

        ctx->pendingPso = nil;
        ctx->pendingDs = nil;
        ctx->pendingGlobalBuf = ctx->defaultUniformBuf;
        ctx->pendingGlobalOff = 0;
        ctx->pendingDrawBuf = ctx->defaultUniformBuf;
        ctx->pendingDrawOff = 256;

        ctx->mainClearColor[0] = r;
        ctx->mainClearColor[1] = g;
        ctx->mainClearColor[2] = b;
        ctx->mainClearColor[3] = a;
        ctx->drawableClearedThisFrame = false;
        ctx->currentDrawable = nil;
        ctx->activeEncoder = nil;
        ctx->activeBlitEncoder = nil;
        ctx->boundFboId = 0;
        ctx->diagDrawImmediate = 0;
        ctx->diagDrawIndexed = 0;
        ctx->diagBlit = 0;
        ctx->diagClear = 0;
        for (auto &kv : ctx->fbos) {
            kv.second.colorCleared = false;
            kv.second.depthCleared = false;
        }
        ctx->mainDepthCleared = false;

        ctx->commandBuffer = [ctx->commandQueue commandBuffer];
        dispatch_semaphore_t sema = ctx->inFlightSemaphore;
        [ctx->commandBuffer addCompletedHandler:^(id<MTLCommandBuffer> _Nonnull) {
            dispatch_semaphore_signal(sema);
        }];
        flushPendingBlits(ctx);
    }
}

void metalmc_end_frame(long ptr) {
    if (!ptr) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        if (ctx->commandBuffer == nil) return;
        int slot = static_cast<int>(ctx->frameIndex % kMaxFramesInFlight);
        ctx->lastStagingBytes = ctx->stagingOffsets[slot];
        ctx->lastDrawCount = ctx->diagDrawImmediate + ctx->diagDrawIndexed;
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
            NSLog(@"[MetalMC-Diag] frame=%llu size=%dx%d imm=%d idx=%d blit=%d clr=%d fbos=%zu texs=%zu bufs=%zu pso=%zu blitPSO=%d",
                  ctx->frameIndex, ctx->drawableWidth, ctx->drawableHeight,
                  ctx->diagDrawImmediate, ctx->diagDrawIndexed, ctx->diagBlit, ctx->diagClear,
                  ctx->fbos.size(), ctx->textureVec.size(), ctx->bufferVec.size(), ctx->pipelineCache.size(),
                  ctx->blitPipeline != nil ? 1 : 0);
        }
        // Ensure at least a clear pass runs on swapchain if nothing was drawn directly to screen
        if (ctx->metalLayer != nil && ctx->currentDrawable == nil && ctx->drawableWidth > 0 && ctx->drawableHeight > 0) {
            ctx->boundFboId = 0;
            ensureEncoder(ctx);
        }
        endActiveBlitEncoder(ctx);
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
            if (ctx->vsyncEnabled && ctx->presentPacingEnabled && ctx->refreshPeriodSec > 0.001) {
                double now = CACurrentMediaTime();
                double target = ctx->lastPresentTime + ctx->refreshPeriodSec;
                if (target < now || target > now + ctx->refreshPeriodSec * 2.0) {
                    target = now + ctx->refreshPeriodSec * 0.5;
                }
                ctx->lastPresentTime = target;
                [ctx->commandBuffer presentDrawable:ctx->currentDrawable atTime:target];
            } else {
                [ctx->commandBuffer presentDrawable:ctx->currentDrawable];
            }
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

int metalmc_register_vertex_format(long ptr, int stride, const int *attrOffsets, const int *attrFormats) {
    if (!ptr || !attrOffsets || !attrFormats) return -1;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    VertexFormatDesc d{};
    d.stride = stride;
    for (int i = 0; i < 6; ++i) {
        d.attrOffsets[i] = attrOffsets[i];
        d.attrFormats[i] = attrFormats[i];
    }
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
        int vpLeft = std::clamp(x, 0, std::max(0, targetW - 1));
        int vpBottom = std::clamp(y, 0, std::max(0, targetH - 1));
        int vpRight = std::clamp(x + std::max(1, w), vpLeft + 1, targetW);
        int vpTop = std::clamp(y + std::max(1, h), vpBottom + 1, targetH);
        int vx = vpLeft;
        int vw = std::max(1, vpRight - vpLeft);
        int vh = std::max(1, vpTop - vpBottom);
        int metalY = std::max(0, targetH - vpTop);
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
            int left   = std::clamp(x, 0, targetW);
            int right  = std::clamp(x + w, 0, targetW);
            int top    = std::clamp(targetH - (y + h), 0, targetH);
            int bottom = std::clamp(targetH - y, 0, targetH);
            NSUInteger sx = static_cast<NSUInteger>(left);
            NSUInteger sy = static_cast<NSUInteger>(top);
            NSUInteger sw = static_cast<NSUInteger>(std::max(0, right - left));
            NSUInteger sh = static_cast<NSUInteger>(std::max(0, bottom - top));
            if (sx >= static_cast<NSUInteger>(targetW)) { sx = 0; sw = 0; }
            if (sy >= static_cast<NSUInteger>(targetH)) { sy = 0; sh = 0; }
            [ctx->activeEncoder setScissorRect:MTLScissorRect{sx, sy, sw, sh}];
        } else {
            [ctx->activeEncoder setScissorRect:MTLScissorRect{0, 0, NSUInteger(std::max(1, targetW)), NSUInteger(std::max(1, targetH))}];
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
        int colorTexId = allocTexId(ctx);
        MetalTex &mt = ctx->textureVec[static_cast<size_t>(colorTexId)];
        mt.texture = fbo.colorTex;
        mt.width = w; mt.height = h; mt.pixelFormat = MTLPixelFormatRGBA8Unorm;
        mt.linearFilter = false; mt.clampEdge = true;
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
    bool clrColor = (mask & 1) != 0;
    bool clrDepth = (mask & 2) != 0;
    if (shouldTraceFrame(ctx)) {
        NSLog(@"[MetalMC-Trace] frame=%llu clear fbo=%d mask=0x%x rgba=(%.3f,%.3f,%.3f,%.3f) depth=%.3f",
              ctx->frameIndex, fboId, mask, r, g, b, a, depth);
    }
    if (fboId == 0) {
        if (clrColor) {
            ctx->mainClearColor[0] = r; ctx->mainClearColor[1] = g; ctx->mainClearColor[2] = b; ctx->mainClearColor[3] = a;
            ctx->drawableClearedThisFrame = false;
        }
        if (clrDepth) {
            ctx->mainClearDepth = depth;
            ctx->mainDepthCleared = false;
        }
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
        if ([it->second.colorTex storageMode] == MTLStorageModeManaged) {
            [blit synchronizeResource:it->second.colorTex];
        }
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
    if (ctx->metalLayer != nil) {
        ctx->metalLayer.framebufferOnly = (ctx->dumpDir.empty() && !ctx->readbackRequested) ? YES : NO;
    }
}

JNIEXPORT jint JNICALL Java_com_metalmc_nativebridge_MetalNative_registerVertexFormat(
    JNIEnv *env, jclass, jlong ctx, jint stride, jintArray attrOffsetsArr, jintArray attrFormatsArr
) {
    if (!ctx || !attrOffsetsArr || !attrFormatsArr) return -1;
    jint offs[6] = {-1, -1, -1, -1, -1, -1};
    jint fmts[6] = {0, 0, 0, 0, 0, 0};
    jsize nOff = std::min<jsize>(6, env->GetArrayLength(attrOffsetsArr));
    jsize nFmt = std::min<jsize>(6, env->GetArrayLength(attrFormatsArr));
    env->GetIntArrayRegion(attrOffsetsArr, 0, nOff, offs);
    env->GetIntArrayRegion(attrFormatsArr, 0, nFmt, fmts);
    return static_cast<jint>(metalmc_register_vertex_format(static_cast<long>(ctx), stride, offs, fmts));
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_initPipelineArchive(
    JNIEnv *env, jclass, jlong ptr, jstring cachePath
) {
    if (!ptr || !cachePath) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        const char *utf = env->GetStringUTFChars(cachePath, nullptr);
        if (!utf) return;
        ctx->archivePath = utf;
        env->ReleaseStringUTFChars(cachePath, utf);

        if (@available(macOS 11.0, *)) {
            NSString *nsPath = [NSString stringWithUTF8String:ctx->archivePath.c_str()];
            NSURL *url = [NSURL fileURLWithPath:nsPath];
            BOOL exists = [[NSFileManager defaultManager] fileExistsAtPath:nsPath];
            MTLBinaryArchiveDescriptor *ad = [[MTLBinaryArchiveDescriptor alloc] init];
            if (exists) {
                ad.url = url;
                NSError *err = nil;
                ctx->binaryArchive = [ctx->device newBinaryArchiveWithDescriptor:ad error:&err];
                if (ctx->binaryArchive != nil && !err) {
                    NSLog(@"[MetalMC] Loaded MTLBinaryArchive (%s)", ctx->archivePath.c_str());
                    return;
                }
                NSLog(@"[MetalMC] MTLBinaryArchive load failed (%@), creating fresh archive.", err);
            }
            ad.url = nil;
            NSError *err = nil;
            ctx->binaryArchive = [ctx->device newBinaryArchiveWithDescriptor:ad error:&err];
            if (err) {
                NSLog(@"[MetalMC] MTLBinaryArchive creation failed: %@", err);
                ctx->binaryArchive = nil;
            }
        }
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_savePipelineArchive(
    JNIEnv *, jclass, jlong ptr
) {
    if (!ptr) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        if (@available(macOS 11.0, *)) {
            if (ctx->binaryArchive != nil && ctx->archiveDirty && !ctx->archivePath.empty()) {
                NSString *nsPath = [NSString stringWithUTF8String:ctx->archivePath.c_str()];
                NSURL *url = [NSURL fileURLWithPath:nsPath];
                NSError *err = nil;
                if ([ctx->binaryArchive serializeToURL:url error:&err]) {
                    ctx->archiveDirty = false;
                    NSLog(@"[MetalMC] Saved MTLBinaryArchive (%s) with %d cached PSOs", ctx->archivePath.c_str(), ctx->archivePsoCount);
                } else {
                    NSLog(@"[MetalMC] Failed saving MTLBinaryArchive: %@", err);
                }
            }
        }
    }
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

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_updateGlobalUniforms(JNIEnv *env, jclass, jlong ptr, jobject globalBuf) {
    if (!ptr || !globalBuf) return;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    const void *src = getBufPtr(env, globalBuf);
    if (!src) return;
    NSUInteger off = 0;
    id<MTLBuffer> buf = allocStagingBytes(ctx, src, sizeof(GlobalUniforms), 256, &off);
    if (buf != nil) {
        ctx->pendingGlobalBuf = buf;
        ctx->pendingGlobalOff = off;
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_updateDrawUniforms(JNIEnv *env, jclass, jlong ptr, jobject drawBuf) {
    if (!ptr || !drawBuf) return;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    const void *src = getBufPtr(env, drawBuf);
    if (!src) return;
    NSUInteger off = 0;
    id<MTLBuffer> buf = allocStagingBytes(ctx, src, sizeof(DrawUniforms), 256, &off);
    if (buf != nil) {
        ctx->pendingDrawBuf = buf;
        ctx->pendingDrawOff = off;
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

JNIEXPORT jint JNICALL Java_com_metalmc_nativebridge_MetalNative_createTexture2D(
    JNIEnv *, jclass, jlong ptr, jint w, jint h, jint mipLevels, jint pixelFormat
) {
    if (!ptr || w <= 0 || h <= 0) return 0;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        MTLPixelFormat pf = (pixelFormat == 1) ? MTLPixelFormatR8Unorm : MTLPixelFormatRGBA8Unorm;
        NSUInteger levels = static_cast<NSUInteger>(std::max(1, std::min(mipLevels, maxPossibleMipLevels(w, h))));
        MTLTextureDescriptor *td = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:pf
                                                                                    width:static_cast<NSUInteger>(w)
                                                                                   height:static_cast<NSUInteger>(h)
                                                                                mipmapped:(levels > 1 ? YES : NO)];
        td.mipmapLevelCount = levels;
        td.usage = MTLTextureUsageShaderRead | ((pf == MTLPixelFormatRGBA8Unorm) ? MTLTextureUsageRenderTarget : 0);
        if (pf == MTLPixelFormatR8Unorm) {
            td.swizzle = MTLTextureSwizzleChannelsMake(MTLTextureSwizzleOne, MTLTextureSwizzleOne, MTLTextureSwizzleOne, MTLTextureSwizzleRed);
        }
        id<MTLTexture> tex = [ctx->device newTextureWithDescriptor:td];
        if (!tex) return 0;
        int id = allocTexId(ctx);
        MetalTex &mt = ctx->textureVec[static_cast<size_t>(id)];
        mt.texture = tex;
        mt.width = w;
        mt.height = h;
        mt.maxMipLevel = static_cast<int>(levels - 1);
        mt.pixelFormat = pf;
        return id;
    }
}

static void prepareTextureImpl(MetalContext *ctx, jint texId, jint w, jint h, jint mipLevels, jint pixelFormat, bool sharedStorage) {
    MetalTex &mt = ensureTexSlot(ctx, texId);
    MTLPixelFormat pf = (pixelFormat == 1) ? MTLPixelFormatR8Unorm : MTLPixelFormatRGBA8Unorm;
    NSUInteger levels = static_cast<NSUInteger>(std::max(1, std::min(mipLevels, maxPossibleMipLevels(w, h))));
    // Intel macOS Metal 2.4 does not allow MTLStorageModeShared on MTLTexture; use Managed for direct replaceRegion:.
    MTLStorageMode sm = sharedStorage ? MTLStorageModeManaged : MTLStorageModePrivate;
    if (mt.texture == nil || mt.width != w || mt.height != h || [mt.texture mipmapLevelCount] != levels || mt.pixelFormat != pf || [mt.texture storageMode] != sm) {
        if (mt.texture != nil) {
            int slot = static_cast<int>(ctx->frameIndex % kMaxFramesInFlight);
            ctx->pendingTextureDeletes[slot].push_back(mt.texture);
            mt.texture = nil;
        }
        MTLTextureDescriptor *td = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:pf
                                                                                    width:static_cast<NSUInteger>(w)
                                                                                   height:static_cast<NSUInteger>(h)
                                                                                mipmapped:(levels > 1 ? YES : NO)];
        td.mipmapLevelCount = levels;
        td.storageMode = sm;
        td.usage = MTLTextureUsageShaderRead | ((!sharedStorage && pf == MTLPixelFormatRGBA8Unorm) ? MTLTextureUsageRenderTarget : 0);
        if (pf == MTLPixelFormatR8Unorm) {
            td.swizzle = MTLTextureSwizzleChannelsMake(MTLTextureSwizzleOne, MTLTextureSwizzleOne, MTLTextureSwizzleOne, MTLTextureSwizzleRed);
        }
        mt.texture = [ctx->device newTextureWithDescriptor:td];
        mt.width = w;
        mt.height = h;
        mt.maxMipLevel = static_cast<int>(levels - 1);
        mt.pixelFormat = pf;
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_prepareTexture2D(
    JNIEnv *, jclass, jlong ptr, jint texId, jint w, jint h, jint mipLevels, jint pixelFormat, jint storageMode
) {
    if (!ptr || texId <= 0 || w <= 0 || h <= 0) return;
    @autoreleasepool {
        prepareTextureImpl(reinterpret_cast<MetalContext *>(ptr), texId, w, h, mipLevels, pixelFormat, storageMode == 1);
    }
}

static void uploadPrivateTextureBlit(
    MetalContext *ctx, id<MTLTexture> tex, int level, int x, int y, int w, int h,
    const uint8_t *srcBytes, size_t srcStrideBytes, size_t dstBpp
) {
    size_t dstBpr = static_cast<size_t>(w) * dstBpp;
    size_t totalBytes = dstBpr * static_cast<size_t>(h);
    NSUInteger stagingOff = 0;
    id<MTLBuffer> staging = allocStagingRaw(ctx, totalBytes, 16, &stagingOff);
    if (!staging) return;
    uint8_t *dst = static_cast<uint8_t *>([staging contents]) + stagingOff;
    if (srcStrideBytes == dstBpr) {
        std::memcpy(dst, srcBytes, totalBytes);
    } else {
        for (int row = 0; row < h; ++row) {
            std::memcpy(dst + static_cast<size_t>(row) * dstBpr, srcBytes + static_cast<size_t>(row) * srcStrideBytes, dstBpr);
        }
    }

    if (ctx->commandBuffer == nil) {
        id<MTLCommandBuffer> cb = [ctx->commandQueue commandBuffer];
        id<MTLBlitCommandEncoder> blit = [cb blitCommandEncoder];
        [blit copyFromBuffer:staging
                sourceOffset:stagingOff
           sourceBytesPerRow:dstBpr
         sourceBytesPerImage:totalBytes
                  sourceSize:MTLSizeMake(static_cast<NSUInteger>(w), static_cast<NSUInteger>(h), 1)
                   toTexture:tex
            destinationSlice:0
            destinationLevel:static_cast<NSUInteger>(level)
           destinationOrigin:MTLOriginMake(static_cast<NSUInteger>(x), static_cast<NSUInteger>(y), 0)];
        [blit endEncoding];
        [cb commit];
        [cb waitUntilCompleted];
    } else {
        if (ctx->activeEncoder != nil) {
            endActiveEncoder(ctx);
        }
        flushPendingBlits(ctx);
        id<MTLBlitCommandEncoder> blit = ensureBlitEncoder(ctx);
        if (blit != nil) {
            [blit copyFromBuffer:staging
                    sourceOffset:stagingOff
               sourceBytesPerRow:dstBpr
             sourceBytesPerImage:totalBytes
                      sourceSize:MTLSizeMake(static_cast<NSUInteger>(w), static_cast<NSUInteger>(h), 1)
                       toTexture:tex
                destinationSlice:0
                destinationLevel:static_cast<NSUInteger>(level)
               destinationOrigin:MTLOriginMake(static_cast<NSUInteger>(x), static_cast<NSUInteger>(y), 0)];
        }
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_uploadTextureRegion(
    JNIEnv *, jclass, jlong ptr, jint texId, jint level, jint x, jint y, jint w, jint h,
    jint stridePixels, jint skipX, jint skipY, jlong pixelsPtr, jint components
) {
    if (!ptr || texId <= 0 || w <= 0 || h <= 0 || pixelsPtr == 0 || level < 0) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        MetalTex *mt = getTextureFast(ctx, texId);
        if (!mt || mt->texture == nil) return;
        if (level >= static_cast<int>([mt->texture mipmapLevelCount])) return;
        int lw = std::max(1, mt->width >> level);
        int lh = std::max(1, mt->height >> level);
        int clampedW = std::min(w, std::max(0, lw - x));
        int clampedH = std::min(h, std::max(0, lh - y));
        if (clampedW <= 0 || clampedH <= 0) return;

        const uint8_t *src = reinterpret_cast<const uint8_t *>(pixelsPtr);
        int rowPix = (stridePixels > 0) ? stridePixels : w;
        bool isPrivate = ([mt->texture storageMode] == MTLStorageModePrivate);

        if (components == 4 || (components == 1 && mt->pixelFormat == MTLPixelFormatR8Unorm)) {
            const uint8_t *ptrOff = src + (static_cast<size_t>(skipY) * rowPix + skipX) * components;
            size_t bpr = static_cast<size_t>(rowPix) * components;
            if (isPrivate) {
                uploadPrivateTextureBlit(ctx, mt->texture, level, x, y, clampedW, clampedH, ptrOff, bpr, static_cast<size_t>(components));
            } else {
                [mt->texture replaceRegion:MTLRegionMake2D(NSUInteger(x), NSUInteger(y), NSUInteger(clampedW), NSUInteger(clampedH))
                               mipmapLevel:static_cast<NSUInteger>(level)
                                 withBytes:ptrOff
                               bytesPerRow:static_cast<NSUInteger>(bpr)];
            }
        } else {
            int glFmt = (components == 1) ? 0x1906 : (components == 2 ? 0x190A : 0x1907);
            std::vector<uint8_t> rgba;
            convertToRgba8(src, w, h, rowPix, skipX, skipY, glFmt, rgba);
            if (isPrivate) {
                uploadPrivateTextureBlit(ctx, mt->texture, level, x, y, clampedW, clampedH, rgba.data(), static_cast<size_t>(w) * 4, 4);
            } else {
                [mt->texture replaceRegion:MTLRegionMake2D(NSUInteger(x), NSUInteger(y), NSUInteger(clampedW), NSUInteger(clampedH))
                               mipmapLevel:static_cast<NSUInteger>(level)
                                 withBytes:rgba.data()
                               bytesPerRow:NSUInteger(w * 4)];
            }
        }
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_setTextureSampler(
    JNIEnv *, jclass, jlong ptr, jint texId, jboolean linear, jboolean clamp, jboolean mipmapped
) {
    if (!ptr) return;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    MetalTex *mt = getTextureFast(ctx, texId);
    if (mt) {
        mt->linearFilter = (linear == JNI_TRUE);
        mt->clampEdge = (clamp == JNI_TRUE);
        mt->mipmapped = (mipmapped == JNI_TRUE);
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_destroyTexture(JNIEnv *, jclass, jlong ptr, jint texId) {
    if (!ptr) return;
    freeTexId(reinterpret_cast<MetalContext *>(ptr), texId);
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_bindTextures(
    JNIEnv *, jclass, jlong ptr, jint tex0, jint tex1, jint tex2
) {
    if (!ptr) return;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    ctx->boundTextures[0] = tex0;
    ctx->boundTextures[1] = tex1;
    ctx->boundTextures[2] = tex2;
}

static inline id<MTLBuffer> getBufferFast(const MetalContext *ctx, int id) {
    if (id <= 0 || static_cast<size_t>(id) >= ctx->bufferVec.size()) return nil;
    return ctx->bufferVec[static_cast<size_t>(id)];
}

JNIEXPORT jint JNICALL Java_com_metalmc_nativebridge_MetalNative_createOrUpdateBuffer(JNIEnv *env, jclass, jlong ptr, jint existingId, jobject data, jint sizeBytes) {
    if (!ptr || sizeBytes <= 0) return 0;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        const void *src = getBufPtr(env, data);
        if (!src) return 0;
        id<MTLBuffer> buf = nil;
        if (sizeBytes >= 1024 && ctx->activeEncoder == nil && ctx->commandBuffer != nil) {
            NSUInteger stagingOff = 0;
            id<MTLBuffer> staging = allocStagingBytes(ctx, src, static_cast<size_t>(sizeBytes), 16, &stagingOff);
            buf = [ctx->device newBufferWithLength:static_cast<NSUInteger>(sizeBytes) options:MTLResourceStorageModePrivate];
            if (staging && buf) {
                flushPendingBlits(ctx);
                id<MTLBlitCommandEncoder> blit = ensureBlitEncoder(ctx);
                [blit copyFromBuffer:staging sourceOffset:stagingOff toBuffer:buf destinationOffset:0 size:static_cast<NSUInteger>(sizeBytes)];
            } else {
                buf = [ctx->device newBufferWithBytes:src length:static_cast<NSUInteger>(sizeBytes) options:MTLResourceStorageModeShared];
            }
        } else {
            buf = [ctx->device newBufferWithBytes:src length:static_cast<NSUInteger>(sizeBytes) options:MTLResourceStorageModeShared];
        }
        int id = (existingId > 0) ? existingId : allocBufId(ctx);
        if (static_cast<size_t>(id) >= ctx->bufferVec.size()) {
            ctx->bufferVec.resize(static_cast<size_t>(id) + 256, nil);
        }
        if (ctx->bufferVec[static_cast<size_t>(id)] != nil) {
            int slot = static_cast<int>(ctx->frameIndex % kMaxFramesInFlight);
            ctx->pendingBufferDeletes[slot].push_back(ctx->bufferVec[static_cast<size_t>(id)]);
        }
        ctx->bufferVec[static_cast<size_t>(id)] = buf;
        return id;
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_deleteBuffer(JNIEnv *, jclass, jlong ptr, jint bufId) {
    if (!ptr) return;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    if (bufId > 0 && static_cast<size_t>(bufId) < ctx->bufferVec.size()) {
        if (ctx->bufferVec[static_cast<size_t>(bufId)] != nil) {
            int slot = static_cast<int>(ctx->frameIndex % kMaxFramesInFlight);
            ctx->pendingBufferDeletes[slot].push_back(ctx->bufferVec[static_cast<size_t>(bufId)]);
            ctx->bufferVec[static_cast<size_t>(bufId)] = nil;
            ctx->freeBufferIds.push_back(bufId);
        }
    }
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

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_blitRenderTargetToScreen(JNIEnv *, jclass, jlong ptr, jint fboId, jint width, jint height, jboolean disableBlend) {
    if (!ptr) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        ctx->diagBlit++;
        auto it = ctx->fbos.find(fboId);
        if (it == ctx->fbos.end() || it->second.colorTex == nil) return;
        id<MTLTexture> srcTex = it->second.colorTex;
        int srcW = static_cast<int>([srcTex width]);
        int srcH = static_cast<int>([srcTex height]);
        int vw = std::clamp(width, 1, std::max(1, ctx->drawableWidth));
        int vh = std::clamp(height, 1, std::max(1, ctx->drawableHeight));
        bool allowPostFx = (disableBlend == JNI_TRUE);
        bool needEasu = allowPostFx && ctx->postFxFsrEnabled && ctx->blitFsrEasuPipeline != nil && (srcW != vw || srcH != vh);
        bool usePostFx = allowPostFx
                         && (needEasu
                             || (ctx->postFxFsrEnabled && ctx->postFxCasSharpness > 0.01f)
                             || ctx->postFxSubtleEnhancements)
                         && (ctx->blitFsrPipeline != nil);
        id<MTLRenderPipelineState> pso = usePostFx
            ? ctx->blitFsrPipeline
            : (disableBlend == JNI_TRUE ? ctx->blitPipeline : ctx->blitBlendPipeline);
        if (pso == nil) return;
        endActiveEncoder(ctx);
        ctx->boundFboId = 0;

        struct PostFxUniforms {
            float texelSizeAndSize[4];
            float params[4];
            float dstInfo[4];
        };

        // Pass 1 (AMD FSR 1.0 EASU): edge-adaptive spatial upscaling into intermediate RGBA8 texture
        id<MTLTexture> rcasSrcTex = srcTex;
        int rcasSrcW = srcW;
        int rcasSrcH = srcH;
        if (needEasu && ctx->commandBuffer != nil) {
            if (ctx->fsrIntermediateTex == nil || ctx->fsrIntermediateW != vw || ctx->fsrIntermediateH != vh) {
                MTLTextureDescriptor *td = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatRGBA8Unorm
                                                                                              width:static_cast<NSUInteger>(vw)
                                                                                             height:static_cast<NSUInteger>(vh)
                                                                                          mipmapped:NO];
                td.storageMode = MTLStorageModePrivate;
                td.usage = MTLTextureUsageRenderTarget | MTLTextureUsageShaderRead;
                ctx->fsrIntermediateTex = [ctx->device newTextureWithDescriptor:td];
                ctx->fsrIntermediateW = vw;
                ctx->fsrIntermediateH = vh;
            }
            if (ctx->fsrIntermediateTex != nil) {
                MTLRenderPassDescriptor *epd = [MTLRenderPassDescriptor renderPassDescriptor];
                epd.colorAttachments[0].texture = ctx->fsrIntermediateTex;
                epd.colorAttachments[0].loadAction = MTLLoadActionDontCare;
                epd.colorAttachments[0].storeAction = MTLStoreActionStore;
                id<MTLRenderCommandEncoder> eenc = [ctx->commandBuffer renderCommandEncoderWithDescriptor:epd];
                if (eenc != nil) {
                    [eenc setViewport:MTLViewport{0.0, 0.0, double(vw), double(vh), 0.0, 1.0}];
                    [eenc setRenderPipelineState:ctx->blitFsrEasuPipeline];
                    [eenc setCullMode:MTLCullModeNone];
                    [eenc setFragmentTexture:srcTex atIndex:0];
                    [eenc setFragmentSamplerState:ctx->samplers[2] atIndex:0];
                    PostFxUniforms epfx = {
                        {1.0f / static_cast<float>(std::max(1, srcW)), 1.0f / static_cast<float>(std::max(1, srcH)),
                         static_cast<float>(srcW), static_cast<float>(srcH)},
                        {ctx->postFxCasSharpness, ctx->postFxSubtleEnhancements ? 1.0f : 0.0f, 1.0f,
                         static_cast<float>(vw) / static_cast<float>(std::max(1, srcW))},
                        {static_cast<float>(vw), static_cast<float>(vh),
                         1.0f / static_cast<float>(vw), 1.0f / static_cast<float>(vh)}
                    };
                    [eenc setFragmentBytes:&epfx length:sizeof(epfx) atIndex:0];
                    [eenc drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
                    [eenc endEncoding];
                    rcasSrcTex = ctx->fsrIntermediateTex;
                    rcasSrcW = vw;
                    rcasSrcH = vh;
                }
            }
        }

        // Pass 2 (AMD FSR 1.0 RCAS / final blit to swapchain drawable)
        bool prevScissor = ctx->scissorEnabled;
        ctx->scissorEnabled = false;
        if (!ensureEncoder(ctx)) {
            ctx->scissorEnabled = prevScissor;
            return;
        }
        ctx->scissorEnabled = prevScissor;

        [ctx->activeEncoder setViewport:MTLViewport{0.0, 0.0, double(vw), double(vh), 0.0, 1.0}];
        [ctx->activeEncoder setScissorRect:MTLScissorRect{0, 0, NSUInteger(vw), NSUInteger(vh)}];
        [ctx->activeEncoder setRenderPipelineState:pso];
        [ctx->activeEncoder setDepthStencilState:getOrCreateDepthStateForParams(ctx, false, false, 7)];
        [ctx->activeEncoder setCullMode:MTLCullModeNone];
        [ctx->activeEncoder setFrontFacingWinding:MTLWindingCounterClockwise];
        [ctx->activeEncoder setFragmentTexture:rcasSrcTex atIndex:0];
        [ctx->activeEncoder setFragmentSamplerState:ctx->samplers[2] atIndex:0];
        if (usePostFx) {
            PostFxUniforms pfx = {
                {1.0f / static_cast<float>(std::max(1, rcasSrcW)), 1.0f / static_cast<float>(std::max(1, rcasSrcH)),
                 static_cast<float>(rcasSrcW), static_cast<float>(rcasSrcH)},
                {ctx->postFxCasSharpness, ctx->postFxSubtleEnhancements ? 1.0f : 0.0f,
                 ctx->postFxFsrEnabled ? 1.0f : 0.0f, 1.0f},
                {static_cast<float>(vw), static_cast<float>(vh),
                 1.0f / static_cast<float>(vw), 1.0f / static_cast<float>(vh)}
            };
            [ctx->activeEncoder setFragmentBytes:&pfx length:sizeof(pfx) atIndex:0];
        }
        [ctx->activeEncoder drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
        // Close blit render pass so subsequent draws re-apply ctx->viewport / ctx->scissorEnabled cleanly
        endActiveEncoder(ctx);
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_copyTexSubImage2D(
    JNIEnv *, jclass, jlong ptr, jint fboId, jint texId, jint level, jint xOff, jint yOff, jint rx, jint ry, jint w, jint h
) {
    if (!ptr || w <= 0 || h <= 0 || level != 0) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        auto fit = ctx->fbos.find(fboId);
        MetalTex *mt = getTextureFast(ctx, texId);
        if (fit == ctx->fbos.end() || !mt) return;
        id<MTLTexture> src = fit->second.colorTex;
        id<MTLTexture> dst = mt->texture;
        if (!src || !dst || !ctx->commandBuffer) return;
        int srcY = std::max(0, fit->second.height - (ry + h));
        int cw = std::min({w, fit->second.width - rx, mt->width - xOff});
        int ch = std::min({h, fit->second.height - srcY, mt->height - yOff});
        if (cw <= 0 || ch <= 0 || rx < 0 || xOff < 0 || yOff < 0) return;
        endActiveEncoder(ctx);
        flushPendingBlits(ctx);
        id<MTLBlitCommandEncoder> blit = ensureBlitEncoder(ctx);
        [blit copyFromTexture:src sourceSlice:0 sourceLevel:0
                 sourceOrigin:MTLOriginMake(NSUInteger(rx), NSUInteger(srcY), 0)
                   sourceSize:MTLSizeMake(NSUInteger(cw), NSUInteger(ch), 1)
                    toTexture:dst destinationSlice:0 destinationLevel:0
            destinationOrigin:MTLOriginMake(NSUInteger(xOff), NSUInteger(yOff), 0)];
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

        int srcMinX = std::min(sx0, sx1);
        int srcMaxX = std::max(sx0, sx1);
        int srcMinY = std::min(sy0, sy1);
        int srcMaxY = std::max(sy0, sy1);
        int dstMinX = std::min(dx0, dx1);
        int dstMaxX = std::max(dx0, dx1);
        int dstMinY = std::min(dy0, dy1);
        int dstMaxY = std::max(dy0, dy1);

        int srcOriginX = std::clamp(srcMinX, 0, sit->second.width);
        int srcOriginY = std::clamp(sit->second.height - srcMaxY, 0, sit->second.height);
        int dstOriginX = std::clamp(dstMinX, 0, dit->second.width);
        int dstOriginY = std::clamp(dit->second.height - dstMaxY, 0, dit->second.height);

        int rw = std::min({srcMaxX - srcMinX, dstMaxX - dstMinX, sit->second.width - srcOriginX, dit->second.width - dstOriginX});
        int rh = std::min({srcMaxY - srcMinY, dstMaxY - dstMinY, sit->second.height - srcOriginY, dit->second.height - dstOriginY});
        if (rw <= 0 || rh <= 0) return;

        endActiveEncoder(ctx);
        flushPendingBlits(ctx);
        id<MTLBlitCommandEncoder> blit = ensureBlitEncoder(ctx);
        if (blit == nil) return;
        if ((mask & 1) && sit->second.colorTex && dit->second.colorTex) {
            [blit copyFromTexture:sit->second.colorTex sourceSlice:0 sourceLevel:0
                     sourceOrigin:MTLOriginMake(NSUInteger(srcOriginX), NSUInteger(srcOriginY), 0)
                       sourceSize:MTLSizeMake(NSUInteger(rw), NSUInteger(rh), 1)
                        toTexture:dit->second.colorTex destinationSlice:0 destinationLevel:0
                destinationOrigin:MTLOriginMake(NSUInteger(dstOriginX), NSUInteger(dstOriginY), 0)];
            dit->second.colorCleared = true;
        }
        if ((mask & 2) && sit->second.depthTex && dit->second.depthTex) {
            [blit copyFromTexture:sit->second.depthTex sourceSlice:0 sourceLevel:0
                     sourceOrigin:MTLOriginMake(NSUInteger(srcOriginX), NSUInteger(srcOriginY), 0)
                       sourceSize:MTLSizeMake(NSUInteger(rw), NSUInteger(rh), 1)
                        toTexture:dit->second.depthTex destinationSlice:0 destinationLevel:0
                destinationOrigin:MTLOriginMake(NSUInteger(dstOriginX), NSUInteger(dstOriginY), 0)];
            dit->second.depthCleared = true;
        }
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_deleteRenderTarget(JNIEnv *, jclass, jlong ptr, jint fboId) {
    if (!ptr) return;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    auto it = ctx->fbos.find(fboId);
    if (it != ctx->fbos.end()) {
        if (ctx->boundFboId == fboId) {
            endActiveEncoder(ctx);
            ctx->boundFboId = 0;
        }
        int slot = static_cast<int>(ctx->frameIndex % kMaxFramesInFlight);
        if (it->second.depthTex != nil) {
            ctx->pendingTextureDeletes[slot].push_back(it->second.depthTex);
            it->second.depthTex = nil;
        }
        if (it->second.colorTexId > 0) {
            freeTexId(ctx, it->second.colorTexId);
        } else if (it->second.colorTex != nil) {
            ctx->pendingTextureDeletes[slot].push_back(it->second.colorTex);
            it->second.colorTex = nil;
        }
        ctx->fbos.erase(it);
    }
}

static void applyPackedState(MetalContext *ctx, int64_t key, float polyFactor, float polyUnits) {
    if (!ctx) return;
    uint64_t u = static_cast<uint64_t>(key);
    ctx->state.blendEnabled  = (u & 1ULL) != 0;
    ctx->state.blendSrcRgb   = static_cast<int>((u >> 1) & 0xF);
    ctx->state.blendDstRgb   = static_cast<int>((u >> 5) & 0xF);
    ctx->state.blendSrcAlpha = static_cast<int>((u >> 9) & 0xF);
    ctx->state.blendDstAlpha = static_cast<int>((u >> 13) & 0xF);
    ctx->state.blendOp       = static_cast<int>((u >> 17) & 0x7);
    ctx->state.depthTest     = ((u >> 20) & 1ULL) != 0;
    ctx->state.depthWrite    = ((u >> 21) & 1ULL) != 0;
    ctx->state.depthFunc     = static_cast<int>((u >> 22) & 0x7);
    ctx->state.cullEnabled   = ((u >> 25) & 1ULL) != 0;
    ctx->state.colorMask     = static_cast<int>((u >> 26) & 0xF);
    ctx->state.polyOffset    = ((u >> 30) & 1ULL) != 0;
    ctx->state.polyFactor    = polyFactor;
    ctx->state.polyUnits     = polyUnits;
}

JNIEXPORT jlong JNICALL Java_com_metalmc_nativebridge_MetalNative_createPipeline(
    JNIEnv *, jclass, jlong ptr, jint shaderId, jint vertexFormatId, jint blendBits, jint colorMask, jint colorFmt, jint depthFmt
) {
    if (!ptr) return 0;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        PipelineStateParams p;
        p.shaderKind     = shaderId;
        p.vertexFormatId = vertexFormatId;
        uint32_t b       = static_cast<uint32_t>(blendBits);
        p.blendEnabled   = (b & 1U) != 0;
        p.blendSrcRgb    = static_cast<int>((b >> 1) & 0xF);
        p.blendDstRgb    = static_cast<int>((b >> 5) & 0xF);
        p.blendSrcAlpha  = static_cast<int>((b >> 9) & 0xF);
        p.blendDstAlpha  = static_cast<int>((b >> 13) & 0xF);
        p.blendOp        = static_cast<int>((b >> 17) & 0x7);
        p.colorMask      = colorMask;
        MTLPixelFormat cf = (colorFmt == 1) ? MTLPixelFormatRGBA8Unorm : MTLPixelFormatBGRA8Unorm;
        MTLPixelFormat df = (depthFmt == 0) ? MTLPixelFormatInvalid : MTLPixelFormatDepth32Float;
        id<MTLRenderPipelineState> pso = getOrCreatePipelineForParams(ctx, p, cf, df);
        return pso ? reinterpret_cast<jlong>((__bridge void *)pso) : 0;
    }
}

JNIEXPORT jlong JNICALL Java_com_metalmc_nativebridge_MetalNative_getDepthStencilState(
    JNIEnv *, jclass, jlong ptr, jboolean depthTest, jboolean depthWrite, jint compareFunc
) {
    if (!ptr) return 0;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        id<MTLDepthStencilState> ds = getOrCreateDepthStateForParams(ctx, depthTest == JNI_TRUE, depthWrite == JNI_TRUE, compareFunc);
        return ds ? reinterpret_cast<jlong>((__bridge void *)ds) : 0;
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_bindPipelineState(
    JNIEnv *, jclass, jlong ptr, jlong psoHandle, jlong dsHandle, jboolean cullEnabled, jboolean polyOffsetEnabled, jfloat polyFactor, jfloat polyUnits
) {
    if (!ptr) return;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    if (!ctx->activeEncoder) return;
    if (psoHandle != 0) {
        id<MTLRenderPipelineState> pso = (__bridge id<MTLRenderPipelineState>)reinterpret_cast<void *>(psoHandle);
        if (ctx->activePso != pso) {
            [ctx->activeEncoder setRenderPipelineState:pso];
            ctx->activePso = pso;
        }
    }
    if (dsHandle != 0) {
        id<MTLDepthStencilState> ds = (__bridge id<MTLDepthStencilState>)reinterpret_cast<void *>(dsHandle);
        if (ctx->activeDepthState != ds) {
            [ctx->activeEncoder setDepthStencilState:ds];
            ctx->activeDepthState = ds;
        }
    }
    int wantCull = (cullEnabled == JNI_TRUE) ? 1 : 0;
    if (ctx->activeCull != wantCull) {
        [ctx->activeEncoder setCullMode:(wantCull ? MTLCullModeBack : MTLCullModeNone)];
        [ctx->activeEncoder setFrontFacingWinding:MTLWindingCounterClockwise];
        ctx->activeCull = wantCull;
    }
    float f = (polyOffsetEnabled == JNI_TRUE) ? polyFactor : 0.0f;
    float u = (polyOffsetEnabled == JNI_TRUE) ? polyUnits : 0.0f;
    if (ctx->activePolyFactor != f || ctx->activePolyUnits != u) {
        [ctx->activeEncoder setDepthBias:u slopeScale:f clamp:0.0f];
        ctx->activePolyFactor = f;
        ctx->activePolyUnits = u;
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_setVsync(
    JNIEnv *, jclass, jlong ptr, jboolean enabled
) {
    if (!ptr) return;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    ctx->vsyncEnabled = (enabled == JNI_TRUE);
    if (ctx->metalLayer != nil) {
        ctx->metalLayer.displaySyncEnabled = enabled ? YES : NO;
    }
}

JNIEXPORT jobject JNICALL Java_com_metalmc_nativebridge_MetalNative_getRingBufferSlice(
    JNIEnv *env, jclass, jlong ptr, jint slot
) {
    if (!ptr || slot < 0 || slot >= kMaxFramesInFlight) return nullptr;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    id<MTLBuffer> buf = ctx->ringBuffers[slot];
    if (buf == nil) return nullptr;
    return env->NewDirectByteBuffer([buf contents], static_cast<jlong>(kRingBufferBytes));
}

JNIEXPORT jint JNICALL Java_com_metalmc_nativebridge_MetalNative_getCurrentFrameSlot(
    JNIEnv *, jclass, jlong ptr
) {
    if (!ptr) return 0;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    return static_cast<jint>(ctx->frameIndex % kMaxFramesInFlight);
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_flushUploads(
    JNIEnv *, jclass, jlong ptr
) {
    if (!ptr) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        if (ctx->commandBuffer != nil) {
            if (!ctx->deferredBlits.empty() && ctx->activeEncoder != nil) {
                endActiveEncoder(ctx);
            }
            if (ctx->activeEncoder == nil) {
                flushPendingBlits(ctx);
                endActiveBlitEncoder(ctx);
            }
        }
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_queueBufferDelete(
    JNIEnv *, jclass, jlong ptr, jint bufId
) {
    if (!ptr || bufId <= 0) return;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    size_t idx = static_cast<size_t>(bufId);
    if (idx < ctx->bufferVec.size() && ctx->bufferVec[idx] != nil) {
        int slot = static_cast<int>(ctx->frameIndex % kMaxFramesInFlight);
        ctx->pendingBufferDeletes[slot].push_back(ctx->bufferVec[idx]);
        ctx->bufferVec[idx] = nil;
        ctx->freeBufferIds.push_back(bufId);
    }
}

struct MetalAreaDrawCmd {
    uint32_t indexCount;
    int32_t  baseVertex;
    uint32_t baseInstance;
    int32_t  iboHandle;      // 0 = sharedQuadIbo; >0 = ChunkArea's translucent MAreaBuffer
    uint32_t iboByteOffset;  // byte offset inside translucent MAreaBuffer (0 for sharedQuadIbo)
    uint32_t indexType;      // 1 = MTLIndexTypeUInt16, 2 = MTLIndexTypeUInt32
};
static_assert(sizeof(MetalAreaDrawCmd) == 24, "MetalAreaDrawCmd must be 24 bytes");

JNIEXPORT jint JNICALL Java_com_metalmc_nativebridge_MetalNative_createAreaBuffer(
    JNIEnv *, jclass, jlong ptr, jint sizeBytes
) {
    if (!ptr || sizeBytes <= 0) return 0;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        id<MTLBuffer> buf = [ctx->device newBufferWithLength:static_cast<NSUInteger>(sizeBytes)
                                                     options:MTLResourceStorageModePrivate];
        if (buf == nil) return 0;
        int id = allocBufId(ctx);
        ctx->bufferVec[static_cast<size_t>(id)] = buf;
        return id;
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_uploadAreaSubRange(
    JNIEnv *env, jclass, jlong ptr, jint bufHandle, jint byteOffset, jobject srcBuf, jint sizeBytes
) {
    if (!ptr || bufHandle <= 0 || !srcBuf || sizeBytes <= 0) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        id<MTLBuffer> buf = getBufferFast(ctx, bufHandle);
        if (buf == nil) return;
        void *src = env->GetDirectBufferAddress(srcBuf);
        if (!src) return;
        if (static_cast<size_t>(byteOffset) + static_cast<size_t>(sizeBytes) > [buf length]) return;

        if ([buf storageMode] == MTLStorageModePrivate) {
            NSUInteger stagingOff = 0;
            id<MTLBuffer> staging = allocStagingBytes(ctx, src, static_cast<size_t>(sizeBytes), 16, &stagingOff);
            if (staging == nil) return;
            if (ctx->commandBuffer == nil) {
                id<MTLCommandBuffer> cb = [ctx->commandQueue commandBuffer];
                id<MTLBlitCommandEncoder> blit = [cb blitCommandEncoder];
                [blit copyFromBuffer:staging
                        sourceOffset:stagingOff
                            toBuffer:buf
                   destinationOffset:static_cast<NSUInteger>(byteOffset)
                                size:static_cast<NSUInteger>(sizeBytes)];
                [blit endEncoding];
                [cb commit];
                [cb waitUntilCompleted];
            } else if (ctx->activeEncoder != nil) {
                PendingBlitOp op;
                op.kind = PendingBlitOp::BUFFER_COPY;
                op.srcBuf = staging;
                op.srcOffset = stagingOff;
                op.dstBuf = buf;
                op.dstOffset = static_cast<NSUInteger>(byteOffset);
                op.sizeBytes = static_cast<NSUInteger>(sizeBytes);
                ctx->deferredBlits.push_back(op);
            } else {
                id<MTLBlitCommandEncoder> blit = ensureBlitEncoder(ctx);
                [blit copyFromBuffer:staging
                        sourceOffset:stagingOff
                            toBuffer:buf
                   destinationOffset:static_cast<NSUInteger>(byteOffset)
                                size:static_cast<NSUInteger>(sizeBytes)];
            }
        } else {
            std::memcpy(static_cast<uint8_t *>([buf contents]) + byteOffset, src, static_cast<size_t>(sizeBytes));
        }
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_copyBufferRange(
    JNIEnv *, jclass, jlong ptr, jint srcBufId, jint srcOff, jint dstBufId, jint dstOff, jint sizeBytes
) {
    if (!ptr || srcBufId <= 0 || dstBufId <= 0 || sizeBytes <= 0 || srcOff < 0 || dstOff < 0) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        id<MTLBuffer> src = getBufferFast(ctx, srcBufId);
        id<MTLBuffer> dst = getBufferFast(ctx, dstBufId);
        if (src == nil || dst == nil) return;
        size_t sOff = static_cast<size_t>(srcOff);
        size_t dOff = static_cast<size_t>(dstOff);
        size_t len = static_cast<size_t>(sizeBytes);
        if (sOff + len > [src length] || dOff + len > [dst length]) return;

        if (ctx->commandBuffer == nil) {
            id<MTLCommandBuffer> cb = [ctx->commandQueue commandBuffer];
            id<MTLBlitCommandEncoder> blit = [cb blitCommandEncoder];
            [blit copyFromBuffer:src sourceOffset:sOff toBuffer:dst destinationOffset:dOff size:len];
            [blit endEncoding];
            [cb commit];
            [cb waitUntilCompleted];
        } else {
            if (ctx->activeEncoder != nil) {
                endActiveEncoder(ctx);
            }
            flushPendingBlits(ctx);
            id<MTLBlitCommandEncoder> blit = ensureBlitEncoder(ctx);
            if (blit != nil) {
                [blit copyFromBuffer:src sourceOffset:sOff toBuffer:dst destinationOffset:dOff size:len];
            }
        }
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_flushCommands(
    JNIEnv *, jclass, jlong ptr, jlong cmdBufPtr, jint byteLength
) {
    if (!ptr || cmdBufPtr == 0 || byteLength <= 0) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        const uint8_t *p = reinterpret_cast<const uint8_t *>(cmdBufPtr);
        const uint8_t *end = p + byteLength;

        auto readI32 = [&]() -> int32_t {
            int32_t v;
            std::memcpy(&v, p, sizeof(v));
            p += sizeof(v);
            return v;
        };
        auto readI64 = [&]() -> int64_t {
            int64_t v;
            std::memcpy(&v, p, sizeof(v));
            p += sizeof(v);
            return v;
        };
        auto readF32 = [&]() -> float {
            float v;
            std::memcpy(&v, p, sizeof(v));
            p += sizeof(v);
            return v;
        };

        while (p < end) {
            uint8_t op = *p++;
            switch (op) {
                case 1: { // OP_SET_STATE
                    int64_t key = readI64();
                    float pf = readF32();
                    float pu = readF32();
                    applyPackedState(ctx, key, pf, pu);
                    ctx->pendingPso = nil;
                    break;
                }
                case 2: { // OP_BIND_TEXTURES
                    ctx->boundTextures[0] = readI32();
                    ctx->boundTextures[1] = readI32();
                    ctx->boundTextures[2] = readI32();
                    break;
                }
                case 3: { // OP_GLOBAL_UNIFORM
                    int slot = readI32();
                    int off = readI32();
                    if (slot >= 0 && slot < kMaxFramesInFlight && ctx->ringBuffers[slot] != nil && off >= 0 && (off & 255) == 0) {
                        ctx->pendingGlobalBuf = ctx->ringBuffers[slot];
                        ctx->pendingGlobalOff = static_cast<NSUInteger>(off);
                    }
                    break;
                }
                case 4: { // OP_DRAW_UNIFORM
                    int slot = readI32();
                    int off = readI32();
                    if (slot >= 0 && slot < kMaxFramesInFlight && ctx->ringBuffers[slot] != nil && off >= 0 && (off & 255) == 0) {
                        ctx->pendingDrawBuf = ctx->ringBuffers[slot];
                        ctx->pendingDrawOff = static_cast<NSUInteger>(off);
                    }
                    break;
                }
                case 5: { // OP_DRAW_RING
                    int slot = readI32();
                    int vOff = readI32();
                    int iOff = readI32();
                    int useShared = readI32();
                    int idxCount = readI32();
                    int idxType = readI32();
                    int primMode = readI32();
                    int shaderKind = readI32();
                    int fmtId = readI32();
                    if (idxCount <= 0 || slot < 0 || slot >= kMaxFramesInFlight) break;
                    id<MTLBuffer> ring = ctx->ringBuffers[slot];
                    if (ring == nil) break;
                    ctx->diagDrawImmediate++;
                    ctx->state.shaderKind = shaderKind;
                    ctx->state.vertexFormatId = fmtId;
                    if (!ensureEncoder(ctx)) break;
                    bindActiveTexturesAndState(ctx);
                    [ctx->activeEncoder setVertexBuffer:ring offset:static_cast<NSUInteger>(vOff) atIndex:0];
                    if (useShared != 0 && ctx->sharedQuadIbo != nil) {
                        [ctx->activeEncoder drawIndexedPrimitives:mcModeToMetal(primMode)
                                                      indexCount:static_cast<NSUInteger>(idxCount)
                                                       indexType:MTLIndexTypeUInt32
                                                     indexBuffer:ctx->sharedQuadIbo
                                               indexBufferOffset:0];
                    } else if (iOff >= 0 && idxType != 0) {
                        [ctx->activeEncoder drawIndexedPrimitives:mcModeToMetal(primMode)
                                                      indexCount:static_cast<NSUInteger>(idxCount)
                                                       indexType:mcIndexTypeToMetal(idxType)
                                                     indexBuffer:ring
                                               indexBufferOffset:static_cast<NSUInteger>(iOff)];
                    } else {
                        [ctx->activeEncoder drawPrimitives:mcModeToMetal(primMode)
                                              vertexStart:0
                                              vertexCount:static_cast<NSUInteger>(idxCount)];
                    }
                    break;
                }
                case 6: { // OP_DRAW_INDEXED
                    int vboId = readI32();
                    int iboId = readI32();
                    int useShared = readI32();
                    int idxCount = readI32();
                    int idxType = readI32();
                    int primMode = readI32();
                    int shaderKind = readI32();
                    int fmtId = readI32();
                    if (idxCount <= 0) break;
                    ctx->diagDrawIndexed++;
                    id<MTLBuffer> vbo = getBufferFast(ctx, vboId);
                    if (vbo == nil) break;
                    ctx->state.shaderKind = shaderKind;
                    ctx->state.vertexFormatId = fmtId;
                    if (!ensureEncoder(ctx)) break;
                    bindActiveTexturesAndState(ctx);
                    [ctx->activeEncoder setVertexBuffer:vbo offset:0 atIndex:0];
                    if (useShared != 0 && ctx->sharedQuadIbo != nil) {
                        [ctx->activeEncoder drawIndexedPrimitives:mcModeToMetal(primMode)
                                                      indexCount:static_cast<NSUInteger>(idxCount)
                                                       indexType:MTLIndexTypeUInt32
                                                     indexBuffer:ctx->sharedQuadIbo
                                               indexBufferOffset:0];
                    } else {
                        id<MTLBuffer> ibo = getBufferFast(ctx, iboId);
                        if (ibo != nil && idxType != 0) {
                            [ctx->activeEncoder drawIndexedPrimitives:mcModeToMetal(primMode)
                                                          indexCount:static_cast<NSUInteger>(idxCount)
                                                           indexType:mcIndexTypeToMetal(idxType)
                                                         indexBuffer:ibo
                                                   indexBufferOffset:0];
                        } else {
                            [ctx->activeEncoder drawPrimitives:mcModeToMetal(primMode)
                                                  vertexStart:0
                                                  vertexCount:static_cast<NSUInteger>(idxCount)];
                        }
                    }
                    break;
                }
                case 7: { // OP_SET_VIEWPORT
                    int x = readI32(), y = readI32(), w = readI32(), h = readI32();
                    metalmc_set_viewport(ptr, x, y, w, h);
                    break;
                }
                case 8: { // OP_SET_SCISSOR
                    int en = readI32(), x = readI32(), y = readI32(), w = readI32(), h = readI32();
                    metalmc_set_scissor(ptr, en != 0, x, y, w, h);
                    break;
                }
                case 9: { // OP_DRAW_CHUNK_AREA
                    int areaVboHandle = readI32();
                    int ringSlot = readI32();
                    int offsetsByteOffset = readI32();
                    int cmdsByteOffset = readI32();
                    int drawCount = readI32();
                    int shaderKind = readI32();
                    int vertexFormatId = readI32();
                    if (drawCount <= 0 || ringSlot < 0 || ringSlot >= kMaxFramesInFlight) break;
                    id<MTLBuffer> areaVbo = getBufferFast(ctx, areaVboHandle);
                    id<MTLBuffer> ring = ctx->ringBuffers[ringSlot];
                    if (areaVbo == nil || ring == nil) break;

                    ctx->state.shaderKind = shaderKind;
                    ctx->state.vertexFormatId = vertexFormatId;
                    ctx->diagDrawIndexed += drawCount;
                    if (!ensureEncoder(ctx)) break;
                    bindActiveTexturesAndState(ctx);
                    [ctx->activeEncoder setVertexBuffer:areaVbo offset:0 atIndex:0];
                    [ctx->activeEncoder setVertexBuffer:ring offset:static_cast<NSUInteger>(offsetsByteOffset) atIndex:3];

                    const auto *cmds = reinterpret_cast<const MetalAreaDrawCmd *>(
                        static_cast<const uint8_t *>([ring contents]) + cmdsByteOffset
                    );
                    for (int i = 0; i < drawCount; ++i) {
                        const MetalAreaDrawCmd &cmd = cmds[i];
                        if (cmd.indexCount == 0) continue;
                        id<MTLBuffer> ibo = (cmd.iboHandle > 0) ? getBufferFast(ctx, cmd.iboHandle) : ctx->sharedQuadIbo;
                        if (ibo == nil) continue;
                        MTLIndexType mt = (cmd.iboHandle > 0 && cmd.indexType == 1) ? MTLIndexTypeUInt16 : MTLIndexTypeUInt32;
                        NSUInteger iboOff = (cmd.iboHandle > 0) ? static_cast<NSUInteger>(cmd.iboByteOffset) : 0;
                        [ctx->activeEncoder drawIndexedPrimitives:MTLPrimitiveTypeTriangle
                                                      indexCount:static_cast<NSUInteger>(cmd.indexCount)
                                                       indexType:mt
                                                     indexBuffer:ibo
                                               indexBufferOffset:iboOff
                                                   instanceCount:1
                                                      baseVertex:static_cast<NSInteger>(cmd.baseVertex)
                                                    baseInstance:static_cast<NSUInteger>(cmd.baseInstance)];
                    }
                    ctx->chunkOffsetDirty = true;
                    break;
                }
                case 10: { // OP_BIND_PIPELINE
                    int64_t psoHandle = readI64();
                    int64_t dsHandle = readI64();
                    int32_t cull = readI32();
                    int32_t poly = readI32();
                    float pf = readF32();
                    float pu = readF32();
                    ctx->pendingPso = (psoHandle != 0) ? (__bridge id<MTLRenderPipelineState>)reinterpret_cast<void *>(psoHandle) : nil;
                    ctx->pendingDs = (dsHandle != 0) ? (__bridge id<MTLDepthStencilState>)reinterpret_cast<void *>(dsHandle) : nil;
                    ctx->pendingCull = (cull != 0);
                    ctx->pendingPolyOffset = (poly != 0);
                    ctx->pendingPolyFactor = pf;
                    ctx->pendingPolyUnits = pu;
                    break;
                }
                default:
                    return;
            }
        }
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_requestDrawableReadback(JNIEnv *, jclass, jlong ptr) {
    if (!ptr) return;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    ctx->readbackRequested = true;
    if (ctx->metalLayer != nil) {
        ctx->metalLayer.framebufferOnly = NO;
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_clearDrawableReadback(JNIEnv *, jclass, jlong ptr) {
    if (!ptr) return;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    ctx->readbackRequested = false;
    if (ctx->metalLayer != nil) {
        ctx->metalLayer.framebufferOnly = (ctx->dumpDir.empty()) ? YES : NO;
    }
}

JNIEXPORT jboolean JNICALL Java_com_metalmc_nativebridge_MetalNative_isDrawableReadable(JNIEnv *, jclass, jlong ptr) {
    if (!ptr) return JNI_FALSE;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    if (ctx->metalLayer == nil || ctx->metalLayer.framebufferOnly) return JNI_FALSE;
    if (ctx->currentDrawable != nil && ctx->currentDrawableFramebufferOnly) return JNI_FALSE;
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL Java_com_metalmc_nativebridge_MetalNative_readTargetPixels(
    JNIEnv *, jclass, jlong ptr, jint fboId, jlong dstRgbaPtr, jint width, jint height
) {
    if (!ptr || dstRgbaPtr == 0 || width <= 0 || height <= 0) return JNI_FALSE;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        if (fboId == 0 && ctx->commandBuffer != nil && ctx->currentDrawable == nil &&
            ctx->metalLayer != nil && !ctx->metalLayer.framebufferOnly) {
            ctx->boundFboId = 0;
            ensureEncoder(ctx);
        }
        endActiveEncoder(ctx);
        endActiveBlitEncoder(ctx);

        id<MTLTexture> srcTex = nil;
        bool isBgra = false;
        if (fboId > 0) {
            auto it = ctx->fbos.find(fboId);
            if (it != ctx->fbos.end()) srcTex = it->second.colorTex;
        } else if (ctx->currentDrawable != nil && !ctx->currentDrawableFramebufferOnly) {
            srcTex = ctx->currentDrawable.texture;
            isBgra = true;
        }
        if (srcTex == nil) return JNI_FALSE;

        int w = std::min<int>(width, static_cast<int>([srcTex width]));
        int h = std::min<int>(height, static_cast<int>([srcTex height]));
        size_t bpr = ((static_cast<size_t>(w) * 4) + 255) & ~size_t(255);
        id<MTLBuffer> buf = [ctx->device newBufferWithLength:bpr * static_cast<size_t>(h) options:MTLResourceStorageModeShared];
        if (!buf) return JNI_FALSE;

        bool hadActiveCb = (ctx->commandBuffer != nil);
        id<MTLCommandBuffer> cb = hadActiveCb ? ctx->commandBuffer : [ctx->commandQueue commandBuffer];
        id<MTLBlitCommandEncoder> blit = [cb blitCommandEncoder];
        if ([srcTex storageMode] == MTLStorageModeManaged) {
            [blit synchronizeResource:srcTex];
        }
        [blit copyFromTexture:srcTex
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

        if (hadActiveCb) {
            dispatch_semaphore_wait(ctx->inFlightSemaphore, DISPATCH_TIME_FOREVER);
            ctx->commandBuffer = [ctx->commandQueue commandBuffer];
            dispatch_semaphore_t sema = ctx->inFlightSemaphore;
            [ctx->commandBuffer addCompletedHandler:^(id<MTLCommandBuffer> _Nonnull) {
                dispatch_semaphore_signal(sema);
            }];
        }

        const uint8_t *src = static_cast<const uint8_t *>([buf contents]);
        uint8_t *dst = reinterpret_cast<uint8_t *>(dstRgbaPtr);
        for (int y = 0; y < h; ++y) {
            const uint8_t *srow = src + static_cast<size_t>(y) * bpr;
            uint8_t *drow = dst + static_cast<size_t>(y) * static_cast<size_t>(width) * 4;
            if (isBgra) {
                for (int x = 0; x < w; ++x) {
                    drow[x * 4 + 0] = srow[x * 4 + 2];
                    drow[x * 4 + 1] = srow[x * 4 + 1];
                    drow[x * 4 + 2] = srow[x * 4 + 0];
                    drow[x * 4 + 3] = srow[x * 4 + 3];
                }
            } else {
                std::memcpy(drow, srow, static_cast<size_t>(w) * 4);
            }
        }
        return JNI_TRUE;
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_getStats(
    JNIEnv *env, jclass, jlong ptr, jlongArray outStatsArr
) {
    if (!ptr || !outStatsArr) return;
    jsize len = env->GetArrayLength(outStatsArr);
    if (len < 7) return;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    jlong stats[7] = {0, 0, 0, 0, 0, 0, 0};
    for (id<MTLBuffer> b : ctx->bufferVec) {
        if (b != nil) stats[0]++;
    }
    for (const auto &t : ctx->textureVec) {
        if (t.texture != nil) stats[1]++;
    }
    stats[2] = static_cast<jlong>(ctx->fbos.size());
    stats[3] = static_cast<jlong>(ctx->pipelineCache.size());
    stats[4] = 0; // populated from MRingBuffer on Java side
    stats[5] = static_cast<jlong>(ctx->lastStagingBytes);
    stats[6] = static_cast<jlong>(ctx->lastDrawCount);
    env->SetLongArrayRegion(outStatsArr, 0, 7, stats);
}

JNIEXPORT jstring JNICALL Java_com_metalmc_nativebridge_MetalNative_getDeviceName(
    JNIEnv *env, jclass, jlong ptr
) {
    if (!ptr) return env->NewStringUTF("Unknown Metal Device");
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        const char *name = ctx->device ? [[ctx->device name] UTF8String] : "Unknown Metal Device";
        return env->NewStringUTF(name ? name : "Unknown Metal Device");
    }
}

} // extern "C"

// ---------------------------------------------------------------------------
// Generic OpenGL-on-Metal Compatibility Backend (Layer 1/2/3)
// ---------------------------------------------------------------------------

namespace {

struct GlAttribDesc {
    int32_t location;
    int32_t bufferId;
    int32_t size;
    int32_t glType;
    int32_t flags; // bit 0: normalized, bit 1: integerAttrib
    int32_t stride;
    int32_t offset;
    int32_t divisor;
};
static_assert(sizeof(GlAttribDesc) == 32, "GlAttribDesc must be 32 bytes");

struct GlTfMeta {
    uint32_t outOffsetFloats[4];
    uint32_t maxVerts[4];
    uint32_t strideFloats[4];
    uint32_t baseVertex;
    uint32_t bufCount;
    uint32_t pad0;
    uint32_t useOrigVid;
};

static MTLStencilOperation glStencilOpToMetal(int idx) {
    static const MTLStencilOperation kTable[8] = {
        MTLStencilOperationKeep,
        MTLStencilOperationZero,
        MTLStencilOperationReplace,
        MTLStencilOperationIncrementClamp,
        MTLStencilOperationDecrementClamp,
        MTLStencilOperationInvert,
        MTLStencilOperationIncrementWrap,
        MTLStencilOperationDecrementWrap
    };
    return (idx >= 0 && idx <= 7) ? kTable[idx] : MTLStencilOperationKeep;
}

static bool glIsDepthFormat(MTLPixelFormat pf) {
    return pf == MTLPixelFormatDepth32Float
        || pf == MTLPixelFormatDepth24Unorm_Stencil8
        || pf == MTLPixelFormatDepth32Float_Stencil8;
}

static bool glIsStencilFormat(MTLPixelFormat pf) {
    return pf == MTLPixelFormatDepth24Unorm_Stencil8
        || pf == MTLPixelFormatDepth32Float_Stencil8
        || pf == MTLPixelFormatStencil8;
}

static id<MTLDepthStencilState> getOrCreateGlDepthStencilState(
    MetalContext *ctx,
    bool depthTest, bool depthWrite, int depthFunc,
    bool stencilTest, int stencilFunc, int stencilReadMask, int stencilWriteMask,
    int sFail, int dFail, int dPass
) {
    uint64_t key = 14695981039346656037ULL;
    auto mix = [&](uint64_t v) { key ^= v; key *= 1099511628211ULL; };
    mix(depthTest ? 1ULL : 0ULL);
    mix(depthWrite ? 1ULL : 0ULL);
    mix(static_cast<uint64_t>(depthFunc & 7));
    mix(stencilTest ? 1ULL : 0ULL);
    if (stencilTest) {
        mix(static_cast<uint64_t>(stencilFunc & 7));
        mix(static_cast<uint64_t>(stencilReadMask & 0xFF));
        mix(static_cast<uint64_t>(stencilWriteMask & 0xFF));
        mix(static_cast<uint64_t>(sFail & 7));
        mix(static_cast<uint64_t>(dFail & 7));
        mix(static_cast<uint64_t>(dPass & 7));
    }
    auto it = ctx->glDepthStencilCache.find(key);
    if (it != ctx->glDepthStencilCache.end()) return it->second;

    MTLDepthStencilDescriptor *dsd = [[MTLDepthStencilDescriptor alloc] init];
    dsd.depthWriteEnabled = depthWrite ? YES : NO;
    dsd.depthCompareFunction = depthTest ? metalCompareFunc(depthFunc) : MTLCompareFunctionAlways;
    if (stencilTest) {
        MTLStencilDescriptor *sd = [[MTLStencilDescriptor alloc] init];
        sd.stencilCompareFunction = metalCompareFunc(stencilFunc);
        sd.readMask = static_cast<uint32_t>(stencilReadMask & 0xFF);
        sd.writeMask = static_cast<uint32_t>(stencilWriteMask & 0xFF);
        sd.stencilFailureOperation = glStencilOpToMetal(sFail);
        sd.depthFailureOperation = glStencilOpToMetal(dFail);
        sd.depthStencilPassOperation = glStencilOpToMetal(dPass);
        dsd.frontFaceStencil = sd;
        dsd.backFaceStencil = sd;
    }
    id<MTLDepthStencilState> state = [ctx->device newDepthStencilStateWithDescriptor:dsd];
    if (state != nil) ctx->glDepthStencilCache[key] = state;
    return state;
}

static void glSynchronizeManagedTexture(MetalContext *ctx, id<MTLTexture> tex) {
    if (!ctx || !tex || [tex storageMode] != MTLStorageModeManaged) return;
    flushPendingBlits(ctx);
    endActiveEncoder(ctx);
    id<MTLBlitCommandEncoder> blit = ensureBlitEncoder(ctx);
    if (blit != nil) {
        [blit synchronizeResource:tex];
    }
}

static float glHalfToFloat(uint16_t h) {
    uint32_t s = (static_cast<uint32_t>(h) & 0x8000u) << 16;
    uint32_t e = (h >> 10) & 0x1Fu;
    uint32_t m = h & 0x3FFu;
    uint32_t out = 0;
    if (e == 0) {
        if (m == 0) { out = s; }
        else {
            e = 1;
            while ((m & 0x400u) == 0) { m <<= 1; e--; }
            m &= 0x3FFu;
            out = s | ((e + 112) << 23) | (m << 13);
        }
    } else if (e == 31) {
        out = s | 0x7F800000u | (m << 13);
    } else {
        out = s | ((e + 112) << 23) | (m << 13);
    }
    float f = 0.0f;
    std::memcpy(&f, &out, 4);
    return f;
}

static uint16_t glFloatToHalf(float f) {
    uint32_t x = 0;
    std::memcpy(&x, &f, 4);
    uint32_t s = (x >> 16) & 0x8000u;
    int32_t e = static_cast<int32_t>((x >> 23) & 0xFFu) - 127 + 15;
    uint32_t m = x & 0x7FFFFFu;
    if (e <= 0) return static_cast<uint16_t>(s);
    if (e >= 31) return static_cast<uint16_t>(s | 0x7C00u);
    return static_cast<uint16_t>(s | (static_cast<uint32_t>(e) << 10) | (m >> 13));
}

static bool glIsIntegerPixelFormat(MTLPixelFormat pf) {
    switch (pf) {
        case MTLPixelFormatR8Uint:
        case MTLPixelFormatR8Sint:
        case MTLPixelFormatR16Uint:
        case MTLPixelFormatR16Sint:
        case MTLPixelFormatR32Uint:
        case MTLPixelFormatR32Sint:
        case MTLPixelFormatRG8Uint:
        case MTLPixelFormatRG8Sint:
        case MTLPixelFormatRG16Uint:
        case MTLPixelFormatRG16Sint:
        case MTLPixelFormatRG32Uint:
        case MTLPixelFormatRG32Sint:
        case MTLPixelFormatRGBA8Uint:
        case MTLPixelFormatRGBA8Sint:
        case MTLPixelFormatRGBA16Uint:
        case MTLPixelFormatRGBA16Sint:
        case MTLPixelFormatRGBA32Uint:
        case MTLPixelFormatRGBA32Sint:
            return true;
        default:
            return false;
    }
}

static size_t glPixelFormatBytesPerPixel(MTLPixelFormat pf) {
    switch (pf) {
        case MTLPixelFormatR8Unorm:
        case MTLPixelFormatR8Uint:
        case MTLPixelFormatR8Sint:
        case MTLPixelFormatStencil8:
            return 1;
        case MTLPixelFormatRG8Unorm:
        case MTLPixelFormatRG8Uint:
        case MTLPixelFormatRG8Sint:
        case MTLPixelFormatR16Unorm:
        case MTLPixelFormatR16Float:
        case MTLPixelFormatR16Uint:
        case MTLPixelFormatR16Sint:
            return 2;
        case MTLPixelFormatRGBA8Unorm:
        case MTLPixelFormatBGRA8Unorm:
        case MTLPixelFormatRGBA8Uint:
        case MTLPixelFormatRGBA8Sint:
        case MTLPixelFormatRG16Unorm:
        case MTLPixelFormatRG16Float:
        case MTLPixelFormatRG16Uint:
        case MTLPixelFormatRG16Sint:
        case MTLPixelFormatR32Float:
        case MTLPixelFormatR32Uint:
        case MTLPixelFormatR32Sint:
        case MTLPixelFormatDepth32Float:
        case MTLPixelFormatDepth24Unorm_Stencil8:
            return 4;
        case MTLPixelFormatRGBA16Unorm:
        case MTLPixelFormatRGBA16Float:
        case MTLPixelFormatRGBA16Uint:
        case MTLPixelFormatRGBA16Sint:
        case MTLPixelFormatRG32Float:
        case MTLPixelFormatRG32Uint:
        case MTLPixelFormatRG32Sint:
        case MTLPixelFormatDepth32Float_Stencil8:
            return 8;
        case MTLPixelFormatRGBA32Float:
        case MTLPixelFormatRGBA32Uint:
        case MTLPixelFormatRGBA32Sint:
            return 16;
        default:
            return 4;
    }
}

static MTLPixelFormat glChooseMetalFormat(int internalFmt, int glFmt, int glType, MetalContext *ctx = nullptr) {
    switch (internalFmt) {
        case 0x8229: /*GL_R8*/     return MTLPixelFormatR8Unorm;
        case 0x822B: /*GL_RG8*/    return MTLPixelFormatRG8Unorm;
        case 0x8051: /*GL_RGB8*/
        case 0x8058: /*GL_RGBA8*/  return MTLPixelFormatRGBA8Unorm;
        case 0x822A: /*GL_R16*/    return MTLPixelFormatR16Unorm;
        case 0x822C: /*GL_RG16*/   return MTLPixelFormatRG16Unorm;
        case 0x8054: /*GL_RGB16*/
        case 0x805B: /*GL_RGBA16*/ return MTLPixelFormatRGBA16Unorm;
        case 0x822D: /*GL_R16F*/   return MTLPixelFormatR16Float;
        case 0x822F: /*GL_RG16F*/  return MTLPixelFormatRG16Float;
        case 0x881B: /*GL_RGB16F*/
        case 0x881A: /*GL_RGBA16F*/return MTLPixelFormatRGBA16Float;
        case 0x822E: /*GL_R32F*/   return MTLPixelFormatR32Float;
        case 0x8230: /*GL_RG32F*/  return MTLPixelFormatRG32Float;
        case 0x8815: /*GL_RGB32F*/
        case 0x8814: /*GL_RGBA32F*/return MTLPixelFormatRGBA32Float;
        case 0x8232: /*GL_R8UI*/   return MTLPixelFormatR8Uint;
        case 0x8231: /*GL_R8I*/    return MTLPixelFormatR8Sint;
        case 0x8234: /*GL_R16UI*/  return MTLPixelFormatR16Uint;
        case 0x8233: /*GL_R16I*/   return MTLPixelFormatR16Sint;
        case 0x8236: /*GL_R32UI*/  return MTLPixelFormatR32Uint;
        case 0x8235: /*GL_R32I*/   return MTLPixelFormatR32Sint;
        case 0x8238: /*GL_RG8UI*/  return MTLPixelFormatRG8Uint;
        case 0x8237: /*GL_RG8I*/   return MTLPixelFormatRG8Sint;
        case 0x823A: /*GL_RG16UI*/ return MTLPixelFormatRG16Uint;
        case 0x8239: /*GL_RG16I*/  return MTLPixelFormatRG16Sint;
        case 0x823C: /*GL_RG32UI*/ return MTLPixelFormatRG32Uint;
        case 0x823B: /*GL_RG32I*/  return MTLPixelFormatRG32Sint;
        case 0x8D7D: /*GL_RGB8UI*/
        case 0x8D7C: /*GL_RGBA8UI*/return MTLPixelFormatRGBA8Uint;
        case 0x8D8F: /*GL_RGB8I*/
        case 0x8D8E: /*GL_RGBA8I*/ return MTLPixelFormatRGBA8Sint;
        case 0x8D77: /*GL_RGB16UI*/
        case 0x8D76: /*GL_RGBA16UI*/return MTLPixelFormatRGBA16Uint;
        case 0x8D89: /*GL_RGB16I*/
        case 0x8D88: /*GL_RGBA16I*/return MTLPixelFormatRGBA16Sint;
        case 0x8D71: /*GL_RGB32UI*/
        case 0x8D70: /*GL_RGBA32UI*/return MTLPixelFormatRGBA32Uint;
        case 0x8D83: /*GL_RGB32I*/
        case 0x8D82: /*GL_RGBA32I*/return MTLPixelFormatRGBA32Sint;
        case 0x81A5: /*GL_DEPTH_COMPONENT16*/
        case 0x81A6: /*GL_DEPTH_COMPONENT24*/
        case 0x8CAC: /*GL_DEPTH_COMPONENT32F*/
        case 0x1902: /*GL_DEPTH_COMPONENT*/
            return MTLPixelFormatDepth32Float;
        case 0x88F0: /*GL_DEPTH24_STENCIL8*/
        case 0x84F9: /*GL_DEPTH_STENCIL*/
        case 0x8CAD: /*GL_DEPTH32F_STENCIL8*/
        case 0x88F1: /*GL_FLOAT_32_UNSIGNED_INT_24_8_REV*/
            return (ctx != nullptr) ? ctx->depthStencilFormat : MTLPixelFormatDepth32Float_Stencil8;
        case 0x8D48: /*GL_STENCIL_INDEX8*/
        case 0x1901: /*GL_STENCIL_INDEX*/
            return MTLPixelFormatStencil8;
        default: break;
    }
    if (glFmt == 0x8D94 /*GL_RED_INTEGER*/ || glFmt == 0x8228 /*GL_RG_INTEGER*/ ||
        glFmt == 0x8D98 /*GL_RGB_INTEGER*/ || glFmt == 0x8D99 /*GL_RGBA_INTEGER*/ ||
        glFmt == 0x8D9B /*GL_BGRA_INTEGER*/) {
        bool isSigned = (glType == 0x1400 /*GL_BYTE*/ || glType == 0x1402 /*GL_SHORT*/ || glType == 0x1404 /*GL_INT*/);
        int bits = (glType == 0x1400 || glType == 0x1401) ? 8
                 : (glType == 0x1402 || glType == 0x1403) ? 16 : 32;
        if (glFmt == 0x8D94) {
            if (bits == 8) return isSigned ? MTLPixelFormatR8Sint : MTLPixelFormatR8Uint;
            if (bits == 16) return isSigned ? MTLPixelFormatR16Sint : MTLPixelFormatR16Uint;
            return isSigned ? MTLPixelFormatR32Sint : MTLPixelFormatR32Uint;
        }
        if (glFmt == 0x8228) {
            if (bits == 8) return isSigned ? MTLPixelFormatRG8Sint : MTLPixelFormatRG8Uint;
            if (bits == 16) return isSigned ? MTLPixelFormatRG16Sint : MTLPixelFormatRG16Uint;
            return isSigned ? MTLPixelFormatRG32Sint : MTLPixelFormatRG32Uint;
        }
        if (bits == 8) return isSigned ? MTLPixelFormatRGBA8Sint : MTLPixelFormatRGBA8Uint;
        if (bits == 16) return isSigned ? MTLPixelFormatRGBA16Sint : MTLPixelFormatRGBA16Uint;
        return isSigned ? MTLPixelFormatRGBA32Sint : MTLPixelFormatRGBA32Uint;
    }
    if (glType == 0x1406 /*GL_FLOAT*/) {
        if (glFmt == 0x1903 /*GL_RED*/) return MTLPixelFormatR32Float;
        if (glFmt == 0x8227 /*GL_RG*/)  return MTLPixelFormatRG32Float;
        return MTLPixelFormatRGBA32Float;
    }
    if (glType == 0x140B /*GL_HALF_FLOAT*/) {
        if (glFmt == 0x1903) return MTLPixelFormatR16Float;
        if (glFmt == 0x8227) return MTLPixelFormatRG16Float;
        return MTLPixelFormatRGBA16Float;
    }
    if (glType == 0x1403 /*GL_UNSIGNED_SHORT*/) {
        if (glFmt == 0x1903) return MTLPixelFormatR16Unorm;
        if (glFmt == 0x8227) return MTLPixelFormatRG16Unorm;
        return MTLPixelFormatRGBA16Unorm;
    }
    if (glFmt == 0x1903 || glFmt == 0x1906 || glFmt == 0x1909) return MTLPixelFormatR8Unorm;
    if (glFmt == 0x8227 || glFmt == 0x190A) return MTLPixelFormatRG8Unorm;
    if (glFmt == 0x80E1 /*GL_BGRA*/) return MTLPixelFormatBGRA8Unorm;
    return MTLPixelFormatRGBA8Unorm;
}

static void glConvertPixels(
    const uint8_t *src, size_t countPixels,
    int glFmt, int glType, MTLPixelFormat dstPf,
    std::vector<uint8_t> &out
) {
    size_t dstBpp = glPixelFormatBytesPerPixel(dstPf);
    out.resize(countPixels * dstBpp);
    if (!src || countPixels == 0) {
        std::memset(out.data(), 0, out.size());
        return;
    }
    int srcComps = 4;
    bool isBgra = (glFmt == 0x80E1 /*GL_BGRA*/ || glFmt == 0x8D9B /*GL_BGRA_INTEGER*/);
    bool isBgr = (glFmt == 0x80E0 /*GL_BGR*/);
    if (glFmt == 0x1907 /*GL_RGB*/ || glFmt == 0x80E0 /*GL_BGR*/ || glFmt == 0x8D98 /*GL_RGB_INTEGER*/) srcComps = 3;
    else if (glFmt == 0x8227 /*GL_RG*/ || glFmt == 0x8228 /*GL_RG_INTEGER*/ || glFmt == 0x190A /*GL_LUMINANCE_ALPHA*/) srcComps = 2;
    else if (glFmt == 0x1903 /*GL_RED*/ || glFmt == 0x8D94 /*GL_RED_INTEGER*/ || glFmt == 0x1906 /*GL_ALPHA*/ || glFmt == 0x1909 /*GL_LUMINANCE*/ || glFmt == 0x1902 /*GL_DEPTH_COMPONENT*/) srcComps = 1;

    // Fast paths for exact memory matches
    if (glType == 0x1406 /*GL_FLOAT*/ && !isBgra &&
        ((srcComps == 4 && dstPf == MTLPixelFormatRGBA32Float) ||
         (srcComps == 2 && dstPf == MTLPixelFormatRG32Float) ||
         (srcComps == 1 && dstPf == MTLPixelFormatR32Float))) {
        std::memcpy(out.data(), src, countPixels * dstBpp);
        return;
    }
    if (glType == 0x140B /*GL_HALF_FLOAT*/ && !isBgra &&
        ((srcComps == 4 && dstPf == MTLPixelFormatRGBA16Float) ||
         (srcComps == 2 && dstPf == MTLPixelFormatRG16Float) ||
         (srcComps == 1 && dstPf == MTLPixelFormatR16Float))) {
        std::memcpy(out.data(), src, countPixels * dstBpp);
        return;
    }
    if (glType == 0x1401 /*GL_UNSIGNED_BYTE*/ &&
        ((srcComps == 4 && dstPf == MTLPixelFormatRGBA8Unorm && !isBgra) ||
         (srcComps == 4 && dstPf == MTLPixelFormatBGRA8Unorm && isBgra) ||
         (srcComps == 2 && dstPf == MTLPixelFormatRG8Unorm) ||
         (srcComps == 1 && dstPf == MTLPixelFormatR8Unorm))) {
        std::memcpy(out.data(), src, countPixels * dstBpp);
        return;
    }
    if (glType == 0x1403 /*GL_UNSIGNED_SHORT*/ && !isBgra &&
        ((srcComps == 4 && dstPf == MTLPixelFormatRGBA16Unorm) ||
         (srcComps == 2 && dstPf == MTLPixelFormatRG16Unorm) ||
         (srcComps == 1 && dstPf == MTLPixelFormatR16Unorm))) {
        std::memcpy(out.data(), src, countPixels * dstBpp);
        return;
    }
    if ((glType == 0x1404 /*GL_INT*/ || glType == 0x1405 /*GL_UNSIGNED_INT*/) && !isBgra &&
        ((srcComps == 1 && (dstPf == MTLPixelFormatR32Sint || dstPf == MTLPixelFormatR32Uint)) ||
         (srcComps == 2 && (dstPf == MTLPixelFormatRG32Sint || dstPf == MTLPixelFormatRG32Uint)) ||
         (srcComps == 4 && (dstPf == MTLPixelFormatRGBA32Sint || dstPf == MTLPixelFormatRGBA32Uint)))) {
        std::memcpy(out.data(), src, countPixels * dstBpp);
        return;
    }
    if ((glType == 0x1402 /*GL_SHORT*/ || glType == 0x1403 /*GL_UNSIGNED_SHORT*/) && !isBgra &&
        ((srcComps == 1 && (dstPf == MTLPixelFormatR16Sint || dstPf == MTLPixelFormatR16Uint)) ||
         (srcComps == 2 && (dstPf == MTLPixelFormatRG16Sint || dstPf == MTLPixelFormatRG16Uint)) ||
         (srcComps == 4 && (dstPf == MTLPixelFormatRGBA16Sint || dstPf == MTLPixelFormatRGBA16Uint)))) {
        std::memcpy(out.data(), src, countPixels * dstBpp);
        return;
    }
    if ((glType == 0x1400 /*GL_BYTE*/ || glType == 0x1401 /*GL_UNSIGNED_BYTE*/) && !isBgra &&
        ((srcComps == 1 && (dstPf == MTLPixelFormatR8Sint || dstPf == MTLPixelFormatR8Uint)) ||
         (srcComps == 2 && (dstPf == MTLPixelFormatRG8Sint || dstPf == MTLPixelFormatRG8Uint)) ||
         (srcComps == 4 && (dstPf == MTLPixelFormatRGBA8Sint || dstPf == MTLPixelFormatRGBA8Uint)))) {
        std::memcpy(out.data(), src, countPixels * dstBpp);
        return;
    }
    if (glType == 0x8033 /*GL_UNSIGNED_SHORT_4_4_4_4*/ || glType == 0x8367 /*GL_UNSIGNED_INT_8_8_8_8_REV*/) {
        if (glType == 0x8367 && srcComps == 4 && dstPf == MTLPixelFormatRGBA8Unorm) {
            for (size_t i = 0; i < countPixels; ++i) {
                out[i * 4 + 0] = src[i * 4 + (isBgra ? 2 : 0)];
                out[i * 4 + 1] = src[i * 4 + 1];
                out[i * 4 + 2] = src[i * 4 + (isBgra ? 0 : 2)];
                out[i * 4 + 3] = src[i * 4 + 3];
            }
            return;
        }
    }

    // Integer destination conversion (8/16/32-bit signed/unsigned, handles 3-comp RGB_INTEGER -> RGBA*, width widening/narrowing)
    if (glIsIntegerPixelFormat(dstPf)) {
        bool dstSigned = (dstPf == MTLPixelFormatR8Sint || dstPf == MTLPixelFormatRG8Sint || dstPf == MTLPixelFormatRGBA8Sint ||
                          dstPf == MTLPixelFormatR16Sint || dstPf == MTLPixelFormatRG16Sint || dstPf == MTLPixelFormatRGBA16Sint ||
                          dstPf == MTLPixelFormatR32Sint || dstPf == MTLPixelFormatRG32Sint || dstPf == MTLPixelFormatRGBA32Sint);
        int dstBits = (dstPf == MTLPixelFormatR8Uint || dstPf == MTLPixelFormatR8Sint || dstPf == MTLPixelFormatRG8Uint || dstPf == MTLPixelFormatRG8Sint || dstPf == MTLPixelFormatRGBA8Uint || dstPf == MTLPixelFormatRGBA8Sint) ? 8
                    : (dstPf == MTLPixelFormatR16Uint || dstPf == MTLPixelFormatR16Sint || dstPf == MTLPixelFormatRG16Uint || dstPf == MTLPixelFormatRG16Sint || dstPf == MTLPixelFormatRGBA16Uint || dstPf == MTLPixelFormatRGBA16Sint) ? 16 : 32;
        int dstComps = (dstPf == MTLPixelFormatR8Uint || dstPf == MTLPixelFormatR8Sint || dstPf == MTLPixelFormatR16Uint || dstPf == MTLPixelFormatR16Sint || dstPf == MTLPixelFormatR32Uint || dstPf == MTLPixelFormatR32Sint) ? 1
                     : (dstPf == MTLPixelFormatRG8Uint || dstPf == MTLPixelFormatRG8Sint || dstPf == MTLPixelFormatRG16Uint || dstPf == MTLPixelFormatRG16Sint || dstPf == MTLPixelFormatRG32Uint || dstPf == MTLPixelFormatRG32Sint) ? 2 : 4;
        for (size_t i = 0; i < countPixels; ++i) {
            int64_t iv[4] = {0, 0, 0, 1};
            for (int c = 0; c < srcComps && c < 4; ++c) {
                size_t idx = i * static_cast<size_t>(srcComps) + static_cast<size_t>(c);
                switch (glType) {
                    case 0x1400: iv[c] = reinterpret_cast<const int8_t *>(src)[idx]; break;
                    case 0x1401: iv[c] = src[idx]; break;
                    case 0x1402: { int16_t v = 0; std::memcpy(&v, src + idx * 2, 2); iv[c] = v; break; }
                    case 0x1403: { uint16_t v = 0; std::memcpy(&v, src + idx * 2, 2); iv[c] = v; break; }
                    case 0x1404: { int32_t v = 0; std::memcpy(&v, src + idx * 4, 4); iv[c] = v; break; }
                    case 0x1405: { uint32_t v = 0; std::memcpy(&v, src + idx * 4, 4); iv[c] = static_cast<int64_t>(v); break; }
                    default: iv[c] = src[idx]; break;
                }
            }
            if ((isBgra && srcComps == 4) || (isBgr && srcComps == 3)) std::swap(iv[0], iv[2]);
            uint8_t *dp = out.data() + i * dstBpp;
            for (int c = 0; c < dstComps; ++c) {
                int64_t val = iv[c];
                if (dstBits == 8) {
                    if (dstSigned) reinterpret_cast<int8_t *>(dp)[c] = static_cast<int8_t>(std::clamp<int64_t>(val, -128, 127));
                    else dp[c] = static_cast<uint8_t>(std::clamp<int64_t>(val, 0, 255));
                } else if (dstBits == 16) {
                    if (dstSigned) {
                        int16_t s16 = static_cast<int16_t>(std::clamp<int64_t>(val, -32768, 32767));
                        std::memcpy(dp + c * 2, &s16, 2);
                    } else {
                        uint16_t u16 = static_cast<uint16_t>(std::clamp<int64_t>(val, 0, 65535));
                        std::memcpy(dp + c * 2, &u16, 2);
                    }
                } else {
                    if (dstSigned) {
                        int32_t s32 = static_cast<int32_t>(val);
                        std::memcpy(dp + c * 4, &s32, 4);
                    } else {
                        uint32_t u32 = static_cast<uint32_t>(val);
                        std::memcpy(dp + c * 4, &u32, 4);
                    }
                }
            }
        }
        return;
    }

    auto readNormFloat = [&](size_t idx) -> float {
        if (glType == 0x1406 /*GL_FLOAT*/) {
            float fv = 0.0f; std::memcpy(&fv, src + idx * 4, 4); return fv;
        } else if (glType == 0x140B /*GL_HALF_FLOAT*/) {
            uint16_t hv = 0; std::memcpy(&hv, src + idx * 2, 2); return glHalfToFloat(hv);
        } else if (glType == 0x1401 /*GL_UNSIGNED_BYTE*/) {
            return src[idx] / 255.0f;
        } else if (glType == 0x1403 /*GL_UNSIGNED_SHORT*/) {
            uint16_t uv = 0; std::memcpy(&uv, src + idx * 2, 2); return uv / 65535.0f;
        } else if (glType == 0x1400 /*GL_BYTE*/) {
            return std::max(-1.0f, reinterpret_cast<const int8_t *>(src)[idx] / 127.0f);
        } else if (glType == 0x1402 /*GL_SHORT*/) {
            int16_t sv = 0; std::memcpy(&sv, src + idx * 2, 2); return std::max(-1.0f, sv / 32767.0f);
        }
        return 0.0f;
    };

    // Half-float destination conversion (RGBA16F/RG16F/R16F, including GL_FLOAT / RGB -> RGBA16F)
    if (dstPf == MTLPixelFormatRGBA16Float || dstPf == MTLPixelFormatRG16Float || dstPf == MTLPixelFormatR16Float) {
        int dstComps = (dstPf == MTLPixelFormatRGBA16Float) ? 4 : (dstPf == MTLPixelFormatRG16Float ? 2 : 1);
        uint16_t *dh = reinterpret_cast<uint16_t *>(out.data());
        for (size_t i = 0; i < countPixels; ++i) {
            float v[4] = {0.0f, 0.0f, 0.0f, 1.0f};
            for (int c = 0; c < srcComps && c < 4; ++c) {
                v[c] = readNormFloat(i * static_cast<size_t>(srcComps) + static_cast<size_t>(c));
            }
            if ((isBgra && srcComps == 4) || (isBgr && srcComps == 3)) std::swap(v[0], v[2]);
            for (int c = 0; c < dstComps; ++c) dh[i * dstComps + c] = glFloatToHalf(v[c]);
        }
        return;
    }

    // 16-bit unorm destination conversion
    if (dstPf == MTLPixelFormatRGBA16Unorm || dstPf == MTLPixelFormatRG16Unorm || dstPf == MTLPixelFormatR16Unorm) {
        int dstComps = (dstPf == MTLPixelFormatRGBA16Unorm) ? 4 : (dstPf == MTLPixelFormatRG16Unorm ? 2 : 1);
        uint16_t *du = reinterpret_cast<uint16_t *>(out.data());
        for (size_t i = 0; i < countPixels; ++i) {
            float v[4] = {0.0f, 0.0f, 0.0f, 1.0f};
            for (int c = 0; c < srcComps && c < 4; ++c) {
                v[c] = readNormFloat(i * static_cast<size_t>(srcComps) + static_cast<size_t>(c));
            }
            if ((isBgra && srcComps == 4) || (isBgr && srcComps == 3)) std::swap(v[0], v[2]);
            for (int c = 0; c < dstComps; ++c) du[i * dstComps + c] = static_cast<uint16_t>(std::clamp(v[c], 0.0f, 1.0f) * 65535.0f + 0.5f);
        }
        return;
    }

    // Float destination conversion (handles RGB32F -> RGBA32F, RGBA8 -> RGBA32F, HALF_FLOAT -> FLOAT, etc.)
    if (dstPf == MTLPixelFormatRGBA32Float || dstPf == MTLPixelFormatRG32Float || dstPf == MTLPixelFormatR32Float) {
        int dstComps = (dstPf == MTLPixelFormatRGBA32Float) ? 4 : (dstPf == MTLPixelFormatRG32Float ? 2 : 1);
        float *df = reinterpret_cast<float *>(out.data());
        for (size_t i = 0; i < countPixels; ++i) {
            float v[4] = {0.0f, 0.0f, 0.0f, 1.0f};
            for (int c = 0; c < srcComps && c < 4; ++c) {
                v[c] = readNormFloat(i * static_cast<size_t>(srcComps) + static_cast<size_t>(c));
            }
            if ((isBgra && srcComps == 4) || (isBgr && srcComps == 3)) std::swap(v[0], v[2]);
            for (int c = 0; c < dstComps; ++c) df[i * dstComps + c] = v[c];
        }
        return;
    }

    // RGBA8 / BGRA8 / RG8 / R8 fallback conversion
    if (dstPf == MTLPixelFormatRGBA8Unorm || dstPf == MTLPixelFormatBGRA8Unorm ||
        dstPf == MTLPixelFormatRG8Unorm || dstPf == MTLPixelFormatR8Unorm) {
        bool wantBgra = (dstPf == MTLPixelFormatBGRA8Unorm);
        int dstComps = (dstPf == MTLPixelFormatR8Unorm) ? 1 : (dstPf == MTLPixelFormatRG8Unorm ? 2 : 4);
        for (size_t i = 0; i < countPixels; ++i) {
            uint8_t v[4] = {0, 0, 0, 255};
            for (int c = 0; c < srcComps && c < 4; ++c) {
                float fv = readNormFloat(i * static_cast<size_t>(srcComps) + static_cast<size_t>(c));
                v[c] = static_cast<uint8_t>(std::clamp(fv, 0.0f, 1.0f) * 255.0f + 0.5f);
            }
            if (srcComps == 1 && glFmt == 0x1906 /*GL_ALPHA*/ && dstComps == 4) {
                v[3] = v[0]; v[0] = v[1] = v[2] = 255;
            } else if (srcComps == 1 && glFmt == 0x1909 /*GL_LUMINANCE*/ && dstComps == 4) {
                v[1] = v[2] = v[0];
            } else if (srcComps == 2 && glFmt == 0x190A /*GL_LUMINANCE_ALPHA*/ && dstComps == 4) {
                v[3] = v[1]; v[1] = v[2] = v[0];
            }
            if ((isBgra != wantBgra) || isBgr) std::swap(v[0], v[2]);
            for (int c = 0; c < dstComps; ++c) out[i * static_cast<size_t>(dstComps) + static_cast<size_t>(c)] = v[c];
        }
        return;
    }

    // Best-effort raw copy bounded by destination size
    size_t srcElemBytes = (glType == 0x1406 || glType == 0x1404 || glType == 0x1405) ? 4 :
                          (glType == 0x1402 || glType == 0x1403 || glType == 0x140B) ? 2 : 1;
    size_t srcTotal = countPixels * static_cast<size_t>(srcComps) * srcElemBytes;
    if (srcTotal == out.size()) {
        std::memcpy(out.data(), src, srcTotal);
    } else {
        std::memset(out.data(), 0, out.size());
        size_t copyBpp = std::min(dstBpp, static_cast<size_t>(srcComps) * srcElemBytes);
        for (size_t i = 0; i < countPixels; ++i) {
            std::memcpy(out.data() + i * dstBpp, src + i * srcComps * srcElemBytes, copyBpp);
        }
    }
}

static void glEnsureFallbacks(MetalContext *ctx) {
    if (ctx->fallbackZeroBuf == nil) {
        ctx->fallbackZeroBuf = [ctx->device newBufferWithLength:4096 options:MTLResourceStorageModeShared];
        if (ctx->fallbackZeroBuf != nil) {
            std::memset([ctx->fallbackZeroBuf contents], 0, 4096);
        }
    }
    if (ctx->fallback2DArrayTex == nil) {
        MTLTextureDescriptor *td = [[MTLTextureDescriptor alloc] init];
        td.textureType = MTLTextureType2DArray;
        td.pixelFormat = MTLPixelFormatRGBA8Unorm;
        td.width = 1; td.height = 1; td.depth = 1; td.arrayLength = 1; td.mipmapLevelCount = 1;
        td.storageMode = MTLStorageModeManaged;
        td.usage = MTLTextureUsageShaderRead;
        ctx->fallback2DArrayTex = [ctx->device newTextureWithDescriptor:td];
        uint32_t white = 0xFFFFFFFF;
        [ctx->fallback2DArrayTex replaceRegion:MTLRegionMake2D(0, 0, 1, 1) mipmapLevel:0 slice:0 withBytes:&white bytesPerRow:4 bytesPerImage:4];
    }
    if (ctx->fallback3DTex == nil) {
        MTLTextureDescriptor *td = [[MTLTextureDescriptor alloc] init];
        td.textureType = MTLTextureType3D;
        td.pixelFormat = MTLPixelFormatRGBA8Unorm;
        td.width = 1; td.height = 1; td.depth = 1; td.mipmapLevelCount = 1;
        td.storageMode = MTLStorageModeManaged;
        td.usage = MTLTextureUsageShaderRead;
        ctx->fallback3DTex = [ctx->device newTextureWithDescriptor:td];
        uint32_t white = 0xFFFFFFFF;
        [ctx->fallback3DTex replaceRegion:MTLRegionMake3D(0, 0, 0, 1, 1, 1) mipmapLevel:0 slice:0 withBytes:&white bytesPerRow:4 bytesPerImage:4];
    }
    if (ctx->fallbackCubeTex == nil) {
        MTLTextureDescriptor *td = [MTLTextureDescriptor textureCubeDescriptorWithPixelFormat:MTLPixelFormatRGBA8Unorm size:1 mipmapped:NO];
        td.storageMode = MTLStorageModeManaged;
        td.usage = MTLTextureUsageShaderRead;
        ctx->fallbackCubeTex = [ctx->device newTextureWithDescriptor:td];
        uint32_t white = 0xFFFFFFFF;
        for (NSUInteger f = 0; f < 6; ++f) {
            [ctx->fallbackCubeTex replaceRegion:MTLRegionMake2D(0, 0, 1, 1) mipmapLevel:0 slice:f withBytes:&white bytesPerRow:4 bytesPerImage:4];
        }
    }
}

static id<MTLSamplerState> glGetOrCreateSampler(MetalContext *ctx, bool linear, bool clampS, bool clampT, bool clampR, bool mipmapped) {
    uint32_t key = (linear ? 1U : 0U)
                 | (clampS ? 2U : 0U)
                 | (clampT ? 4U : 0U)
                 | (clampR ? 8U : 0U)
                 | (mipmapped ? 16U : 0U);
    auto it = ctx->glSamplerCache.find(key);
    if (it != ctx->glSamplerCache.end()) return it->second;
    MTLSamplerDescriptor *sd = [[MTLSamplerDescriptor alloc] init];
    MTLSamplerMinMagFilter f = linear ? MTLSamplerMinMagFilterLinear : MTLSamplerMinMagFilterNearest;
    sd.minFilter = f;
    sd.magFilter = f;
    sd.mipFilter = mipmapped ? (linear ? MTLSamplerMipFilterLinear : MTLSamplerMipFilterNearest) : MTLSamplerMipFilterNotMipmapped;
    sd.sAddressMode = clampS ? MTLSamplerAddressModeClampToEdge : MTLSamplerAddressModeRepeat;
    sd.tAddressMode = clampT ? MTLSamplerAddressModeClampToEdge : MTLSamplerAddressModeRepeat;
    sd.rAddressMode = clampR ? MTLSamplerAddressModeClampToEdge : MTLSamplerAddressModeRepeat;
    sd.maxAnisotropy = 1;
    id<MTLSamplerState> s = [ctx->device newSamplerStateWithDescriptor:sd];
    if (s != nil) ctx->glSamplerCache[key] = s;
    return s;
}

static void glFlushAndSyncGpu(MetalContext *ctx) {
    if (!ctx) return;
    flushPendingBlits(ctx);
    endActiveBlitEncoder(ctx);
    endActiveEncoder(ctx);
    if (ctx->commandBuffer != nil) {
        id<MTLCommandBuffer> cb = ctx->commandBuffer;
        ctx->commandBuffer = nil;
        [cb commit];
        [cb waitUntilCompleted];
        // Completed handler signaled inFlightSemaphore; re-acquire and open fresh CB.
        dispatch_semaphore_wait(ctx->inFlightSemaphore, DISPATCH_TIME_FOREVER);
        ctx->commandBuffer = [ctx->commandQueue commandBuffer];
        dispatch_semaphore_t sema = ctx->inFlightSemaphore;
        [ctx->commandBuffer addCompletedHandler:^(id<MTLCommandBuffer> _Nonnull) {
            dispatch_semaphore_signal(sema);
        }];
    }
    ctx->activePso = nil;
    ctx->activeDepthState = nil;
    ctx->activeCull = -1;
    ctx->activePolyUnits = -9999.0f;
    ctx->activePolyFactor = -9999.0f;
    ctx->activeTexPtrs[0] = ctx->activeTexPtrs[1] = ctx->activeTexPtrs[2] = nil;
    ctx->activeSamps[0] = ctx->activeSamps[1] = ctx->activeSamps[2] = nil;
    ctx->activeDummyBound = false;
    ctx->activeGlobalBuf = nil;
    ctx->activeGlobalOff = NSUIntegerMax;
    ctx->activeDrawBuf = nil;
    ctx->activeDrawOff = NSUIntegerMax;
    ctx->chunkOffsetDirty = true;
    ctx->glAnyGpuWritePending = false;
    for (auto &kv : ctx->glBuffers) {
        kv.second.gpuDirty = false;
    }
}

static MTLVertexFormat glAttribToMetal(int size, int glType, bool normalized, bool isInt) {
    int c = std::clamp(size, 1, 4);
    if (glType == 0x1406 /*GL_FLOAT*/) {
        static const MTLVertexFormat kF[4] = {MTLVertexFormatFloat, MTLVertexFormatFloat2, MTLVertexFormatFloat3, MTLVertexFormatFloat4};
        return kF[c - 1];
    }
    if (glType == 0x140B /*GL_HALF_FLOAT*/) {
        if (c == 1) return MTLVertexFormatFloat;
        return (c == 2) ? MTLVertexFormatHalf2 : (c == 3 ? MTLVertexFormatHalf3 : MTLVertexFormatHalf4);
    }
    if (glType == 0x1401 /*GL_UNSIGNED_BYTE*/) {
        if (isInt) return (c == 1) ? MTLVertexFormatUChar : (c == 2 ? MTLVertexFormatUChar2 : (c == 3 ? MTLVertexFormatUChar3 : MTLVertexFormatUChar4));
        if (normalized) return (c == 1) ? MTLVertexFormatUCharNormalized : (c == 2 ? MTLVertexFormatUChar2Normalized : (c == 3 ? MTLVertexFormatUChar3Normalized : MTLVertexFormatUChar4Normalized));
        return (c == 1) ? MTLVertexFormatUChar : (c == 2 ? MTLVertexFormatUChar2 : (c == 3 ? MTLVertexFormatUChar3 : MTLVertexFormatUChar4));
    }
    if (glType == 0x1400 /*GL_BYTE*/) {
        if (isInt) return (c == 1) ? MTLVertexFormatChar : (c == 2 ? MTLVertexFormatChar2 : (c == 3 ? MTLVertexFormatChar3 : MTLVertexFormatChar4));
        if (normalized) return (c == 1) ? MTLVertexFormatCharNormalized : (c == 2 ? MTLVertexFormatChar2Normalized : (c == 3 ? MTLVertexFormatChar3Normalized : MTLVertexFormatChar4Normalized));
        return (c == 1) ? MTLVertexFormatChar : (c == 2 ? MTLVertexFormatChar2 : (c == 3 ? MTLVertexFormatChar3 : MTLVertexFormatChar4));
    }
    if (glType == 0x1403 /*GL_UNSIGNED_SHORT*/) {
        if (isInt) return (c == 1) ? MTLVertexFormatUShort : (c == 2 ? MTLVertexFormatUShort2 : (c == 3 ? MTLVertexFormatUShort3 : MTLVertexFormatUShort4));
        if (normalized) return (c == 1) ? MTLVertexFormatUShortNormalized : (c == 2 ? MTLVertexFormatUShort2Normalized : (c == 3 ? MTLVertexFormatUShort3Normalized : MTLVertexFormatUShort4Normalized));
        return (c == 1) ? MTLVertexFormatUShort : (c == 2 ? MTLVertexFormatUShort2 : (c == 3 ? MTLVertexFormatUShort3 : MTLVertexFormatUShort4));
    }
    if (glType == 0x1402 /*GL_SHORT*/) {
        if (isInt) return (c == 1) ? MTLVertexFormatShort : (c == 2 ? MTLVertexFormatShort2 : (c == 3 ? MTLVertexFormatShort3 : MTLVertexFormatShort4));
        if (normalized) return (c == 1) ? MTLVertexFormatShortNormalized : (c == 2 ? MTLVertexFormatShort2Normalized : (c == 3 ? MTLVertexFormatShort3Normalized : MTLVertexFormatShort4Normalized));
        return (c == 1) ? MTLVertexFormatShort : (c == 2 ? MTLVertexFormatShort2 : (c == 3 ? MTLVertexFormatShort3 : MTLVertexFormatShort4));
    }
    if (glType == 0x1404 /*GL_INT*/) {
        static const MTLVertexFormat kI[4] = {MTLVertexFormatInt, MTLVertexFormatInt2, MTLVertexFormatInt3, MTLVertexFormatInt4};
        return kI[c - 1];
    }
    if (glType == 0x1405 /*GL_UNSIGNED_INT*/) {
        static const MTLVertexFormat kU[4] = {MTLVertexFormatUInt, MTLVertexFormatUInt2, MTLVertexFormatUInt3, MTLVertexFormatUInt4};
        return kU[c - 1];
    }
    return MTLVertexFormatFloat4;
}

static size_t glAttribByteSize(int size, int glType) {
    size_t elem = 4;
    if (glType == 0x1400 || glType == 0x1401) elem = 1;
    else if (glType == 0x1402 || glType == 0x1403 || glType == 0x140B) elem = 2;
    return static_cast<size_t>(std::clamp(size, 1, 4)) * elem;
}

static MTLPrimitiveType glModeToMetal(int glMode) {
    switch (glMode) {
        case 0x0000: /*GL_POINTS*/         return MTLPrimitiveTypePoint;
        case 0x0001: /*GL_LINES*/          return MTLPrimitiveTypeLine;
        case 0x0003: /*GL_LINE_STRIP*/     return MTLPrimitiveTypeLineStrip;
        case 0x0004: /*GL_TRIANGLES*/      return MTLPrimitiveTypeTriangle;
        case 0x0005: /*GL_TRIANGLE_STRIP*/ return MTLPrimitiveTypeTriangleStrip;
        default:                           return MTLPrimitiveTypeTriangle;
    }
}

static id<MTLTexture> glResolveTextureForUnit(MetalContext *ctx, int texId, int wantType) {
    MTLTextureType expected = (wantType == 1) ? MTLTextureType2DArray
                            : (wantType == 2) ? MTLTextureType3D
                            : (wantType == 3) ? MTLTextureTypeCube
                            : MTLTextureType2D;
    if (texId > 0) {
        auto it = ctx->glTextures.find(texId);
        if (it != ctx->glTextures.end() && it->second.texture != nil && it->second.type == expected) {
            return it->second.texture;
        }
        MetalTex *mt = getTextureFast(ctx, texId);
        if (mt && mt->texture != nil && wantType == 0) {
            return mt->texture;
        }
    }
    if (wantType == 1) return ctx->fallback2DArrayTex;
    if (wantType == 2) return ctx->fallback3DTex;
    if (wantType == 3) return ctx->fallbackCubeTex;
    return ctx->fallbackWhiteTex;
}

} // anonymous namespace

extern "C" {

JNIEXPORT jint JNICALL Java_com_metalmc_nativebridge_MetalNative_glCompileDynamicProgram(
    JNIEnv *env, jclass, jlong ptr, jstring mslSource, jboolean hasFragment, jboolean hasCompute
) {
    if (!ptr || !mslSource) return 0;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        const char *utf = env->GetStringUTFChars(mslSource, nullptr);
        NSString *src = utf ? [NSString stringWithUTF8String:utf] : @"";
        if (utf) env->ReleaseStringUTFChars(mslSource, utf);

        MTLCompileOptions *opts = [[MTLCompileOptions alloc] init];
        opts.fastMathEnabled = YES;
        NSError *err = nil;
        id<MTLLibrary> lib = [ctx->device newLibraryWithSource:src options:opts error:&err];
        if (!lib) {
            std::string msg = (err && err.localizedDescription) ? std::string([err.localizedDescription UTF8String]) : "MSL compilation failed";
            ctx->lastDynamicError = msg;
            NSLog(@"[MetalMC-GL] Dynamic MSL compile failed: %s", msg.c_str());
            return 0;
        }
        MetalContext::DynamicGlProgram prog;
        prog.library = lib;
        if (hasCompute == JNI_TRUE) {
            prog.csFunc = [lib newFunctionWithName:@"cs_main"];
            if (!prog.csFunc) {
                ctx->lastDynamicError = "Missing cs_main entry point";
                return 0;
            }
            NSError *cerr = nil;
            prog.computePso = [ctx->device newComputePipelineStateWithFunction:prog.csFunc error:&cerr];
            if (!prog.computePso) {
                ctx->lastDynamicError = (cerr && cerr.localizedDescription) ? std::string([cerr.localizedDescription UTF8String]) : "Compute PSO failed";
                return 0;
            }
        } else {
            prog.vsFunc = [lib newFunctionWithName:@"vs_main"];
            if (!prog.vsFunc) {
                ctx->lastDynamicError = "Missing vs_main entry point";
                return 0;
            }
            if (hasFragment == JNI_TRUE) {
                prog.fsFunc = [lib newFunctionWithName:@"fs_main"];
                prog.vsDiscardFunc = [lib newFunctionWithName:@"vs_main_discard"];
            }
        }
        ctx->lastDynamicError.clear();
        int id = ctx->nextDynamicProgId++;
        ctx->dynamicPrograms[id] = std::move(prog);
        return id;
    }
}

JNIEXPORT jstring JNICALL Java_com_metalmc_nativebridge_MetalNative_glGetLastDynamicError(
    JNIEnv *env, jclass, jlong ptr
) {
    if (!ptr) return env->NewStringUTF("");
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    return env->NewStringUTF(ctx->lastDynamicError.c_str());
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_glDestroyDynamicProgram(
    JNIEnv *, jclass, jlong ptr, jint progId
) {
    if (!ptr || progId <= 0) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        ctx->dynamicPrograms.erase(progId);
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_glCreateOrUpdateBuffer(
    JNIEnv *, jclass, jlong ptr, jint bufId, jlong dataPtr, jint sizeBytes
) {
    if (!ptr || bufId <= 0 || sizeBytes < 0) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        size_t sz = std::max<size_t>(16, static_cast<size_t>(sizeBytes));
        auto &entry = ctx->glBuffers[bufId];
        bool inFlightUse = (entry.lastUseFrame != 0 && (ctx->frameIndex < entry.lastUseFrame + static_cast<uint64_t>(kMaxFramesInFlight)));
        bool shouldRename = ctx->bufferRenamingEnabled && sz <= (256 * 1024)
            && entry.buffer != nil && (entry.gpuDirty || inFlightUse || entry.lastWriteFrame == ctx->frameIndex);
        if (entry.buffer == nil || entry.size != sz || shouldRename) {
            if (entry.buffer != nil) {
                int slot = static_cast<int>(ctx->frameIndex % kMaxFramesInFlight);
                ctx->pendingBufferDeletes[slot].push_back(entry.buffer);
            }
            entry.buffer = [ctx->device newBufferWithLength:sz options:MTLResourceStorageModeShared];
            entry.size = sz;
        }
        if (entry.buffer != nil && dataPtr != 0 && sizeBytes > 0) {
            std::memcpy([entry.buffer contents], reinterpret_cast<const void *>(dataPtr), static_cast<size_t>(sizeBytes));
        } else if (entry.buffer != nil && dataPtr == 0 && sizeBytes > 0) {
            std::memset([entry.buffer contents], 0, static_cast<size_t>(sizeBytes));
        }
        entry.gpuDirty = false;
        entry.lastWriteFrame = ctx->frameIndex;
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_glUpdateBufferSubData(
    JNIEnv *, jclass, jlong ptr, jint bufId, jlong offset, jlong dataPtr, jint sizeBytes
) {
    if (!ptr || bufId <= 0 || dataPtr == 0 || sizeBytes <= 0 || offset < 0) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        auto &entry = ctx->glBuffers[bufId];
        size_t required = static_cast<size_t>(offset) + static_cast<size_t>(sizeBytes);
        size_t newSz = std::max<size_t>(16, std::max(entry.size, required));
        bool inFlightUse = (entry.lastUseFrame != 0 && (ctx->frameIndex < entry.lastUseFrame + static_cast<uint64_t>(kMaxFramesInFlight)));
        bool shouldRename = ctx->bufferRenamingEnabled && newSz <= (256 * 1024)
            && entry.buffer != nil && (entry.gpuDirty || inFlightUse || entry.lastWriteFrame == ctx->frameIndex);
        if (entry.buffer == nil || entry.size < required || shouldRename) {
            id<MTLBuffer> grown = [ctx->device newBufferWithLength:newSz options:MTLResourceStorageModeShared];
            if (grown != nil && entry.buffer != nil && entry.size > 0) {
                std::memcpy([grown contents], [entry.buffer contents], std::min(entry.size, newSz));
                int slot = static_cast<int>(ctx->frameIndex % kMaxFramesInFlight);
                ctx->pendingBufferDeletes[slot].push_back(entry.buffer);
            }
            entry.buffer = grown;
            entry.size = newSz;
        }
        if (entry.buffer != nil) {
            std::memcpy(static_cast<uint8_t *>([entry.buffer contents]) + offset, reinterpret_cast<const void *>(dataPtr), static_cast<size_t>(sizeBytes));
        }
        entry.gpuDirty = false;
        entry.lastWriteFrame = ctx->frameIndex;
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_glReadBufferSubData(
    JNIEnv *, jclass, jlong ptr, jint bufId, jlong offset, jlong dstPtr, jint sizeBytes
) {
    if (!ptr || bufId <= 0 || dstPtr == 0 || sizeBytes <= 0 || offset < 0) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        auto it = ctx->glBuffers.find(bufId);
        if (it == ctx->glBuffers.end() || it->second.buffer == nil) {
            std::memset(reinterpret_cast<void *>(dstPtr), 0, static_cast<size_t>(sizeBytes));
            return;
        }
        if (it->second.gpuDirty || ctx->glAnyGpuWritePending) {
            glFlushAndSyncGpu(ctx);
        }
        size_t avail = (static_cast<size_t>(offset) < it->second.size) ? (it->second.size - static_cast<size_t>(offset)) : 0;
        size_t copyBytes = std::min(avail, static_cast<size_t>(sizeBytes));
        if (copyBytes > 0) {
            std::memcpy(reinterpret_cast<void *>(dstPtr), static_cast<const uint8_t *>([it->second.buffer contents]) + offset, copyBytes);
        }
        if (copyBytes < static_cast<size_t>(sizeBytes)) {
            std::memset(reinterpret_cast<uint8_t *>(dstPtr) + copyBytes, 0, static_cast<size_t>(sizeBytes) - copyBytes);
        }
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_glCopyBufferSubData(
    JNIEnv *, jclass, jlong ptr, jint srcBufId, jint dstBufId, jlong srcOffset, jlong dstOffset, jint sizeBytes
) {
    if (!ptr || srcBufId <= 0 || dstBufId <= 0 || sizeBytes <= 0 || srcOffset < 0 || dstOffset < 0) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        auto sit = ctx->glBuffers.find(srcBufId);
        auto dit = ctx->glBuffers.find(dstBufId);
        if (sit == ctx->glBuffers.end() || dit == ctx->glBuffers.end() || sit->second.buffer == nil || dit->second.buffer == nil) return;
        if (static_cast<size_t>(srcOffset + sizeBytes) > sit->second.size || static_cast<size_t>(dstOffset + sizeBytes) > dit->second.size) return;
        if (sit->second.gpuDirty || dit->second.gpuDirty) {
            flushPendingBlits(ctx);
            id<MTLBlitCommandEncoder> blit = ensureBlitEncoder(ctx);
            if (blit != nil) {
                [blit copyFromBuffer:sit->second.buffer
                        sourceOffset:static_cast<NSUInteger>(srcOffset)
                            toBuffer:dit->second.buffer
                   destinationOffset:static_cast<NSUInteger>(dstOffset)
                                size:static_cast<NSUInteger>(sizeBytes)];
                dit->second.gpuDirty = true;
                ctx->glAnyGpuWritePending = true;
                return;
            }
        }
        std::memmove(
            static_cast<uint8_t *>([dit->second.buffer contents]) + dstOffset,
            static_cast<const uint8_t *>([sit->second.buffer contents]) + srcOffset,
            static_cast<size_t>(sizeBytes)
        );
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_glDeleteBuffer(
    JNIEnv *, jclass, jlong ptr, jint bufId
) {
    if (!ptr || bufId <= 0) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        auto it = ctx->glBuffers.find(bufId);
        if (it != ctx->glBuffers.end()) {
            if (it->second.buffer != nil) {
                int slot = static_cast<int>(ctx->frameIndex % kMaxFramesInFlight);
                ctx->pendingBufferDeletes[slot].push_back(it->second.buffer);
            }
            ctx->glBuffers.erase(it);
        }
    }
}

static void glUploadTextureRegionBlit(
    MetalContext *ctx, id<MTLTexture> tex, MTLPixelFormat pf,
    int level, NSUInteger slice,
    int x, int y, int z, int w, int h, int d,
    const uint8_t *srcBytes, size_t srcBpr, size_t srcBpi
) {
    if (!ctx || tex == nil || !srcBytes || w <= 0 || h <= 0 || d <= 0) return;
    size_t rowAlign = 16;
    if ([ctx->device respondsToSelector:@selector(minimumLinearTextureAlignmentForPixelFormat:)]) {
        NSUInteger minAlign = [ctx->device minimumLinearTextureAlignmentForPixelFormat:pf];
        if (minAlign > rowAlign) rowAlign = static_cast<size_t>(minAlign);
    }
    size_t alignedBpr = (srcBpr + rowAlign - 1) & ~(rowAlign - 1);
    size_t alignedBpi = alignedBpr * static_cast<size_t>(h);
    size_t totalBytes = alignedBpi * static_cast<size_t>(d);

    NSUInteger stagingOff = 0;
    id<MTLBuffer> staging = allocStagingRaw(ctx, totalBytes, rowAlign, &stagingOff);
    if (staging == nil) return;
    uint8_t *dst = static_cast<uint8_t *>([staging contents]) + stagingOff;
    if (alignedBpr == srcBpr && alignedBpi == srcBpi) {
        std::memcpy(dst, srcBytes, totalBytes);
    } else {
        for (int iz = 0; iz < d; ++iz) {
            const uint8_t *srcSlice = srcBytes + static_cast<size_t>(iz) * srcBpi;
            uint8_t *dstSlice = dst + static_cast<size_t>(iz) * alignedBpi;
            for (int iy = 0; iy < h; ++iy) {
                std::memcpy(dstSlice + static_cast<size_t>(iy) * alignedBpr,
                            srcSlice + static_cast<size_t>(iy) * srcBpr,
                            srcBpr);
            }
        }
    }

    if (ctx->commandBuffer != nil) {
        if (ctx->activeEncoder != nil) {
            endActiveEncoder(ctx);
        }
        flushPendingBlits(ctx);
        id<MTLBlitCommandEncoder> blit = ensureBlitEncoder(ctx);
        if (blit != nil) {
            [blit copyFromBuffer:staging
                    sourceOffset:stagingOff
               sourceBytesPerRow:alignedBpr
             sourceBytesPerImage:alignedBpi
                      sourceSize:MTLSizeMake(static_cast<NSUInteger>(w), static_cast<NSUInteger>(h), static_cast<NSUInteger>(d))
                       toTexture:tex
                destinationSlice:slice
                destinationLevel:static_cast<NSUInteger>(level)
               destinationOrigin:MTLOriginMake(static_cast<NSUInteger>(x), static_cast<NSUInteger>(y), static_cast<NSUInteger>(z))];
        }
    } else {
        id<MTLCommandBuffer> cb = [ctx->commandQueue commandBuffer];
        id<MTLBlitCommandEncoder> blit = [cb blitCommandEncoder];
        [blit copyFromBuffer:staging
                sourceOffset:stagingOff
           sourceBytesPerRow:alignedBpr
         sourceBytesPerImage:alignedBpi
                  sourceSize:MTLSizeMake(static_cast<NSUInteger>(w), static_cast<NSUInteger>(h), static_cast<NSUInteger>(d))
                   toTexture:tex
            destinationSlice:slice
            destinationLevel:static_cast<NSUInteger>(level)
           destinationOrigin:MTLOriginMake(static_cast<NSUInteger>(x), static_cast<NSUInteger>(y), static_cast<NSUInteger>(z))];
        [blit endEncoding];
        [cb commit];
        [cb waitUntilCompleted];
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_glUploadTexture2D(
    JNIEnv *, jclass, jlong ptr, jint texId, jint target, jint level,
    jint x, jint y, jint w, jint h,
    jint internalFmt, jint glFmt, jint glType,
    jlong pixelsPtr, jint fullAlloc, jint fullW, jint fullH
) {
    if (!ptr || texId <= 0 || w <= 0 || h <= 0 || level < 0) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        bool isCubeFace = (target >= 0x8515 && target <= 0x851A);
        NSUInteger slice = isCubeFace ? static_cast<NSUInteger>(target - 0x8515) : 0;
        MTLTextureType ttype = isCubeFace ? MTLTextureTypeCube : MTLTextureType2D;

        auto &entry = ctx->glTextures[texId];
        MTLPixelFormat pf = (fullAlloc != 0 || entry.texture == nil)
            ? glChooseMetalFormat(internalFmt, glFmt, glType, ctx)
            : entry.pixelFormat;
        int allocW = std::max(1, fullAlloc != 0 ? fullW : (entry.width > 0 ? entry.width : w));
        int allocH = std::max(1, fullAlloc != 0 ? fullH : (entry.height > 0 ? entry.height : h));

        bool newlyAllocated = false;
        if (entry.texture == nil || (fullAlloc != 0 && level == 0 && (entry.width != allocW || entry.height != allocH || entry.pixelFormat != pf || entry.type != ttype))) {
            if (entry.texture != nil) {
                int slot = static_cast<int>(ctx->frameIndex % kMaxFramesInFlight);
                ctx->pendingTextureDeletes[slot].push_back(entry.texture);
            }
            bool isDepthOrStencil = glIsDepthFormat(pf) || glIsStencilFormat(pf);
            bool noMips = isCubeFace || isDepthOrStencil || glIsIntegerPixelFormat(pf);
            NSUInteger mips = noMips ? 1 : static_cast<NSUInteger>(std::max(1, maxPossibleMipLevels(allocW, allocH)));
            MTLTextureDescriptor *td = isCubeFace
                ? [MTLTextureDescriptor textureCubeDescriptorWithPixelFormat:pf size:static_cast<NSUInteger>(allocW) mipmapped:NO]
                : [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:pf width:static_cast<NSUInteger>(allocW) height:static_cast<NSUInteger>(allocH) mipmapped:(mips > 1 ? YES : NO)];
            td.mipmapLevelCount = mips;
            // On Intel Macs, depth/stencil attachments should use Private storage (or Managed for readable color textures)
            td.storageMode = isDepthOrStencil ? MTLStorageModePrivate : MTLStorageModeManaged;
            td.usage = MTLTextureUsageShaderRead | (glIsIntegerPixelFormat(pf) ? 0 : MTLTextureUsageRenderTarget);
            entry.texture = [ctx->device newTextureWithDescriptor:td];
            entry.type = ttype;
            entry.pixelFormat = pf;
            entry.width = allocW;
            entry.height = allocH;
            entry.depth = 1;
            entry.mipLevels = static_cast<int>(mips);
            entry.isInteger = glIsIntegerPixelFormat(pf);
            entry.gpuDirty = false;
            entry.everUsed = false;
            newlyAllocated = true;
        }
        if (entry.texture == nil || pixelsPtr == 0) return;
        if (glIsDepthFormat(entry.pixelFormat) || glIsStencilFormat(entry.pixelFormat)) return;
        if (level >= entry.mipLevels) return;
        int lw = std::max(1, entry.width >> level);
        int lh = std::max(1, entry.height >> level);
        if (x < 0 || y < 0 || x >= lw || y >= lh) return;
        int cw = std::min(w, lw - x);
        int ch = std::min(h, lh - y);
        if (cw <= 0 || ch <= 0) return;

        std::vector<uint8_t> converted;
        glConvertPixels(reinterpret_cast<const uint8_t *>(pixelsPtr), static_cast<size_t>(cw) * static_cast<size_t>(ch), glFmt, glType, entry.pixelFormat, converted);
        size_t bpp = glPixelFormatBytesPerPixel(entry.pixelFormat);
        size_t bpr = static_cast<size_t>(cw) * bpp;
        if (ctx->commandBuffer != nil || (!newlyAllocated && entry.everUsed)) {
            glUploadTextureRegionBlit(
                ctx, entry.texture, entry.pixelFormat, level, slice,
                x, y, 0, cw, ch, 1,
                converted.data(), bpr, bpr * static_cast<size_t>(ch)
            );
            entry.gpuDirty = true;
        } else {
            [entry.texture replaceRegion:MTLRegionMake2D(static_cast<NSUInteger>(x), static_cast<NSUInteger>(y), static_cast<NSUInteger>(cw), static_cast<NSUInteger>(ch))
                             mipmapLevel:static_cast<NSUInteger>(level)
                                   slice:slice
                               withBytes:converted.data()
                             bytesPerRow:bpr
                           bytesPerImage:bpr * static_cast<size_t>(ch)];
        }
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_glUploadTexture3D(
    JNIEnv *, jclass, jlong ptr, jint texId, jint target, jint level,
    jint x, jint y, jint z, jint w, jint h, jint d,
    jint internalFmt, jint glFmt, jint glType,
    jlong pixelsPtr, jint fullAlloc, jint fullW, jint fullH, jint fullD
) {
    if (!ptr || texId <= 0 || w <= 0 || h <= 0 || d <= 0 || level < 0) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        bool isArray = (target == 0x8C1A /*GL_TEXTURE_2D_ARRAY*/);
        MTLTextureType ttype = isArray ? MTLTextureType2DArray : MTLTextureType3D;
        auto &entry = ctx->glTextures[texId];
        MTLPixelFormat pf = (fullAlloc != 0 || entry.texture == nil)
            ? glChooseMetalFormat(internalFmt, glFmt, glType, ctx)
            : entry.pixelFormat;
        int allocW = std::max(1, fullAlloc != 0 ? fullW : (entry.width > 0 ? entry.width : w));
        int allocH = std::max(1, fullAlloc != 0 ? fullH : (entry.height > 0 ? entry.height : h));
        int allocD = std::max(1, fullAlloc != 0 ? fullD : (entry.depth > 0 ? entry.depth : d));

        bool newlyAllocated = false;
        if (entry.texture == nil || (fullAlloc != 0 && level == 0 && (entry.width != allocW || entry.height != allocH || entry.depth != allocD || entry.pixelFormat != pf || entry.type != ttype))) {
            if (entry.texture != nil) {
                int slot = static_cast<int>(ctx->frameIndex % kMaxFramesInFlight);
                ctx->pendingTextureDeletes[slot].push_back(entry.texture);
            }
            bool noMips = glIsDepthFormat(pf) || glIsStencilFormat(pf) || glIsIntegerPixelFormat(pf);
            NSUInteger mips = noMips ? 1 : static_cast<NSUInteger>(std::max(1, maxPossibleMipLevels(allocW, allocH)));
            MTLTextureDescriptor *td = [[MTLTextureDescriptor alloc] init];
            td.textureType = ttype;
            td.pixelFormat = pf;
            td.width = static_cast<NSUInteger>(allocW);
            td.height = static_cast<NSUInteger>(allocH);
            td.depth = isArray ? 1 : static_cast<NSUInteger>(allocD);
            td.arrayLength = isArray ? static_cast<NSUInteger>(allocD) : 1;
            td.mipmapLevelCount = mips;
            td.storageMode = MTLStorageModeManaged;
            td.usage = MTLTextureUsageShaderRead;
            entry.texture = [ctx->device newTextureWithDescriptor:td];
            entry.type = ttype;
            entry.pixelFormat = pf;
            entry.width = allocW;
            entry.height = allocH;
            entry.depth = allocD;
            entry.mipLevels = static_cast<int>(mips);
            entry.isInteger = glIsIntegerPixelFormat(pf);
            entry.gpuDirty = false;
            entry.everUsed = false;
            newlyAllocated = true;
        }
        if (entry.texture == nil || pixelsPtr == 0 || level >= entry.mipLevels) return;
        int lw = std::max(1, entry.width >> level);
        int lh = std::max(1, entry.height >> level);
        int ld = isArray ? entry.depth : std::max(1, entry.depth >> level);
        if (x < 0 || y < 0 || z < 0 || x >= lw || y >= lh || z >= ld) return;
        int cw = std::min(w, lw - x);
        int ch = std::min(h, lh - y);
        int cd = std::min(d, ld - z);
        if (cw <= 0 || ch <= 0 || cd <= 0) return;

        size_t bpp = glPixelFormatBytesPerPixel(entry.pixelFormat);
        size_t slicePixels = static_cast<size_t>(w) * static_cast<size_t>(h);
        size_t bpr = static_cast<size_t>(w) * bpp;
        size_t bpi = bpr * static_cast<size_t>(h);

        std::vector<uint8_t> converted;
        glConvertPixels(reinterpret_cast<const uint8_t *>(pixelsPtr), slicePixels * static_cast<size_t>(d), glFmt, glType, entry.pixelFormat, converted);

        if (ctx->commandBuffer != nil || (!newlyAllocated && entry.everUsed)) {
            if (isArray) {
                for (int iz = 0; iz < cd; ++iz) {
                    int dstSlice = z + iz;
                    glUploadTextureRegionBlit(
                        ctx, entry.texture, entry.pixelFormat, level, static_cast<NSUInteger>(dstSlice),
                        x, y, 0, cw, ch, 1,
                        converted.data() + static_cast<size_t>(iz) * bpi, bpr, bpi
                    );
                }
            } else {
                glUploadTextureRegionBlit(
                    ctx, entry.texture, entry.pixelFormat, level, 0,
                    x, y, z, cw, ch, cd,
                    converted.data(), bpr, bpi
                );
            }
            entry.gpuDirty = true;
        } else if (isArray) {
            for (int iz = 0; iz < cd; ++iz) {
                int dstSlice = z + iz;
                [entry.texture replaceRegion:MTLRegionMake2D(static_cast<NSUInteger>(x), static_cast<NSUInteger>(y), static_cast<NSUInteger>(cw), static_cast<NSUInteger>(ch))
                                 mipmapLevel:static_cast<NSUInteger>(level)
                                       slice:static_cast<NSUInteger>(dstSlice)
                                   withBytes:converted.data() + static_cast<size_t>(iz) * bpi
                                 bytesPerRow:bpr
                               bytesPerImage:bpi];
            }
        } else {
            [entry.texture replaceRegion:MTLRegionMake3D(static_cast<NSUInteger>(x), static_cast<NSUInteger>(y), static_cast<NSUInteger>(z), static_cast<NSUInteger>(cw), static_cast<NSUInteger>(ch), static_cast<NSUInteger>(cd))
                             mipmapLevel:static_cast<NSUInteger>(level)
                                   slice:0
                               withBytes:converted.data()
                             bytesPerRow:bpr
                           bytesPerImage:bpi];
        }
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_glSetTextureSampler(
    JNIEnv *, jclass, jlong ptr, jint texId, jboolean linear, jboolean clampS, jboolean clampT, jboolean clampR, jboolean mipmapped
) {
    if (!ptr || texId <= 0) return;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    auto &entry = ctx->glTextures[texId];
    entry.linear = (linear == JNI_TRUE);
    entry.clampS = (clampS == JNI_TRUE);
    entry.clampT = (clampT == JNI_TRUE);
    entry.clampR = (clampR == JNI_TRUE);
    entry.mipmapped = (mipmapped == JNI_TRUE);
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_glGenerateMipmap(
    JNIEnv *, jclass, jlong ptr, jint texId
) {
    if (!ptr || texId <= 0) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        auto it = ctx->glTextures.find(texId);
        if (it == ctx->glTextures.end() || it->second.texture == nil || it->second.mipLevels <= 1 || it->second.isInteger) return;
        flushPendingBlits(ctx);
        id<MTLBlitCommandEncoder> blit = ensureBlitEncoder(ctx);
        if (blit != nil) {
            [blit generateMipmapsForTexture:it->second.texture];
            it->second.mipmapped = true;
        }
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_glDestroyTexture(
    JNIEnv *, jclass, jlong ptr, jint texId
) {
    if (!ptr || texId <= 0) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        auto it = ctx->glTextures.find(texId);
        if (it != ctx->glTextures.end()) {
            if (it->second.texture != nil) {
                int slot = static_cast<int>(ctx->frameIndex % kMaxFramesInFlight);
                ctx->pendingTextureDeletes[slot].push_back(it->second.texture);
            }
            ctx->glTextures.erase(it);
        }
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_glRegisterFboAttachment(
    JNIEnv *, jclass, jlong ptr, jint fboId, jint colorTexId, jint depthTexId
) {
    if (!ptr || fboId <= 0) return;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    auto &fbo = ctx->glFbos[fboId];
    if (colorTexId >= 0) {
        fbo.colorTexIds[0] = colorTexId;
        fbo.colorLevels[0] = 0;
        fbo.colorCleared[0] = false;
    }
    if (depthTexId >= 0) {
        fbo.depthTexId = depthTexId;
        fbo.depthLevel = 0;
        fbo.depthCleared = false;
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_glRegisterFboAttachmentEx(
    JNIEnv *, jclass, jlong ptr, jint fboId, jint attachmentSlot, jint texId, jint level
) {
    if (!ptr || fboId <= 0) return;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    auto &fbo = ctx->glFbos[fboId];
    int safeLvl = std::max(0, static_cast<int>(level));
    if (attachmentSlot >= 0 && attachmentSlot < 8) {
        fbo.colorTexIds[attachmentSlot] = std::max(0, static_cast<int>(texId));
        fbo.colorLevels[attachmentSlot] = safeLvl;
        fbo.colorCleared[attachmentSlot] = false;
    } else if (attachmentSlot == 8) {
        fbo.depthTexId = std::max(0, static_cast<int>(texId));
        fbo.depthLevel = safeLvl;
        fbo.depthCleared = false;
    } else if (attachmentSlot == 9) {
        // GL_DEPTH_STENCIL_ATTACHMENT
        fbo.depthTexId = std::max(0, static_cast<int>(texId));
        fbo.depthLevel = safeLvl;
        fbo.depthCleared = false;
        fbo.stencilTexId = std::max(0, static_cast<int>(texId));
        fbo.stencilLevel = safeLvl;
        fbo.stencilCleared = false;
    } else if (attachmentSlot == 10) {
        fbo.stencilTexId = std::max(0, static_cast<int>(texId));
        fbo.stencilLevel = safeLvl;
        fbo.stencilCleared = false;
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_glSetFboDrawBuffers(
    JNIEnv *env, jclass, jlong ptr, jint fboId, jintArray colorSlotsArr, jint count
) {
    if (!ptr || fboId <= 0 || !colorSlotsArr || count <= 0) return;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    auto &fbo = ctx->glFbos[fboId];
    int n = std::min(8, std::min(static_cast<int>(count), static_cast<int>(env->GetArrayLength(colorSlotsArr))));
    jint tmp[8] = {-1, -1, -1, -1, -1, -1, -1, -1};
    env->GetIntArrayRegion(colorSlotsArr, 0, n, tmp);
    for (int i = 0; i < 8; ++i) {
        fbo.drawBuffers[i] = (i < n) ? tmp[i] : -1;
    }
    fbo.drawBufferCount = n;
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_glClearCustomFbo(
    JNIEnv *, jclass, jlong ptr, jint fboId, jfloat r, jfloat g, jfloat b, jfloat a, jfloat depth, jint stencil, jint mask
) {
    if (!ptr || fboId <= 0 || mask == 0) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        auto it = ctx->glFbos.find(fboId);
        if (it == ctx->glFbos.end()) return;
        auto &fbo = it->second;
        endActiveEncoder(ctx);
        endActiveBlitEncoder(ctx);
        flushPendingBlits(ctx);
        if (ctx->commandBuffer == nil) return;

        MTLRenderPassDescriptor *rpd = [MTLRenderPassDescriptor renderPassDescriptor];
        bool anyAttachment = false;
        if (mask & 1) {
            fbo.clearColor[0] = r; fbo.clearColor[1] = g; fbo.clearColor[2] = b; fbo.clearColor[3] = a;
            for (int i = 0; i < 8; ++i) {
                int tid = fbo.colorTexIds[i];
                if (tid <= 0 || !ctx->glTextures.count(tid) || ctx->glTextures[tid].texture == nil) continue;
                rpd.colorAttachments[i].texture = ctx->glTextures[tid].texture;
                rpd.colorAttachments[i].level = static_cast<NSUInteger>(std::min(fbo.colorLevels[i], std::max(0, ctx->glTextures[tid].mipLevels - 1)));
                rpd.colorAttachments[i].loadAction = MTLLoadActionClear;
                rpd.colorAttachments[i].storeAction = MTLStoreActionStore;
                rpd.colorAttachments[i].clearColor = MTLClearColorMake(r, g, b, a);
                fbo.colorCleared[i] = true;
                ctx->glTextures[tid].gpuDirty = true;
                anyAttachment = true;
            }
        }
        if ((mask & 2) && fbo.depthTexId > 0 && ctx->glTextures.count(fbo.depthTexId) && ctx->glTextures[fbo.depthTexId].texture != nil) {
            id<MTLTexture> dt = ctx->glTextures[fbo.depthTexId].texture;
            if (glIsDepthFormat([dt pixelFormat])) {
                fbo.clearDepth = depth;
                rpd.depthAttachment.texture = dt;
                rpd.depthAttachment.loadAction = MTLLoadActionClear;
                rpd.depthAttachment.storeAction = MTLStoreActionStore;
                rpd.depthAttachment.clearDepth = depth;
                fbo.depthCleared = true;
                anyAttachment = true;
            }
        }
        if ((mask & 4) && fbo.stencilTexId > 0 && ctx->glTextures.count(fbo.stencilTexId) && ctx->glTextures[fbo.stencilTexId].texture != nil) {
            id<MTLTexture> st = ctx->glTextures[fbo.stencilTexId].texture;
            if (glIsStencilFormat([st pixelFormat])) {
                fbo.clearStencil = static_cast<uint8_t>(stencil & 0xFF);
                rpd.stencilAttachment.texture = st;
                rpd.stencilAttachment.loadAction = MTLLoadActionClear;
                rpd.stencilAttachment.storeAction = MTLStoreActionStore;
                rpd.stencilAttachment.clearStencil = static_cast<uint32_t>(stencil & 0xFF);
                fbo.stencilCleared = true;
                anyAttachment = true;
            }
        }
        if (anyAttachment) {
            id<MTLRenderCommandEncoder> enc = [ctx->commandBuffer renderCommandEncoderWithDescriptor:rpd];
            if (enc != nil) [enc endEncoding];
            ctx->diagClear++;
        }
    }
}

static id<MTLRenderPipelineState> getOrCreateGlBlitColorPipeline(MetalContext *ctx, MTLPixelFormat dstPf) {
    if (!ctx || !ctx->glBlitVsFunc || !ctx->glBlitFsFunc) return nil;
    uint64_t key = static_cast<uint64_t>(dstPf);
    auto it = ctx->glBlitColorPipelines.find(key);
    if (it != ctx->glBlitColorPipelines.end()) return it->second;
    MTLRenderPipelineDescriptor *desc = [[MTLRenderPipelineDescriptor alloc] init];
    desc.vertexFunction = ctx->glBlitVsFunc;
    desc.fragmentFunction = ctx->glBlitFsFunc;
    desc.colorAttachments[0].pixelFormat = dstPf;
    NSError *err = nil;
    id<MTLRenderPipelineState> pso = [ctx->device newRenderPipelineStateWithDescriptor:desc error:&err];
    if (pso != nil) ctx->glBlitColorPipelines[key] = pso;
    return pso;
}

static void glReadbackConvertRow(
    const uint8_t *srow, MTLPixelFormat srcPf,
    uint8_t *drow, int width, int glFormat, int glType, size_t maxDstBytes
) {
    size_t srcBpp = glPixelFormatBytesPerPixel(srcPf);
    int dstComps = 4;
    bool dstBgra = (glFormat == 0x80E1 /*GL_BGRA*/ || glFormat == 0x8D9B /*GL_BGRA_INTEGER*/);
    if (glFormat == 0x1907 /*GL_RGB*/ || glFormat == 0x80E0 /*GL_BGR*/ || glFormat == 0x8D98 /*GL_RGB_INTEGER*/) dstComps = 3;
    else if (glFormat == 0x8227 /*GL_RG*/ || glFormat == 0x8228 /*GL_RG_INTEGER*/ || glFormat == 0x190A) dstComps = 2;
    else if (glFormat == 0x1903 /*GL_RED*/ || glFormat == 0x8D94 /*GL_RED_INTEGER*/ || glFormat == 0x1902 /*GL_DEPTH_COMPONENT*/
             || glFormat == 0x1901 /*GL_STENCIL_INDEX*/ || glFormat == 0x1906 || glFormat == 0x1909) dstComps = 1;

    size_t typeBytes = 1;
    switch (glType) {
        case 0x1406: /*GL_FLOAT*/
        case 0x1405: /*GL_UNSIGNED_INT*/
        case 0x1404: /*GL_INT*/
            typeBytes = 4; break;
        case 0x140B: /*GL_HALF_FLOAT*/
        case 0x1403: /*GL_UNSIGNED_SHORT*/
        case 0x1402: /*GL_SHORT*/
            typeBytes = 2; break;
        default:
            typeBytes = 1; break;
    }

    // Fast path when source format & requested format/type already match in memory
    bool exactMatch = (glType == 0x1401 /*GL_UNSIGNED_BYTE*/ && dstComps == 4 && !dstBgra && srcPf == MTLPixelFormatRGBA8Unorm)
        || (glType == 0x1401 && dstComps == 4 && dstBgra && srcPf == MTLPixelFormatBGRA8Unorm)
        || (glType == 0x1401 && dstComps == 1 && (srcPf == MTLPixelFormatR8Unorm || srcPf == MTLPixelFormatStencil8))
        || (glType == 0x1401 && dstComps == 2 && srcPf == MTLPixelFormatRG8Unorm)
        || (glType == 0x1406 && dstComps == 4 && !dstBgra && srcPf == MTLPixelFormatRGBA32Float)
        || (glType == 0x1406 && dstComps == 2 && srcPf == MTLPixelFormatRG32Float)
        || (glType == 0x1406 && dstComps == 1 && (srcPf == MTLPixelFormatR32Float || srcPf == MTLPixelFormatDepth32Float))
        || ((glType == 0x1405 || glType == 0x1404) && dstComps == 1 && (srcPf == MTLPixelFormatR32Uint || srcPf == MTLPixelFormatR32Sint))
        || ((glType == 0x1405 || glType == 0x1404) && dstComps == 4 && (srcPf == MTLPixelFormatRGBA32Uint || srcPf == MTLPixelFormatRGBA32Sint));
    if (exactMatch) {
        size_t copyBytes = std::min(maxDstBytes, static_cast<size_t>(width) * srcBpp);
        std::memcpy(drow, srow, copyBytes);
        return;
    }

    // Fast BGRA8 -> RGBA8 byte swap
    if (srcPf == MTLPixelFormatBGRA8Unorm && glFormat == 0x1908 && glType == 0x1401) {
        int n = std::min(width, static_cast<int>(maxDstBytes / 4));
        for (int px = 0; px < n; ++px) {
            drow[px * 4 + 0] = srow[px * 4 + 2];
            drow[px * 4 + 1] = srow[px * 4 + 1];
            drow[px * 4 + 2] = srow[px * 4 + 0];
            drow[px * 4 + 3] = srow[px * 4 + 3];
        }
        return;
    }

    size_t dstPixelBytes = static_cast<size_t>(dstComps) * typeBytes;
    int maxPx = std::min(width, static_cast<int>(maxDstBytes / std::max<size_t>(1, dstPixelBytes)));
    for (int px = 0; px < maxPx; ++px) {
        const uint8_t *sp = srow + static_cast<size_t>(px) * srcBpp;
        float rgba[4] = {0.0f, 0.0f, 0.0f, 1.0f};
        switch (srcPf) {
            case MTLPixelFormatRGBA8Unorm:
                rgba[0] = sp[0] / 255.0f; rgba[1] = sp[1] / 255.0f; rgba[2] = sp[2] / 255.0f; rgba[3] = sp[3] / 255.0f; break;
            case MTLPixelFormatBGRA8Unorm:
                rgba[0] = sp[2] / 255.0f; rgba[1] = sp[1] / 255.0f; rgba[2] = sp[0] / 255.0f; rgba[3] = sp[3] / 255.0f; break;
            case MTLPixelFormatRG8Unorm:
                rgba[0] = sp[0] / 255.0f; rgba[1] = sp[1] / 255.0f; break;
            case MTLPixelFormatR8Unorm:
                rgba[0] = sp[0] / 255.0f; break;
            case MTLPixelFormatStencil8:
                rgba[0] = (glType == 0x1405 || glType == 0x1404 || glType == 0x1403) ? static_cast<float>(sp[0]) : (sp[0] / 255.0f);
                break;
            case MTLPixelFormatRGBA16Float: {
                const uint16_t *hp = reinterpret_cast<const uint16_t *>(sp);
                rgba[0] = glHalfToFloat(hp[0]); rgba[1] = glHalfToFloat(hp[1]);
                rgba[2] = glHalfToFloat(hp[2]); rgba[3] = glHalfToFloat(hp[3]); break;
            }
            case MTLPixelFormatRG16Float: {
                const uint16_t *hp = reinterpret_cast<const uint16_t *>(sp);
                rgba[0] = glHalfToFloat(hp[0]); rgba[1] = glHalfToFloat(hp[1]); break;
            }
            case MTLPixelFormatR16Float: {
                const uint16_t *hp = reinterpret_cast<const uint16_t *>(sp);
                rgba[0] = glHalfToFloat(hp[0]); break;
            }
            case MTLPixelFormatRGBA32Float:
                std::memcpy(rgba, sp, 16); break;
            case MTLPixelFormatRG32Float:
                std::memcpy(rgba, sp, 8); break;
            case MTLPixelFormatR32Float:
            case MTLPixelFormatDepth32Float:
            case MTLPixelFormatDepth32Float_Stencil8:
                std::memcpy(&rgba[0], sp, 4); break;
            case MTLPixelFormatDepth24Unorm_Stencil8: {
                uint32_t v = 0; std::memcpy(&v, sp, 4);
                rgba[0] = (v & 0x00FFFFFFu) / static_cast<float>(0x00FFFFFFu);
                break;
            }
            case MTLPixelFormatRGBA32Uint: {
                const uint32_t *up = reinterpret_cast<const uint32_t *>(sp);
                rgba[0] = static_cast<float>(up[0]); rgba[1] = static_cast<float>(up[1]);
                rgba[2] = static_cast<float>(up[2]); rgba[3] = static_cast<float>(up[3]); break;
            }
            case MTLPixelFormatR32Uint: {
                uint32_t u = 0; std::memcpy(&u, sp, 4);
                rgba[0] = static_cast<float>(u); break;
            }
            default:
                if (srcBpp >= 4) { rgba[0] = sp[0] / 255.0f; rgba[1] = sp[1] / 255.0f; rgba[2] = sp[2] / 255.0f; rgba[3] = sp[3] / 255.0f; }
                break;
        }
        if (dstBgra || glFormat == 0x80E0) {
            std::swap(rgba[0], rgba[2]);
        }
        uint8_t *dp = drow + static_cast<size_t>(px) * dstPixelBytes;
        for (int c = 0; c < dstComps; ++c) {
            float v = rgba[c];
            switch (glType) {
                case 0x1406: /*GL_FLOAT*/
                    std::memcpy(dp + c * 4, &v, 4); break;
                case 0x140B: /*GL_HALF_FLOAT*/ {
                    uint16_t h = glFloatToHalf(v);
                    std::memcpy(dp + c * 2, &h, 2); break;
                }
                case 0x1403: /*GL_UNSIGNED_SHORT*/ {
                    uint16_t u16 = static_cast<uint16_t>(std::clamp(v, 0.0f, 1.0f) * 65535.0f + 0.5f);
                    std::memcpy(dp + c * 2, &u16, 2); break;
                }
                case 0x1405: /*GL_UNSIGNED_INT*/ {
                    uint32_t u32 = static_cast<uint32_t>(std::max(0.0f, v));
                    std::memcpy(dp + c * 4, &u32, 4); break;
                }
                case 0x1404: /*GL_INT*/ {
                    int32_t i32 = static_cast<int32_t>(v);
                    std::memcpy(dp + c * 4, &i32, 4); break;
                }
                default: /*GL_UNSIGNED_BYTE*/
                    dp[c] = static_cast<uint8_t>(std::clamp(v, 0.0f, 1.0f) * 255.0f + 0.5f); break;
            }
        }
    }
}

static void glSelectBlitPlane(
    MTLPixelFormat srcPf, bool isStencilReq,
    MTLBlitOption &outOption, size_t &outPlaneBpp, bool &outStencilPlane
) {
    outOption = MTLBlitOptionNone;
    outStencilPlane = false;
    if (srcPf == MTLPixelFormatDepth24Unorm_Stencil8 || srcPf == MTLPixelFormatDepth32Float_Stencil8) {
        if (isStencilReq) {
            outOption = MTLBlitOptionStencilFromDepthStencil;
            outPlaneBpp = 1;
            outStencilPlane = true;
        } else {
            outOption = MTLBlitOptionDepthFromDepthStencil;
            outPlaneBpp = 4;
        }
    } else if (srcPf == MTLPixelFormatStencil8) {
        outPlaneBpp = 1;
        outStencilPlane = true;
    } else {
        outPlaneBpp = glPixelFormatBytesPerPixel(srcPf);
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_glBlitCustomFbo(
    JNIEnv *, jclass, jlong ptr, jint srcFboId, jint dstFboId,
    jint sx0, jint sy0, jint sx1, jint sy1,
    jint dx0, jint dy0, jint dx1, jint dy1,
    jint mask, jboolean linear
) {
    if (!ptr || mask == 0) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        auto resolveColor = [&](int fid, bool forRead, int &w, int &h) -> id<MTLTexture> {
            if (fid == 0) {
                if (forRead && ctx->currentDrawableFramebufferOnly) return nil;
                w = ctx->drawableWidth; h = ctx->drawableHeight;
                return ctx->currentDrawable ? ctx->currentDrawable.texture : nil;
            }
            auto git = ctx->glFbos.find(fid);
            if (git != ctx->glFbos.end() && git->second.colorTexIds[0] > 0 && ctx->glTextures.count(git->second.colorTexIds[0])) {
                id<MTLTexture> t = ctx->glTextures[git->second.colorTexIds[0]].texture;
                if (t) { w = static_cast<int>([t width]); h = static_cast<int>([t height]); }
                return t;
            }
            auto fit = ctx->fbos.find(fid);
            if (fit != ctx->fbos.end() && fit->second.colorTex) {
                w = fit->second.width; h = fit->second.height;
                return fit->second.colorTex;
            }
            return nil;
        };
        auto resolveDepth = [&](int fid, int &w, int &h) -> id<MTLTexture> {
            if (fid == 0) {
                w = ctx->drawableWidth; h = ctx->drawableHeight;
                return ctx->mainDepthTex;
            }
            auto git = ctx->glFbos.find(fid);
            if (git != ctx->glFbos.end() && git->second.depthTexId > 0 && ctx->glTextures.count(git->second.depthTexId)) {
                id<MTLTexture> t = ctx->glTextures[git->second.depthTexId].texture;
                if (t) { w = static_cast<int>([t width]); h = static_cast<int>([t height]); }
                return t;
            }
            auto fit = ctx->fbos.find(fid);
            if (fit != ctx->fbos.end() && fit->second.depthTex) {
                w = fit->second.width; h = fit->second.height;
                return fit->second.depthTex;
            }
            return nil;
        };
        auto resolveStencil = [&](int fid, int &w, int &h) -> id<MTLTexture> {
            if (fid == 0) {
                w = ctx->drawableWidth; h = ctx->drawableHeight;
                return (ctx->mainDepthTex && glIsStencilFormat([ctx->mainDepthTex pixelFormat])) ? ctx->mainDepthTex : nil;
            }
            auto git = ctx->glFbos.find(fid);
            if (git != ctx->glFbos.end()) {
                int sid = git->second.stencilTexId > 0 ? git->second.stencilTexId : git->second.depthTexId;
                if (sid > 0 && ctx->glTextures.count(sid)) {
                    id<MTLTexture> t = ctx->glTextures[sid].texture;
                    if (t && glIsStencilFormat([t pixelFormat])) {
                        w = static_cast<int>([t width]); h = static_cast<int>([t height]);
                        return t;
                    }
                }
            }
            return nil;
        };

        endActiveEncoder(ctx);
        flushPendingBlits(ctx);
        if (ctx->commandBuffer == nil) return;

        auto copyRegion = [&](id<MTLTexture> src, id<MTLTexture> dst, int sw, int sh, int dw, int dh) {
            if (!src || !dst || [src pixelFormat] != [dst pixelFormat]) return;
            int sMinX = std::min(sx0, sx1), sMaxX = std::max(sx0, sx1);
            int sMinY = std::min(sy0, sy1), sMaxY = std::max(sy0, sy1);
            int dMinX = std::min(dx0, dx1), dMaxX = std::max(dx0, dx1);
            int dMinY = std::min(dy0, dy1), dMaxY = std::max(dy0, dy1);
            int sOX = std::clamp(sMinX, 0, sw);
            int sOY = std::clamp(sh - sMaxY, 0, sh);
            int dOX = std::clamp(dMinX, 0, dw);
            int dOY = std::clamp(dh - dMaxY, 0, dh);
            int rw = std::min({sMaxX - sMinX, dMaxX - dMinX, sw - sOX, dw - dOX});
            int rh = std::min({sMaxY - sMinY, dMaxY - dMinY, sh - sOY, dh - dOY});
            if (rw <= 0 || rh <= 0) return;
            id<MTLBlitCommandEncoder> blit = ensureBlitEncoder(ctx);
            if (blit == nil) return;
            [blit copyFromTexture:src sourceSlice:0 sourceLevel:0
                     sourceOrigin:MTLOriginMake(NSUInteger(sOX), NSUInteger(sOY), 0)
                       sourceSize:MTLSizeMake(NSUInteger(rw), NSUInteger(rh), 1)
                        toTexture:dst destinationSlice:0 destinationLevel:0
                destinationOrigin:MTLOriginMake(NSUInteger(dOX), NSUInteger(dOY), 0)];
        };

        if (mask & 1) {
            int sw = 0, sh = 0, dw = 0, dh = 0;
            id<MTLTexture> sc = resolveColor(srcFboId, true, sw, sh);
            id<MTLTexture> dc = resolveColor(dstFboId, false, dw, dh);
            if (sc && dc && sw > 0 && sh > 0 && dw > 0 && dh > 0) {
                bool flipX = (sx0 > sx1) != (dx0 > dx1);
                bool flipY = (sy0 > sy1) != (dy0 > dy1);
                bool sameSize = (std::abs(sx1 - sx0) == std::abs(dx1 - dx0)) && (std::abs(sy1 - sy0) == std::abs(dy1 - dy0));
                if ([sc pixelFormat] == [dc pixelFormat] && sameSize && !flipX && !flipY) {
                    copyRegion(sc, dc, sw, sh, dw, dh);
                } else if (!glIsIntegerPixelFormat([dc pixelFormat])) {
                    int dMinX = std::clamp(std::min(dx0, dx1), 0, dw);
                    int dMaxX = std::clamp(std::max(dx0, dx1), 0, dw);
                    int dMinY = std::clamp(std::min(dy0, dy1), 0, dh);
                    int dMaxY = std::clamp(std::max(dy0, dy1), 0, dh);
                    int vw = dMaxX - dMinX;
                    int vh = dMaxY - dMinY;
                    if (vw > 0 && vh > 0) {
                        // Scaled, flipped, or cross-format color blit via render pass
                        id<MTLRenderPipelineState> bpso = getOrCreateGlBlitColorPipeline(ctx, [dc pixelFormat]);
                        if (bpso != nil) {
                            endActiveBlitEncoder(ctx);
                            MTLRenderPassDescriptor *rpd = [MTLRenderPassDescriptor renderPassDescriptor];
                            rpd.colorAttachments[0].texture = dc;
                            rpd.colorAttachments[0].loadAction = MTLLoadActionLoad;
                            rpd.colorAttachments[0].storeAction = MTLStoreActionStore;
                            id<MTLRenderCommandEncoder> benc = [ctx->commandBuffer renderCommandEncoderWithDescriptor:rpd];
                            if (benc != nil) {
                                int scY = std::clamp(dh - dMaxY, 0, dh - vh);
                                [benc setViewport:MTLViewport{double(dMinX), double(scY), double(vw), double(vh), 0.0, 1.0}];
                                [benc setScissorRect:MTLScissorRect{NSUInteger(dMinX), NSUInteger(scY), NSUInteger(vw), NSUInteger(vh)}];
                                [benc setRenderPipelineState:bpso];
                                [benc setCullMode:MTLCullModeNone];
                                [benc setFragmentTexture:sc atIndex:0];
                                id<MTLSamplerState> samp = glGetOrCreateSampler(ctx, linear == JNI_TRUE && !glIsIntegerPixelFormat([sc pixelFormat]), true, true, true, false);
                                [benc setFragmentSamplerState:samp atIndex:0];
                                // Convert GL bottom-left coords to Metal top-left UVs preserving flips
                                float u0 = static_cast<float>(sx0) / static_cast<float>(sw);
                                float u1 = static_cast<float>(sx1) / static_cast<float>(sw);
                                float v0 = 1.0f - static_cast<float>(sy0) / static_cast<float>(sh);
                                float v1 = 1.0f - static_cast<float>(sy1) / static_cast<float>(sh);
                                if (dx0 > dx1) std::swap(u0, u1);
                                if (dy0 > dy1) std::swap(v0, v1);
                                float uvRect[4] = {u0, v0, u1, v1};
                                [benc setVertexBytes:uvRect length:sizeof(uvRect) atIndex:0];
                                [benc drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
                                [benc endEncoding];
                            }
                        }
                    }
                }
                if (dstFboId > 0 && ctx->glFbos.count(dstFboId)) {
                    auto &df = ctx->glFbos[dstFboId];
                    df.colorCleared[0] = true;
                    if (df.colorTexIds[0] > 0 && ctx->glTextures.count(df.colorTexIds[0])) {
                        ctx->glTextures[df.colorTexIds[0]].gpuDirty = true;
                    }
                }
            }
        }
        bool didPackedDS = false;
        if (mask & 2) {
            int sw = 0, sh = 0, dw = 0, dh = 0;
            id<MTLTexture> sd = resolveDepth(srcFboId, sw, sh);
            id<MTLTexture> dd = resolveDepth(dstFboId, dw, dh);
            copyRegion(sd, dd, sw, sh, dw, dh);
            if (sd && dd && sd == resolveStencil(srcFboId, sw, sh) && dd == resolveStencil(dstFboId, dw, dh)) {
                didPackedDS = true;
            }
            if (dstFboId > 0 && ctx->glFbos.count(dstFboId)) {
                ctx->glFbos[dstFboId].depthCleared = true;
                if (didPackedDS) ctx->glFbos[dstFboId].stencilCleared = true;
            }
        }
        if ((mask & 4) && !didPackedDS) {
            int sw = 0, sh = 0, dw = 0, dh = 0;
            id<MTLTexture> ss = resolveStencil(srcFboId, sw, sh);
            id<MTLTexture> ds = resolveStencil(dstFboId, dw, dh);
            copyRegion(ss, ds, sw, sh, dw, dh);
            if (dstFboId > 0 && ctx->glFbos.count(dstFboId)) {
                ctx->glFbos[dstFboId].stencilCleared = true;
            }
        }
    }
}

JNIEXPORT jboolean JNICALL Java_com_metalmc_nativebridge_MetalNative_glReadFboPixels(
    JNIEnv *, jclass, jlong ptr, jint fboId, jint x, jint y, jint width, jint height,
    jint glFormat, jint glType, jlong dstPtr, jint dstBytes
) {
    if (!ptr || dstPtr == 0 || width <= 0 || height <= 0 || dstBytes <= 0) return JNI_FALSE;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        id<MTLTexture> srcTex = nil;
        bool isDepthReq = (glFormat == 0x1902 /*GL_DEPTH_COMPONENT*/);
        bool isStencilReq = (glFormat == 0x1901 /*GL_STENCIL_INDEX*/);
        if (fboId > 0 && ctx->glFbos.count(fboId)) {
            auto &gf = ctx->glFbos[fboId];
            int tid = isStencilReq ? (gf.stencilTexId > 0 ? gf.stencilTexId : gf.depthTexId)
                    : (isDepthReq ? gf.depthTexId : gf.colorTexIds[0]);
            if (tid > 0 && ctx->glTextures.count(tid)) srcTex = ctx->glTextures[tid].texture;
        } else if (fboId > 0 && ctx->fbos.count(fboId)) {
            srcTex = isDepthReq ? ctx->fbos[fboId].depthTex : ctx->fbos[fboId].colorTex;
        } else if (fboId == 0) {
            srcTex = (isDepthReq || isStencilReq) ? ctx->mainDepthTex
                : (ctx->currentDrawable && !ctx->currentDrawableFramebufferOnly ? ctx->currentDrawable.texture : nil);
        }
        if (srcTex == nil) return JNI_FALSE;

        int tw = static_cast<int>([srcTex width]);
        int th = static_cast<int>([srcTex height]);
        int rx = std::clamp(static_cast<int>(x), 0, tw);
        int ryBottom = std::clamp(static_cast<int>(y), 0, th);
        int rw = std::min(static_cast<int>(width), tw - rx);
        int rh = std::min(static_cast<int>(height), th - ryBottom);
        if (rw <= 0 || rh <= 0) return JNI_FALSE;
        int ryTop = std::max(0, th - (ryBottom + rh));

        MTLPixelFormat srcPf = [srcTex pixelFormat];
        MTLBlitOption blitOption = MTLBlitOptionNone;
        size_t bpp = 4;
        bool stencilPlane = false;
        glSelectBlitPlane(srcPf, isStencilReq, blitOption, bpp, stencilPlane);
        MTLPixelFormat effectivePf = stencilPlane ? MTLPixelFormatStencil8
            : (srcPf == MTLPixelFormatDepth32Float_Stencil8 ? MTLPixelFormatDepth32Float : srcPf);
        size_t bpr = ((static_cast<size_t>(rw) * bpp) + 255) & ~size_t(255);
        id<MTLBuffer> buf = [ctx->device newBufferWithLength:bpr * static_cast<size_t>(rh) options:MTLResourceStorageModeShared];
        if (!buf) return JNI_FALSE;

        endActiveEncoder(ctx);
        endActiveBlitEncoder(ctx);
        flushPendingBlits(ctx);
        id<MTLCommandBuffer> cb = (ctx->commandBuffer != nil) ? ctx->commandBuffer : [ctx->commandQueue commandBuffer];
        bool hadActiveCb = (ctx->commandBuffer != nil);
        id<MTLBlitCommandEncoder> blit = [cb blitCommandEncoder];
        if ([srcTex storageMode] == MTLStorageModeManaged) {
            [blit synchronizeResource:srcTex];
        }
        [blit copyFromTexture:srcTex
                  sourceSlice:0
                  sourceLevel:0
                 sourceOrigin:MTLOriginMake(static_cast<NSUInteger>(rx), static_cast<NSUInteger>(ryTop), 0)
                   sourceSize:MTLSizeMake(static_cast<NSUInteger>(rw), static_cast<NSUInteger>(rh), 1)
                     toBuffer:buf
            destinationOffset:0
       destinationBytesPerRow:bpr
     destinationBytesPerImage:bpr * static_cast<size_t>(rh)
                      options:blitOption];
        [blit endEncoding];
        [cb commit];
        [cb waitUntilCompleted];
        if (hadActiveCb) {
            dispatch_semaphore_wait(ctx->inFlightSemaphore, DISPATCH_TIME_FOREVER);
            ctx->commandBuffer = [ctx->commandQueue commandBuffer];
            dispatch_semaphore_t sema = ctx->inFlightSemaphore;
            [ctx->commandBuffer addCompletedHandler:^(id<MTLCommandBuffer> _Nonnull) {
                dispatch_semaphore_signal(sema);
            }];
        }

        int dstComps = (glFormat == 0x1907 || glFormat == 0x80E0 || glFormat == 0x8D98) ? 3
                     : (glFormat == 0x8227 || glFormat == 0x8228 || glFormat == 0x190A) ? 2
                     : (glFormat == 0x1903 || glFormat == 0x8D94 || glFormat == 0x1902 || glFormat == 0x1901 || glFormat == 0x1906 || glFormat == 0x1909) ? 1 : 4;
        size_t dstTypeBytes = (glType == 0x1406 || glType == 0x1405 || glType == 0x1404) ? 4
                            : (glType == 0x140B || glType == 0x1403 || glType == 0x1402) ? 2 : 1;
        size_t dstRowBytes = static_cast<size_t>(rw) * static_cast<size_t>(dstComps) * dstTypeBytes;

        const uint8_t *src = static_cast<const uint8_t *>([buf contents]);
        uint8_t *dst = reinterpret_cast<uint8_t *>(dstPtr);
        for (int row = 0; row < rh; ++row) {
            size_t dstOff = static_cast<size_t>(row) * dstRowBytes;
            if (dstOff >= static_cast<size_t>(dstBytes)) break;
            const uint8_t *srow = src + static_cast<size_t>(rh - 1 - row) * bpr;
            glReadbackConvertRow(srow, effectivePf, dst + dstOff, rw, glFormat, glType, static_cast<size_t>(dstBytes) - dstOff);
        }
        return JNI_TRUE;
    }
}

JNIEXPORT jboolean JNICALL Java_com_metalmc_nativebridge_MetalNative_glGetTexImage(
    JNIEnv *, jclass, jlong ptr, jint texId, jint level, jint glFormat, jint glType, jlong dstPtr, jint dstBytes
) {
    if (!ptr || texId <= 0 || level < 0 || dstPtr == 0 || dstBytes <= 0) return JNI_FALSE;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        auto it = ctx->glTextures.find(texId);
        if (it == ctx->glTextures.end() || it->second.texture == nil || level >= it->second.mipLevels) return JNI_FALSE;
        id<MTLTexture> srcTex = it->second.texture;
        int tw = std::max(1, it->second.width >> level);
        int th = std::max(1, it->second.height >> level);
        MTLPixelFormat srcPf = it->second.pixelFormat;
        bool isStencilReq = (glFormat == 0x1901 /*GL_STENCIL_INDEX*/);
        MTLBlitOption blitOption = MTLBlitOptionNone;
        size_t bpp = 4;
        bool stencilPlane = false;
        glSelectBlitPlane(srcPf, isStencilReq, blitOption, bpp, stencilPlane);
        MTLPixelFormat effectivePf = stencilPlane ? MTLPixelFormatStencil8
            : (srcPf == MTLPixelFormatDepth32Float_Stencil8 ? MTLPixelFormatDepth32Float : srcPf);
        size_t bpr = ((static_cast<size_t>(tw) * bpp) + 255) & ~size_t(255);
        id<MTLBuffer> buf = [ctx->device newBufferWithLength:bpr * static_cast<size_t>(th) options:MTLResourceStorageModeShared];
        if (!buf) return JNI_FALSE;

        endActiveEncoder(ctx);
        endActiveBlitEncoder(ctx);
        flushPendingBlits(ctx);
        id<MTLCommandBuffer> cb = (ctx->commandBuffer != nil) ? ctx->commandBuffer : [ctx->commandQueue commandBuffer];
        bool hadActiveCb = (ctx->commandBuffer != nil);
        id<MTLBlitCommandEncoder> blit = [cb blitCommandEncoder];
        if ([srcTex storageMode] == MTLStorageModeManaged) {
            [blit synchronizeResource:srcTex];
        }
        [blit copyFromTexture:srcTex
                  sourceSlice:0
                  sourceLevel:static_cast<NSUInteger>(level)
                 sourceOrigin:MTLOriginMake(0, 0, 0)
                   sourceSize:MTLSizeMake(static_cast<NSUInteger>(tw), static_cast<NSUInteger>(th), 1)
                     toBuffer:buf
            destinationOffset:0
       destinationBytesPerRow:bpr
     destinationBytesPerImage:bpr * static_cast<size_t>(th)
                      options:blitOption];
        [blit endEncoding];
        [cb commit];
        [cb waitUntilCompleted];
        it->second.gpuDirty = false;
        if (hadActiveCb) {
            dispatch_semaphore_wait(ctx->inFlightSemaphore, DISPATCH_TIME_FOREVER);
            ctx->commandBuffer = [ctx->commandQueue commandBuffer];
            dispatch_semaphore_t sema = ctx->inFlightSemaphore;
            [ctx->commandBuffer addCompletedHandler:^(id<MTLCommandBuffer> _Nonnull) {
                dispatch_semaphore_signal(sema);
            }];
        }

        int dstComps = (glFormat == 0x1907 || glFormat == 0x80E0 || glFormat == 0x8D98) ? 3
                     : (glFormat == 0x8227 || glFormat == 0x8228 || glFormat == 0x190A) ? 2
                     : (glFormat == 0x1903 || glFormat == 0x8D94 || glFormat == 0x1902 || glFormat == 0x1901 || glFormat == 0x1906 || glFormat == 0x1909) ? 1 : 4;
        size_t dstTypeBytes = (glType == 0x1406 || glType == 0x1405 || glType == 0x1404) ? 4
                            : (glType == 0x140B || glType == 0x1403 || glType == 0x1402) ? 2 : 1;
        size_t dstRowBytes = static_cast<size_t>(tw) * static_cast<size_t>(dstComps) * dstTypeBytes;

        const uint8_t *src = static_cast<const uint8_t *>([buf contents]);
        uint8_t *dst = reinterpret_cast<uint8_t *>(dstPtr);
        for (int row = 0; row < th; ++row) {
            size_t dstOff = static_cast<size_t>(row) * dstRowBytes;
            if (dstOff >= static_cast<size_t>(dstBytes)) break;
            const uint8_t *srow = src + static_cast<size_t>(row) * bpr;
            glReadbackConvertRow(srow, effectivePf, dst + dstOff, tw, glFormat, glType, static_cast<size_t>(dstBytes) - dstOff);
        }
        return JNI_TRUE;
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_glCopyTexSubImage2D(
    JNIEnv *, jclass, jlong ptr, jint fboId, jint texId, jint level, jint xOff, jint yOff, jint rx, jint ry, jint w, jint h
) {
    if (!ptr || texId <= 0 || w <= 0 || h <= 0 || level < 0) return;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        auto dit = ctx->glTextures.find(texId);
        if (dit == ctx->glTextures.end() || dit->second.texture == nil || level >= dit->second.mipLevels) return;
        id<MTLTexture> src = nil;
        int sw = 0, sh = 0;
        if (fboId > 0 && ctx->glFbos.count(fboId)) {
            int stid = ctx->glFbos[fboId].colorTexIds[0];
            if (stid > 0 && ctx->glTextures.count(stid)) {
                src = ctx->glTextures[stid].texture;
                sw = static_cast<int>([src width]);
                sh = static_cast<int>([src height]);
            }
        } else if (fboId > 0 && ctx->fbos.count(fboId)) {
            src = ctx->fbos[fboId].colorTex;
            sw = ctx->fbos[fboId].width;
            sh = ctx->fbos[fboId].height;
        } else if (fboId == 0 && ctx->currentDrawable && !ctx->currentDrawableFramebufferOnly) {
            src = ctx->currentDrawable.texture;
            sw = static_cast<int>([src width]);
            sh = static_cast<int>([src height]);
        }
        if (!src || [src pixelFormat] != [dit->second.texture pixelFormat]) return;
        int srcY = std::max(0, sh - (ry + h));
        int dw = std::max(1, dit->second.width >> level);
        int dh = std::max(1, dit->second.height >> level);
        int cw = std::min({static_cast<int>(w), sw - static_cast<int>(rx), dw - static_cast<int>(xOff)});
        int ch = std::min({static_cast<int>(h), sh - srcY, dh - static_cast<int>(yOff)});
        if (cw <= 0 || ch <= 0 || rx < 0 || xOff < 0 || yOff < 0) return;
        endActiveEncoder(ctx);
        flushPendingBlits(ctx);
        id<MTLBlitCommandEncoder> blit = ensureBlitEncoder(ctx);
        if (blit == nil) return;
        [blit copyFromTexture:src sourceSlice:0 sourceLevel:0
                 sourceOrigin:MTLOriginMake(NSUInteger(rx), NSUInteger(srcY), 0)
                   sourceSize:MTLSizeMake(NSUInteger(cw), NSUInteger(ch), 1)
                    toTexture:dit->second.texture destinationSlice:0 destinationLevel:NSUInteger(level)
            destinationOrigin:MTLOriginMake(NSUInteger(xOff), NSUInteger(yOff), 0)];
        dit->second.gpuDirty = true;
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_glDeleteFbo(
    JNIEnv *, jclass, jlong ptr, jint fboId
) {
    if (!ptr || fboId <= 0) return;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    ctx->glFbos.erase(fboId);
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_glSyncGpu(JNIEnv *, jclass, jlong ptr) {
    if (!ptr) return;
    @autoreleasepool {
        glFlushAndSyncGpu(reinterpret_cast<MetalContext *>(ptr));
    }
}

JNIEXPORT jboolean JNICALL Java_com_metalmc_nativebridge_MetalNative_glDrawGeneric(
    JNIEnv *env, jclass, jlong ptr, jint progId, jint fboId, jint glMode,
    jint firstOrBaseVertex, jint count, jint instanceCount,
    jint indexType, jint indexBufId, jlong indexByteOffset,
    jlong attribsPtr, jint attribCount,
    jlong uniformPtr, jint uniformLen,
    jintArray texIdsArr, jintArray texTypesArr,
    jintArray tboBufIdsArr, jlongArray tboOffsetsArr,
    jintArray stateIntsArr, jfloatArray stateFloatsArr,
    jint tfActive, jint rasterizerDiscard,
    jintArray tfBufIdsArr, jlongArray tfBufOffsetsArr, jintArray tfStridesArr, jint tfSeparate,
    jintArray drawBuffersArr
) {
    if (!ptr || progId <= 0 || count <= 0 || instanceCount <= 0) return JNI_FALSE;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        ctx->lastDynamicError.clear();
        auto pit = ctx->dynamicPrograms.find(progId);
        if (pit == ctx->dynamicPrograms.end() || pit->second.vsFunc == nil) {
            ctx->lastDynamicError = "glDrawGeneric: missing program or vsFunc";
            return JNI_FALSE;
        }
        auto &prog = pit->second;

        glEnsureFallbacks(ctx);

        // Read state arrays (29 ints including stencil state)
        jint st[29] = {0};
        st[1] = 4; st[2] = 5; st[3] = 1; st[4] = 5; st[5] = 0; // default alpha blend factors
        st[7] = 1; st[8] = 3; st[9] = 0; st[10] = 1; st[11] = 0xF;
        st[21] = 0; st[22] = 7; st[23] = 0; st[24] = 0xFF; st[25] = 0xFF; st[26] = 0; st[27] = 0; st[28] = 0;
        if (stateIntsArr != nullptr) {
            jsize slen = std::min<jsize>(29, env->GetArrayLength(stateIntsArr));
            env->GetIntArrayRegion(stateIntsArr, 0, slen, st);
        }
        jfloat sf[2] = {0.0f, 0.0f};
        if (stateFloatsArr != nullptr) {
            jsize flen = std::min<jsize>(2, env->GetArrayLength(stateFloatsArr));
            env->GetFloatArrayRegion(stateFloatsArr, 0, flen, sf);
        }

        jint drawBufSlots[8] = {0, -1, -1, -1, -1, -1, -1, -1};
        if (drawBuffersArr != nullptr) {
            jsize dlen = std::min<jsize>(8, env->GetArrayLength(drawBuffersArr));
            env->GetIntArrayRegion(drawBuffersArr, 0, dlen, drawBufSlots);
        }

        // If Transform Feedback needs CPU de-indexing of a GPU-dirty index or vertex buffer, flush BEFORE opening any encoder
        bool preHasIndexBuf = (indexType != 0 && indexBufId > 0 && ctx->glBuffers.count(indexBufId) && ctx->glBuffers[indexBufId].buffer != nil);
        if (tfActive == 1 && preHasIndexBuf) {
            bool needSyncForTf = ctx->glBuffers[indexBufId].gpuDirty;
            if (!needSyncForTf && attribsPtr != 0 && attribCount > 0) {
                const GlAttribDesc *preAttribs = reinterpret_cast<const GlAttribDesc *>(attribsPtr);
                int preSafeCount = std::min(16, std::max(0, attribCount));
                for (int i = 0; i < preSafeCount; ++i) {
                    const GlAttribDesc &a = preAttribs[i];
                    if (a.divisor == 0 && a.bufferId > 0 && ctx->glBuffers.count(a.bufferId) && ctx->glBuffers[a.bufferId].gpuDirty) {
                        needSyncForTf = true;
                        break;
                    }
                }
            }
            if (needSyncForTf) {
                glFlushAndSyncGpu(ctx);
            }
        }

        // Determine render target attachments (MRT colorAttachments[0..7] + depth + stencil)
        bool useCustomFbo = (fboId > 0 && ctx->glFbos.count(fboId) > 0);
        id<MTLRenderCommandEncoder> enc = nil;
        MTLPixelFormat colorFmts[8];
        for (int i = 0; i < 8; ++i) colorFmts[i] = MTLPixelFormatInvalid;
        MTLPixelFormat depthFmt = MTLPixelFormatInvalid;
        MTLPixelFormat stencilFmt = MTLPixelFormatInvalid;
        int targetW = ctx->drawableWidth;
        int targetH = ctx->drawableHeight;

        if (useCustomFbo) {
            endActiveEncoder(ctx);
            endActiveBlitEncoder(ctx);
            flushPendingBlits(ctx);
            if (ctx->commandBuffer == nil) {
                ctx->lastDynamicError = "glDrawGeneric(customFbo): commandBuffer==nil";
                return JNI_FALSE;
            }
            auto &gfbo = ctx->glFbos[fboId];
            MTLRenderPassDescriptor *rpd = [MTLRenderPassDescriptor renderPassDescriptor];
            bool hasAnyColor = false;
            bool sizedFromAny = false;
            for (int i = 0; i < 8; ++i) {
                int slot = (gfbo.drawBufferCount > 0 && i < gfbo.drawBufferCount) ? gfbo.drawBuffers[i] : drawBufSlots[i];
                if (slot < 0 || slot >= 8) continue;
                int ctid = gfbo.colorTexIds[slot];
                if (ctid <= 0 || !ctx->glTextures.count(ctid)) continue;
                auto &centry = ctx->glTextures[ctid];
                id<MTLTexture> cTex = centry.texture;
                if (!cTex) continue;
                colorFmts[i] = [cTex pixelFormat];
                if (!sizedFromAny) {
                    targetW = std::max(1, static_cast<int>([cTex width]) >> gfbo.colorLevels[slot]);
                    targetH = std::max(1, static_cast<int>([cTex height]) >> gfbo.colorLevels[slot]);
                    sizedFromAny = true;
                }
                rpd.colorAttachments[i].texture = cTex;
                rpd.colorAttachments[i].level = static_cast<NSUInteger>(std::min(gfbo.colorLevels[slot], std::max(0, centry.mipLevels - 1)));
                rpd.colorAttachments[i].loadAction = gfbo.colorCleared[slot] ? MTLLoadActionLoad : MTLLoadActionClear;
                rpd.colorAttachments[i].storeAction = MTLStoreActionStore;
                rpd.colorAttachments[i].clearColor = MTLClearColorMake(gfbo.clearColor[0], gfbo.clearColor[1], gfbo.clearColor[2], gfbo.clearColor[3]);
                gfbo.colorCleared[slot] = true;
                centry.gpuDirty = true;
                centry.everUsed = true;
                hasAnyColor = true;
            }
            id<MTLTexture> dTex = (gfbo.depthTexId > 0 && ctx->glTextures.count(gfbo.depthTexId)) ? ctx->glTextures[gfbo.depthTexId].texture : nil;
            if (dTex && glIsDepthFormat([dTex pixelFormat])) {
                depthFmt = [dTex pixelFormat];
                if (!sizedFromAny) {
                    targetW = static_cast<int>([dTex width]);
                    targetH = static_cast<int>([dTex height]);
                    sizedFromAny = true;
                }
                rpd.depthAttachment.texture = dTex;
                rpd.depthAttachment.loadAction = gfbo.depthCleared ? MTLLoadActionLoad : MTLLoadActionClear;
                rpd.depthAttachment.storeAction = MTLStoreActionStore;
                rpd.depthAttachment.clearDepth = gfbo.clearDepth;
                gfbo.depthCleared = true;
            }
            id<MTLTexture> sTex = (gfbo.stencilTexId > 0 && ctx->glTextures.count(gfbo.stencilTexId)) ? ctx->glTextures[gfbo.stencilTexId].texture : nil;
            if (!sTex && dTex && glIsStencilFormat([dTex pixelFormat])) {
                sTex = dTex;
            }
            if (sTex && glIsStencilFormat([sTex pixelFormat])) {
                stencilFmt = [sTex pixelFormat];
                rpd.stencilAttachment.texture = sTex;
                rpd.stencilAttachment.loadAction = gfbo.stencilCleared ? MTLLoadActionLoad : MTLLoadActionClear;
                rpd.stencilAttachment.storeAction = MTLStoreActionStore;
                rpd.stencilAttachment.clearStencil = gfbo.clearStencil;
                gfbo.stencilCleared = true;
            }
            if (!hasAnyColor && depthFmt == MTLPixelFormatInvalid && stencilFmt == MTLPixelFormatInvalid) {
                ctx->lastDynamicError = "glDrawGeneric(customFbo): no valid attachments";
                return JNI_FALSE;
            }
            enc = [ctx->commandBuffer renderCommandEncoderWithDescriptor:rpd];
            if (!enc) {
                ctx->lastDynamicError = "glDrawGeneric(customFbo): renderCommandEncoder==nil";
                return JNI_FALSE;
            }
        } else {
            std::string encErr;
            if (!ensureEncoder(ctx, &encErr)) {
                ctx->lastDynamicError = encErr.empty() ? "glDrawGeneric: ensureEncoder failed" : encErr;
                return JNI_FALSE;
            }
            enc = ctx->activeEncoder;
            colorFmts[0] = MTLPixelFormatBGRA8Unorm;
            depthFmt = MTLPixelFormatDepth32Float;
            if (ctx->boundFboId != 0) {
                auto fit = ctx->fbos.find(ctx->boundFboId);
                if (fit != ctx->fbos.end()) {
                    colorFmts[0] = MTLPixelFormatRGBA8Unorm;
                    depthFmt = fit->second.useDepth ? MTLPixelFormatDepth32Float : MTLPixelFormatInvalid;
                    targetW = fit->second.width;
                    targetH = fit->second.height;
                }
            }
        }

        // Build vertex descriptor mapping unique (bufferId, stride, divisor) -> buffer slot 0..7
        MTLVertexDescriptor *vd = [MTLVertexDescriptor vertexDescriptor];
        struct SlotBinding { int bufferId; int stride; int divisor; };
        SlotBinding slots[8];
        int slotCount = 0;
        bool needDummy = false;
        const GlAttribDesc *attribs = (attribsPtr != 0 && attribCount > 0)
            ? reinterpret_cast<const GlAttribDesc *>(attribsPtr) : nullptr;
        int safeAttribCount = std::min(16, std::max(0, attribCount));

        uint64_t psoKey = 14695981039346656037ULL;
        auto mix = [&](uint64_t v) { psoKey ^= v; psoKey *= 1099511628211ULL; };
        for (int i = 0; i < 8; ++i) mix(static_cast<uint64_t>(colorFmts[i]));
        mix(static_cast<uint64_t>(depthFmt));
        mix(static_cast<uint64_t>(stencilFmt));
        mix(static_cast<uint64_t>(rasterizerDiscard != 0 ? 1 : 0));
        mix(static_cast<uint64_t>(st[0]));
        mix(static_cast<uint64_t>(st[1])); mix(static_cast<uint64_t>(st[2]));
        mix(static_cast<uint64_t>(st[3])); mix(static_cast<uint64_t>(st[4]));
        mix(static_cast<uint64_t>(st[5])); mix(static_cast<uint64_t>(st[11]));

        for (int i = 0; i < safeAttribCount; ++i) {
            const GlAttribDesc &a = attribs[i];
            if (a.location < 0 || a.location >= 16) continue;
            bool isInt = (a.flags & 2) != 0;
            bool norm = (a.flags & 1) != 0;
            MTLVertexFormat vf = glAttribToMetal(a.size, a.glType, norm, isInt);
            int effStride = (a.stride > 0) ? a.stride : static_cast<int>(glAttribByteSize(a.size, a.glType));
            int slotIdx = -1;
            if (a.bufferId > 0 && ctx->glBuffers.count(a.bufferId) && ctx->glBuffers[a.bufferId].buffer != nil) {
                for (int s = 0; s < slotCount; ++s) {
                    if (slots[s].bufferId == a.bufferId && slots[s].stride == effStride && slots[s].divisor == a.divisor) {
                        slotIdx = s; break;
                    }
                }
                if (slotIdx < 0 && slotCount < 7) {
                    slotIdx = slotCount++;
                    slots[slotIdx] = {a.bufferId, effStride, a.divisor};
                }
            }
            if (slotIdx >= 0) {
                vd.attributes[a.location].format = vf;
                vd.attributes[a.location].offset = static_cast<NSUInteger>(std::max(0, a.offset));
                vd.attributes[a.location].bufferIndex = static_cast<NSUInteger>(slotIdx);
                mix(static_cast<uint64_t>(a.location));
                mix(static_cast<uint64_t>(vf));
                mix(static_cast<uint64_t>(std::max(0, a.offset)));
                mix(static_cast<uint64_t>(slotIdx));
                mix(static_cast<uint64_t>(effStride));
                mix(static_cast<uint64_t>(a.divisor));
            } else {
                vd.attributes[a.location].format = vf;
                vd.attributes[a.location].offset = 0;
                vd.attributes[a.location].bufferIndex = 7;
                needDummy = true;
                mix(static_cast<uint64_t>(a.location) | 0x100ULL);
                mix(static_cast<uint64_t>(vf));
            }
        }
        for (int s = 0; s < slotCount; ++s) {
            vd.layouts[s].stride = static_cast<NSUInteger>(std::max(4, slots[s].stride));
            if (slots[s].divisor > 0) {
                vd.layouts[s].stepFunction = MTLVertexStepFunctionPerInstance;
                vd.layouts[s].stepRate = static_cast<NSUInteger>(slots[s].divisor);
            } else {
                vd.layouts[s].stepFunction = MTLVertexStepFunctionPerVertex;
                vd.layouts[s].stepRate = 1;
            }
        }
        if (needDummy && slotCount < 8) {
            vd.layouts[7].stride = 64;
            vd.layouts[7].stepFunction = MTLVertexStepFunctionConstant;
            vd.layouts[7].stepRate = 0;
        }

        // Lookup or compile render pipeline state (with MRT colorAttachments[0..7] & stencil)
        id<MTLRenderPipelineState> pso = nil;
        auto psit = prog.psoCache.find(psoKey);
        if (psit != prog.psoCache.end()) {
            pso = psit->second;
        } else {
            MTLRenderPipelineDescriptor *desc = [[MTLRenderPipelineDescriptor alloc] init];
            if (rasterizerDiscard != 0 || prog.fsFunc == nil) {
                desc.fragmentFunction = nil;
                if (prog.fsFunc == nil) {
                    desc.vertexFunction = prog.vsFunc;
                    desc.rasterizationEnabled = NO;
                } else if (prog.vsDiscardFunc != nil) {
                    desc.vertexFunction = prog.vsDiscardFunc;
                    desc.rasterizationEnabled = NO;
                } else {
                    desc.vertexFunction = prog.vsFunc;
                    desc.rasterizationEnabled = YES;
                }
            } else {
                desc.vertexFunction = prog.vsFunc;
                desc.fragmentFunction = prog.fsFunc;
                desc.rasterizationEnabled = YES;
            }
            desc.vertexDescriptor = (safeAttribCount > 0) ? vd : nil;
            MTLColorWriteMask cm = MTLColorWriteMaskNone;
            if (st[11] & 1) cm |= MTLColorWriteMaskRed;
            if (st[11] & 2) cm |= MTLColorWriteMaskGreen;
            if (st[11] & 4) cm |= MTLColorWriteMaskBlue;
            if (st[11] & 8) cm |= MTLColorWriteMaskAlpha;
            for (int i = 0; i < 8; ++i) {
                if (colorFmts[i] == MTLPixelFormatInvalid) continue;
                desc.colorAttachments[i].pixelFormat = colorFmts[i];
                desc.colorAttachments[i].writeMask = cm;
                if (st[0] != 0 && rasterizerDiscard == 0 && !glIsIntegerPixelFormat(colorFmts[i])) {
                    desc.colorAttachments[i].blendingEnabled = YES;
                    desc.colorAttachments[i].sourceRGBBlendFactor = metalBlendFactor(st[1]);
                    desc.colorAttachments[i].destinationRGBBlendFactor = metalBlendFactor(st[2]);
                    desc.colorAttachments[i].sourceAlphaBlendFactor = metalBlendFactor(st[3]);
                    desc.colorAttachments[i].destinationAlphaBlendFactor = metalBlendFactor(st[4]);
                    desc.colorAttachments[i].rgbBlendOperation = metalBlendOp(st[5]);
                    desc.colorAttachments[i].alphaBlendOperation = metalBlendOp(st[5]);
                }
            }
            desc.depthAttachmentPixelFormat = depthFmt;
            desc.stencilAttachmentPixelFormat = stencilFmt;
            NSError *perr = nil;
            pso = [ctx->device newRenderPipelineStateWithDescriptor:desc error:&perr];
            if (!pso) {
                std::string msg = (perr && perr.localizedDescription)
                    ? std::string([perr.localizedDescription UTF8String])
                    : "unknown error";
                ctx->lastDynamicError = "Dynamic PSO failed: " + msg;
                NSLog(@"[MetalMC-GL] Dynamic PSO failed: %@", perr);
                if (useCustomFbo) [enc endEncoding];
                return JNI_FALSE;
            }
            prog.psoCache[psoKey] = pso;
        }

        [enc setRenderPipelineState:pso];
        if (depthFmt != MTLPixelFormatInvalid || stencilFmt != MTLPixelFormatInvalid) {
            bool doStencil = (st[21] != 0) && (stencilFmt != MTLPixelFormatInvalid);
            id<MTLDepthStencilState> ds = getOrCreateGlDepthStencilState(
                ctx,
                (st[6] != 0) && (depthFmt != MTLPixelFormatInvalid),
                (st[7] != 0) && (depthFmt != MTLPixelFormatInvalid),
                st[8],
                doStencil, st[22], st[24], st[25], st[26], st[27], st[28]
            );
            [enc setDepthStencilState:ds];
            if (doStencil) {
                [enc setStencilReferenceValue:static_cast<uint32_t>(st[23] & 0xFF)];
            }
        }
        if (st[9] == 0) [enc setCullMode:MTLCullModeNone];
        else if (st[9] == 1) [enc setCullMode:MTLCullModeBack];
        else [enc setCullMode:MTLCullModeFront];
        [enc setFrontFacingWinding:(st[10] != 0 ? MTLWindingCounterClockwise : MTLWindingClockwise)];
        [enc setDepthBias:sf[1] slopeScale:sf[0] clamp:0.0f];

        if (st[14] > 0 && st[15] > 0) {
            int vx = std::clamp(st[12], 0, std::max(0, targetW - 1));
            int vb = std::clamp(st[13], 0, std::max(0, targetH - 1));
            int vr = std::clamp(st[12] + st[14], vx + 1, targetW);
            int vt = std::clamp(st[13] + st[15], vb + 1, targetH);
            MTLViewport vp{static_cast<double>(vx), static_cast<double>(std::max(0, targetH - vt)), static_cast<double>(std::max(1, vr - vx)), static_cast<double>(std::max(1, vt - vb)), 0.0, 1.0};
            [enc setViewport:vp];
        }
        if (st[16] != 0) {
            int l = std::clamp(st[17], 0, targetW);
            int r = std::clamp(st[17] + st[19], 0, targetW);
            int t = std::clamp(targetH - (st[18] + st[20]), 0, targetH);
            int b = std::clamp(targetH - st[18], 0, targetH);
            MTLScissorRect sr{static_cast<NSUInteger>(l), static_cast<NSUInteger>(t), static_cast<NSUInteger>(std::max(0, r - l)), static_cast<NSUInteger>(std::max(0, b - t))};
            [enc setScissorRect:sr];
        } else {
            MTLScissorRect sr{0, 0, static_cast<NSUInteger>(std::max(1, targetW)), static_cast<NSUInteger>(std::max(1, targetH))};
            [enc setScissorRect:sr];
        }

        // Check if we need sequential emission-order de-indexing for indexed Transform Feedback draws
        bool hasIndexBuf = (indexType != 0 && indexBufId > 0 && ctx->glBuffers.count(indexBufId) && ctx->glBuffers[indexBufId].buffer != nil);
        bool deindexForTf = (tfActive == 1 && hasIndexBuf);
        std::vector<uint32_t> tfEmissionIndices;
        MTLPrimitiveType pt = glModeToMetal(glMode);

        if (deindexForTf) {
            id<MTLBuffer> ibo = ctx->glBuffers[indexBufId].buffer;
            ctx->glBuffers[indexBufId].lastUseFrame = ctx->frameIndex;
            size_t iboSize = ctx->glBuffers[indexBufId].size;
            NSUInteger iboOff = static_cast<NSUInteger>(std::max<jlong>(0, indexByteOffset));
            const uint8_t *raw = static_cast<const uint8_t *>([ibo contents]) + iboOff;
            size_t avail = (iboOff < iboSize) ? (iboSize - iboOff) : 0;
            size_t elemSize = (indexType == 4) ? 4 : (indexType == 1 ? 1 : 2);
            size_t maxIdx = std::min(static_cast<size_t>(count), avail / elemSize);
            auto readIdx = [&](size_t i) -> uint32_t {
                uint32_t v = 0;
                if (elemSize == 4) std::memcpy(&v, raw + i * 4, 4);
                else if (elemSize == 2) { uint16_t u16 = 0; std::memcpy(&u16, raw + i * 2, 2); v = u16; }
                else v = raw[i];
                int64_t shifted = static_cast<int64_t>(v) + static_cast<int64_t>(firstOrBaseVertex);
                return shifted > 0 ? static_cast<uint32_t>(shifted) : 0u;
            };
            if (glMode == 0x0007 /*GL_QUADS*/ && maxIdx >= 4) {
                size_t quads = maxIdx / 4;
                tfEmissionIndices.reserve(quads * 6);
                for (size_t q = 0; q < quads; ++q) {
                    uint32_t i0 = readIdx(q * 4 + 0), i1 = readIdx(q * 4 + 1), i2 = readIdx(q * 4 + 2), i3 = readIdx(q * 4 + 3);
                    tfEmissionIndices.push_back(i0); tfEmissionIndices.push_back(i1); tfEmissionIndices.push_back(i2);
                    tfEmissionIndices.push_back(i2); tfEmissionIndices.push_back(i3); tfEmissionIndices.push_back(i0);
                }
                pt = MTLPrimitiveTypeTriangle;
            } else if (glMode == 0x0006 /*GL_TRIANGLE_FAN*/ && maxIdx >= 3) {
                size_t tris = maxIdx - 2;
                tfEmissionIndices.reserve(tris * 3);
                uint32_t root = readIdx(0);
                for (size_t t = 0; t < tris; ++t) {
                    tfEmissionIndices.push_back(root);
                    tfEmissionIndices.push_back(readIdx(t + 1));
                    tfEmissionIndices.push_back(readIdx(t + 2));
                }
                pt = MTLPrimitiveTypeTriangle;
            } else if (glMode == 0x0005 /*GL_TRIANGLE_STRIP*/ && maxIdx >= 3) {
                size_t tris = maxIdx - 2;
                tfEmissionIndices.reserve(tris * 3);
                for (size_t t = 0; t < tris; ++t) {
                    uint32_t i0 = readIdx(t);
                    uint32_t i1 = readIdx(t + 1);
                    uint32_t i2 = readIdx(t + 2);
                    if ((t & 1) == 0) {
                        tfEmissionIndices.push_back(i0); tfEmissionIndices.push_back(i1); tfEmissionIndices.push_back(i2);
                    } else {
                        tfEmissionIndices.push_back(i1); tfEmissionIndices.push_back(i0); tfEmissionIndices.push_back(i2);
                    }
                }
                pt = MTLPrimitiveTypeTriangle;
            } else if (glMode == 0x0003 /*GL_LINE_STRIP*/ && maxIdx >= 2) {
                size_t segs = maxIdx - 1;
                tfEmissionIndices.reserve(segs * 2);
                for (size_t sIdx = 0; sIdx < segs; ++sIdx) {
                    tfEmissionIndices.push_back(readIdx(sIdx));
                    tfEmissionIndices.push_back(readIdx(sIdx + 1));
                }
                pt = MTLPrimitiveTypeLine;
            } else if (glMode == 0x0002 /*GL_LINE_LOOP*/ && maxIdx >= 2) {
                tfEmissionIndices.reserve(maxIdx * 2);
                for (size_t sIdx = 0; sIdx < maxIdx; ++sIdx) {
                    tfEmissionIndices.push_back(readIdx(sIdx));
                    tfEmissionIndices.push_back(readIdx((sIdx + 1) % maxIdx));
                }
                pt = MTLPrimitiveTypeLine;
            } else {
                tfEmissionIndices.reserve(maxIdx);
                for (size_t i = 0; i < maxIdx; ++i) tfEmissionIndices.push_back(readIdx(i));
            }
        }

        // Bind vertex attribute buffers (gathering PerVertex streams sequentially when deindexForTf is active)
        for (int s = 0; s < slotCount; ++s) {
            auto &vEntry = ctx->glBuffers[slots[s].bufferId];
            vEntry.lastUseFrame = ctx->frameIndex;
            id<MTLBuffer> vbuf = vEntry.buffer;
            NSUInteger voff = 0;
            if (deindexForTf && slots[s].divisor == 0 && !tfEmissionIndices.empty()) {
                size_t stride = static_cast<size_t>(std::max(4, slots[s].stride));
                size_t srcSize = vEntry.size;
                const uint8_t *srcBytes = static_cast<const uint8_t *>([vbuf contents]);
                size_t outBytes = tfEmissionIndices.size() * stride;
                std::vector<uint8_t> gathered(outBytes, 0);
                for (size_t e = 0; e < tfEmissionIndices.size(); ++e) {
                    size_t srcPos = static_cast<size_t>(tfEmissionIndices[e]) * stride;
                    if (srcPos + stride <= srcSize) {
                        std::memcpy(gathered.data() + e * stride, srcBytes + srcPos, stride);
                    }
                }
                NSUInteger gOff = 0;
                id<MTLBuffer> gBuf = allocStagingBytes(ctx, gathered.data(), outBytes, 16, &gOff);
                if (gBuf != nil) { vbuf = gBuf; voff = gOff; }
            }
            [enc setVertexBuffer:vbuf offset:voff atIndex:static_cast<NSUInteger>(s)];
        }
        if (needDummy && slotCount < 8) {
            [enc setVertexBuffer:ctx->dummyAttrBuffer offset:0 atIndex:7];
        }

        // Bind dynamic uniform buffer at index 8 (vertex & fragment)
        if (uniformPtr != 0 && uniformLen > 0) {
            NSUInteger uOff = 0;
            id<MTLBuffer> uBuf = allocStagingBytes(ctx, reinterpret_cast<const void *>(uniformPtr), static_cast<size_t>(uniformLen), 256, &uOff);
            if (uBuf != nil) {
                [enc setVertexBuffer:uBuf offset:uOff atIndex:8];
                if (rasterizerDiscard == 0) [enc setFragmentBuffer:uBuf offset:uOff atIndex:8];
            }
        } else {
            [enc setVertexBuffer:ctx->fallbackZeroBuf offset:0 atIndex:8];
            if (rasterizerDiscard == 0) [enc setFragmentBuffer:ctx->fallbackZeroBuf offset:0 atIndex:8];
        }

        // Bind textures 0..15 to both vertex & fragment stages
        jint texIds[16] = {0};
        jint texTypes[16] = {0};
        if (texIdsArr != nullptr) {
            jsize n = std::min<jsize>(16, env->GetArrayLength(texIdsArr));
            env->GetIntArrayRegion(texIdsArr, 0, n, texIds);
        }
        if (texTypesArr != nullptr) {
            jsize n = std::min<jsize>(16, env->GetArrayLength(texTypesArr));
            env->GetIntArrayRegion(texTypesArr, 0, n, texTypes);
        }
        for (int u = 0; u < 16; ++u) {
            id<MTLTexture> tex = glResolveTextureForUnit(ctx, texIds[u], texTypes[u]);
            id<MTLSamplerState> samp = ctx->samplers[0];
            auto tit = ctx->glTextures.find(texIds[u]);
            if (tit != ctx->glTextures.end()) {
                tit->second.everUsed = true;
                bool allowLinear = tit->second.linear && !tit->second.isInteger;
                samp = glGetOrCreateSampler(ctx, allowLinear, tit->second.clampS, tit->second.clampT, tit->second.clampR, tit->second.mipmapped);
            } else if (texIds[u] > 0) {
                MetalTex *mt = getTextureFast(ctx, texIds[u]);
                if (mt != nullptr) {
                    int sIdx = (mt->linearFilter ? 1 : 0) | (mt->clampEdge ? 2 : 0) | (mt->mipmapped ? 4 : 0);
                    samp = ctx->samplers[sIdx];
                }
            }
            [enc setVertexTexture:tex atIndex:static_cast<NSUInteger>(u)];
            [enc setVertexSamplerState:samp atIndex:static_cast<NSUInteger>(u)];
            if (rasterizerDiscard == 0) {
                [enc setFragmentTexture:tex atIndex:static_cast<NSUInteger>(u)];
                [enc setFragmentSamplerState:samp atIndex:static_cast<NSUInteger>(u)];
            }
        }

        // Bind texture buffers / SSBOs at buffer indices 16..27
        jint tboIds[12] = {0};
        jlong tboOffs[12] = {0};
        if (tboBufIdsArr != nullptr) {
            jsize n = std::min<jsize>(12, env->GetArrayLength(tboBufIdsArr));
            env->GetIntArrayRegion(tboBufIdsArr, 0, n, tboIds);
        }
        if (tboOffsetsArr != nullptr) {
            jsize n = std::min<jsize>(12, env->GetArrayLength(tboOffsetsArr));
            env->GetLongArrayRegion(tboOffsetsArr, 0, n, tboOffs);
        }
        for (int b = 0; b < 12; ++b) {
            id<MTLBuffer> buf = ctx->fallbackZeroBuf;
            NSUInteger off = 0;
            if (tboIds[b] > 0) {
                auto bit = ctx->glBuffers.find(tboIds[b]);
                if (bit != ctx->glBuffers.end() && bit->second.buffer != nil && static_cast<size_t>(std::max<jlong>(0, tboOffs[b])) < bit->second.size) {
                    buf = bit->second.buffer;
                    off = static_cast<NSUInteger>(std::max<jlong>(0, tboOffs[b]));
                    bit->second.lastUseFrame = ctx->frameIndex;
                }
            }
            [enc setVertexBuffer:buf offset:off atIndex:static_cast<NSUInteger>(16 + b)];
            if (rasterizerDiscard == 0) [enc setFragmentBuffer:buf offset:off atIndex:static_cast<NSUInteger>(16 + b)];
        }

        // Bind Transform Feedback output buffers (slots 28, 12, 13, 14), original vertex IDs (15), & GlTfMeta (29)
        // tfActive == 1: TF active with at least one bound output buffer
        // tfActive == 2: shader declares TF varyings but no TF output buffer is bound (guard all slots with fallbackZeroBuf)
        if (tfActive == 1) {
            static const NSUInteger kTfSlots[4] = {28, 12, 13, 14};
            jint tfBufIds[4] = {0, 0, 0, 0};
            jlong tfOffs[4] = {0, 0, 0, 0};
            jint tfStrides[4] = {0, 0, 0, 0};
            if (tfBufIdsArr != nullptr) {
                jsize n = std::min<jsize>(4, env->GetArrayLength(tfBufIdsArr));
                env->GetIntArrayRegion(tfBufIdsArr, 0, n, tfBufIds);
            }
            if (tfBufOffsetsArr != nullptr) {
                jsize n = std::min<jsize>(4, env->GetArrayLength(tfBufOffsetsArr));
                env->GetLongArrayRegion(tfBufOffsetsArr, 0, n, tfOffs);
            }
            if (tfStridesArr != nullptr) {
                jsize n = std::min<jsize>(4, env->GetArrayLength(tfStridesArr));
                env->GetIntArrayRegion(tfStridesArr, 0, n, tfStrides);
            }
            int tfBindCount = (tfSeparate != 0) ? 4 : 1;
            GlTfMeta meta{};
            meta.baseVertex = deindexForTf ? 0u : static_cast<uint32_t>(std::max(0, firstOrBaseVertex));
            uint32_t boundCount = 0;
            for (int ti = 0; ti < tfBindCount; ++ti) {
                bool bound = false;
                if (tfBufIds[ti] > 0) {
                    auto tfit = ctx->glBuffers.find(tfBufIds[ti]);
                    if (tfit != ctx->glBuffers.end() && tfit->second.buffer != nil) {
                        NSUInteger tfOff = static_cast<NSUInteger>(std::max<jlong>(0, tfOffs[ti]));
                        int strideB = tfStrides[ti];
                        uint32_t maxVerts = (strideB > 0 && tfit->second.size > tfOff)
                            ? static_cast<uint32_t>((tfit->second.size - tfOff) / static_cast<size_t>(strideB))
                            : 0u;
                        meta.outOffsetFloats[ti] = 0u;
                        meta.maxVerts[ti] = maxVerts;
                        meta.strideFloats[ti] = static_cast<uint32_t>(std::max(0, strideB / 4));
                        [enc setVertexBuffer:tfit->second.buffer offset:tfOff atIndex:kTfSlots[ti]];
                        tfit->second.gpuDirty = true;
                        tfit->second.lastUseFrame = ctx->frameIndex;
                        ctx->glAnyGpuWritePending = true;
                        boundCount++;
                        bound = true;
                    }
                }
                if (!bound) {
                    [enc setVertexBuffer:ctx->fallbackZeroBuf offset:0 atIndex:kTfSlots[ti]];
                }
            }
            meta.bufCount = boundCount;
            if (deindexForTf && !tfEmissionIndices.empty()) {
                NSUInteger vidOff = 0;
                id<MTLBuffer> vidBuf = allocStagingBytes(ctx, tfEmissionIndices.data(), tfEmissionIndices.size() * sizeof(uint32_t), 4, &vidOff);
                if (vidBuf != nil) {
                    [enc setVertexBuffer:vidBuf offset:vidOff atIndex:15];
                    meta.useOrigVid = 1u;
                } else {
                    [enc setVertexBuffer:ctx->fallbackZeroBuf offset:0 atIndex:15];
                    meta.useOrigVid = 0u;
                }
            } else {
                [enc setVertexBuffer:ctx->fallbackZeroBuf offset:0 atIndex:15];
                meta.useOrigVid = 0u;
            }
            [enc setVertexBytes:&meta length:sizeof(meta) atIndex:29];
        } else if (tfActive == 2) {
            static const NSUInteger kTfSlots[4] = {28, 12, 13, 14};
            GlTfMeta meta{};
            for (int ti = 0; ti < 4; ++ti) {
                [enc setVertexBuffer:ctx->fallbackZeroBuf offset:0 atIndex:kTfSlots[ti]];
            }
            [enc setVertexBuffer:ctx->fallbackZeroBuf offset:0 atIndex:15];
            [enc setVertexBytes:&meta length:sizeof(meta) atIndex:29];
        }

        // Issue draw call
        if (deindexForTf) {
            if (!tfEmissionIndices.empty()) {
                [enc drawPrimitives:pt
                        vertexStart:0
                        vertexCount:static_cast<NSUInteger>(tfEmissionIndices.size())
                      instanceCount:static_cast<NSUInteger>(instanceCount)
                       baseInstance:0];
            }
        } else if (hasIndexBuf) {
            ctx->glBuffers[indexBufId].lastUseFrame = ctx->frameIndex;
            id<MTLBuffer> ibo = ctx->glBuffers[indexBufId].buffer;
            size_t iboSize = ctx->glBuffers[indexBufId].size;
            NSUInteger iboOff = static_cast<NSUInteger>(std::max<jlong>(0, indexByteOffset));
            if (glMode == 0x0007 /*GL_QUADS*/ && count >= 4 && ctx->sharedQuadIbo != nil) {
                [enc drawIndexedPrimitives:MTLPrimitiveTypeTriangle
                                indexCount:static_cast<NSUInteger>((count / 4) * 6)
                                 indexType:MTLIndexTypeUInt32
                               indexBuffer:ctx->sharedQuadIbo
                         indexBufferOffset:0
                             instanceCount:static_cast<NSUInteger>(instanceCount)
                                baseVertex:static_cast<NSInteger>(firstOrBaseVertex)
                              baseInstance:0];
            } else if (indexType == 1 /*GL_UNSIGNED_BYTE*/) {
                size_t avail = (iboOff < iboSize) ? (iboSize - iboOff) : 0;
                size_t nIdx = std::min(static_cast<size_t>(count), avail);
                std::vector<uint16_t> widened(nIdx);
                const uint8_t *src = static_cast<const uint8_t *>([ibo contents]) + iboOff;
                for (size_t i = 0; i < nIdx; ++i) widened[i] = src[i];
                NSUInteger wOff = 0;
                id<MTLBuffer> wBuf = allocStagingBytes(ctx, widened.data(), nIdx * sizeof(uint16_t), 4, &wOff);
                if (wBuf != nil && nIdx > 0) {
                    [enc drawIndexedPrimitives:pt
                                    indexCount:static_cast<NSUInteger>(nIdx)
                                     indexType:MTLIndexTypeUInt16
                                   indexBuffer:wBuf
                             indexBufferOffset:wOff
                                 instanceCount:static_cast<NSUInteger>(instanceCount)
                                    baseVertex:static_cast<NSInteger>(firstOrBaseVertex)
                                  baseInstance:0];
                }
            } else {
                MTLIndexType mt = (indexType == 4) ? MTLIndexTypeUInt32 : MTLIndexTypeUInt16;
                [enc drawIndexedPrimitives:pt
                                indexCount:static_cast<NSUInteger>(count)
                                 indexType:mt
                               indexBuffer:ibo
                         indexBufferOffset:iboOff
                             instanceCount:static_cast<NSUInteger>(instanceCount)
                                baseVertex:static_cast<NSInteger>(firstOrBaseVertex)
                              baseInstance:0];
            }
        } else if (glMode == 0x0007 /*GL_QUADS*/ && count >= 4 && ctx->sharedQuadIbo != nil) {
            [enc drawIndexedPrimitives:MTLPrimitiveTypeTriangle
                            indexCount:static_cast<NSUInteger>((count / 4) * 6)
                             indexType:MTLIndexTypeUInt32
                           indexBuffer:ctx->sharedQuadIbo
                     indexBufferOffset:0
                         instanceCount:static_cast<NSUInteger>(instanceCount)
                            baseVertex:static_cast<NSInteger>(firstOrBaseVertex)
                          baseInstance:0];
        } else if (glMode == 0x0006 /*GL_TRIANGLE_FAN*/ && count >= 3) {
            int tris = count - 2;
            std::vector<uint32_t> fan(static_cast<size_t>(tris) * 3);
            for (int i = 0; i < tris; ++i) {
                fan[i * 3 + 0] = static_cast<uint32_t>(firstOrBaseVertex);
                fan[i * 3 + 1] = static_cast<uint32_t>(firstOrBaseVertex + i + 1);
                fan[i * 3 + 2] = static_cast<uint32_t>(firstOrBaseVertex + i + 2);
            }
            NSUInteger fOff = 0;
            id<MTLBuffer> fBuf = allocStagingBytes(ctx, fan.data(), fan.size() * sizeof(uint32_t), 4, &fOff);
            if (fBuf != nil) {
                [enc drawIndexedPrimitives:MTLPrimitiveTypeTriangle
                                indexCount:static_cast<NSUInteger>(tris * 3)
                                 indexType:MTLIndexTypeUInt32
                               indexBuffer:fBuf
                         indexBufferOffset:fOff
                             instanceCount:static_cast<NSUInteger>(instanceCount)
                                baseVertex:0
                              baseInstance:0];
            }
        } else {
            [enc drawPrimitives:pt
                    vertexStart:static_cast<NSUInteger>(std::max(0, firstOrBaseVertex))
                    vertexCount:static_cast<NSUInteger>(count)
                  instanceCount:static_cast<NSUInteger>(instanceCount)
                   baseInstance:0];
        }

        // Close the render encoder so the next ensureEncoder cleanly restores viewport, scissor, and all cached state
        if (useCustomFbo) {
            [enc endEncoding];
        } else {
            endActiveEncoder(ctx);
        }
        ctx->diagDrawImmediate++;
        return JNI_TRUE;
    }
}

JNIEXPORT jboolean JNICALL Java_com_metalmc_nativebridge_MetalNative_glDispatchComputeGeneric(
    JNIEnv *env, jclass, jlong ptr, jint progId, jint gx, jint gy, jint gz,
    jint lx, jint ly, jint lz,
    jlong uniformPtr, jint uniformLen,
    jintArray texIdsArr, jintArray texTypesArr,
    jintArray tboBufIdsArr, jlongArray tboOffsetsArr
) {
    if (!ptr || progId <= 0 || gx <= 0 || gy <= 0 || gz <= 0) return JNI_FALSE;
    @autoreleasepool {
        auto *ctx = reinterpret_cast<MetalContext *>(ptr);
        auto pit = ctx->dynamicPrograms.find(progId);
        if (pit == ctx->dynamicPrograms.end() || pit->second.computePso == nil) return JNI_FALSE;
        glEnsureFallbacks(ctx);
        endActiveEncoder(ctx);
        endActiveBlitEncoder(ctx);
        flushPendingBlits(ctx);
        if (ctx->commandBuffer == nil) return JNI_FALSE;
        id<MTLComputeCommandEncoder> ce = [ctx->commandBuffer computeCommandEncoder];
        if (!ce) return JNI_FALSE;
        [ce setComputePipelineState:pit->second.computePso];
        if (uniformPtr != 0 && uniformLen > 0) {
            NSUInteger uOff = 0;
            id<MTLBuffer> uBuf = allocStagingBytes(ctx, reinterpret_cast<const void *>(uniformPtr), static_cast<size_t>(uniformLen), 256, &uOff);
            if (uBuf != nil) [ce setBuffer:uBuf offset:uOff atIndex:8];
        }
        jint texIds[16] = {0}, texTypes[16] = {0};
        if (texIdsArr) env->GetIntArrayRegion(texIdsArr, 0, std::min<jsize>(16, env->GetArrayLength(texIdsArr)), texIds);
        if (texTypesArr) env->GetIntArrayRegion(texTypesArr, 0, std::min<jsize>(16, env->GetArrayLength(texTypesArr)), texTypes);
        for (int u = 0; u < 16; ++u) {
            auto tit = ctx->glTextures.find(texIds[u]);
            if (tit != ctx->glTextures.end()) tit->second.everUsed = true;
            [ce setTexture:glResolveTextureForUnit(ctx, texIds[u], texTypes[u]) atIndex:static_cast<NSUInteger>(u)];
        }
        jint tboIds[12] = {0}; jlong tboOffs[12] = {0};
        if (tboBufIdsArr) env->GetIntArrayRegion(tboBufIdsArr, 0, std::min<jsize>(12, env->GetArrayLength(tboBufIdsArr)), tboIds);
        if (tboOffsetsArr) env->GetLongArrayRegion(tboOffsetsArr, 0, std::min<jsize>(12, env->GetArrayLength(tboOffsetsArr)), tboOffs);
        for (int b = 0; b < 12; ++b) {
            id<MTLBuffer> buf = ctx->fallbackZeroBuf;
            NSUInteger off = 0;
            if (tboIds[b] > 0) {
                auto bit = ctx->glBuffers.find(tboIds[b]);
                if (bit != ctx->glBuffers.end() && bit->second.buffer != nil) {
                    buf = bit->second.buffer;
                    off = static_cast<NSUInteger>(std::max<jlong>(0, tboOffs[b]));
                    bit->second.gpuDirty = true;
                    ctx->glAnyGpuWritePending = true;
                }
            }
            [ce setBuffer:buf offset:off atIndex:static_cast<NSUInteger>(16 + b)];
        }
        NSUInteger maxTg = [pit->second.computePso maxTotalThreadsPerThreadgroup];
        NSUInteger tx = static_cast<NSUInteger>(std::max(1, lx));
        NSUInteger ty = static_cast<NSUInteger>(std::max(1, ly));
        NSUInteger tz = static_cast<NSUInteger>(std::max(1, lz));
        if (tx * ty * tz > maxTg) {
            tx = std::min<NSUInteger>(tx, maxTg);
            ty = 1;
            tz = 1;
        }
        [ce dispatchThreadgroups:MTLSizeMake(static_cast<NSUInteger>(gx), static_cast<NSUInteger>(gy), static_cast<NSUInteger>(gz))
           threadsPerThreadgroup:MTLSizeMake(tx, ty, tz)];
        [ce endEncoding];
        return JNI_TRUE;
    }
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_setPresentPacing(
    JNIEnv *, jclass, jlong ptr, jboolean enabled
) {
    if (!ptr) return;
    reinterpret_cast<MetalContext *>(ptr)->presentPacingEnabled = (enabled == JNI_TRUE);
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_setBufferRenaming(
    JNIEnv *, jclass, jlong ptr, jboolean enabled
) {
    if (!ptr) return;
    reinterpret_cast<MetalContext *>(ptr)->bufferRenamingEnabled = (enabled == JNI_TRUE);
}

JNIEXPORT void JNICALL Java_com_metalmc_nativebridge_MetalNative_setPostFxConfig(
    JNIEnv *, jclass, jlong ptr, jboolean fsrEnabled, jfloat casSharpness, jboolean subtleEnhancements
) {
    if (!ptr) return;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    ctx->postFxFsrEnabled = (fsrEnabled == JNI_TRUE);
    ctx->postFxCasSharpness = std::clamp(static_cast<float>(casSharpness), 0.0f, 1.0f);
    ctx->postFxSubtleEnhancements = (subtleEnhancements == JNI_TRUE);
}

JNIEXPORT jstring JNICALL Java_com_metalmc_nativebridge_MetalNative_getDepthStencilFormatName(
    JNIEnv *env, jclass, jlong ptr
) {
    if (!ptr) return env->NewStringUTF("D32S8");
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    return env->NewStringUTF(ctx->depthStencilFormat == MTLPixelFormatDepth24Unorm_Stencil8 ? "D24S8" : "D32S8");
}

JNIEXPORT jdouble JNICALL Java_com_metalmc_nativebridge_MetalNative_getRefreshRateHz(
    JNIEnv *, jclass, jlong ptr
) {
    if (!ptr) return 60.0;
    auto *ctx = reinterpret_cast<MetalContext *>(ptr);
    return ctx->refreshPeriodSec > 0.001 ? (1.0 / ctx->refreshPeriodSec) : 60.0;
}

} // extern "C"
