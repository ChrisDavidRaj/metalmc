package com.metalmc.mixin;

import com.metalmc.MetalMCMod;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.LoadingOverlay;
import net.minecraft.server.packs.resources.ReloadInstance;
import net.minecraftforge.client.loading.ForgeLoadingOverlay;
import net.minecraftforge.fml.earlydisplay.DisplayWindow;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;

@Mixin(value = ForgeLoadingOverlay.class, remap = false)
public final class ForgeLoadingOverlayMixin {
    @Inject(method = "newInstance", at = @At("HEAD"), cancellable = true)
    private static void metalmc$useVanillaLoadingOverlay(
        Supplier<Minecraft> mc,
        Supplier<ReloadInstance> reload,
        Consumer<Optional<Throwable>> onFinish,
        DisplayWindow window,
        CallbackInfoReturnable<Supplier<LoadingOverlay>> cir
    ) {
        if (MetalMCMod.isMacOS()) {
            cir.setReturnValue(() -> new LoadingOverlay(mc.get(), reload.get(), onFinish, false));
        }
    }
}
