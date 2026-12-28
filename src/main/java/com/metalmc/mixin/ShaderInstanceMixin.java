package com.metalmc.mixin;

import com.metalmc.MetalMCMod;
import com.metalmc.render.MPipeline;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.renderer.ShaderInstance;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ShaderInstance.class)
public abstract class ShaderInstanceMixin implements MPipeline.Provider {
    @Shadow @Final private String name;
    @Shadow @Final private VertexFormat vertexFormat;

    @Unique
    private MPipeline metalmc$pipeline;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void metalmc$onInit(CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            this.metalmc$pipeline = MPipeline.resolve(this.name, this.vertexFormat);
        }
    }

    @Inject(method = "apply", at = @At("HEAD"))
    private void metalmc$onApply(CallbackInfo ci) {
        if (MetalMCMod.isMacOS() && this.metalmc$pipeline != null) {
            com.metalmc.render.MRenderSystem.bindPipeline(this.metalmc$pipeline);
        }
    }

    @Inject(method = "clear", at = @At("RETURN"))
    private void metalmc$onClear(CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            com.metalmc.texture.MTextureSelector.setActiveUnit(0);
            com.metalmc.integration.opengl.GlMetalBackend.activeTextureUnit(0);
        }
    }

    @Unique
    public MPipeline metalmc$getPipeline() {
        return this.metalmc$pipeline;
    }
}
