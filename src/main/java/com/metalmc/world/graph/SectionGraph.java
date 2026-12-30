package com.metalmc.world.graph;

import com.metalmc.world.ChunkArea;
import com.metalmc.world.MWorldRenderer;
import com.metalmc.world.RenderSection;
import com.metalmc.world.SectionGrid;
import com.metalmc.world.util.AreaSetQueue;
import com.metalmc.world.util.ResettableQueue;
import com.metalmc.world.util.StaticQueue;
import net.minecraft.client.Camera;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Mth;

import java.util.ArrayList;
import java.util.List;

/**
 * Allocation-free BFS occlusion & frustum culling graph over SectionGrid.
 */
public final class SectionGraph {
    private static final Direction[] DIRECTIONS = Direction.values();

    private final SectionGrid grid;
    private final ResettableQueue<RenderSection> bfsQueue;
    private final AreaSetQueue visibleAreas;
    private final StaticQueue<RenderSection> blockEntitySections;
    private final List<RenderSection> sectionsToCompile = new ArrayList<>(128);

    private int frameId = 1;
    private int totalVisibleSections = 0;
    private int renderedSections = 0;

    public SectionGraph(SectionGrid grid) {
        this.grid = grid;
        int cap = Math.max(512, grid.totalSections());
        this.bfsQueue = new ResettableQueue<>(cap);
        this.visibleAreas = new AreaSetQueue(Math.max(32, cap / 64));
        this.blockEntitySections = new StaticQueue<>(256);
    }

    public void update(Camera camera, MWorldRenderer.FrustumAccess frustum, boolean spectator) {
        this.frameId++;
        if (this.frameId == Integer.MAX_VALUE) {
            this.frameId = 1;
        }

        this.bfsQueue.clear();
        this.visibleAreas.clear();
        this.blockEntitySections.clear();
        this.sectionsToCompile.clear();
        this.renderedSections = 0;
        this.totalVisibleSections = 0;

        BlockPos camBlock = camera.getBlockPosition();
        int camSecX = SectionPos.blockToSectionCoord(camBlock.getX());
        int camSecY = Mth.clamp(
            SectionPos.blockToSectionCoord(camBlock.getY()),
            this.grid.minSectionY(),
            this.grid.maxSectionY() - 1
        );
        int camSecZ = SectionPos.blockToSectionCoord(camBlock.getZ());

        RenderSection start = this.grid.getSectionAtSectionPos(camSecX, camSecY, camSecZ);
        if (start == null) {
            return;
        }

        start.lastFrame = this.frameId;
        start.culledFrame = -1;
        start.entryDirs = 0x3F;
        start.traversedDirs = 0;
        start.dirs = 0;
        start.inQueue = true;
        this.bfsQueue.add(start);

        while (this.bfsQueue.hasNext()) {
            RenderSection section = this.bfsQueue.poll();
            section.inQueue = false;

            if (section.listedFrame != this.frameId) {
                section.listedFrame = this.frameId;
                this.totalVisibleSections++;

                if (!section.isCompiled() || section.isDirty()) {
                    this.sectionsToCompile.add(section);
                }

                if (!section.isCompletelyEmpty()) {
                    ChunkArea area = section.chunkArea();
                    if (area != null) {
                        this.visibleAreas.add(area);
                        area.addSection(section);
                        this.renderedSections++;
                    }
                }

                if (section.hasBlockEntities()) {
                    this.blockEntitySections.add(section);
                }
            }

            int newEntries = (section.entryDirs & ~section.traversedDirs) & 0x3F;
            if (newEntries == 0) {
                continue;
            }
            section.traversedDirs |= (byte) newEntries;

            int allowedOutMask = 0x3F;
            if (!spectator && section != start) {
                long visMask = section.visibilityMask();
                allowedOutMask = 0;
                for (int e = 0; e < 6; e++) {
                    if ((newEntries & (1 << e)) != 0) {
                        allowedOutMask |= (int) ((visMask >>> (e * 6)) & 0x3FL);
                    }
                }
            }

            for (int d = 0; d < DIRECTIONS.length; d++) {
                if ((allowedOutMask & (1 << d)) == 0) continue;

                RenderSection adj = section.adjDirs[d];
                if (adj == null || adj.culledFrame == this.frameId) continue;

                int oppOrd = DIRECTIONS[d].getOpposite().ordinal();
                byte entryBit = (byte) (1 << oppOrd);

                if (adj.lastFrame == this.frameId) {
                    adj.entryDirs |= entryBit;
                    if ((adj.entryDirs & ~adj.traversedDirs) != 0 && !adj.inQueue) {
                        adj.inQueue = true;
                        this.bfsQueue.add(adj);
                    }
                    continue;
                }

                ChunkArea adjArea = adj.chunkArea();
                if (adjArea != null && frustum != null) {
                    int areaState = adjArea.getOrComputeFrustumState(this.frameId, frustum);
                    if (areaState >= 0) {
                        adj.culledFrame = this.frameId;
                        continue;
                    }
                    if (areaState == -1) {
                        float sx = adj.xOffset();
                        float sy = adj.yOffset();
                        float sz = adj.zOffset();
                        if (!frustum.metalmc$testAabb(sx, sy, sz, sx + 16.0f, sy + 16.0f, sz + 16.0f)) {
                            adj.culledFrame = this.frameId;
                            continue;
                        }
                    }
                }

                adj.lastFrame = this.frameId;
                adj.culledFrame = -1;
                adj.entryDirs = entryBit;
                adj.traversedDirs = 0;
                adj.inQueue = true;
                this.bfsQueue.add(adj);
            }
        }
    }

    public AreaSetQueue visibleAreas() {
        return this.visibleAreas;
    }

    public StaticQueue<RenderSection> blockEntitySections() {
        return this.blockEntitySections;
    }

    public List<RenderSection> sectionsToCompile() {
        return this.sectionsToCompile;
    }

    public int totalVisibleSections() {
        return this.totalVisibleSections;
    }

    public int renderedSections() {
        return this.renderedSections;
    }
}
