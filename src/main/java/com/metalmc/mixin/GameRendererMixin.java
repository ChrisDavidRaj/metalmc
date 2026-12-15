package com.metalmc.mixin;

import com.metalmc.MetalMCMod;
import com.metalmc.render.MRenderSystem;
import net.minecraft.client.renderer.GameRenderer;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GameRenderer.class)
public abstract class GameRendererMixin {
    @Inject(method = "resetProjectionMatrix", at = @At("HEAD"))
    private void metalmc$onResetProjectionMatrix(Matrix4f projMat, CallbackInfo ci) {
        if (MetalMCMod.isMacOS() && projMat != null) {
            MRenderSystem.setProjectionMatrix(projMat);
        }
    }
}
