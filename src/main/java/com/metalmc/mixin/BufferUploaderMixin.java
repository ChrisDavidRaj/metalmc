package com.metalmc.mixin;

import com.metalmc.MetalMCMod;
import com.metalmc.backend.MetalBackend;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(BufferUploader.class)
public final class BufferUploaderMixin {
    @Inject(method = "reset", at = @At("HEAD"), cancellable = true)
    private static void metalmc$reset(CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            ci.cancel();
        }
    }

    @Inject(method = "_drawWithShader", at = @At("HEAD"), cancellable = true)
    private static void metalmc$drawWithShader(BufferBuilder.RenderedBuffer rendered, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        try {
            MetalBackend.drawRenderedBuffer(rendered, RenderSystem.getShader());
        } finally {
            rendered.release();
        }
        ci.cancel();
    }

    @Inject(method = "draw", at = @At("HEAD"), cancellable = true)
    private static void metalmc$draw(BufferBuilder.RenderedBuffer rendered, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        try {
            MetalBackend.drawRenderedBuffer(rendered, RenderSystem.getShader());
        } finally {
            rendered.release();
        }
        ci.cancel();
    }
}
