package com.metalmc.mixin;

import com.metalmc.MetalMCMod;
import com.metalmc.render.MRenderSystem;
import com.metalmc.world.MWorldRenderer;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexBuffer;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectListIterator;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.chunk.ChunkRenderDispatcher;
import net.minecraft.core.SectionPos;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

@Mixin(LevelRenderer.class)
public abstract class LevelRendererMixin {
    @Shadow @Final private Minecraft minecraft;
    @Shadow @Final private ObjectArrayList<?> renderChunksInFrustum;
    @Shadow private ChunkRenderDispatcher chunkRenderDispatcher;
    @Shadow private double xTransparentOld;
    @Shadow private double yTransparentOld;
    @Shadow private double zTransparentOld;

    @Unique private static volatile Field metalmc$chunkInfoField = null;

    @Unique
    private static ChunkRenderDispatcher.RenderChunk metalmc$extractChunk(Object infoObj) {
        Field f = metalmc$chunkInfoField;
        if (f == null) {
            for (Field cand : infoObj.getClass().getDeclaredFields()) {
                if (cand.getType() == ChunkRenderDispatcher.RenderChunk.class) {
                    cand.setAccessible(true);
                    metalmc$chunkInfoField = cand;
                    f = cand;
                    break;
                }
            }
        }
        if (f == null) return null;
        try {
            return (ChunkRenderDispatcher.RenderChunk) f.get(infoObj);
        } catch (IllegalAccessException e) {
            return null;
        }
    }

    @Inject(method = "allChanged", at = @At("HEAD"))
    private void metalmc$onAllChanged(CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            MWorldRenderer.clearAllAreas(MRenderSystem.ctx());
        }
    }

    @Inject(method = "setupRender", at = @At("HEAD"))
    private void metalmc$onSetupRender(
        net.minecraft.client.Camera camera,
        net.minecraft.client.renderer.culling.Frustum frustum,
        boolean hasCapturedFrustum,
        boolean isSpectator,
        CallbackInfo ci
    ) {
        if (MetalMCMod.isMacOS()) {
            MWorldRenderer.onSetupRender(frustum);
        }
    }

    @Inject(method = "needsUpdate", at = @At("HEAD"))
    private void metalmc$onNeedsUpdate(CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            MWorldRenderer.onNeedsUpdate();
        }
    }

    @Inject(method = "renderChunkLayer", at = @At("HEAD"), cancellable = true)
    private void metalmc$renderChunkLayer(
        RenderType renderType, PoseStack poseStack, double camX, double camY, double camZ, Matrix4f projectionMatrix, CallbackInfo ci
    ) {
        if (!MetalMCMod.isMacOS()) return;
        long ctx = MRenderSystem.ctx();
        if (ctx == 0L) return;

        renderType.setupRenderState();
        boolean isTranslucent = (renderType == RenderType.translucent());

        if (isTranslucent) {
            this.minecraft.getProfiler().push("translucent_sort");
            double dx = camX - this.xTransparentOld;
            double dy = camY - this.yTransparentOld;
            double dz = camZ - this.zTransparentOld;
            if (dx * dx + dy * dy + dz * dz > 1.0D) {
                int sx = SectionPos.posToSectionCoord(camX);
                int sy = SectionPos.posToSectionCoord(camY);
                int sz = SectionPos.posToSectionCoord(camZ);
                boolean movedSection = sx != SectionPos.posToSectionCoord(this.xTransparentOld)
                    || sz != SectionPos.posToSectionCoord(this.zTransparentOld)
                    || sy != SectionPos.posToSectionCoord(this.yTransparentOld);
                this.xTransparentOld = camX;
                this.yTransparentOld = camY;
                this.zTransparentOld = camZ;
                int resorted = 0;
                for (Object infoObj : this.renderChunksInFrustum) {
                    if (resorted >= 15) break;
                    ChunkRenderDispatcher.RenderChunk chunk = metalmc$extractChunk(infoObj);
                    if (chunk != null && (movedSection || chunk.getCompiledChunk().isEmpty(renderType))) {
                        if (chunk.resortTransparency(renderType, this.chunkRenderDispatcher)) {
                            resorted++;
                        }
                    }
                }
            }
            this.minecraft.getProfiler().pop();
        }

        this.minecraft.getProfiler().push("metalmc_area_batch");
        List<MWorldRenderer.SectionSlot> slots = new ArrayList<>(this.renderChunksInFrustum.size());
        boolean forward = !isTranslucent;
        ObjectListIterator<?> it = this.renderChunksInFrustum.listIterator(forward ? 0 : this.renderChunksInFrustum.size());
        while (forward ? it.hasNext() : it.hasPrevious()) {
            Object infoObj = forward ? it.next() : it.previous();
            ChunkRenderDispatcher.RenderChunk chunk = metalmc$extractChunk(infoObj);
            if (chunk == null || chunk.getCompiledChunk().isEmpty(renderType)) continue;
            VertexBuffer vb = chunk.getBuffer(renderType);
            if (vb instanceof MWorldRenderer.SectionBufferAccess access) {
                MWorldRenderer.SectionSlot slot = access.metalmc$getSectionSlot();
                if (slot != null && slot.indexCount > 0) {
                    slots.add(slot);
                }
            }
        }

        MWorldRenderer.renderBatchedSections(ctx, slots, poseStack, camX, camY, camZ, projectionMatrix);

        this.minecraft.getProfiler().pop();
        renderType.clearRenderState();
        ci.cancel();
    }
}
