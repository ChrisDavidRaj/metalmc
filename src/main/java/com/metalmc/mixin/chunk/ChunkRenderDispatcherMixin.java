package com.metalmc.mixin.chunk;

import com.metalmc.MetalMCMod;
import net.minecraft.client.renderer.chunk.ChunkRenderDispatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Suppresses vanilla ChunkRenderDispatcher task scheduling and worker execution when MetalMC MWorldRenderer is active.
 */
@Mixin(ChunkRenderDispatcher.class)
public abstract class ChunkRenderDispatcherMixin {

    @Inject(method = "schedule", at = @At("HEAD"), cancellable = true)
    private void metalmc$cancelSchedule(ChunkRenderDispatcher.RenderChunk.ChunkCompileTask task, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            if (task != null) task.cancel();
            ci.cancel();
        }
    }

    @Inject(method = "runTask", at = @At("HEAD"), cancellable = true)
    private void metalmc$cancelRunTask(CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            ci.cancel();
        }
    }

    @Inject(method = "uploadAllPendingUploads", at = @At("HEAD"), cancellable = true)
    private void metalmc$cancelUploads(CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            ci.cancel();
        }
    }

    @Inject(method = "isQueueEmpty", at = @At("HEAD"), cancellable = true)
    private void metalmc$isQueueEmpty(CallbackInfoReturnable<Boolean> cir) {
        if (MetalMCMod.isMacOS()) {
            cir.setReturnValue(true);
        }
    }
}
