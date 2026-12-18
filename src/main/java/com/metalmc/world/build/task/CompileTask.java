package com.metalmc.world.build.task;

import com.metalmc.world.CompiledSection;
import com.metalmc.world.MWorldRenderer;
import com.metalmc.world.RenderSection;
import com.metalmc.world.TerrainRenderType;
import com.metalmc.world.build.RenderRegion;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ItemBlockRenderTypes;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.BlockRenderDispatcher;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.chunk.VisGraph;
import net.minecraft.client.renderer.chunk.VisibilitySet;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraftforge.client.model.data.ModelData;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * Asynchronous 16x16x16 RenderSection mesh compiler building compact 20-byte TerrainVertexFormat buffers.
 */
public final class CompileTask extends ChunkTask {
    public static final class CompileResult implements ChunkTask.Result {
        public final CompileTask task;
        public final RenderSection renderSection;
        public final CompiledSection compiledSection;
        public final ByteBuffer[] vertexData = new ByteBuffer[TerrainRenderType.VALUES.length];
        public final int[] vertexCounts = new int[TerrainRenderType.VALUES.length];
        public ByteBuffer translucentIndexData;
        public int translucentIndexCount;
        public int translucentIndexType;

        public CompileResult(CompileTask task, RenderSection renderSection, CompiledSection compiledSection) {
            this.task = task;
            this.renderSection = renderSection;
            this.compiledSection = compiledSection;
        }

        @Override public ChunkTask task() { return task; }
        @Override public RenderSection renderSection() { return renderSection; }

        @Override
        public void free() {
            for (int i = 0; i < vertexData.length; i++) {
                if (vertexData[i] != null) {
                    MemoryUtil.memFree(vertexData[i]);
                    vertexData[i] = null;
                }
            }
            if (translucentIndexData != null) {
                MemoryUtil.memFree(translucentIndexData);
                translucentIndexData = null;
            }
        }
    }

    private final RenderRegion region;
    private final float camX;
    private final float camY;
    private final float camZ;

    public CompileTask(
        RenderSection renderSection, RenderRegion region,
        float camX, float camY, float camZ, boolean highPriority
    ) {
        super(renderSection, highPriority);
        this.region = region;
        this.camX = camX;
        this.camY = camY;
        this.camZ = camZ;
    }

    private static <E extends BlockEntity> void classifyBlockEntity(
        BlockEntityRenderDispatcher beDispatcher, E be,
        List<BlockEntity> regular, List<BlockEntity> global
    ) {
        BlockEntityRenderer<E> renderer = beDispatcher.getRenderer(be);
        if (renderer == null) return;
        if (renderer.shouldRenderOffScreen(be)) {
            global.add(be);
        } else {
            regular.add(be);
        }
    }

    @Override
    public void runTask(BuildBuffers buffers, TaskDispatcher dispatcher) {
        if (isCancelled()) return;

        if (this.region == null) {
            CompiledSection empty = new CompiledSection();
            empty.setVisibilityMask(0xFFFFFFFFFL);
            dispatcher.pushResult(new CompileResult(this, this.renderSection, empty));
            return;
        }

        buffers.reset();
        VisGraph visGraph = new VisGraph();
        List<BlockEntity> blockEntities = new ArrayList<>();
        List<BlockEntity> globalBlockEntities = new ArrayList<>();

        int ox = this.renderSection.xOffset();
        int oy = this.renderSection.yOffset();
        int oz = this.renderSection.zOffset();

        Minecraft mc = Minecraft.getInstance();
        BlockRenderDispatcher blockRenderer = mc.getBlockRenderer();
        BlockEntityRenderDispatcher beDispatcher = mc.getBlockEntityRenderDispatcher();
        PoseStack poseStack = new PoseStack();
        RandomSource random = RandomSource.create();

        ModelBlockRenderer.enableCaching();
        try {
            for (BlockPos pos : BlockPos.betweenClosed(ox, oy, oz, ox + 15, oy + 15, oz + 15)) {
                if (isCancelled()) return;

                BlockState state = this.region.getBlockState(pos);
                if (state.isAir()) continue;

                if (state.isSolidRender(this.region, pos)) {
                    visGraph.setOpaque(pos);
                }

                if (state.hasBlockEntity()) {
                    BlockEntity be = this.region.getBlockEntity(pos);
                    if (be != null) {
                        classifyBlockEntity(beDispatcher, be, blockEntities, globalBlockEntities);
                    }
                }

                FluidState fluid = state.getFluidState();
                if (!fluid.isEmpty()) {
                    RenderType rt = ItemBlockRenderTypes.getRenderLayer(fluid);
                    TerrainRenderType trt = TerrainRenderType.get(rt);
                    if (trt != null) {
                        trt = TerrainRenderType.uniqueOpaqueLayer(trt);
                        // LiquidBlockRenderer.tesselate natively emits (pos & 15) section-local coords
                        blockRenderer.renderLiquid(pos, this.region, buffers.get(trt), state, fluid);
                    }
                }

                if (state.getRenderShape() != RenderShape.INVISIBLE) {
                    BakedModel model = blockRenderer.getBlockModel(state);
                    ModelData md = model.getModelData(this.region, pos, state, this.region.getModelData(pos));
                    random.setSeed(state.getSeed(pos));
                    for (RenderType rt : model.getRenderTypes(state, random, md)) {
                        TerrainRenderType trt = TerrainRenderType.get(rt);
                        if (trt == null) continue;
                        trt = TerrainRenderType.uniqueOpaqueLayer(trt);
                        poseStack.pushPose();
                        poseStack.translate(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15);
                        blockRenderer.renderBatched(
                            state, pos, this.region, poseStack, buffers.get(trt),
                            true, random, md, rt
                        );
                        poseStack.popPose();
                    }
                }
            }
        } finally {
            ModelBlockRenderer.clearCache();
        }

        if (isCancelled()) return;

        VisibilitySet visSet = visGraph.resolve();
        long visMask = (visSet instanceof MWorldRenderer.VisibilityAccess va)
            ? va.metalmc$getMask()
            : 0xFFFFFFFFFL;

        CompiledSection compiled = new CompiledSection();
        compiled.setVisibilityMask(visMask);
        compiled.setBlockEntities(blockEntities, globalBlockEntities);

        CompileResult result = new CompileResult(this, this.renderSection, compiled);
        for (TerrainRenderType trt : TerrainRenderType.COMPACT_RENDER_TYPES) {
            TerrainBufferBuilder tb = buffers.get(trt);
            int vCount = tb.vertexCount();
            if (vCount <= 0) continue;

            ByteBuffer vBytes = tb.copyVertexBytes();
            if (vBytes == null) continue;

            compiled.setLayerRendered(trt);
            result.vertexData[trt.id] = vBytes;
            result.vertexCounts[trt.id] = vCount;

            if (trt == TerrainRenderType.TRANSLUCENT) {
                float[] centroids = tb.copyCentroids();
                compiled.setTranslucentSortData(centroids, vCount);
                if (centroids != null) {
                    int quads = vCount >>> 2;
                    if (quads > 0) {
                        int[] idxTypeOut = new int[1];
                        result.translucentIndexData = SortTask.sortQuadIndices(
                            centroids, quads, this.camX - ox, this.camY - oy, this.camZ - oz, idxTypeOut
                        );
                        result.translucentIndexCount = quads * 6;
                        result.translucentIndexType = idxTypeOut[0];
                    }
                }
            }
        }

        if (isCancelled()) {
            result.free();
            return;
        }
        dispatcher.pushResult(result);
    }
}
