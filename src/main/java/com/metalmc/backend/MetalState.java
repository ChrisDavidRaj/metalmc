package com.metalmc.backend;

public final class MetalState {
    private static float clearR = 0.0f, clearG = 0.0f, clearB = 0.0f, clearA = 1.0f;
    private static float clearDepth = 1.0f;

    private static boolean blendEnabled = false;
    private static int blendSrcRgb = 0x0302;
    private static int blendDstRgb = 0x0303;
    private static int blendSrcAlpha = 1;
    private static int blendDstAlpha = 0x0303;
    private static int blendOp = 0x8006; // GL_FUNC_ADD

    private static boolean depthTest = false;
    private static boolean depthWrite = true;
    private static int depthFunc = 0x0203; // GL_LEQUAL

    private static boolean cullEnabled = true;
    private static int colorMask = 0xF;
    private static boolean polyOffsetEnabled = false;
    private static float polyOffsetFactor = 0.0f;
    private static float polyOffsetUnits = 0.0f;

    private static int activeTextureUnit = 0;
    private static final int[] boundTextures = new int[16];
    private static int boundFboId = 0;
    private static int activeShaderKind = 3;

    private MetalState() {}

    public static void reset() {
        blendEnabled = false;
        blendOp = 0x8006;
        depthTest = false;
        depthWrite = true;
        depthFunc = 0x0203;
        cullEnabled = true;
        colorMask = 0xF;
        polyOffsetEnabled = false;
        polyOffsetFactor = 0.0f;
        polyOffsetUnits = 0.0f;
        activeTextureUnit = 0;
        boundFboId = 0;
        activeShaderKind = 3;
    }

    public static void setClearColor(float r, float g, float b, float a) {
        clearR = r; clearG = g; clearB = b; clearA = a;
    }

    public static void setClearDepth(double d) { clearDepth = (float) d; }
    public static float getClearR() { return clearR; }
    public static float getClearG() { return clearG; }
    public static float getClearB() { return clearB; }
    public static float getClearA() { return clearA; }
    public static float getClearDepth() { return clearDepth; }

    public static void setBlendEnabled(boolean enabled) { blendEnabled = enabled; }
    public static void setBlendFunc(int srcRgb, int dstRgb, int srcAlpha, int dstAlpha) {
        blendSrcRgb = srcRgb; blendDstRgb = dstRgb; blendSrcAlpha = srcAlpha; blendDstAlpha = dstAlpha;
    }
    public static void setBlendOp(int op) { blendOp = op; }
    public static boolean isBlendEnabled() { return blendEnabled; }
    public static int getBlendSrcRgb() { return blendSrcRgb; }
    public static int getBlendDstRgb() { return blendDstRgb; }
    public static int getBlendSrcAlpha() { return blendSrcAlpha; }
    public static int getBlendDstAlpha() { return blendDstAlpha; }
    public static int getBlendOp() { return blendOp; }

    public static void setDepthTest(boolean test) { depthTest = test; }
    public static void setDepthWrite(boolean write) { depthWrite = write; }
    public static void setDepthFunc(int func) { depthFunc = func; }
    public static boolean isDepthTest() { return depthTest; }
    public static boolean isDepthWrite() { return depthWrite; }
    public static int getDepthFunc() { return depthFunc; }

    public static void setCullEnabled(boolean cull) { cullEnabled = cull; }
    public static boolean isCullEnabled() { return cullEnabled; }

    public static void setPolygonOffsetEnabled(boolean enabled) { polyOffsetEnabled = enabled; }
    public static void setPolygonOffset(float factor, float units) { polyOffsetFactor = factor; polyOffsetUnits = units; }
    public static boolean isPolygonOffsetEnabled() { return polyOffsetEnabled; }
    public static float getPolygonOffsetFactor() { return polyOffsetFactor; }
    public static float getPolygonOffsetUnits() { return polyOffsetUnits; }

    public static void setColorMask(boolean r, boolean g, boolean b, boolean a) {
        colorMask = (r ? 1 : 0) | (g ? 2 : 0) | (b ? 4 : 0) | (a ? 8 : 0);
    }
    public static int getColorMask() { return colorMask; }

    public static void setActiveTextureUnit(int unit) {
        activeTextureUnit = Math.max(0, Math.min(unit, 15));
    }
    public static int getActiveTextureUnit() { return activeTextureUnit; }

    public static void bindTexture(int texId) {
        boundTextures[activeTextureUnit] = texId;
    }
    public static int getBoundTexture(int unit) {
        return (unit >= 0 && unit < 16) ? boundTextures[unit] : 0;
    }

    public static void setBoundFboId(int fboId) { boundFboId = fboId; }
    public static int getBoundFboId() { return boundFboId; }

    public static void setActiveShaderKind(int kind) { activeShaderKind = kind; }
    public static int getActiveShaderKind() { return activeShaderKind; }
}
