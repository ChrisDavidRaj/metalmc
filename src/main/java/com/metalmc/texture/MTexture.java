package com.metalmc.texture;

import com.metalmc.nativebridge.MetalNative;

/**
 * Direct Metal 2D texture handle with explicit storage policy and sampler flags.
 */
public final class MTexture {
    public static final int FORMAT_RGBA8 = 0;
    public static final int FORMAT_R8_SWIZZLE = 1;

    public static final int STORAGE_PRIVATE = 0;
    public static final int STORAGE_MANAGED = 1;

    private int handle;
    private int width;
    private int height;
    private int mipLevels;
    private int pixelFormat;
    private int storageMode;
    private int samplerFlags; // bit 0: linear, bit 1: clamp, bit 2: mipmapped

    public MTexture(int handle, int width, int height, int mipLevels) {
        this(handle, width, height, mipLevels, FORMAT_RGBA8, STORAGE_PRIVATE);
    }

    public MTexture(int handle, int width, int height, int mipLevels, int pixelFormat, int storageMode) {
        this.handle = handle;
        this.width = width;
        this.height = height;
        this.mipLevels = mipLevels;
        this.pixelFormat = pixelFormat;
        this.storageMode = storageMode;
    }

    public static MTexture create(long ctx, int w, int h, int mipLevels, int pixelFormat) {
        int id = (ctx != 0L) ? MetalNative.createTexture2D(ctx, w, h, mipLevels, pixelFormat) : 0;
        MTexture tex = new MTexture(id, w, h, mipLevels, pixelFormat, STORAGE_PRIVATE);
        if (id > 0) MTextureManager.register(tex);
        return tex;
    }

    public void prepare(long ctx, int w, int h, int mipLevels, int pixelFormat, int storageMode) {
        this.width = w;
        this.height = h;
        this.mipLevels = mipLevels;
        this.pixelFormat = pixelFormat;
        this.storageMode = storageMode;
        if (ctx != 0L && this.handle > 0) {
            MetalNative.prepareTexture2D(ctx, this.handle, w, h, mipLevels, pixelFormat, storageMode);
        }
    }

    public void upload(long ctx, int level, int x, int y, int w, int h, int stridePixels, int skipX, int skipY, long pixelsPtr, int components) {
        if (ctx != 0L && this.handle > 0 && pixelsPtr != 0L) {
            MetalNative.uploadTextureRegion(ctx, this.handle, level, x, y, w, h, stridePixels, skipX, skipY, pixelsPtr, components);
        }
    }

    public int handle() { return handle; }
    public int width() { return width; }
    public int height() { return height; }
    public int mipLevels() { return mipLevels; }
    public int pixelFormat() { return pixelFormat; }
    public int storageMode() { return storageMode; }
    public int samplerFlags() { return samplerFlags; }
    public boolean linear() { return (samplerFlags & 1) != 0; }
    public boolean clamp() { return (samplerFlags & 2) != 0; }
    public boolean mipmapped() { return (samplerFlags & 4) != 0; }

    public void setStorageMode(int storageMode) {
        this.storageMode = storageMode;
    }

    public void setSampler(long ctx, boolean linear, boolean clamp, boolean mipmapped) {
        this.samplerFlags = (linear ? 1 : 0) | (clamp ? 2 : 0) | (mipmapped ? 4 : 0);
        if (ctx != 0L && this.handle > 0) {
            MetalNative.setTextureSampler(ctx, this.handle, linear, clamp, mipmapped);
        }
    }

    public void setFilter(long ctx, boolean linear, boolean mipmapped) {
        setSampler(ctx, linear, clamp(), mipmapped);
    }

    public void setClamp(long ctx, boolean clamp) {
        setSampler(ctx, linear(), clamp, mipmapped());
    }

    public void destroy(long ctx) {
        if (this.handle > 0) {
            MTextureManager.unregister(this.handle);
            if (ctx != 0L) {
                MetalNative.destroyTexture(ctx, this.handle);
            }
        }
        this.handle = 0;
    }
}
