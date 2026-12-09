package com.metalmc.mixin;

import com.metalmc.MetalMCMod;
import com.metalmc.MetalStrictGuard;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Guards GlStateManager$BooleanState.setEnabled against direct GL11.glEnable/glDisable
 * calls on the Metal backend.
 */
@Mixin(targets = "com.mojang.blaze3d.platform.GlStateManager$BooleanState")
public final class GlStateManagerBooleanStateMixin {
    @Shadow
    private int state;

    @Shadow
    private boolean enabled;

    @Inject(method = "setEnabled", at = @At("HEAD"), cancellable = true)
    private void metalmc$skipBooleanState(boolean enable, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            this.enabled = enable;
            MetalStrictGuard.warnOnce(
                "GlStateManager$BooleanState.setEnabled:" + this.state,
                "state=0x" + Integer.toHexString(this.state) + " enabled=" + enable
            );
            ci.cancel();
        }
    }
}
