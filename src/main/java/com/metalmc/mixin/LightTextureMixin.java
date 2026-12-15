package com.metalmc.mixin;

import com.metalmc.MetalMCMod;
import com.metalmc.render.MRenderSystem;
import com.metalmc.texture.MTexture;
import com.metalmc.texture.MTextureManager;
import com.metalmc.texture.MTextureSelector;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.texture.DynamicTexture;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LightTexture.class)
public abstract class LightTextureMixin {
    @Shadow @Final private DynamicTexture lightTexture;

    @Unique private int metalmc$savedUnit0OnTurnOn;
    @Unique private int metalmc$savedUnit0OnUpdate;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void metalmc$onInit(CallbackInfo ci) {
        if (MetalMCMod.isMacOS() && this.lightTexture != null) {
            int id = this.lightTexture.getId();
            if (id > 0) {
                MTextureManager.markManaged(id);
                MTexture tex = MTextureManager.get(id);
                if (tex != null) {
                    tex.prepare(MRenderSystem.ctx(), 16, 16, 1, MTexture.FORMAT_RGBA8, MTexture.STORAGE_MANAGED);
                    tex.setSampler(MRenderSystem.ctx(), true, true, false);
                }
            }
        }
    }

    @Inject(method = "updateLightTexture", at = @At("HEAD"))
    private void metalmc$beforeUpdate(float partialTicks, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            this.metalmc$savedUnit0OnUpdate = MTextureSelector.getBoundId(0);
        }
    }

    @Inject(method = "updateLightTexture", at = @At("RETURN"))
    private void metalmc$afterUpdate(float partialTicks, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            MTextureSelector.bindId(0, this.metalmc$savedUnit0OnUpdate);
        }
    }

    @Inject(method = "turnOnLightLayer", at = @At("HEAD"))
    private void metalmc$beforeTurnOn(CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            this.metalmc$savedUnit0OnTurnOn = MTextureSelector.getBoundId(0);
        }
    }

    @Inject(method = "turnOnLightLayer", at = @At("RETURN"))
    private void metalmc$onTurnOn(CallbackInfo ci) {
        if (MetalMCMod.isMacOS() && this.lightTexture != null) {
            int id = this.lightTexture.getId();
            if (id > 0) MTextureManager.markManaged(id);
            MTextureSelector.bindId(0, this.metalmc$savedUnit0OnTurnOn);
            MTextureSelector.bindId(2, id);
        }
    }

    @Inject(method = "turnOffLightLayer", at = @At("RETURN"))
    private void metalmc$onTurnOff(CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            MTextureSelector.bindId(2, 0);
        }
    }
}
