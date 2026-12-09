package com.metalmc.mixin;

import com.metalmc.MetalMCMod;
import com.mojang.blaze3d.systems.TimerQuery;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Optional;

@Mixin(TimerQuery.class)
public abstract class TimerQueryMixin {
    @Inject(method = "getInstance", at = @At("HEAD"), cancellable = true)
    private static void metalmc$disableTimerQuery(CallbackInfoReturnable<Optional<TimerQuery>> cir) {
        if (MetalMCMod.isMacOS()) {
            cir.setReturnValue(Optional.empty());
        }
    }
}
