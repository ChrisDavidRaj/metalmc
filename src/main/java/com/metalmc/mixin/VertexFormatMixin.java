package com.metalmc.mixin;

import com.metalmc.MetalMCMod;
import com.mojang.blaze3d.vertex.VertexFormat;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(VertexFormat.class)
public abstract class VertexFormatMixin {
    @Inject(method = "_setupBufferState", at = @At("HEAD"), cancellable = true)
    private void metalmc$skipSetupBufferState(CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) ci.cancel();
    }

    @Inject(method = "_clearBufferState", at = @At("HEAD"), cancellable = true)
    private void metalmc$skipClearBufferState(CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) ci.cancel();
    }
}
