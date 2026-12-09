package com.metalmc.mixin;

import com.metalmc.MetalMCMod;
import com.mojang.blaze3d.platform.GlStateManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Redirects TLauncher tl_skin_cape raw GL11 texture bind/delete calls through
 * GlStateManager so MetalMC handles skin/cape textures without an active GL context.
 */
@Pseudo
@Mixin(targets = "org.tlauncher.renderer.TextureHandlerCC", remap = false)
public abstract class TLSkinCapeMixin {
    @Inject(method = "bindTex", at = @At("HEAD"), cancellable = true, remap = false)
    private void metalmc$bindTex(int tex, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            GlStateManager._bindTexture(tex);
            ci.cancel();
        }
    }

    @Inject(method = "delTex", at = @At("HEAD"), cancellable = true, remap = false)
    private void metalmc$delTex(int tex, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            GlStateManager._deleteTexture(tex);
            ci.cancel();
        }
    }
}
