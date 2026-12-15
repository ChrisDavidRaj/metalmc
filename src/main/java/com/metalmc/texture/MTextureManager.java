package com.metalmc.texture;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;

/**
 * Zero-boxing registry mapping Metal texture IDs to MTexture metadata.
 */
public final class MTextureManager {
    private static final Int2ObjectOpenHashMap<MTexture> TEXTURES = new Int2ObjectOpenHashMap<>(256);

    private MTextureManager() {}

    public static void register(MTexture texture) {
        if (texture != null && texture.handle() > 0) {
            TEXTURES.put(texture.handle(), texture);
        }
    }

    public static MTexture get(int texId) {
        return texId > 0 ? TEXTURES.get(texId) : null;
    }

    public static MTexture getOrCreate(int texId) {
        if (texId <= 0) return null;
        MTexture tex = TEXTURES.get(texId);
        if (tex == null) {
            tex = new MTexture(texId, 1, 1, 1, MTexture.FORMAT_RGBA8, MTexture.STORAGE_PRIVATE);
            TEXTURES.put(texId, tex);
        }
        return tex;
    }

    public static void markManaged(int texId) {
        MTexture tex = getOrCreate(texId);
        if (tex != null) {
            tex.setStorageMode(MTexture.STORAGE_MANAGED);
        }
    }

    public static int getStorageMode(int texId) {
        MTexture tex = TEXTURES.get(texId);
        return (tex != null) ? tex.storageMode() : MTexture.STORAGE_PRIVATE;
    }

    public static void unregister(int texId) {
        if (texId > 0) {
            TEXTURES.remove(texId);
        }
    }

    public static void clear() {
        TEXTURES.clear();
    }
}
