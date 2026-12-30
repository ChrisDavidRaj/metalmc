package com.metalmc.mixin;

import com.metalmc.MetalMCMod;
import com.metalmc.nativebridge.MetalNative;
import com.metalmc.render.MRenderSystem;
import com.mojang.blaze3d.platform.GlStateManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.List;

@Mixin(GlStateManager.class)
public final class GlStateManagerMixin {
    @Unique private static int metalmc$readFboId = 0;
    @Unique private static boolean metalmc$scissorEnabled = false;
    @Unique private static int metalmc$scissorX = 0;
    @Unique private static int metalmc$scissorY = 0;
    @Unique private static int metalmc$scissorW = 16384;
    @Unique private static int metalmc$scissorH = 16384;
    @Unique private static int metalmc$unpackRowLength = 0;
    @Unique private static int metalmc$unpackSkipRows = 0;
    @Unique private static int metalmc$unpackSkipPixels = 0;
    @Unique private static final java.util.Set<String> metalmc$ignoredUseProgKeys = java.util.concurrent.ConcurrentHashMap.newKeySet();

    // --- Scissor ---
    @Inject(method = "_disableScissorTest", at = @At("HEAD"), cancellable = true)
    private static void metalmc$disableScissor(CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        metalmc$scissorEnabled = false;
        com.metalmc.integration.opengl.GlMetalBackend.setCap(0x0C11, false);
        MRenderSystem.diagRecordScissor(false, metalmc$scissorX, metalmc$scissorY, metalmc$scissorW, metalmc$scissorH);
        long ctx = MRenderSystem.ctx();
        if (ctx != 0L) {
            com.metalmc.render.MCommandEncoder.recordScissor(ctx, false, metalmc$scissorX, metalmc$scissorY, metalmc$scissorW, metalmc$scissorH);
        }
        ci.cancel();
    }

    @Inject(method = "_enableScissorTest", at = @At("HEAD"), cancellable = true)
    private static void metalmc$enableScissor(CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        metalmc$scissorEnabled = true;
        com.metalmc.integration.opengl.GlMetalBackend.setCap(0x0C11, true);
        MRenderSystem.diagRecordScissor(true, metalmc$scissorX, metalmc$scissorY, metalmc$scissorW, metalmc$scissorH);
        long ctx = MRenderSystem.ctx();
        if (ctx != 0L) {
            com.metalmc.render.MCommandEncoder.recordScissor(ctx, true, metalmc$scissorX, metalmc$scissorY, metalmc$scissorW, metalmc$scissorH);
        }
        ci.cancel();
    }

    @Inject(method = "_scissorBox", at = @At("HEAD"), cancellable = true)
    private static void metalmc$scissorBox(int x, int y, int w, int h, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        metalmc$scissorX = x;
        metalmc$scissorY = y;
        metalmc$scissorW = w;
        metalmc$scissorH = h;
        com.metalmc.integration.opengl.GlMetalBackend.scissor(x, y, w, h);
        MRenderSystem.diagRecordScissor(metalmc$scissorEnabled, x, y, w, h);
        long ctx = MRenderSystem.ctx();
        if (ctx != 0L) {
            com.metalmc.render.MCommandEncoder.recordScissor(ctx, metalmc$scissorEnabled, x, y, w, h);
        }
        ci.cancel();
    }

    // --- Depth ---
    @Inject(method = "_disableDepthTest", at = @At("HEAD"), cancellable = true)
    private static void metalmc$disableDepth(CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            com.metalmc.render.MRenderSystem.setDepthTest(false);
            com.metalmc.integration.opengl.GlMetalBackend.setCap(0x0B71, false);
            ci.cancel();
        }
    }

    @Inject(method = "_enableDepthTest", at = @At("HEAD"), cancellable = true)
    private static void metalmc$enableDepth(CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            com.metalmc.render.MRenderSystem.setDepthTest(true);
            com.metalmc.integration.opengl.GlMetalBackend.setCap(0x0B71, true);
            ci.cancel();
        }
    }

    @Inject(method = "_depthFunc", at = @At("HEAD"), cancellable = true)
    private static void metalmc$depthFunc(int func, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            com.metalmc.render.MRenderSystem.setDepthFunc(com.metalmc.render.MRenderSystem.glCompareToMetal(func));
            com.metalmc.integration.opengl.GlMetalBackend.depthFunc(func);
            ci.cancel();
        }
    }

    @Inject(method = "_depthMask", at = @At("HEAD"), cancellable = true)
    private static void metalmc$depthMask(boolean flag, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            com.metalmc.render.MRenderSystem.setDepthWrite(flag);
            com.metalmc.integration.opengl.GlMetalBackend.depthMask(flag);
            ci.cancel();
        }
    }

    // --- Blend ---
    @Inject(method = "_disableBlend", at = @At("HEAD"), cancellable = true)
    private static void metalmc$disableBlend(CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            com.metalmc.render.MRenderSystem.setBlendEnabled(false);
            com.metalmc.integration.opengl.GlMetalBackend.setCap(0x0BE2, false);
            ci.cancel();
        }
    }

    @Inject(method = "_enableBlend", at = @At("HEAD"), cancellable = true)
    private static void metalmc$enableBlend(CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            com.metalmc.render.MRenderSystem.setBlendEnabled(true);
            com.metalmc.integration.opengl.GlMetalBackend.setCap(0x0BE2, true);
            ci.cancel();
        }
    }

    @Inject(method = "_blendFunc", at = @At("HEAD"), cancellable = true)
    private static void metalmc$blendFunc(int src, int dst, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            int s = com.metalmc.render.MRenderSystem.glBlendToMetal(src);
            int d = com.metalmc.render.MRenderSystem.glBlendToMetal(dst);
            com.metalmc.render.MRenderSystem.setBlendFuncSeparate(s, d, s, d);
            com.metalmc.integration.opengl.GlMetalBackend.blendFunc(src, dst);
            ci.cancel();
        }
    }

    @Inject(method = "_blendFuncSeparate", at = @At("HEAD"), cancellable = true)
    private static void metalmc$blendFuncSep(int srcRgb, int dstRgb, int srcAlpha, int dstAlpha, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            com.metalmc.render.MRenderSystem.setBlendFuncSeparate(
                com.metalmc.render.MRenderSystem.glBlendToMetal(srcRgb),
                com.metalmc.render.MRenderSystem.glBlendToMetal(dstRgb),
                com.metalmc.render.MRenderSystem.glBlendToMetal(srcAlpha),
                com.metalmc.render.MRenderSystem.glBlendToMetal(dstAlpha)
            );
            com.metalmc.integration.opengl.GlMetalBackend.blendFuncSeparate(srcRgb, dstRgb, srcAlpha, dstAlpha);
            ci.cancel();
        }
    }

    @Inject(method = "_blendEquation", at = @At("HEAD"), cancellable = true)
    private static void metalmc$blendEq(int mode, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            com.metalmc.render.MRenderSystem.setBlendOp(com.metalmc.render.MRenderSystem.glBlendOpToMetal(mode));
            com.metalmc.integration.opengl.GlMetalBackend.blendEquation(mode);
            ci.cancel();
        }
    }

    // --- Cull / ColorMask / Misc State ---
    @Inject(method = "_enableCull", at = @At("HEAD"), cancellable = true)
    private static void metalmc$enableCull(CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            com.metalmc.render.MRenderSystem.setCullEnabled(true);
            com.metalmc.integration.opengl.GlMetalBackend.setCap(0x0B44, true);
            ci.cancel();
        }
    }

    @Inject(method = "_disableCull", at = @At("HEAD"), cancellable = true)
    private static void metalmc$disableCull(CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            com.metalmc.render.MRenderSystem.setCullEnabled(false);
            com.metalmc.integration.opengl.GlMetalBackend.setCap(0x0B44, false);
            ci.cancel();
        }
    }

    @Inject(method = "_colorMask", at = @At("HEAD"), cancellable = true)
    private static void metalmc$colorMask(boolean r, boolean g, boolean b, boolean a, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            com.metalmc.render.MRenderSystem.setColorMask(r, g, b, a);
            com.metalmc.integration.opengl.GlMetalBackend.colorMask(r, g, b, a);
            ci.cancel();
        }
    }

    @Inject(method = "_polygonMode", at = @At("HEAD"), cancellable = true)
    private static void metalmc$polyMode(int face, int mode, CallbackInfo ci) { if (MetalMCMod.isMacOS()) ci.cancel(); }

    @Inject(method = "_enablePolygonOffset", at = @At("HEAD"), cancellable = true)
    private static void metalmc$enablePolyOff(CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            com.metalmc.render.MRenderSystem.setPolygonOffsetEnabled(true);
            com.metalmc.integration.opengl.GlMetalBackend.setCap(0x8037, true);
            ci.cancel();
        }
    }

    @Inject(method = "_disablePolygonOffset", at = @At("HEAD"), cancellable = true)
    private static void metalmc$disablePolyOff(CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            com.metalmc.render.MRenderSystem.setPolygonOffsetEnabled(false);
            com.metalmc.integration.opengl.GlMetalBackend.setCap(0x8037, false);
            ci.cancel();
        }
    }

    @Inject(method = "_polygonOffset", at = @At("HEAD"), cancellable = true)
    private static void metalmc$polyOff(float factor, float units, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            com.metalmc.render.MRenderSystem.setPolygonOffsetValues(factor, units);
            com.metalmc.integration.opengl.GlMetalBackend.polygonOffset(factor, units);
            ci.cancel();
        }
    }

    @Inject(method = "_enableColorLogicOp", at = @At("HEAD"), cancellable = true)
    private static void metalmc$enableLogicOp(CallbackInfo ci) { if (MetalMCMod.isMacOS()) ci.cancel(); }

    @Inject(method = "_disableColorLogicOp", at = @At("HEAD"), cancellable = true)
    private static void metalmc$disableLogicOp(CallbackInfo ci) { if (MetalMCMod.isMacOS()) ci.cancel(); }

    @Inject(method = "_logicOp", at = @At("HEAD"), cancellable = true)
    private static void metalmc$logicOp(int op, CallbackInfo ci) { if (MetalMCMod.isMacOS()) ci.cancel(); }

    @Inject(method = "_stencilFunc", at = @At("HEAD"), cancellable = true)
    private static void metalmc$stencilFunc(int func, int ref, int mask, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            com.metalmc.integration.opengl.GlMetalBackend.stencilFunc(func, ref, mask);
            ci.cancel();
        }
    }

    @Inject(method = "_stencilMask", at = @At("HEAD"), cancellable = true)
    private static void metalmc$stencilMask(int mask, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            com.metalmc.integration.opengl.GlMetalBackend.stencilMask(mask);
            ci.cancel();
        }
    }

    @Inject(method = "_stencilOp", at = @At("HEAD"), cancellable = true)
    private static void metalmc$stencilOp(int sfail, int dpfail, int dppass, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            com.metalmc.integration.opengl.GlMetalBackend.stencilOp(sfail, dpfail, dppass);
            ci.cancel();
        }
    }

    // --- Viewport & Clear ---
    @Inject(method = "_viewport", at = @At("HEAD"), cancellable = true)
    private static void metalmc$viewport(int x, int y, int w, int h, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        com.metalmc.integration.opengl.GlMetalBackend.viewport(x, y, w, h);
        MRenderSystem.diagRecordViewport(x, y, w, h);
        long ctx = MRenderSystem.ctx();
        if (ctx != 0L) {
            com.metalmc.render.MCommandEncoder.recordViewport(ctx, x, y, w, h);
        }
        ci.cancel();
    }

    @Inject(method = "_clearColor", at = @At("HEAD"), cancellable = true)
    private static void metalmc$clearColor(float r, float g, float b, float a, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            MRenderSystem.setClearColor(r, g, b, a);
            com.metalmc.integration.opengl.GlMetalBackend.clearColor(r, g, b, a);
            ci.cancel();
        }
    }

    @Inject(method = "_clearDepth", at = @At("HEAD"), cancellable = true)
    private static void metalmc$clearDepth(double depth, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            MRenderSystem.setClearDepth(depth);
            com.metalmc.integration.opengl.GlMetalBackend.clearDepth(depth);
            ci.cancel();
        }
    }

    @Inject(method = "_clearStencil", at = @At("HEAD"), cancellable = true)
    private static void metalmc$clearStencil(int s, CallbackInfo ci) { if (MetalMCMod.isMacOS()) ci.cancel(); }

    @Inject(method = "_clear", at = @At("HEAD"), cancellable = true)
    private static void metalmc$clear(int mask, boolean checkError, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        long ctx = MRenderSystem.ctx();
        if (ctx != 0L) {
            com.metalmc.render.MCommandEncoder.flush(ctx);
            int mMask = com.metalmc.render.MClearMask.fromGlMask(mask);
            int fboId = MRenderSystem.getBoundFboId();
            MRenderSystem.diagLogClear("GSM", fboId, mMask,
                MRenderSystem.getClearR(), MRenderSystem.getClearG(), MRenderSystem.getClearB(), MRenderSystem.getClearA(),
                MRenderSystem.getClearDepth());
            MetalNative.clearRenderTarget(ctx, fboId,
                MRenderSystem.getClearR(), MRenderSystem.getClearG(), MRenderSystem.getClearB(), MRenderSystem.getClearA(),
                MRenderSystem.getClearDepth(), mMask);
        }
        ci.cancel();
    }

    // --- Textures ---
    @Inject(method = "_activeTexture", at = @At("HEAD"), cancellable = true)
    private static void metalmc$activeTex(int texture, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        int unit = (texture >= 33984) ? (texture - 33984) : texture;
        com.metalmc.texture.MTextureSelector.setActiveUnit(unit);
        com.metalmc.integration.opengl.GlMetalBackend.activeTextureUnit(unit);
        ci.cancel();
    }

    @Inject(method = "glActiveTexture", at = @At("HEAD"), cancellable = true)
    private static void metalmc$glActiveTex(int texture, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        int unit = (texture >= 33984) ? (texture - 33984) : texture;
        com.metalmc.texture.MTextureSelector.setActiveUnit(unit);
        com.metalmc.integration.opengl.GlMetalBackend.activeTextureUnit(unit);
        ci.cancel();
    }

    @Inject(method = "_getActiveTexture", at = @At("HEAD"), cancellable = true)
    private static void metalmc$getActiveTex(CallbackInfoReturnable<Integer> cir) {
        if (MetalMCMod.isMacOS()) cir.setReturnValue(33984 + com.metalmc.texture.MTextureSelector.getActiveUnit());
    }

    @Inject(method = "_genTexture", at = @At("HEAD"), cancellable = true)
    private static void metalmc$genTex(CallbackInfoReturnable<Integer> cir) {
        if (!MetalMCMod.isMacOS()) return;
        long ctx = com.metalmc.render.MRenderSystem.ctx();
        if (ctx != 0L) cir.setReturnValue(MetalNative.createTexture2D(ctx, 1, 1, 1, 0));
    }

    @Inject(method = "_genTextures", at = @At("HEAD"), cancellable = true)
    private static void metalmc$genTexs(int[] textures, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        long ctx = com.metalmc.render.MRenderSystem.ctx();
        if (ctx != 0L) {
            for (int i = 0; i < textures.length; i++) textures[i] = MetalNative.createTexture2D(ctx, 1, 1, 1, 0);
        }
        ci.cancel();
    }

    @Inject(method = "_deleteTexture", at = @At("HEAD"), cancellable = true)
    private static void metalmc$delTex(int tex, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        if (tex > 0) {
            com.metalmc.texture.MTextureManager.unregister(tex);
            com.metalmc.integration.opengl.GlMetalBackend.clearBoundTexture2D(tex);
            long ctx = com.metalmc.render.MRenderSystem.ctx();
            if (ctx != 0L) {
                com.metalmc.render.MCommandEncoder.flush(ctx);
                MetalNative.destroyTexture(ctx, tex);
            }
        }
        ci.cancel();
    }

    @Inject(method = "_deleteTextures", at = @At("HEAD"), cancellable = true)
    private static void metalmc$delTexs(int[] textures, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        long ctx = com.metalmc.render.MRenderSystem.ctx();
        if (ctx != 0L && textures != null && textures.length > 0) {
            com.metalmc.render.MCommandEncoder.flush(ctx);
        }
        for (int t : textures) {
            if (t > 0) {
                com.metalmc.texture.MTextureManager.unregister(t);
                com.metalmc.integration.opengl.GlMetalBackend.clearBoundTexture2D(t);
                if (ctx != 0L) MetalNative.destroyTexture(ctx, t);
            }
        }
        ci.cancel();
    }

    @Inject(method = "_bindTexture", at = @At("HEAD"), cancellable = true)
    private static void metalmc$bindTex(int tex, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        int unit = com.metalmc.texture.MTextureSelector.getActiveUnit();
        com.metalmc.texture.MTextureSelector.bindId(unit, tex);
        com.metalmc.integration.opengl.GlMetalBackend.setBoundTexture2D(unit, tex);
        ci.cancel();
    }

    @Inject(method = "_texParameter(III)V", at = @At("HEAD"), cancellable = true)
    private static void metalmc$texParamI(int target, int pname, int param, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        long ctx = com.metalmc.render.MRenderSystem.ctx();
        int tex = com.metalmc.texture.MTextureSelector.getBoundId(com.metalmc.texture.MTextureSelector.getActiveUnit());
        if (ctx != 0L && tex > 0) {
            com.metalmc.texture.MTexture mt = com.metalmc.texture.MTextureManager.getOrCreate(tex);
            if (pname == 10240 || pname == 10241) {
                boolean linear = (param == 9729 || param == 9985 || param == 9987);
                boolean mip = (pname == 10241) ? (param >= 9984 && param <= 9987) : mt.mipmapped();
                mt.setFilter(ctx, linear, mip);
            } else if (pname == 10242 || pname == 10243) {
                mt.setClamp(ctx, param == 33071);
            }
        }
        ci.cancel();
    }

    @Inject(method = "_texParameter(IIF)V", at = @At("HEAD"), cancellable = true)
    private static void metalmc$texParamF(int target, int pname, float param, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) ci.cancel();
    }

    @Inject(method = "_getTexLevelParameter", at = @At("HEAD"), cancellable = true)
    private static void metalmc$getTexLevelParam(int target, int level, int pname, CallbackInfoReturnable<Integer> cir) {
        if (MetalMCMod.isMacOS()) cir.setReturnValue(0);
    }

    @Inject(method = "_pixelStore", at = @At("HEAD"), cancellable = true)
    private static void metalmc$pixelStore(int pname, int param, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        switch (pname) {
            case 0x0CF2 -> metalmc$unpackRowLength = Math.max(0, param);
            case 0x0CF3 -> metalmc$unpackSkipRows = Math.max(0, param);
            case 0x0CF4 -> metalmc$unpackSkipPixels = Math.max(0, param);
            default -> {}
        }
        ci.cancel();
    }

    @Inject(method = "_texImage2D", at = @At("HEAD"), cancellable = true)
    private static void metalmc$texImage2D(int target, int level, int internalFormat, int width, int height, int border, int format, int type, IntBuffer pixels, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        long ctx = com.metalmc.render.MRenderSystem.ctx();
        int texId = com.metalmc.texture.MTextureSelector.getBoundId(com.metalmc.texture.MTextureSelector.getActiveUnit());
        if (ctx != 0L && texId > 0 && width > 0 && height > 0) {
            com.metalmc.render.MCommandEncoder.flush(ctx);
            if (level == 0) {
                int fmt = (format == 0x1903 /*GL_RED*/) ? 1 : 0;
                int storage = com.metalmc.texture.MTextureManager.getStorageMode(texId);
                MetalNative.prepareTexture2D(ctx, texId, width, height, 1, fmt, storage);
            }
            if (pixels != null) {
                int comps = (format == 0x1903 || format == 0x1906 || format == 0x1909) ? 1 : (format == 0x1907 ? 3 : 4);
                int stridePix = (metalmc$unpackRowLength > 0) ? metalmc$unpackRowLength : width;
                int rem = pixels.remaining();
                ByteBuffer direct = org.lwjgl.system.MemoryUtil.memAlloc(rem * 4);
                try {
                    int pos = pixels.position();
                    direct.order(java.nio.ByteOrder.nativeOrder()).asIntBuffer().put(pixels);
                    pixels.position(pos);
                    MetalNative.uploadTextureRegion(
                        ctx, texId, level, 0, 0, width, height,
                        stridePix, metalmc$unpackSkipPixels, metalmc$unpackSkipRows,
                        org.lwjgl.system.MemoryUtil.memAddress(direct), comps
                    );
                } finally {
                    org.lwjgl.system.MemoryUtil.memFree(direct);
                }
            }
        }
        ci.cancel();
    }

    @Inject(method = "_texSubImage2D", at = @At("HEAD"), cancellable = true)
    private static void metalmc$texSubImage2D(int target, int level, int xOffset, int yOffset, int width, int height, int format, int type, long pixels, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        long ctx = com.metalmc.render.MRenderSystem.ctx();
        int texId = com.metalmc.texture.MTextureSelector.getBoundId(com.metalmc.texture.MTextureSelector.getActiveUnit());
        if (ctx != 0L && texId > 0 && pixels != 0L) {
            com.metalmc.render.MCommandEncoder.flush(ctx);
            int comps = (format == 0x1903 || format == 0x1906 || format == 0x1909) ? 1 : (format == 0x1907 ? 3 : 4);
            int stridePix = (metalmc$unpackRowLength > 0) ? metalmc$unpackRowLength : width;
            MetalNative.uploadTextureRegion(
                ctx, texId, level, xOffset, yOffset, width, height,
                stridePix, metalmc$unpackSkipPixels, metalmc$unpackSkipRows, pixels, comps
            );
        }
        ci.cancel();
    }

    @Inject(method = "_getTexImage", at = @At("HEAD"), cancellable = true)
    private static void metalmc$getTexImage(int target, int level, int format, int type, long pixels, CallbackInfo ci) { if (MetalMCMod.isMacOS()) ci.cancel(); }

    @Inject(method = "_glCopyTexSubImage2D", at = @At("HEAD"), cancellable = true)
    private static void metalmc$copyTexSub(int t, int l, int x, int y, int rx, int ry, int w, int h, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        long ctx = com.metalmc.render.MRenderSystem.ctx();
        int texId = com.metalmc.texture.MTextureSelector.getBoundId(com.metalmc.texture.MTextureSelector.getActiveUnit());
        int fboId = MRenderSystem.getBoundFboId();
        if (ctx != 0L && texId > 0 && fboId > 0) {
            com.metalmc.render.MCommandEncoder.flush(ctx);
            MetalNative.copyTexSubImage2D(ctx, fboId, texId, l, x, y, rx, ry, w, h);
        }
        ci.cancel();
    }

    // --- Shaders & Programs ---
    @Inject(method = "glCreateShader", at = @At("HEAD"), cancellable = true)
    private static void metalmc$createShader(int type, CallbackInfoReturnable<Integer> cir) {
        if (MetalMCMod.isMacOS()) {
            cir.setReturnValue(com.metalmc.integration.opengl.GlProgramRuntime.createExternalShader(type));
        }
    }

    @Inject(method = "glShaderSource", at = @At("HEAD"), cancellable = true)
    private static void metalmc$shaderSource(int shader, List<String> sources, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        com.metalmc.integration.opengl.GlProgramRuntime.shaderSource(
            shader, sources == null ? null : sources.toArray(new CharSequence[0])
        );
        ci.cancel();
    }

    @Inject(method = "glCompileShader", at = @At("HEAD"), cancellable = true)
    private static void metalmc$compileShader(int shader, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        com.metalmc.integration.opengl.GlProgramRuntime.compileShader(shader);
        ci.cancel();
    }

    @Inject(method = "glDeleteShader", at = @At("HEAD"), cancellable = true)
    private static void metalmc$delShader(int shader, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        com.metalmc.integration.opengl.GlProgramRuntime.deleteShader(shader);
        ci.cancel();
    }

    @Inject(method = "glGetShaderi", at = @At("HEAD"), cancellable = true)
    private static void metalmc$getShaderi(int shader, int pname, CallbackInfoReturnable<Integer> cir) {
        if (MetalMCMod.isMacOS()) {
            cir.setReturnValue(com.metalmc.integration.opengl.GlProgramRuntime.getShaderi(shader, pname));
        }
    }

    @Inject(method = "glGetShaderInfoLog", at = @At("HEAD"), cancellable = true)
    private static void metalmc$getShaderLog(int shader, int maxLen, CallbackInfoReturnable<String> cir) {
        if (MetalMCMod.isMacOS()) {
            cir.setReturnValue(com.metalmc.integration.opengl.GlProgramRuntime.getShaderInfoLog(shader, maxLen));
        }
    }

    @Inject(method = "glCreateProgram", at = @At("HEAD"), cancellable = true)
    private static void metalmc$createProgram(CallbackInfoReturnable<Integer> cir) {
        if (MetalMCMod.isMacOS()) {
            cir.setReturnValue(com.metalmc.integration.opengl.GlProgramRuntime.createExternalProgram());
        }
    }

    @Inject(method = "glAttachShader", at = @At("HEAD"), cancellable = true)
    private static void metalmc$attachShader(int p, int s, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        com.metalmc.integration.opengl.GlProgramRuntime.attachShader(p, s);
        ci.cancel();
    }

    @Inject(method = "glLinkProgram", at = @At("HEAD"), cancellable = true)
    private static void metalmc$linkProgram(int p, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        com.metalmc.integration.opengl.GlProgramRuntime.linkProgram(p);
        ci.cancel();
    }

    @Inject(method = "glDeleteProgram", at = @At("HEAD"), cancellable = true)
    private static void metalmc$delProgram(int p, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        com.metalmc.integration.opengl.GlProgramRuntime.deleteProgram(p);
        ci.cancel();
    }

    @Inject(method = "_glUseProgram", at = @At("HEAD"), cancellable = true)
    private static void metalmc$useProgram(int p, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        if (p == 0 || com.metalmc.integration.opengl.GlProgramRuntime.isProgram(p)) {
            com.metalmc.integration.opengl.GlProgramRuntime.useProgram(p, "GSM");
        } else {
            String caller = MRenderSystem.diagCaller();
            String key = p + "|" + caller;
            if (metalmc$ignoredUseProgKeys.size() < 32 && metalmc$ignoredUseProgKeys.add(key)) {
                com.metalmc.render.MPipeline bp = MRenderSystem.boundPipeline();
                MetalMCMod.LOGGER.info("[MetalMC-GL] _glUseProgram ignored non-GL id={} boundPipeline={} caller={}",
                    p, bp != null ? bp.name() : "null", caller);
            }
        }
        ci.cancel();
    }

    @Inject(method = "glGetProgrami", at = @At("HEAD"), cancellable = true)
    private static void metalmc$getProgrami(int p, int pname, CallbackInfoReturnable<Integer> cir) {
        if (MetalMCMod.isMacOS()) {
            cir.setReturnValue(com.metalmc.integration.opengl.GlProgramRuntime.getProgrami(p, pname));
        }
    }

    @Inject(method = "glGetProgramInfoLog", at = @At("HEAD"), cancellable = true)
    private static void metalmc$getProgramLog(int p, int maxLen, CallbackInfoReturnable<String> cir) {
        if (MetalMCMod.isMacOS()) {
            cir.setReturnValue(com.metalmc.integration.opengl.GlProgramRuntime.getProgramInfoLog(p, maxLen));
        }
    }

    @Inject(method = "_glGetUniformLocation", at = @At("HEAD"), cancellable = true)
    private static void metalmc$getUniLoc(int p, CharSequence name, CallbackInfoReturnable<Integer> cir) {
        if (MetalMCMod.isMacOS()) {
            cir.setReturnValue(com.metalmc.integration.opengl.GlProgramRuntime.getUniformLocation(p, name));
        }
    }

    @Inject(method = "_glGetAttribLocation", at = @At("HEAD"), cancellable = true)
    private static void metalmc$getAttrLoc(int p, CharSequence name, CallbackInfoReturnable<Integer> cir) {
        if (MetalMCMod.isMacOS()) {
            cir.setReturnValue(com.metalmc.integration.opengl.GlProgramRuntime.getAttribLocation(p, name));
        }
    }

    @Inject(method = "_glBindAttribLocation", at = @At("HEAD"), cancellable = true)
    private static void metalmc$bindAttrLoc(int p, int i, CharSequence n, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        com.metalmc.integration.opengl.GlProgramRuntime.bindAttribLocation(p, i, n);
        ci.cancel();
    }

    @Inject(method = "_glUniform1i", at = @At("HEAD"), cancellable = true)
    private static void metalmc$u1i(int l, int v, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        com.metalmc.integration.opengl.GlMetalBackend.uniform1i(l, v);
        ci.cancel();
    }
    @Inject(method = "_glUniform1(ILjava/nio/IntBuffer;)V", at = @At("HEAD"), cancellable = true)
    private static void metalmc$u1iv(int l, IntBuffer v, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        com.metalmc.integration.opengl.GlMetalBackend.uniform1iv(l, v);
        ci.cancel();
    }
    @Inject(method = "_glUniform1(ILjava/nio/FloatBuffer;)V", at = @At("HEAD"), cancellable = true)
    private static void metalmc$u1fv(int l, FloatBuffer v, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        com.metalmc.integration.opengl.GlMetalBackend.uniform1fv(l, v);
        ci.cancel();
    }
    @Inject(method = "_glUniform2(ILjava/nio/IntBuffer;)V", at = @At("HEAD"), cancellable = true)
    private static void metalmc$u2iv(int l, IntBuffer v, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        com.metalmc.integration.opengl.GlMetalBackend.uniform2iv(l, v);
        ci.cancel();
    }
    @Inject(method = "_glUniform2(ILjava/nio/FloatBuffer;)V", at = @At("HEAD"), cancellable = true)
    private static void metalmc$u2fv(int l, FloatBuffer v, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        com.metalmc.integration.opengl.GlMetalBackend.uniform2fv(l, v);
        ci.cancel();
    }
    @Inject(method = "_glUniform3(ILjava/nio/IntBuffer;)V", at = @At("HEAD"), cancellable = true)
    private static void metalmc$u3iv(int l, IntBuffer v, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        com.metalmc.integration.opengl.GlMetalBackend.uniform3iv(l, v);
        ci.cancel();
    }
    @Inject(method = "_glUniform3(ILjava/nio/FloatBuffer;)V", at = @At("HEAD"), cancellable = true)
    private static void metalmc$u3fv(int l, FloatBuffer v, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        com.metalmc.integration.opengl.GlMetalBackend.uniform3fv(l, v);
        ci.cancel();
    }
    @Inject(method = "_glUniform4(ILjava/nio/IntBuffer;)V", at = @At("HEAD"), cancellable = true)
    private static void metalmc$u4iv(int l, IntBuffer v, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        com.metalmc.integration.opengl.GlMetalBackend.uniform4iv(l, v);
        ci.cancel();
    }
    @Inject(method = "_glUniform4(ILjava/nio/FloatBuffer;)V", at = @At("HEAD"), cancellable = true)
    private static void metalmc$u4fv(int l, FloatBuffer v, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        com.metalmc.integration.opengl.GlMetalBackend.uniform4fv(l, v);
        ci.cancel();
    }
    @Inject(method = "_glUniformMatrix2", at = @At("HEAD"), cancellable = true)
    private static void metalmc$um2(int l, boolean t, FloatBuffer v, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        com.metalmc.integration.opengl.GlMetalBackend.uniformMatrix2fv(l, t, v);
        ci.cancel();
    }
    @Inject(method = "_glUniformMatrix3", at = @At("HEAD"), cancellable = true)
    private static void metalmc$um3(int l, boolean t, FloatBuffer v, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        com.metalmc.integration.opengl.GlMetalBackend.uniformMatrix3fv(l, t, v);
        ci.cancel();
    }
    @Inject(method = "_glUniformMatrix4", at = @At("HEAD"), cancellable = true)
    private static void metalmc$um4(int l, boolean t, FloatBuffer v, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        com.metalmc.integration.opengl.GlMetalBackend.uniformMatrix4fv(l, t, v);
        ci.cancel();
    }

    // --- Buffers / VAOs / FBOs / Queries ---
    @Inject(method = "_glGenBuffers", at = @At("HEAD"), cancellable = true)
    private static void metalmc$genBuf(CallbackInfoReturnable<Integer> cir) {
        if (MetalMCMod.isMacOS()) cir.setReturnValue(com.metalmc.integration.opengl.GlCallsiteDispatch.glGenBuffers());
    }
    @Inject(method = "_glGenVertexArrays", at = @At("HEAD"), cancellable = true)
    private static void metalmc$genVao(CallbackInfoReturnable<Integer> cir) {
        if (MetalMCMod.isMacOS()) cir.setReturnValue(com.metalmc.integration.opengl.GlCallsiteDispatch.glGenVertexArrays());
    }
    @Inject(method = "_glBindBuffer", at = @At("HEAD"), cancellable = true)
    private static void metalmc$bindBuf(int t, int b, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        com.metalmc.integration.opengl.GlCallsiteDispatch.glBindBuffer(t, b);
        ci.cancel();
    }
    @Inject(method = "_glBindVertexArray", at = @At("HEAD"), cancellable = true)
    private static void metalmc$bindVao(int a, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        com.metalmc.integration.opengl.GlCallsiteDispatch.glBindVertexArray(a);
        ci.cancel();
    }
    @Inject(method = "_glBufferData(ILjava/nio/ByteBuffer;I)V", at = @At("HEAD"), cancellable = true)
    private static void metalmc$bufDataB(int t, ByteBuffer d, int u, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        com.metalmc.integration.opengl.GlCallsiteDispatch.glBufferData(t, d, u);
        ci.cancel();
    }
    @Inject(method = "_glBufferData(IJI)V", at = @At("HEAD"), cancellable = true)
    private static void metalmc$bufDataL(int t, long s, int u, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        com.metalmc.integration.opengl.GlCallsiteDispatch.glBufferData(t, s, u);
        ci.cancel();
    }
    @Inject(method = "_glMapBuffer", at = @At("HEAD"), cancellable = true)
    private static void metalmc$mapBuf(int t, int a, CallbackInfoReturnable<ByteBuffer> cir) {
        if (MetalMCMod.isMacOS()) cir.setReturnValue(com.metalmc.integration.opengl.GlCallsiteDispatch.glMapBuffer(t, a));
    }
    @Inject(method = "_glUnmapBuffer", at = @At("HEAD"), cancellable = true)
    private static void metalmc$unmapBuf(int t, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        com.metalmc.integration.opengl.GlCallsiteDispatch.glUnmapBuffer(t);
        ci.cancel();
    }
    @Inject(method = "_glDeleteBuffers", at = @At("HEAD"), cancellable = true)
    private static void metalmc$delBuf(int b, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        com.metalmc.integration.opengl.GlCallsiteDispatch.glDeleteBuffers(b);
        ci.cancel();
    }
    @Inject(method = "_glDeleteVertexArrays", at = @At("HEAD"), cancellable = true)
    private static void metalmc$delVao(int a, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        com.metalmc.integration.opengl.GlCallsiteDispatch.glDeleteVertexArrays(a);
        ci.cancel();
    }

    @Inject(method = "_glBindFramebuffer", at = @At("HEAD"), cancellable = true)
    private static void metalmc$bindFbo(int t, int fb, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        if (t == 36008) { // GL_READ_FRAMEBUFFER
            metalmc$readFboId = fb;
        } else {
            if (t == 36160) metalmc$readFboId = fb; // GL_FRAMEBUFFER binds both
            long ctx = MRenderSystem.ctx();
            if (ctx != 0L && MRenderSystem.getBoundFboId() != fb) {
                com.metalmc.render.MCommandEncoder.flush(ctx);
                MetalNative.bindRenderTarget(ctx, fb);
            }
            MRenderSystem.setBoundFboId(fb);
        }
        ci.cancel();
    }
    @Inject(method = "getBoundFramebuffer", at = @At("HEAD"), cancellable = true)
    private static void metalmc$getBoundFbo(CallbackInfoReturnable<Integer> cir) {
        if (MetalMCMod.isMacOS()) cir.setReturnValue(MRenderSystem.getBoundFboId());
    }
    @Inject(method = "_glBlitFrameBuffer", at = @At("HEAD"), cancellable = true)
    private static void metalmc$blitFbo(int sx0, int sy0, int sx1, int sy1, int dx0, int dy0, int dx1, int dy1, int m, int f, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        long ctx = MRenderSystem.ctx();
        int dst = MRenderSystem.getBoundFboId();
        if (ctx != 0L && metalmc$readFboId > 0 && dst > 0) {
            com.metalmc.render.MCommandEncoder.flush(ctx);
            MetalNative.blitFramebuffer(ctx, metalmc$readFboId, dst, sx0, sy0, sx1, sy1, dx0, dy0, dx1, dy1,
                com.metalmc.render.MClearMask.fromGlMask(m), f == 9729);
        }
        ci.cancel();
    }
    @Inject(method = "_glBindRenderbuffer", at = @At("HEAD"), cancellable = true)
    private static void metalmc$bindRbo(int t, int r, CallbackInfo ci) { if (MetalMCMod.isMacOS()) ci.cancel(); }
    @Inject(method = "_glDeleteRenderbuffers", at = @At("HEAD"), cancellable = true)
    private static void metalmc$delRbo(int r, CallbackInfo ci) { if (MetalMCMod.isMacOS()) ci.cancel(); }
    @Inject(method = "_glDeleteFramebuffers", at = @At("HEAD"), cancellable = true)
    private static void metalmc$delFbo(int f, CallbackInfo ci) { if (MetalMCMod.isMacOS()) ci.cancel(); }
    @Inject(method = "glGenFramebuffers", at = @At("HEAD"), cancellable = true)
    private static void metalmc$genFbo(CallbackInfoReturnable<Integer> cir) { if (MetalMCMod.isMacOS()) cir.setReturnValue(1); }
    @Inject(method = "glGenRenderbuffers", at = @At("HEAD"), cancellable = true)
    private static void metalmc$genRbo(CallbackInfoReturnable<Integer> cir) { if (MetalMCMod.isMacOS()) cir.setReturnValue(1); }
    @Inject(method = "_glRenderbufferStorage", at = @At("HEAD"), cancellable = true)
    private static void metalmc$rboStore(int t, int i, int w, int h, CallbackInfo ci) { if (MetalMCMod.isMacOS()) ci.cancel(); }
    @Inject(method = "_glFramebufferRenderbuffer", at = @At("HEAD"), cancellable = true)
    private static void metalmc$fboRbo(int t, int a, int rt, int r, CallbackInfo ci) { if (MetalMCMod.isMacOS()) ci.cancel(); }
    @Inject(method = "glCheckFramebufferStatus", at = @At("HEAD"), cancellable = true)
    private static void metalmc$checkFbo(int t, CallbackInfoReturnable<Integer> cir) { if (MetalMCMod.isMacOS()) cir.setReturnValue(36053); }
    @Inject(method = "_glFramebufferTexture2D", at = @At("HEAD"), cancellable = true)
    private static void metalmc$fboTex2D(int t, int a, int tt, int tex, int lvl, CallbackInfo ci) { if (MetalMCMod.isMacOS()) ci.cancel(); }

    @Inject(method = "_vertexAttribPointer", at = @At("HEAD"), cancellable = true)
    private static void metalmc$vap(int i, int s, int t, boolean n, int st, long p, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        com.metalmc.integration.opengl.GlCallsiteDispatch.glVertexAttribPointer(i, s, t, n, st, p);
        ci.cancel();
    }
    @Inject(method = "_vertexAttribIPointer", at = @At("HEAD"), cancellable = true)
    private static void metalmc$vaip(int i, int s, int t, int st, long p, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        com.metalmc.integration.opengl.GlCallsiteDispatch.glVertexAttribIPointer(i, s, t, st, p);
        ci.cancel();
    }
    @Inject(method = "_enableVertexAttribArray", at = @At("HEAD"), cancellable = true)
    private static void metalmc$evaa(int i, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        com.metalmc.integration.opengl.GlCallsiteDispatch.glEnableVertexAttribArray(i);
        ci.cancel();
    }
    @Inject(method = "_disableVertexAttribArray", at = @At("HEAD"), cancellable = true)
    private static void metalmc$dvaa(int i, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        com.metalmc.integration.opengl.GlCallsiteDispatch.glDisableVertexAttribArray(i);
        ci.cancel();
    }
    @Inject(method = "_drawElements", at = @At("HEAD"), cancellable = true)
    private static void metalmc$drawElem(int m, int c, int t, long i, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        com.metalmc.integration.opengl.GlCallsiteDispatch.glDrawElements(m, c, t, i);
        ci.cancel();
    }
    @Inject(method = "_glDrawPixels", at = @At("HEAD"), cancellable = true)
    private static void metalmc$drawPix(int w, int h, int f, int t, long p, CallbackInfo ci) { if (MetalMCMod.isMacOS()) ci.cancel(); }
    @Inject(method = "_readPixels(IIIIIILjava/nio/ByteBuffer;)V", at = @At("HEAD"), cancellable = true)
    private static void metalmc$readPixB(int x, int y, int w, int h, int f, int t, ByteBuffer p, CallbackInfo ci) { if (MetalMCMod.isMacOS()) ci.cancel(); }
    @Inject(method = "_readPixels(IIIIIIJ)V", at = @At("HEAD"), cancellable = true)
    private static void metalmc$readPixL(int x, int y, int w, int h, int f, int t, long p, CallbackInfo ci) { if (MetalMCMod.isMacOS()) ci.cancel(); }

    @Inject(method = "_getError", at = @At("HEAD"), cancellable = true)
    private static void metalmc$getErr(CallbackInfoReturnable<Integer> cir) { if (MetalMCMod.isMacOS()) cir.setReturnValue(0); }
    @Inject(method = "_getString", at = @At("HEAD"), cancellable = true)
    private static void metalmc$getStr(int name, CallbackInfoReturnable<String> cir) {
        if (!MetalMCMod.isMacOS()) return;
        cir.setReturnValue(switch (name) {
            case 7936 -> "Apple Inc.";
            case 7937 -> "Apple Metal (Intel Iris Plus 640)";
            case 7938 -> "Metal 2.4 (MetalMC 1.0.0)";
            default -> "MetalMC";
        });
    }
    @Inject(method = "_getInteger", at = @At("HEAD"), cancellable = true)
    private static void metalmc$getInt(int pname, CallbackInfoReturnable<Integer> cir) {
        if (!MetalMCMod.isMacOS()) return;
        cir.setReturnValue(com.metalmc.integration.opengl.GlCallsiteDispatch.glGetInteger(pname));
    }
}
