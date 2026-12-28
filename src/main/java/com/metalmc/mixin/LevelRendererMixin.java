package com.metalmc.mixin;

import com.metalmc.MetalMCMod;
import com.metalmc.render.MRenderSystem;
import com.metalmc.world.MWorldRenderer;
import com.metalmc.world.TerrainRenderType;
import com.mojang.blaze3d.vertex.PoseStack;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderBuffers;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.BlockDestructionProgress;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.Slice;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.SortedSet;

/**
 * Zero-reflection LevelRenderer integration delegating chunk setup, compilation, terrain draws,
 * and visible block entities to MWorldRenderer while preserving Forge render stages.
 */
@Mixin(LevelRenderer.class)
public abstract class LevelRendererMixin {
    @Shadow @Final private Long2ObjectMap<SortedSet<BlockDestructionProgress>> destructionProgress;

    @Unique
    private MWorldRenderer metalmc$worldRenderer;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void metalmc$init(
        Minecraft minecraft,
        EntityRenderDispatcher entityRenderDispatcher,
        BlockEntityRenderDispatcher blockEntityRenderDispatcher,
        RenderBuffers renderBuffers,
        CallbackInfo ci
    ) {
        if (MetalMCMod.isMacOS()) {
            this.metalmc$worldRenderer = MWorldRenderer.init(
                entityRenderDispatcher, blockEntityRenderDispatcher, renderBuffers
            );
        }
    }

    @Inject(method = "setLevel", at = @At("HEAD"))
    private void metalmc$setLevel(ClientLevel level, CallbackInfo ci) {
        if (MetalMCMod.isMacOS() && this.metalmc$worldRenderer != null) {
            this.metalmc$worldRenderer.setLevel(level);
        }
    }

    @Inject(method = "allChanged", at = @At("HEAD"))
    private void metalmc$onAllChanged(CallbackInfo ci) {
        if (MetalMCMod.isMacOS() && this.metalmc$worldRenderer != null) {
            this.metalmc$worldRenderer.allChanged();
        }
    }

    @Inject(method = "renderLevel", at = @At("HEAD"))
    private void metalmc$beforeRenderLevel(
        PoseStack poseStack, float partialTick, long finishNanoTime, boolean renderBlockOutline,
        Camera camera, GameRenderer gameRenderer, LightTexture lightTexture, Matrix4f projectionMatrix,
        CallbackInfo ci
    ) {
        if (MetalMCMod.isMacOS()) {
            MRenderSystem.setGuiRenderPass(false);
            String gfx = "unknown";
            try {
                Minecraft mc = Minecraft.getInstance();
                if (mc != null && mc.options != null) {
                    gfx = String.valueOf(mc.options.graphicsMode().get());
                }
            } catch (Throwable ignored) {}
            MRenderSystem.diagOnWorldFrameStart(gfx);
            if (this.metalmc$worldRenderer != null) {
                this.metalmc$worldRenderer.setPartialTick(partialTick);
            }
        }
    }

    @Inject(method = "renderLevel", at = @At("RETURN"))
    private void metalmc$afterRenderLevel(
        PoseStack poseStack, float partialTick, long finishNanoTime, boolean renderBlockOutline,
        Camera camera, GameRenderer gameRenderer, LightTexture lightTexture, Matrix4f projectionMatrix,
        CallbackInfo ci
    ) {
        if (MetalMCMod.isMacOS()) {
            MRenderSystem.diagOnWorldFrameEnd();
            MRenderSystem.setGuiRenderPass(true);
        }
    }

    @Inject(method = "setupRender", at = @At("HEAD"), cancellable = true)
    private void metalmc$setupRender(
        Camera camera, Frustum frustum, boolean hasCapturedFrustum, boolean isSpectator, CallbackInfo ci
    ) {
        if (!MetalMCMod.isMacOS() || this.metalmc$worldRenderer == null) return;
        this.metalmc$worldRenderer.setupRenderer(camera, frustum, hasCapturedFrustum, isSpectator);
        ci.cancel();
    }

    @Inject(method = "compileChunks", at = @At("HEAD"), cancellable = true)
    private void metalmc$compileChunks(Camera camera, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS() || this.metalmc$worldRenderer == null) return;
        this.metalmc$worldRenderer.uploadSections();
        ci.cancel();
    }

    @Inject(
        method = "renderChunkLayer",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/ShaderInstance;clear()V", shift = At.Shift.BEFORE)
    )
    private void metalmc$renderSectionLayer(
        RenderType renderType, PoseStack poseStack, double camX, double camY, double camZ,
        Matrix4f projectionMatrix, CallbackInfo ci
    ) {
        if (!MetalMCMod.isMacOS() || this.metalmc$worldRenderer == null) return;
        TerrainRenderType trt = TerrainRenderType.get(renderType);
        if (trt != null) {
            this.metalmc$worldRenderer.renderSectionLayer(
                trt, camX, camY, camZ, poseStack.last().pose(), projectionMatrix
            );
        }
    }

    @Redirect(
        method = "renderLevel",
        slice = @Slice(
            from = @At(value = "CONSTANT", args = "stringValue=blockentities"),
            to = @At(value = "CONSTANT", args = "stringValue=destroyProgress")
        ),
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/blockentity/BlockEntityRenderDispatcher;render(Lnet/minecraft/world/level/block/entity/BlockEntity;FLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;)V"
        )
    )
    private void metalmc$skipVanillaBlockEntityLoops(
        BlockEntityRenderDispatcher dispatcher, BlockEntity be, float partialTick,
        PoseStack poseStack, MultiBufferSource bufferSource
    ) {
        if (!MetalMCMod.isMacOS()) {
            dispatcher.render(be, partialTick, poseStack, bufferSource);
        }
    }

    @Inject(
        method = "renderLevel",
        at = @At(value = "CONSTANT", args = "stringValue=destroyProgress", shift = At.Shift.BEFORE)
    )
    private void metalmc$renderVisibleBlockEntities(
        PoseStack poseStack, float partialTick, long finishNanoTime, boolean renderBlockOutline,
        Camera camera, GameRenderer gameRenderer, LightTexture lightTexture, Matrix4f projectionMatrix,
        CallbackInfo ci
    ) {
        if (MetalMCMod.isMacOS() && this.metalmc$worldRenderer != null) {
            this.metalmc$worldRenderer.renderBlockEntities(poseStack, camera.getPosition(), this.destructionProgress);
        }
    }

    @Inject(method = "setSectionDirty(IIIZ)V", at = @At("HEAD"), cancellable = true)
    private void metalmc$setSectionDirtyImmediate(int x, int y, int z, boolean important, CallbackInfo ci) {
        if (MetalMCMod.isMacOS() && this.metalmc$worldRenderer != null) {
            this.metalmc$worldRenderer.setSectionDirty(x, y, z, important);
            ci.cancel();
        }
    }

    @Inject(method = "setSectionDirty(III)V", at = @At("HEAD"), cancellable = true)
    private void metalmc$setSectionDirty(int x, int y, int z, CallbackInfo ci) {
        if (MetalMCMod.isMacOS() && this.metalmc$worldRenderer != null) {
            this.metalmc$worldRenderer.setSectionDirty(x, y, z, false);
            ci.cancel();
        }
    }

    @Inject(method = "setSectionDirtyWithNeighbors", at = @At("HEAD"), cancellable = true)
    private void metalmc$setSectionDirtyWithNeighbors(int x, int y, int z, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS() || this.metalmc$worldRenderer == null) return;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dy = -1; dy <= 1; dy++) {
                for (int dz = -1; dz <= 1; dz++) {
                    this.metalmc$worldRenderer.setSectionDirty(x + dx, y + dy, z + dz, false);
                }
            }
        }
        ci.cancel();
    }

    @Inject(method = "isChunkCompiled", at = @At("HEAD"), cancellable = true)
    private void metalmc$isChunkCompiled(BlockPos pos, CallbackInfoReturnable<Boolean> cir) {
        if (MetalMCMod.isMacOS() && this.metalmc$worldRenderer != null) {
            cir.setReturnValue(this.metalmc$worldRenderer.isSectionCompiled(pos));
        }
    }

    @Inject(method = "getChunkStatistics", at = @At("HEAD"), cancellable = true)
    private void metalmc$getChunkStatistics(CallbackInfoReturnable<String> cir) {
        if (MetalMCMod.isMacOS() && this.metalmc$worldRenderer != null) {
            cir.setReturnValue(this.metalmc$worldRenderer.getChunkStatistics());
        }
    }

    @Inject(method = "countRenderedChunks", at = @At("HEAD"), cancellable = true)
    private void metalmc$countRenderedChunks(CallbackInfoReturnable<Integer> cir) {
        if (MetalMCMod.isMacOS() && this.metalmc$worldRenderer != null) {
            cir.setReturnValue(this.metalmc$worldRenderer.getVisibleSectionsCount());
        }
    }

    @Inject(method = "hasRenderedAllChunks", at = @At("HEAD"), cancellable = true)
    private void metalmc$hasRenderedAllChunks(CallbackInfoReturnable<Boolean> cir) {
        if (MetalMCMod.isMacOS() && this.metalmc$worldRenderer != null) {
            cir.setReturnValue(
                !this.metalmc$worldRenderer.graphNeedsUpdate()
                    && this.metalmc$worldRenderer.getTaskDispatcher().isIdle()
            );
        }
    }
}
