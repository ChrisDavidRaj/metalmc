package com.metalmc.mixin.chunk;

import com.metalmc.world.MWorldRenderer;
import net.minecraft.client.renderer.culling.Frustum;
import org.joml.FrustumIntersection;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Exposes JOML FrustumIntersection and camera origin to MWorldRenderer for [0, 1] clip-space culling.
 */
@Mixin(Frustum.class)
public abstract class FrustumMixin implements MWorldRenderer.FrustumAccess {
    @Shadow @Final private FrustumIntersection intersection;
    @Shadow private double camX;
    @Shadow private double camY;
    @Shadow private double camZ;

    @Unique
    @Override
    public boolean metalmc$testAabb(float minX, float minY, float minZ, float maxX, float maxY, float maxZ) {
        return this.intersection.testAab(
            (float) (minX - this.camX), (float) (minY - this.camY), (float) (minZ - this.camZ),
            (float) (maxX - this.camX), (float) (maxY - this.camY), (float) (maxZ - this.camZ)
        );
    }

    @Unique
    @Override
    public int metalmc$intersectAab(float minX, float minY, float minZ, float maxX, float maxY, float maxZ) {
        return this.intersection.intersectAab(
            (float) (minX - this.camX), (float) (minY - this.camY), (float) (minZ - this.camZ),
            (float) (maxX - this.camX), (float) (maxY - this.camY), (float) (maxZ - this.camZ)
        );
    }
}
