package com.metalmc.mixin;

import com.metalmc.MetalMCMod;
import com.metalmc.render.MRenderSystem;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.renderer.FogRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(FogRenderer.class)
public abstract class FogRendererMixin {
    @Inject(method = "levelFogColor", at = @At("RETURN"))
    private static void metalmc$onLevelFogColor(CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            float[] c = RenderSystem.getShaderFogColor();
            if (c != null && c.length >= 4) {
                MRenderSystem.setShaderFogColor(c[0], c[1], c[2], c[3]);
            }
            MRenderSystem.setShaderFogStart(RenderSystem.getShaderFogStart());
            MRenderSystem.setShaderFogEnd(RenderSystem.getShaderFogEnd());
            MRenderSystem.setShaderFogShape(RenderSystem.getShaderFogShape().getIndex());
        }
    }
}
