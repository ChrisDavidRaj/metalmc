package com.metalmc.mixin.render;

import com.metalmc.MetalMCMod;
import com.metalmc.render.MCommandEncoder;
import com.metalmc.render.MRenderSystem;
import net.minecraft.client.renderer.PostPass;
import com.mojang.blaze3d.pipeline.RenderTarget;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Ensures MCommandEncoder flushes cleanly around PostPass offscreen render target passes.
 */
@Mixin(PostPass.class)
public abstract class PostPassMixin {
    @Shadow @Final public RenderTarget inTarget;
    @Shadow @Final public RenderTarget outTarget;
    @Shadow public abstract String getName();

    @Inject(method = "process(F)V", at = @At("HEAD"))
    private void metalmc$beforePostPass(float partialTicks, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            MCommandEncoder.flush(MRenderSystem.ctx());
            if (MRenderSystem.diagAllowPostPassLog()) {
                MetalMCMod.LOGGER.info(
                    "[MetalMC-WorldDiag] PostPass '{}' inFbo={} outFbo={}",
                    this.getName(),
                    this.inTarget != null ? this.inTarget.frameBufferId : -1,
                    this.outTarget != null ? this.outTarget.frameBufferId : -1
                );
            }
        }
    }

    @Inject(method = "process(F)V", at = @At("RETURN"))
    private void metalmc$afterPostPass(float partialTicks, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            MCommandEncoder.flush(MRenderSystem.ctx());
        }
    }
}
