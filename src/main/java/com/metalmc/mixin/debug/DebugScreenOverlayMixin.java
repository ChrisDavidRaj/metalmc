package com.metalmc.mixin.debug;

import com.metalmc.MetalConfig;
import com.metalmc.MetalMCMod;
import com.metalmc.nativebridge.MetalNative;
import com.metalmc.render.MDrawer;
import com.metalmc.render.MRenderSystem;
import net.minecraft.client.gui.components.DebugScreenOverlay;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

/**
 * Adds Apple Metal 2.4 hardware name, profile, upscaling/pacing telemetry,
 * depth-stencil format, PSO cache, buffer/texture census, ring usage,
 * and staging telemetry lines to the F3 debug screen.
 */
@Mixin(DebugScreenOverlay.class)
public abstract class DebugScreenOverlayMixin {
    @Unique
    private static final long[] METALMC_STATS = new long[7];

    @Inject(method = "getSystemInformation", at = @At("RETURN"))
    private void metalmc$appendDebugInfo(CallbackInfoReturnable<List<String>> cir) {
        if (!MetalMCMod.isMacOS()) return;
        long ctx = MRenderSystem.ctx();
        if (ctx == 0L) return;

        List<String> list = cir.getReturnValue();
        if (list == null) return;

        MetalNative.getStats(ctx, METALMC_STATS);
        String devName = MetalNative.getDeviceName(ctx);
        String dsFmt = MetalNative.getDepthStencilFormatName(ctx);
        int refreshHz = (int) Math.round(MetalNative.getRefreshRateHz(ctx));
        MetalConfig cfg = MetalConfig.get();
        double ringUsedMb = MDrawer.ring().lastUsedBytes() / (1024.0 * 1024.0);
        double ringCapMb = MDrawer.ring().capacityBytes() / (1024.0 * 1024.0);
        double stagingMb = METALMC_STATS[5] / (1024.0 * 1024.0);

        list.add("");
        list.add("[MetalMC] Apple Metal 2.4: " + devName);
        list.add(String.format(
            "[MetalMC] Profile: %s | Scale: %.2fx | FSR: %s (CAS %.2f) | %dHz | DS: %s",
            cfg.effectiveProfile(),
            MRenderSystem.getRenderScale(),
            cfg.fsrUpscaling ? "ON" : "OFF",
            cfg.casSharpness,
            refreshHz,
            dsFmt
        ));
        list.add(String.format(
            "[MetalMC] PSOs: %d | Bufs: %d | Texs: %d | FBOs: %d",
            METALMC_STATS[3], METALMC_STATS[0], METALMC_STATS[1], METALMC_STATS[2]
        ));
        list.add(String.format(
            "[MetalMC] Ring: %.2f/%.1f MB | Staging: %.2f MB | Draws: %d",
            ringUsedMb, ringCapMb, stagingMb, METALMC_STATS[6]
        ));
    }
}
