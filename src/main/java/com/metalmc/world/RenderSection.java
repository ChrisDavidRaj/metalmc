package com.metalmc.world;

import com.metalmc.world.build.task.ChunkTask;
import net.minecraft.core.Direction;

/**
 * Represents one 16x16x16 world chunk section in SectionGrid.
 */
public final class RenderSection {
    public final int gridIndex;
    public final DrawParameters[] drawParameters = new DrawParameters[TerrainRenderType.VALUES.length];
    public final RenderSection[] adjDirs = new RenderSection[6];

    private int chunkX;
    private int chunkY;
    private int chunkZ;
    private int xOffset;
    private int yOffset;
    private int zOffset;

    private ChunkArea chunkArea;
    private volatile CompiledSection compiledSection = CompiledSection.EMPTY;

    private boolean dirty;
    private boolean playerChanged;
    private boolean compiled;
    private volatile boolean disposed;

    // BFS traversal state (main thread only)
    public int lastFrame = -1;
    public int listedFrame = -1;
    public int culledFrame = -1;
    public byte entryDirs = 0;
    public byte traversedDirs = 0;
    public byte dirs = 0;
    public boolean inQueue = false;
    public ChunkTask runningTask;

    public RenderSection(int gridIndex) {
        this.gridIndex = gridIndex;
        for (int i = 0; i < this.drawParameters.length; i++) {
            this.drawParameters[i] = new DrawParameters();
        }
    }

    public void setPosition(int cx, int cy, int cz, ChunkArea area) {
        this.chunkX = cx;
        this.chunkY = cy;
        this.chunkZ = cz;
        this.xOffset = cx << 4;
        this.yOffset = cy << 4;
        this.zOffset = cz << 4;
        this.chunkArea = area;
        this.compiledSection = CompiledSection.EMPTY;
        this.dirty = true;
        this.playerChanged = false;
        this.compiled = false;
        this.disposed = false;
        this.lastFrame = -1;
        this.listedFrame = -1;
        this.culledFrame = -1;
        this.entryDirs = 0;
        this.traversedDirs = 0;
        this.inQueue = false;
    }

    public int chunkX() { return chunkX; }
    public int chunkY() { return chunkY; }
    public int chunkZ() { return chunkZ; }
    public int xOffset() { return xOffset; }
    public int yOffset() { return yOffset; }
    public int zOffset() { return zOffset; }
    public ChunkArea chunkArea() { return chunkArea; }

    public void setCompiledSection(CompiledSection compiledSection) {
        this.compiledSection = (compiledSection != null) ? compiledSection : CompiledSection.EMPTY;
        this.compiled = true;
    }

    public CompiledSection compiledSection() {
        return this.compiledSection;
    }

    public void setDirty(boolean important) {
        this.dirty = true;
        if (important) this.playerChanged = true;
    }

    public void setNotDirty() {
        this.dirty = false;
        this.playerChanged = false;
    }

    public boolean isDirty() { return this.dirty; }
    public boolean isPlayerChanged() { return this.playerChanged; }
    public boolean isCompiled() { return this.compiled; }
    public boolean isDisposed() { return this.disposed; }

    public boolean isCompletelyEmpty() {
        return this.compiled && this.compiledSection.hasNoGeometry();
    }

    public long visibilityMask() {
        return this.compiledSection.visibilityMask();
    }

    public boolean hasBlockEntities() {
        return !this.compiledSection.blockEntities().isEmpty();
    }

    public DrawParameters drawParameters(TerrainRenderType type) {
        return this.drawParameters[type.id];
    }

    public void cancelRunningTask() {
        if (this.runningTask != null) {
            this.runningTask.cancel();
            this.runningTask = null;
        }
    }

    public void resetBuffers(long ctx) {
        cancelRunningTask();
        for (int i = 0; i < this.drawParameters.length; i++) {
            this.drawParameters[i].reset(ctx);
        }
        this.compiledSection = CompiledSection.EMPTY;
        this.compiled = false;
        this.dirty = true;
        this.playerChanged = false;
    }

    public void markDisposed(long ctx) {
        this.disposed = true;
        resetBuffers(ctx);
    }

    public void setAdjacent(Direction dir, RenderSection neighbor) {
        this.adjDirs[dir.ordinal()] = neighbor;
    }

    public double distSqToCamera(double camX, double camY, double camZ) {
        double dx = (this.xOffset + 8.0) - camX;
        double dy = (this.yOffset + 8.0) - camY;
        double dz = (this.zOffset + 8.0) - camZ;
        return dx * dx + dy * dy + dz * dz;
    }
}
