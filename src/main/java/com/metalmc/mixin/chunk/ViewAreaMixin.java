package com.metalmc.mixin.chunk;

import com.metalmc.MetalMCMod;
import com.metalmc.world.MWorldRenderer;
import com.mojang.blaze3d.vertex.VertexBuffer;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ViewArea;
import net.minecraft.client.renderer.chunk.ChunkRenderDispatcher;
import net.minecraft.core.BlockPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Marks RenderChunk section VertexBuffers with region/layer metadata and redirects
 * ViewArea.setDirty notifications to MWorldRenderer.
 */
@Mixin(ViewArea.class)
public abstract class ViewAreaMixin {
    @Shadow public ChunkRenderDispatcher.RenderChunk[] chunks;

    @Unique
    private void metalmc$markAllSections() {
        if (this.chunks == null) return;
        for (ChunkRenderDispatcher.RenderChunk chunk : this.chunks) {
            if (chunk == null) continue;
            BlockPos origin = chunk.getOrigin();
            for (RenderType rt : RenderType.chunkBufferLayers()) {
                VertexBuffer vb = chunk.getBuffer(rt);
                if (vb instanceof MWorldRenderer.SectionBufferAccess access) {
                    access.metalmc$markChunkSection(origin, MWorldRenderer.layerIndex(rt));
                }
            }
        }
    }

    @Inject(method = "createChunks", at = @At("RETURN"))
    private void metalmc$onCreateChunks(ChunkRenderDispatcher dispatcher, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            metalmc$markAllSections();
        }
    }

    @Inject(method = "repositionCamera", at = @At("RETURN"))
    private void metalmc$onRepositionCamera(double x, double z, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            metalmc$markAllSections();
        }
    }

    @Inject(method = "setDirty", at = @At("HEAD"))
    private void metalmc$onSetDirty(int sectionX, int sectionY, int sectionZ, boolean urgent, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            MWorldRenderer.setSectionDirty(sectionX, sectionY, sectionZ, urgent);
        }
    }
}
