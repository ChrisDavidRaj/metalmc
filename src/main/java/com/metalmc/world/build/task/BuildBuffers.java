package com.metalmc.world.build.task;

import com.metalmc.world.TerrainRenderType;

/**
 * Per-worker reusable set of TerrainBufferBuilder instances, one per TerrainRenderType.
 */
public final class BuildBuffers {
    private final TerrainBufferBuilder[] builders = new TerrainBufferBuilder[TerrainRenderType.VALUES.length];

    public BuildBuffers() {
        for (int i = 0; i < this.builders.length; i++) {
            this.builders[i] = new TerrainBufferBuilder();
        }
    }

    public TerrainBufferBuilder get(TerrainRenderType type) {
        return this.builders[type.id];
    }

    public void reset() {
        for (TerrainRenderType t : TerrainRenderType.VALUES) {
            this.builders[t.id].reset(t == TerrainRenderType.TRANSLUCENT);
        }
    }

    public void free() {
        for (int i = 0; i < this.builders.length; i++) {
            if (this.builders[i] != null) {
                this.builders[i].free();
                this.builders[i] = null;
            }
        }
    }
}
