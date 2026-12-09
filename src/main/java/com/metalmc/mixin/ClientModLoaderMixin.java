package com.metalmc.mixin;

import com.metalmc.MetalMCMod;
import net.minecraftforge.client.loading.ClientModLoader;
import net.minecraftforge.fml.ModLoader;
import net.minecraftforge.fml.ModWorkManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.concurrent.Executor;

@Mixin(value = ClientModLoader.class, remap = false)
public final class ClientModLoaderMixin {
    @Redirect(
        method = "lambda$begin$1",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraftforge/fml/ModLoader;gatherAndInitializeMods(Lnet/minecraftforge/fml/ModWorkManager$DrivenExecutor;Ljava/util/concurrent/Executor;Ljava/lang/Runnable;)V"
        )
    )
    private static void metalmc$gatherNoEarlyRender(ModLoader loader, ModWorkManager.DrivenExecutor sync, Executor parallel, Runnable periodic) {
        loader.gatherAndInitializeMods(sync, parallel, MetalMCMod.isMacOS() ? () -> {} : periodic);
    }

    @Redirect(
        method = "lambda$startModLoading$5",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraftforge/fml/ModLoader;loadMods(Lnet/minecraftforge/fml/ModWorkManager$DrivenExecutor;Ljava/util/concurrent/Executor;Ljava/lang/Runnable;)V"
        )
    )
    private static void metalmc$loadModsNoEarlyRender(ModLoader loader, ModWorkManager.DrivenExecutor sync, Executor parallel, Runnable periodic) {
        loader.loadMods(sync, parallel, MetalMCMod.isMacOS() ? () -> {} : periodic);
    }

    @Redirect(
        method = "lambda$finishModLoading$6",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraftforge/fml/ModLoader;finishMods(Lnet/minecraftforge/fml/ModWorkManager$DrivenExecutor;Ljava/util/concurrent/Executor;Ljava/lang/Runnable;)V"
        )
    )
    private static void metalmc$finishModsNoEarlyRender(ModLoader loader, ModWorkManager.DrivenExecutor sync, Executor parallel, Runnable periodic) {
        loader.finishMods(sync, parallel, MetalMCMod.isMacOS() ? () -> {} : periodic);
    }
}
