package com.metalmc.world;

import com.metalmc.MetalConfig;
import com.metalmc.memory.MRingBuffer;
import com.metalmc.nativebridge.MetalNative;
import com.metalmc.render.MCommandEncoder;
import com.metalmc.render.MDrawer;
import com.metalmc.render.MPipeline;
import com.metalmc.render.MRenderSystem;
import com.metalmc.world.buffer.MAreaBuffer;
import com.metalmc.world.build.RenderRegion;
import com.metalmc.world.build.RenderRegionBuilder;
import com.metalmc.world.build.task.ChunkTask;
import com.metalmc.world.build.task.CompileTask;
import com.metalmc.world.build.task.SortTask;
import com.metalmc.world.build.task.TaskDispatcher;
import com.metalmc.world.graph.SectionGraph;
import com.metalmc.world.util.AreaSetQueue;
import com.metalmc.world.util.StaticQueue;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.SheetedDecalTextureGenerator;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexMultiConsumer;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderBuffers;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.resources.model.ModelBakery;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.BlockDestructionProgress;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.SortedSet;

/**
 * Direct Metal world renderer managing toroidal SectionGrid, SectionGraph BFS occlusion/frustum culling,
 * async background chunk compilation, and single-JNI-per-layer MCommandEncoder chunk area submission.
 */
public final class MWorldRenderer {
    public interface FrustumAccess {
        boolean metalmc$testAabb(float minX, float minY, float minZ, float maxX, float maxY, float maxZ);
        int metalmc$intersectAab(float minX, float minY, float minZ, float maxX, float maxY, float maxZ);
    }

    public interface VisibilityAccess {
        long metalmc$getMask();
    }

    private static final int MAX_TRANSLUCENT_SORTS_PER_FRAME = 15;
    private static final int CMD_STRIDE_BYTES = 24;
    private static final MPipeline[] LAYER_PIPELINES = new MPipeline[TerrainRenderType.VALUES.length];

    static {
        for (TerrainRenderType trt : TerrainRenderType.VALUES) {
            LAYER_PIPELINES[trt.id] = new MPipeline(
                TerrainVertexFormat.SHADER_KIND_COMPACT, trt.name(), trt.alphaCutout, true, false, true
            );
        }
    }

    private static volatile MWorldRenderer INSTANCE;
    private static int ringOverflowLogs = 0;

    private final Minecraft minecraft;
    private final EntityRenderDispatcherRef entityDispatcherRef;
    private final BlockEntityRenderDispatcher blockEntityRenderDispatcher;
    private final RenderBuffers renderBuffers;

    private final ChunkAreaManager areaManager = new ChunkAreaManager();
    private final TaskDispatcher taskDispatcher = new TaskDispatcher();
    private final ArrayDeque<ChunkTask.Result> deferredResults = new ArrayDeque<>();
    private final Set<BlockEntity> globalBlockEntities = new HashSet<>();

    // Reusable per-frame containers (zero steady-state GC)
    private final List<ChunkArea> frameAreas = new ArrayList<>(64);
    private final List<RenderSection> sortCandidates = new ArrayList<>(64);
    private final List<RenderSection> sectionOrder = new ArrayList<>(256);

    private ClientLevel level;
    private int renderDistance = 0;
    private SectionGrid sectionGrid;
    private SectionGraph sectionGraph;
    private volatile boolean graphNeedsUpdate = true;

    private float partialTick = 0.0f;
    private double xTransparentOld = Double.NaN;
    private double yTransparentOld = Double.NaN;
    private double zTransparentOld = Double.NaN;

    private static final class EntityRenderDispatcherRef {
        final net.minecraft.client.renderer.entity.EntityRenderDispatcher dispatcher;
        EntityRenderDispatcherRef(net.minecraft.client.renderer.entity.EntityRenderDispatcher d) {
            this.dispatcher = d;
        }
    }

    private MWorldRenderer(
        net.minecraft.client.renderer.entity.EntityRenderDispatcher entityRenderDispatcher,
        BlockEntityRenderDispatcher blockEntityRenderDispatcher,
        RenderBuffers renderBuffers
    ) {
        this.minecraft = Minecraft.getInstance();
        this.entityDispatcherRef = new EntityRenderDispatcherRef(entityRenderDispatcher);
        this.blockEntityRenderDispatcher = blockEntityRenderDispatcher;
        this.renderBuffers = renderBuffers;
    }

    public static synchronized MWorldRenderer init(
        net.minecraft.client.renderer.entity.EntityRenderDispatcher entityRenderDispatcher,
        BlockEntityRenderDispatcher blockEntityRenderDispatcher,
        RenderBuffers renderBuffers
    ) {
        if (INSTANCE == null) {
            INSTANCE = new MWorldRenderer(entityRenderDispatcher, blockEntityRenderDispatcher, renderBuffers);
        }
        return INSTANCE;
    }

    public static MWorldRenderer getInstance() {
        return INSTANCE;
    }

    public void setPartialTick(float partialTick) {
        this.partialTick = partialTick;
    }

    public void setLevel(ClientLevel level) {
        this.level = level;
        this.xTransparentOld = Double.NaN;
        this.yTransparentOld = Double.NaN;
        this.zTransparentOld = Double.NaN;
        if (level == null) {
            cleanUp();
        } else {
            allChanged();
        }
    }

    public void allChanged() {
        long ctx = MRenderSystem.ctx();
        this.taskDispatcher.clearBatchQueue();
        drainDeferredResults();
        synchronized (this.globalBlockEntities) {
            this.globalBlockEntities.clear();
        }
        if (this.sectionGrid != null) {
            this.sectionGrid.clear(ctx);
            this.sectionGrid = null;
        }
        this.areaManager.clear(ctx);
        this.sectionGraph = null;

        if (this.level != null) {
            this.renderDistance = this.minecraft.options.getEffectiveRenderDistance();
            this.sectionGrid = new SectionGrid(this.level, this.renderDistance, this.areaManager);
            this.sectionGraph = new SectionGraph(this.sectionGrid);
            this.graphNeedsUpdate = true;
        }
    }

    public void cleanUp() {
        long ctx = MRenderSystem.ctx();
        this.taskDispatcher.clearBatchQueue();
        drainDeferredResults();
        synchronized (this.globalBlockEntities) {
            this.globalBlockEntities.clear();
        }
        if (this.sectionGrid != null) {
            this.sectionGrid.clear(ctx);
            this.sectionGrid = null;
        }
        this.areaManager.clear(ctx);
        this.sectionGraph = null;
        this.graphNeedsUpdate = true;
    }

    private void drainDeferredResults() {
        ChunkTask.Result r;
        while ((r = this.deferredResults.pollFirst()) != null) {
            r.free();
        }
    }

    public static void shutdown(long ctx) {
        MWorldRenderer wr = INSTANCE;
        if (wr != null) {
            wr.taskDispatcher.stopThreads();
            wr.cleanUp();
        }
    }

    public void setupRenderer(Camera camera, Frustum frustum, boolean hasCapturedFrustum, boolean isSpectator) {
        if (this.level == null) return;
        int currentRd = this.minecraft.options.getEffectiveRenderDistance();
        if (currentRd != this.renderDistance || this.sectionGrid == null || this.sectionGraph == null) {
            allChanged();
        }
        if (this.sectionGrid == null || this.sectionGraph == null) return;

        Vec3 camPos = camera.getPosition();
        float camX = (float) camPos.x;
        float camY = (float) camPos.y;
        float camZ = (float) camPos.z;
        long ctx = MRenderSystem.ctx();

        if (this.sectionGrid.repositionCamera(ctx, camX, camZ)) {
            this.graphNeedsUpdate = true;
        }

        FrustumAccess fa = (frustum instanceof FrustumAccess access) ? access : null;
        this.sectionGraph.update(camera, fa, isSpectator);
        this.graphNeedsUpdate = false;

        List<RenderSection> toCompile = this.sectionGraph.sectionsToCompile();
        if (toCompile.isEmpty()) return;

        int buildBudget = Math.max(1, MetalConfig.get().chunkUploadBudgetPerFrame);
        int normalScheduled = 0;
        for (int i = 0; i < toCompile.size(); i++) {
            RenderSection sec = toCompile.get(i);
            boolean urgent = sec.isPlayerChanged();
            if (!urgent) {
                if (sec.runningTask != null) continue;
                if (normalScheduled >= buildBudget || this.taskDispatcher.queuedCount() >= 64) {
                    continue;
                }
            } else {
                sec.cancelRunningTask();
            }

            RenderRegion region = RenderRegionBuilder.createRegion(this.level, sec.chunkX(), sec.chunkY(), sec.chunkZ());
            CompileTask task = new CompileTask(sec, region, camX, camY, camZ, urgent);
            sec.runningTask = task;
            sec.setNotDirty();
            this.taskDispatcher.schedule(task);
            if (!urgent) {
                normalScheduled++;
            }
        }
    }

    public void uploadSections() {
        long ctx = MRenderSystem.ctx();
        if (ctx == 0L) return;

        MAreaBuffer.advanceFrame();
        int uploadBudget = Math.max(1, MetalConfig.get().chunkUploadBudgetPerFrame);
        int uploaded = 0;

        while (uploaded < uploadBudget && !this.deferredResults.isEmpty()) {
            ChunkTask.Result result = this.deferredResults.pollFirst();
            try {
                applyTaskResult(ctx, result);
                if (result instanceof CompileTask.CompileResult) {
                    uploaded++;
                }
            } finally {
                result.free();
            }
        }

        final int[] uploadedBox = {uploaded};
        this.taskDispatcher.pollResults(result -> {
            boolean isCompile = result instanceof CompileTask.CompileResult;
            if (isCompile && uploadedBox[0] >= uploadBudget) {
                this.deferredResults.addLast(result);
                return;
            }
            try {
                applyTaskResult(ctx, result);
                if (isCompile) {
                    uploadedBox[0]++;
                }
            } finally {
                result.free();
            }
        });

        MetalNative.flushUploads(ctx);
    }

    private void applyTaskResult(long ctx, ChunkTask.Result result) {
        if (result instanceof CompileTask.CompileResult cr) {
            RenderSection sec = cr.renderSection;
            if (sec.runningTask == cr.task) {
                sec.runningTask = null;
            }
            if (sec.isDisposed()) return;

            CompiledSection oldCompiled = sec.compiledSection();
            if (oldCompiled != null && !oldCompiled.globalBlockEntities().isEmpty()) {
                synchronized (this.globalBlockEntities) {
                    this.globalBlockEntities.removeAll(oldCompiled.globalBlockEntities());
                }
            }

            for (int i = 0; i < sec.drawParameters.length; i++) {
                sec.drawParameters[i].reset(ctx);
            }

            sec.setCompiledSection(cr.compiledSection);

            if (!cr.compiledSection.globalBlockEntities().isEmpty()) {
                synchronized (this.globalBlockEntities) {
                    this.globalBlockEntities.addAll(cr.compiledSection.globalBlockEntities());
                }
            }

            ChunkArea area = sec.chunkArea();
            if (area == null) return;

            for (TerrainRenderType trt : TerrainRenderType.COMPACT_RENDER_TYPES) {
                ByteBuffer vBuf = cr.vertexData[trt.id];
                int vCount = cr.vertexCounts[trt.id];
                if (vBuf == null || vCount <= 0) continue;

                DrawParameters dp = sec.drawParameters(trt);
                if (!area.drawBuffers().uploadVertices(ctx, trt, vBuf, vCount, dp)) {
                    continue;
                }

                if (trt == TerrainRenderType.TRANSLUCENT && cr.translucentIndexData != null && cr.translucentIndexCount > 0) {
                    area.drawBuffers().uploadTranslucentIndices(
                        ctx, cr.translucentIndexData, cr.translucentIndexCount, cr.translucentIndexType, dp
                    );
                }
            }
            this.graphNeedsUpdate = true;
        } else if (result instanceof SortTask.SortResult sr) {
            RenderSection sec = sr.renderSection;
            if (sec.isDisposed() || sec.compiledSection() != sr.compiledSection) return;
            DrawParameters dp = sec.drawParameters(TerrainRenderType.TRANSLUCENT);
            if (!dp.ready() || sr.indexData == null || sr.indexCount <= 0) return;

            ChunkArea area = sec.chunkArea();
            if (area != null) {
                area.drawBuffers().uploadTranslucentIndices(
                    ctx, sr.indexData, sr.indexCount, sr.indexType, dp
                );
            }
        }
    }

    public void renderSectionLayer(
        TerrainRenderType layer, double camX, double camY, double camZ,
        Matrix4f modelView, Matrix4f projection
    ) {
        if (layer == null || TerrainRenderType.isMergedSolidSkipped(layer)) return;
        long ctx = MRenderSystem.ctx();
        if (ctx == 0L || this.sectionGraph == null) return;

        AreaSetQueue areas = this.sectionGraph.visibleAreas();
        int areaCount = areas.size();
        if (areaCount <= 0) return;

        this.frameAreas.clear();
        for (int i = 0; i < areaCount; i++) {
            this.frameAreas.add(areas.get(i));
        }

        boolean translucent = (layer == TerrainRenderType.TRANSLUCENT);
        if (translucent) {
            scheduleTranslucentSorts(camX, camY, camZ);
            this.frameAreas.sort(Comparator.comparingDouble(
                a -> -distSq(a.minX + 64.0, a.minY + 32.0, a.minZ + 64.0, camX, camY, camZ)
            ));
        }

        ShaderInstance shader = RenderSystem.getShader();
        MPipeline pipeline = LAYER_PIPELINES[layer.id];
        int slot = MDrawer.ensureActiveSlot(ctx);
        MRenderSystem.syncDrawStateQueued(
            modelView, projection, shader, pipeline, false,
            MRenderSystem.getScaledWidth(), MRenderSystem.getScaledHeight(),
            MDrawer.ring(), slot
        );
        int fmtId = TerrainVertexFormat.getOrRegister(ctx);
        MRenderSystem.bindPipelineAndStateQueued(TerrainVertexFormat.SHADER_KIND_COMPACT, fmtId);

        MRingBuffer ring = MDrawer.ring();
        long ringBase = ring.baseAddress(slot);
        if (ringBase == 0L) return;

        int drawnSections = 0;
        for (int a = 0; a < this.frameAreas.size(); a++) {
            ChunkArea area = this.frameAreas.get(a);
            StaticQueue<RenderSection> q = area.sectionQueue();
            int qSize = q.size();
            if (qSize <= 0) continue;

            this.sectionOrder.clear();
            MAreaBuffer areaBuf = null;
            for (int i = 0; i < qSize; i++) {
                RenderSection sec = q.get(i);
                DrawParameters dp = sec.drawParameters(layer);
                if (!dp.ready()) continue;
                if (areaBuf == null) areaBuf = dp.areaBuffer;
                this.sectionOrder.add(sec);
            }

            int count = this.sectionOrder.size();
            if (count == 0 || areaBuf == null) continue;
            drawnSections += count;

            if (translucent && count > 1) {
                this.sectionOrder.sort(Comparator.comparingDouble(s -> -s.distSqToCamera(camX, camY, camZ)));
            }

            int offsetsBytes = count * 16;
            int cmdsBytes = count * CMD_STRIDE_BYTES;
            int offsetsOff = ring.allocate(slot, offsetsBytes, 16);
            int cmdsOff = ring.allocate(slot, cmdsBytes, 16);
            if (offsetsOff < 0 || cmdsOff < 0) {
                if (ringOverflowLogs < 8) {
                    ringOverflowLogs++;
                    com.metalmc.MetalMCMod.LOGGER.warn(
                        "[MetalMC-World] Terrain ring overflow dropping area ({},{},{}) count={} bytes={}+{}",
                        area.areaX, area.areaY, area.areaZ, count, offsetsBytes, cmdsBytes
                    );
                }
                continue;
            }

            for (int i = 0; i < count; i++) {
                RenderSection sec = this.sectionOrder.get(i);
                DrawParameters dp = sec.drawParameters(layer);

                long oPtr = ringBase + offsetsOff + (long) i * 16L;
                MemoryUtil.memPutFloat(oPtr,       (float) (sec.xOffset() - camX));
                MemoryUtil.memPutFloat(oPtr + 4L,  (float) (sec.yOffset() - camY));
                MemoryUtil.memPutFloat(oPtr + 8L,  (float) (sec.zOffset() - camZ));
                MemoryUtil.memPutFloat(oPtr + 12L, 0.0f);

                long cPtr = ringBase + cmdsOff + (long) i * CMD_STRIDE_BYTES;
                MemoryUtil.memPutInt(cPtr,       dp.indexCount);
                MemoryUtil.memPutInt(cPtr + 4L,  dp.baseVertex);
                MemoryUtil.memPutInt(cPtr + 8L,  i);
                MemoryUtil.memPutInt(cPtr + 12L, dp.effectiveIboHandle());
                MemoryUtil.memPutInt(cPtr + 16L, dp.iboByteOffset);
                MemoryUtil.memPutInt(cPtr + 20L, dp.indexType);
            }

            MCommandEncoder.recordDrawChunkArea(
                ctx, areaBuf.bufferHandle(), slot, offsetsOff, cmdsOff, count,
                TerrainVertexFormat.SHADER_KIND_COMPACT, fmtId
            );
        }

        MRenderSystem.diagRecordTerrain(areaCount, drawnSections);
        MCommandEncoder.flush(ctx);
    }

    private void scheduleTranslucentSorts(double camX, double camY, double camZ) {
        if (!Double.isNaN(this.xTransparentOld)) {
            double dx = camX - this.xTransparentOld;
            double dy = camY - this.yTransparentOld;
            double dz = camZ - this.zTransparentOld;
            if (dx * dx + dy * dy + dz * dz <= 1.0) {
                return;
            }
        }
        this.xTransparentOld = camX;
        this.yTransparentOld = camY;
        this.zTransparentOld = camZ;

        this.sortCandidates.clear();
        for (int a = 0; a < this.frameAreas.size(); a++) {
            StaticQueue<RenderSection> q = this.frameAreas.get(a).sectionQueue();
            for (int i = 0; i < q.size(); i++) {
                RenderSection sec = q.get(i);
                CompiledSection cs = sec.compiledSection();
                if (!cs.isEmpty(TerrainRenderType.TRANSLUCENT) && cs.translucentCentroids() != null) {
                    this.sortCandidates.add(sec);
                }
            }
        }
        if (this.sortCandidates.isEmpty()) return;

        this.sortCandidates.sort(Comparator.comparingDouble(s -> s.distSqToCamera(camX, camY, camZ)));
        int limit = Math.min(MAX_TRANSLUCENT_SORTS_PER_FRAME, this.sortCandidates.size());
        for (int i = 0; i < limit; i++) {
            RenderSection sec = this.sortCandidates.get(i);
            SortTask task = new SortTask(sec, sec.compiledSection(), (float) camX, (float) camY, (float) camZ, false);
            this.taskDispatcher.schedule(task);
        }
    }

    public void renderBlockEntities(
        PoseStack poseStack, Vec3 cameraPos,
        Long2ObjectMap<SortedSet<BlockDestructionProgress>> destructionProgress
    ) {
        if (this.sectionGraph == null) return;
        MultiBufferSource.BufferSource bufferSource = this.renderBuffers.bufferSource();
        double camX = cameraPos.x;
        double camY = cameraPos.y;
        double camZ = cameraPos.z;

        StaticQueue<RenderSection> beSections = this.sectionGraph.blockEntitySections();
        for (int i = 0; i < beSections.size(); i++) {
            RenderSection sec = beSections.get(i);
            List<BlockEntity> bes = sec.compiledSection().blockEntities();
            for (int j = 0; j < bes.size(); j++) {
                renderSingleBlockEntity(bes.get(j), poseStack, camX, camY, camZ, bufferSource, destructionProgress);
            }
        }

        synchronized (this.globalBlockEntities) {
            for (BlockEntity be : this.globalBlockEntities) {
                renderSingleBlockEntity(be, poseStack, camX, camY, camZ, bufferSource, destructionProgress);
            }
        }
    }

    private void renderSingleBlockEntity(
        BlockEntity be, PoseStack poseStack, double camX, double camY, double camZ,
        MultiBufferSource.BufferSource bufferSource,
        Long2ObjectMap<SortedSet<BlockDestructionProgress>> destructionProgress
    ) {
        if (be == null || be.isRemoved()) return;
        BlockPos pos = be.getBlockPos();
        poseStack.pushPose();
        poseStack.translate(pos.getX() - camX, pos.getY() - camY, pos.getZ() - camZ);

        MultiBufferSource effectiveSource = bufferSource;
        if (destructionProgress != null) {
            SortedSet<BlockDestructionProgress> destroySet = destructionProgress.get(pos.asLong());
            if (destroySet != null && !destroySet.isEmpty()) {
                int progress = destroySet.last().getProgress();
                if (progress >= 0 && progress < ModelBakery.DESTROY_TYPES.size()) {
                    PoseStack.Pose pose = poseStack.last();
                    VertexConsumer crumbling = new SheetedDecalTextureGenerator(
                        this.renderBuffers.crumblingBufferSource().getBuffer(ModelBakery.DESTROY_TYPES.get(progress)),
                        pose.pose(), pose.normal(), 1.0f
                    );
                    effectiveSource = rt -> {
                        VertexConsumer base = bufferSource.getBuffer(rt);
                        return rt.affectsCrumbling() ? VertexMultiConsumer.create(crumbling, base) : base;
                    };
                }
            }
        }

        this.blockEntityRenderDispatcher.render(be, this.partialTick, poseStack, effectiveSource);
        poseStack.popPose();
    }

    public void setSectionDirty(int secX, int secY, int secZ, boolean important) {
        if (this.sectionGrid != null) {
            this.sectionGrid.setDirty(secX, secY, secZ, important);
            this.graphNeedsUpdate = true;
        }
    }

    public void onChunkLoaded(int chunkX, int chunkZ) {
        if (this.sectionGrid != null) {
            this.sectionGrid.setColumnDirty(chunkX, chunkZ, false);
            this.sectionGrid.setColumnDirty(chunkX - 1, chunkZ, false);
            this.sectionGrid.setColumnDirty(chunkX + 1, chunkZ, false);
            this.sectionGrid.setColumnDirty(chunkX, chunkZ - 1, false);
            this.sectionGrid.setColumnDirty(chunkX, chunkZ + 1, false);
            this.graphNeedsUpdate = true;
        }
    }

    public void onChunkUnloaded(int chunkX, int chunkZ) {
        if (this.sectionGrid != null) {
            this.sectionGrid.setColumnDirty(chunkX, chunkZ, false);
            this.graphNeedsUpdate = true;
        }
    }

    public void onBlockChanged(BlockPos pos) {
        if (this.sectionGrid == null || pos == null) return;
        int bx = pos.getX(), by = pos.getY(), bz = pos.getZ();
        int sx = bx >> 4, sy = by >> 4, sz = bz >> 4;
        setSectionDirty(sx, sy, sz, true);
        if ((bx & 15) == 0) setSectionDirty(sx - 1, sy, sz, true);
        else if ((bx & 15) == 15) setSectionDirty(sx + 1, sy, sz, true);
        if ((by & 15) == 0) setSectionDirty(sx, sy - 1, sz, true);
        else if ((by & 15) == 15) setSectionDirty(sx, sy + 1, sz, true);
        if ((bz & 15) == 0) setSectionDirty(sx, sy, sz - 1, true);
        else if ((bz & 15) == 15) setSectionDirty(sx, sy, sz + 1, true);
    }

    public boolean isSectionCompiled(BlockPos pos) {
        if (this.sectionGrid == null || pos == null) return false;
        RenderSection sec = this.sectionGrid.getSectionAtBlockPos(pos);
        return sec != null && sec.isCompiled();
    }

    public int getVisibleSectionsCount() {
        return (this.sectionGraph != null) ? this.sectionGraph.renderedSections() : 0;
    }

    public boolean graphNeedsUpdate() {
        return this.graphNeedsUpdate;
    }

    public TaskDispatcher getTaskDispatcher() {
        return this.taskDispatcher;
    }

    public String getChunkStatistics() {
        int total = (this.sectionGrid != null) ? this.sectionGrid.totalSections() : 0;
        int rendered = (this.sectionGraph != null) ? this.sectionGraph.renderedSections() : 0;
        int queued = this.taskDispatcher.queuedCount();
        int areas = this.areaManager.areaCount();
        return String.format("C: %d/%d pC: %d A: %d (Metal)", rendered, total, queued, areas);
    }

    private static double distSq(double ax, double ay, double az, double bx, double by, double bz) {
        double dx = ax - bx;
        double dy = ay - by;
        double dz = az - bz;
        return dx * dx + dy * dy + dz * dz;
    }
}
