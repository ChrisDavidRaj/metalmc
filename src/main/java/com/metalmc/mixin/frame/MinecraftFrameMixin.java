package com.metalmc.mixin.frame;

import com.metalmc.MetalMCMod;
import com.metalmc.render.MRenderSystem;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Owns the top-level Minecraft.runTick() frame brackets for Metal 2.4.
 */
@Mixin(Minecraft.class)
public abstract class MinecraftFrameMixin {

    @Inject(method = "runTick(Z)V", at = @At("HEAD"))
    private void metalmc$beginFrame(boolean renderLevel, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            MRenderSystem.beginFrame();
        }
    }

    @Inject(
        method = "runTick(Z)V",
        at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/platform/Window;updateDisplay()V")
    )
    private void metalmc$endFrame(boolean renderLevel, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            MRenderSystem.endFrame();
        }
    }
}
