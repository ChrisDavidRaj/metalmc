package com.metalmc.mixin.render;

import com.metalmc.MetalMCMod;
import com.metalmc.render.MRenderSystem;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraftforge.client.gui.overlay.ForgeGui;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Ensures Forge HUD overlay layers start with consistent MRenderSystem blend/depth state.
 */
@Mixin(ForgeGui.class)
public abstract class ForgeGuiOverlayMixin {

    @Inject(method = "render(Lnet/minecraft/client/gui/GuiGraphics;F)V", at = @At("HEAD"))
    private void metalmc$beforeForgeGui(GuiGraphics guiGraphics, float partialTick, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            MRenderSystem.setBlendEnabled(true);
            MRenderSystem.setDepthTest(false);
        }
    }
}
