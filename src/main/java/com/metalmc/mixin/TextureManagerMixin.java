package com.metalmc.mixin;

import com.metalmc.MetalMCMod;
import com.metalmc.texture.MTextureManager;
import com.metalmc.texture.MTextureSelector;
import net.minecraft.client.renderer.texture.TextureManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(TextureManager.class)
public abstract class TextureManagerMixin {
    @Inject(method = "close", at = @At("HEAD"))
    private void metalmc$onClose(CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            MTextureManager.clear();
            MTextureSelector.reset();
        }
    }
}
