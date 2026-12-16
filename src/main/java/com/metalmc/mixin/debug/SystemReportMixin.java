package com.metalmc.mixin.debug;

import com.metalmc.MetalMCMod;
import com.metalmc.nativebridge.MetalNative;
import com.metalmc.render.MRenderSystem;
import net.minecraft.SystemReport;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Records Apple Metal 2.4 backend & device name in Minecraft crash/system reports.
 */
@Mixin(SystemReport.class)
public abstract class SystemReportMixin {

    @Inject(method = "<init>", at = @At("RETURN"))
    private void metalmc$addMetalDetails(CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        SystemReport self = (SystemReport) (Object) this;
        long ctx = MRenderSystem.ctx();
        String dev = (ctx != 0L) ? MetalNative.getDeviceName(ctx) : "initializing";
        self.setDetail("MetalMC Backend", "Apple Metal 2.4 (" + dev + ")");
    }
}
