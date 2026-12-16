package com.metalmc.mixin.chunk;

import com.metalmc.world.MWorldRenderer;
import net.minecraft.client.renderer.chunk.VisibilitySet;
import net.minecraft.core.Direction;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * Exposes packed 36-bit face-to-face visibility mask on VisibilitySet for allocation-free BFS traversal.
 */
@Mixin(VisibilitySet.class)
public abstract class VisibilitySetMixin implements MWorldRenderer.VisibilityAccess {
    @Unique
    private static final Direction[] METALMC_DIRS = Direction.values();

    @Unique
    @Override
    public long metalmc$getMask() {
        VisibilitySet self = (VisibilitySet) (Object) this;
        long mask = 0L;
        for (int from = 0; from < METALMC_DIRS.length; from++) {
            Direction dFrom = METALMC_DIRS[from];
            for (int to = 0; to < METALMC_DIRS.length; to++) {
                if (self.visibilityBetween(dFrom, METALMC_DIRS[to])) {
                    mask |= (1L << (from * 6 + to));
                }
            }
        }
        return mask;
    }
}
