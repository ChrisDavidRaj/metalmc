package com.metalmc.mixin;

import com.metalmc.MetalMCMod;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(EntityRenderDispatcher.class)
public final class EntityCullingMixin {
    private static final double CULL_DIST = parseCullDist("metalmc.cullEntityDist", 48.0);
    private static final double CULL_DIST_SQ = CULL_DIST * CULL_DIST;

    private static double parseCullDist(String prop, double def) {
        String v = System.getProperty(prop);
        if (v == null || v.isBlank()) return def;
        try { return Math.max(0.0, Double.parseDouble(v.trim())); } catch (NumberFormatException e) { return def; }
    }

    @Inject(method = "shouldRender", at = @At("HEAD"), cancellable = true)
    private <E extends Entity> void metalmc$cullDistantEntity(
        E entity, Frustum frustum, double camX, double camY, double camZ, CallbackInfoReturnable<Boolean> cir
    ) {
        if (!MetalMCMod.isMacOS() || CULL_DIST <= 0.0 || entity == null || entity.noCulling || entity instanceof LocalPlayer) {
            return;
        }
        double dx = entity.getX() - camX;
        double dy = entity.getY() - camY;
        double dz = entity.getZ() - camZ;
        if (dx * dx + dy * dy + dz * dz > CULL_DIST_SQ) {
            cir.setReturnValue(false);
        }
    }
}
