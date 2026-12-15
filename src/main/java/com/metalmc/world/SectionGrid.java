package com.metalmc.world;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.Level;

/**
 * Toroidal grid of RenderSections covering (2*renderDistance + 1)^2 columns x heightSections.
 */
public final class SectionGrid {
    private final int renderDistance;
    private final int widthXZ;
    private final int minSectionY;
    private final int maxSectionY;
    private final int heightY;
    private final ChunkAreaManager areaManager;
    private final RenderSection[] sections;

    private int centerSecX = Integer.MIN_VALUE;
    private int centerSecZ = Integer.MIN_VALUE;

    public SectionGrid(Level level, int renderDistance, ChunkAreaManager areaManager) {
        this.renderDistance = Math.max(2, renderDistance);
        this.widthXZ = this.renderDistance * 2 + 1;
        this.minSectionY = level.getMinSection();
        this.maxSectionY = level.getMaxSection();
        this.heightY = Math.max(1, this.maxSectionY - this.minSectionY);
        this.areaManager = areaManager;
        this.sections = new RenderSection[this.widthXZ * this.widthXZ * this.heightY];
        for (int i = 0; i < this.sections.length; i++) {
            this.sections[i] = new RenderSection(i);
        }
    }

    private int index(int gx, int gy, int gz) {
        return (gz * this.widthXZ + gx) * this.heightY + gy;
    }

    public int totalSections() {
        return this.sections.length;
    }

    public int minSectionY() { return this.minSectionY; }
    public int maxSectionY() { return this.maxSectionY; }
    public int renderDistance() { return this.renderDistance; }

    public boolean repositionCamera(long ctx, double camX, double camZ) {
        int newCenterX = SectionPos.blockToSectionCoord((int) Math.floor(camX));
        int newCenterZ = SectionPos.blockToSectionCoord((int) Math.floor(camZ));
        if (newCenterX == this.centerSecX && newCenterZ == this.centerSecZ) {
            return false;
        }

        boolean initial = (this.centerSecX == Integer.MIN_VALUE);
        this.centerSecX = newCenterX;
        this.centerSecZ = newCenterZ;

        boolean anyColumnChanged = initial;
        for (int dz = -this.renderDistance; dz <= this.renderDistance; dz++) {
            int worldZ = newCenterZ + dz;
            int gz = Math.floorMod(worldZ, this.widthXZ);
            for (int dx = -this.renderDistance; dx <= this.renderDistance; dx++) {
                int worldX = newCenterX + dx;
                int gx = Math.floorMod(worldX, this.widthXZ);

                RenderSection baseSec = this.sections[index(gx, 0, gz)];
                if (initial || baseSec.chunkX() != worldX || baseSec.chunkZ() != worldZ) {
                    anyColumnChanged = true;
                    for (int gy = 0; gy < this.heightY; gy++) {
                        int worldY = this.minSectionY + gy;
                        RenderSection sec = this.sections[index(gx, gy, gz)];
                        if (!initial) {
                            sec.resetBuffers(ctx);
                        }
                        ChunkArea area = this.areaManager.getOrCreateForSection(worldX, worldY, worldZ);
                        sec.setPosition(worldX, worldY, worldZ, area);
                    }
                }
            }
        }

        if (anyColumnChanged) {
            rewireNeighbors();
            this.areaManager.pruneOutsideRadius(ctx, newCenterX, newCenterZ, this.renderDistance);
        }
        return anyColumnChanged;
    }

    private void rewireNeighbors() {
        for (int dz = -this.renderDistance; dz <= this.renderDistance; dz++) {
            int worldZ = this.centerSecZ + dz;
            int gz = Math.floorMod(worldZ, this.widthXZ);
            for (int dx = -this.renderDistance; dx <= this.renderDistance; dx++) {
                int worldX = this.centerSecX + dx;
                int gx = Math.floorMod(worldX, this.widthXZ);

                RenderSection west = (dx > -this.renderDistance)
                    ? this.sections[index(Math.floorMod(worldX - 1, this.widthXZ), 0, gz)] : null;
                RenderSection east = (dx < this.renderDistance)
                    ? this.sections[index(Math.floorMod(worldX + 1, this.widthXZ), 0, gz)] : null;
                RenderSection north = (dz > -this.renderDistance)
                    ? this.sections[index(gx, 0, Math.floorMod(worldZ - 1, this.widthXZ))] : null;
                RenderSection south = (dz < this.renderDistance)
                    ? this.sections[index(gx, 0, Math.floorMod(worldZ + 1, this.widthXZ))] : null;

                int baseIdx = index(gx, 0, gz);
                int wIdx = (west != null) ? west.gridIndex : -1;
                int eIdx = (east != null) ? east.gridIndex : -1;
                int nIdx = (north != null) ? north.gridIndex : -1;
                int sIdx = (south != null) ? south.gridIndex : -1;

                for (int gy = 0; gy < this.heightY; gy++) {
                    RenderSection sec = this.sections[baseIdx + gy];
                    sec.setAdjacent(Direction.DOWN, (gy > 0) ? this.sections[baseIdx + gy - 1] : null);
                    sec.setAdjacent(Direction.UP, (gy + 1 < this.heightY) ? this.sections[baseIdx + gy + 1] : null);
                    sec.setAdjacent(Direction.WEST, (wIdx >= 0) ? this.sections[wIdx + gy] : null);
                    sec.setAdjacent(Direction.EAST, (eIdx >= 0) ? this.sections[eIdx + gy] : null);
                    sec.setAdjacent(Direction.NORTH, (nIdx >= 0) ? this.sections[nIdx + gy] : null);
                    sec.setAdjacent(Direction.SOUTH, (sIdx >= 0) ? this.sections[sIdx + gy] : null);
                }
            }
        }
    }

    public RenderSection getSectionAtSectionPos(int sx, int sy, int sz) {
        if (this.centerSecX == Integer.MIN_VALUE) return null;
        if (sy < this.minSectionY || sy >= this.maxSectionY) return null;
        if (Math.abs(sx - this.centerSecX) > this.renderDistance || Math.abs(sz - this.centerSecZ) > this.renderDistance) {
            return null;
        }
        int gx = Math.floorMod(sx, this.widthXZ);
        int gz = Math.floorMod(sz, this.widthXZ);
        return this.sections[index(gx, sy - this.minSectionY, gz)];
    }

    public RenderSection getSectionAtBlockPos(BlockPos pos) {
        return getSectionAtSectionPos(
            pos.getX() >> 4,
            pos.getY() >> 4,
            pos.getZ() >> 4
        );
    }

    public void setDirty(int sx, int sy, int sz, boolean important) {
        RenderSection sec = getSectionAtSectionPos(sx, sy, sz);
        if (sec != null) {
            sec.setDirty(important);
        }
    }

    public void setColumnDirty(int chunkX, int chunkZ, boolean important) {
        if (this.centerSecX == Integer.MIN_VALUE) return;
        if (Math.abs(chunkX - this.centerSecX) > this.renderDistance || Math.abs(chunkZ - this.centerSecZ) > this.renderDistance) {
            return;
        }
        int gx = Math.floorMod(chunkX, this.widthXZ);
        int gz = Math.floorMod(chunkZ, this.widthXZ);
        int baseIdx = index(gx, 0, gz);
        for (int gy = 0; gy < this.heightY; gy++) {
            this.sections[baseIdx + gy].setDirty(important);
        }
    }

    public void clear(long ctx) {
        for (RenderSection sec : this.sections) {
            sec.markDisposed(ctx);
        }
    }
}
