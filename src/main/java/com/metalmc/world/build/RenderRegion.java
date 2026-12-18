package com.metalmc.world.build;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import net.minecraftforge.client.model.data.ModelData;
import net.minecraftforge.client.model.data.ModelDataManager;

import javax.annotation.Nullable;
import java.util.Map;

/**
 * Thread-safe immutable 3x3x3 section snapshot implementing BlockAndTintGetter
 * for lock-free background chunk meshing.
 */
public final class RenderRegion implements BlockAndTintGetter {
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();

    private final ClientLevel level;
    private final int startSecX;
    private final int startSecY;
    private final int startSecZ;
    private final int minBuildHeight;
    private final int height;

    private final PalettedContainer<BlockState>[] blockStates;
    private final DataLayer[] blockLightLayers;
    private final DataLayer[] skyLightLayers;
    private final Map<BlockPos, BlockEntity> blockEntities;
    private final Map<BlockPos, ModelData> modelDataMap;
    private final float[] shadesTrue = new float[6];
    private final float[] shadesFalse = new float[6];

    public RenderRegion(
        ClientLevel level,
        int startSecX,
        int startSecY,
        int startSecZ,
        PalettedContainer<BlockState>[] blockStates,
        DataLayer[] blockLightLayers,
        DataLayer[] skyLightLayers,
        Map<BlockPos, BlockEntity> blockEntities,
        Map<BlockPos, ModelData> modelDataMap
    ) {
        this.level = level;
        this.startSecX = startSecX;
        this.startSecY = startSecY;
        this.startSecZ = startSecZ;
        this.minBuildHeight = level.getMinBuildHeight();
        this.height = level.getHeight();
        this.blockStates = blockStates;
        this.blockLightLayers = blockLightLayers;
        this.skyLightLayers = skyLightLayers;
        this.blockEntities = blockEntities;
        this.modelDataMap = modelDataMap;
        for (Direction d : Direction.values()) {
            this.shadesTrue[d.ordinal()] = level.getShade(d, true);
            this.shadesFalse[d.ordinal()] = level.getShade(d, false);
        }
    }

    private int sectionIndex(int sx, int sy, int sz) {
        int dx = sx - this.startSecX;
        int dy = sy - this.startSecY;
        int dz = sz - this.startSecZ;
        if ((dx | dy | dz) < 0 || dx > 2 || dy > 2 || dz > 2) {
            return -1;
        }
        return (dy * 3 + dz) * 3 + dx;
    }

    @Override
    public BlockState getBlockState(BlockPos pos) {
        int idx = sectionIndex(pos.getX() >> 4, pos.getY() >> 4, pos.getZ() >> 4);
        if (idx < 0) return AIR;
        PalettedContainer<BlockState> container = this.blockStates[idx];
        return (container != null) ? container.get(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15) : AIR;
    }

    @Override
    public FluidState getFluidState(BlockPos pos) {
        return getBlockState(pos).getFluidState();
    }

    @Override
    @Nullable
    public BlockEntity getBlockEntity(BlockPos pos) {
        return (this.blockEntities != null) ? this.blockEntities.get(pos) : null;
    }

    public ModelData getModelData(BlockPos pos) {
        if (this.modelDataMap == null || this.modelDataMap.isEmpty()) {
            return ModelData.EMPTY;
        }
        return this.modelDataMap.getOrDefault(pos, ModelData.EMPTY);
    }

    @Override
    public int getBrightness(LightLayer lightType, BlockPos pos) {
        int idx = sectionIndex(pos.getX() >> 4, pos.getY() >> 4, pos.getZ() >> 4);
        if (idx < 0) {
            return (lightType == LightLayer.SKY) ? 15 : 0;
        }
        DataLayer dl = (lightType == LightLayer.SKY) ? this.skyLightLayers[idx] : this.blockLightLayers[idx];
        if (dl == null) {
            return 0;
        }
        return dl.get(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15);
    }

    @Override
    public int getRawBrightness(BlockPos pos, int ambientDarkening) {
        int sky = getBrightness(LightLayer.SKY, pos) - ambientDarkening;
        int block = getBrightness(LightLayer.BLOCK, pos);
        return Math.max(block, sky);
    }

    @Override
    public boolean canSeeSky(BlockPos pos) {
        return getBrightness(LightLayer.SKY, pos) >= 15;
    }

    @Override
    public float getShade(Direction direction, boolean shade) {
        return shade ? this.shadesTrue[direction.ordinal()] : this.shadesFalse[direction.ordinal()];
    }

    @Override
    public float getShade(float normalX, float normalY, float normalZ, boolean shade) {
        return this.level.getShade(normalX, normalY, normalZ, shade);
    }

    @Override
    public LevelLightEngine getLightEngine() {
        return this.level.getLightEngine();
    }

    @Override
    public int getBlockTint(BlockPos pos, ColorResolver colorResolver) {
        return this.level.getBlockTint(pos, colorResolver);
    }

    @Override
    public int getMinBuildHeight() {
        return this.minBuildHeight;
    }

    @Override
    public int getHeight() {
        return this.height;
    }

    @Override
    @Nullable
    public ModelDataManager getModelDataManager() {
        return null;
    }
}
