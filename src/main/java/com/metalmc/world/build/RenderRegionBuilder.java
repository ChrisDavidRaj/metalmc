package com.metalmc.world.build;

import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.lighting.LayerLightEventListener;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraftforge.client.model.data.ModelData;
import net.minecraftforge.client.model.data.ModelDataManager;

import java.util.HashMap;
import java.util.Map;

/**
 * Main-thread snapshot builder creating immutable RenderRegions for background workers.
 */
public final class RenderRegionBuilder {
    private RenderRegionBuilder() {}

    @SuppressWarnings("unchecked")
    public static RenderRegion createRegion(ClientLevel level, int secX, int secY, int secZ) {
        if (level == null) return null;
        ClientChunkCache chunkSource = level.getChunkSource();
        LevelChunk centerChunk = chunkSource.getChunk(secX, secZ, ChunkStatus.FULL, false);
        if (centerChunk == null) return null;

        int minSec = level.getMinSection();
        int maxSec = level.getMaxSection();
        int centerRelY = secY - minSec;
        LevelChunkSection[] centerSections = centerChunk.getSections();
        if (centerRelY < 0 || centerRelY >= centerSections.length) return null;

        LevelChunkSection centerSec = centerSections[centerRelY];
        if (centerSec == null || centerSec.hasOnlyAir()) {
            return null;
        }

        int startX = secX - 1;
        int startY = secY - 1;
        int startZ = secZ - 1;

        PalettedContainer<BlockState>[] blockStates = new PalettedContainer[27];
        DataLayer[] blockLights = new DataLayer[27];
        DataLayer[] skyLights = new DataLayer[27];

        LevelLightEngine lightEngine = level.getLightEngine();
        LayerLightEventListener blockListener = lightEngine.getLayerListener(LightLayer.BLOCK);
        LayerLightEventListener skyListener = lightEngine.getLayerListener(LightLayer.SKY);
        ModelDataManager modelDataManager = level.getModelDataManager();

        Map<BlockPos, BlockEntity> blockEntitySnapshot = null;
        Map<BlockPos, ModelData> modelDataSnapshot = null;

        LevelChunk[][] chunks = new LevelChunk[3][3];
        for (int dx = 0; dx < 3; dx++) {
            for (int dz = 0; dz < 3; dz++) {
                int cx = startX + dx;
                int cz = startZ + dz;
                LevelChunk chunk = (dx == 1 && dz == 1)
                    ? centerChunk
                    : chunkSource.getChunk(cx, cz, ChunkStatus.FULL, false);
                chunks[dx][dz] = chunk;
                if (chunk == null) continue;

                if (dx == 1 && dz == 1) {
                    Map<BlockPos, BlockEntity> beMap = chunk.getBlockEntities();
                    if (!beMap.isEmpty()) {
                        for (Map.Entry<BlockPos, BlockEntity> e : beMap.entrySet()) {
                            BlockPos pos = e.getKey();
                            if ((pos.getY() >> 4) == secY) {
                                if (blockEntitySnapshot == null) blockEntitySnapshot = new HashMap<>();
                                blockEntitySnapshot.put(pos, e.getValue());
                            }
                        }
                    }
                }

                if (modelDataManager != null) {
                    Map<BlockPos, ModelData> colMd = modelDataManager.getAt(new ChunkPos(cx, cz));
                    if (colMd != null && !colMd.isEmpty()) {
                        if (modelDataSnapshot == null) modelDataSnapshot = new HashMap<>();
                        modelDataSnapshot.putAll(colMd);
                    }
                }
            }
        }

        for (int dy = 0; dy < 3; dy++) {
            int sy = startY + dy;
            int relY = sy - minSec;
            boolean yInRange = (sy >= minSec && sy < maxSec);
            for (int dz = 0; dz < 3; dz++) {
                int sz = startZ + dz;
                for (int dx = 0; dx < 3; dx++) {
                    int sx = startX + dx;
                    int idx = (dy * 3 + dz) * 3 + dx;

                    if (yInRange) {
                        LevelChunk chunk = chunks[dx][dz];
                        if (chunk != null) {
                            LevelChunkSection[] secs = chunk.getSections();
                            if (relY >= 0 && relY < secs.length) {
                                LevelChunkSection sec = secs[relY];
                                if (sec != null && !sec.hasOnlyAir()) {
                                    blockStates[idx] = sec.getStates().copy();
                                }
                            }
                        }
                    }

                    SectionPos spos = SectionPos.of(sx, sy, sz);
                    DataLayer bl = blockListener.getDataLayerData(spos);
                    if (bl != null) {
                        blockLights[idx] = bl.copy();
                    }
                    DataLayer sl = skyListener.getDataLayerData(spos);
                    if (sl != null) {
                        skyLights[idx] = sl.copy();
                    }
                }
            }
        }

        return new RenderRegion(
            level, startX, startY, startZ,
            blockStates, blockLights, skyLights,
            blockEntitySnapshot, modelDataSnapshot
        );
    }
}
