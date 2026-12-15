package com.metalmc.mixin;

import com.metalmc.MetalMCMod;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(BlockEntityRenderDispatcher.class)
public final class BlockEntityCullingMixin {
    private static final double CULL_DIST = parseCullDist("metalmc.cullTileEntityDist", 48.0);
    private static final double CULL_DIST_SQ = CULL_DIST * CULL_DIST;

    @Shadow public Camera camera;

    private static double parseCullDist(String prop, double def) {
        String v = System.getProperty(prop);
        if (v == null || v.isBlank()) return def;
        try { return Math.max(0.0, Double.parseDouble(v.trim())); } catch (NumberFormatException e) { return def; }
    }

    @Inject(method = "render", at = @At("HEAD"), cancellable = true)
    private <E extends BlockEntity> void metalmc$cullDistantBlockEntity(
        E blockEntity, float partialTick, PoseStack poseStack, MultiBufferSource bufferSource, CallbackInfo ci
    ) {
        if (!MetalMCMod.isMacOS() || CULL_DIST <= 0.0 || blockEntity == null || this.camera == null) {
            return;
        }
        Vec3 camPos = this.camera.getPosition();
        BlockPos pos = blockEntity.getBlockPos();
        double dx = (pos.getX() + 0.5) - camPos.x;
        double dy = (pos.getY() + 0.5) - camPos.y;
        double dz = (pos.getZ() + 0.5) - camPos.z;
        if (dx * dx + dy * dy + dz * dz > CULL_DIST_SQ) {
            ci.cancel();
        }
    }
}
