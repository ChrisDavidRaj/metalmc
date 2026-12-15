package com.metalmc.mixin.render;

import com.metalmc.MetalMCMod;
import net.minecraft.client.renderer.EffectInstance;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Stubs post-processing EffectInstance apply/clear on macOS until Milestone 5 (PostPassMixin).
 */
@Mixin(EffectInstance.class)
public abstract class EffectInstanceMixin {

    @Inject(method = "apply()V", at = @At("HEAD"), cancellable = true)
    private void metalmc$skipApply(CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            ci.cancel();
        }
    }

    @Inject(method = "clear()V", at = @At("HEAD"), cancellable = true)
    private void metalmc$skipClear(CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            ci.cancel();
        }
    }
}
