package com.metalmc.mixin.chunk;

import com.metalmc.MetalMCMod;
import com.metalmc.world.MWorldRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Notifies MWorldRenderer when a block state changes in a loaded LevelChunk.
 */
@Mixin(LevelChunk.class)
public abstract class LevelChunkMixin {

    @Inject(method = "setBlockState", at = @At("RETURN"))
    private void metalmc$onBlockStateChanged(BlockPos pos, BlockState state, boolean isMoving, CallbackInfoReturnable<BlockState> cir) {
        if (MetalMCMod.isMacOS() && cir.getReturnValue() != null && pos != null) {
            MWorldRenderer wr = MWorldRenderer.getInstance();
            if (wr != null) {
                wr.onBlockChanged(pos);
            }
        }
    }
}
