package com.metalmc.render;

/**
 * Direct Metal render target handle wrapping native offscreen FBO or main swapchain (fboId == 0).
 */
public final class MRenderTarget {
    private int fboId;
    private int width;
    private int height;
    private final boolean useDepth;

    public MRenderTarget(int fboId, int width, int height, boolean useDepth) {
        this.fboId = fboId;
        this.width = width;
        this.height = height;
        this.useDepth = useDepth;
    }

    public int fboId() { return fboId; }
    public int width() { return width; }
    public int height() { return height; }
    public boolean useDepth() { return useDepth; }

    public void update(int fboId, int width, int height) {
        this.fboId = fboId;
        this.width = width;
        this.height = height;
    }
}
