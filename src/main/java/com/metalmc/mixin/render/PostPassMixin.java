package com.metalmc.mixin.render;

import com.metalmc.MetalMCMod;
import com.metalmc.render.MCommandEncoder;
import com.metalmc.render.MRenderSystem;
import net.minecraft.client.renderer.PostPass;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Ensures MCommandEncoder flushes cleanly around PostPass offscreen render target passes.
 */
@Mixin(PostPass.class)
public abstract class PostPassMixin {

    @Inject(method = "process(F)V", at = @At("HEAD"))
    private void metalmc$beforePostPass(float partialTicks, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            MCommandEncoder.flush(MRenderSystem.ctx());
        }
    }

    @Inject(method = "process(F)V", at = @At("RETURN"))
    private void metalmc$afterPostPass(float partialTicks, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            MCommandEncoder.flush(MRenderSystem.ctx());
        }
    }
}
