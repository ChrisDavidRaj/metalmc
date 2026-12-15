package com.metalmc.world;

import com.metalmc.memory.MRingBuffer;
import com.metalmc.nativebridge.MetalNative;
import com.metalmc.render.MCommandEncoder;
import com.metalmc.render.MDrawer;
import com.metalmc.render.MPipeline;
import com.metalmc.render.MRenderSystem;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import org.joml.Matrix4f;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Direct Metal world renderer managing 8x4x8 RenderRegion pools, 20-byte TerrainVertexFormat,
 * SectionBuilder blit uploads, and single-JNI-per-layer MCommandEncoder submission.
 */
public final class MWorldRenderer {
    public interface FrustumAccess {
        boolean metalmc$testAabb(float minX, float minY, float minZ, float maxX, float maxY, float maxZ);
    }

    public static final class SectionSlot {
        public final MAreaBuffer areaBuf;
        public final int byteOffset;
        public final int byteSize;
        public final int baseVertex;
        public final int indexCount;
        public final int customIboHandle;
        public final VertexFormat format;
        public final boolean compact;
        public final float originX;
        public final float originY;
        public final float originZ;

        public SectionSlot(
            MAreaBuffer areaBuf, int byteOffset, int byteSize, int baseVertex,
            int indexCount, int customIboHandle, VertexFormat format, boolean compact,
            float originX, float originY, float originZ
        ) {
            this.areaBuf = areaBuf;
            this.byteOffset = byteOffset;
            this.byteSize = byteSize;
            this.baseVertex = baseVertex;
            this.indexCount = indexCount;
            this.customIboHandle = customIboHandle;
            this.format = format;
            this.compact = compact;
            this.originX = originX;
            this.originY = originY;
            this.originZ = originZ;
        }
    }

    public interface SectionBufferAccess {
        void metalmc$markChunkSection(BlockPos origin, int layer);
        boolean metalmc$isChunkSection();
        SectionSlot metalmc$getSectionSlot();
        void metalmc$setSectionSlot(SectionSlot slot);
        BlockPos metalmc$getSectionOrigin();
        int metalmc$getSectionLayer();
    }

    private static final Long2ObjectOpenHashMap<RenderRegion> REGIONS = new Long2ObjectOpenHashMap<>();
    private static final List<RenderRegion> VISIBLE_REGIONS = new ArrayList<>();
    private static volatile Frustum activeFrustum = null;
    private static volatile boolean terrainNeedsUpdate = false;

    private MWorldRenderer() {}

    public static void onSetupRender(Frustum frustum) {
        activeFrustum = frustum;
        VISIBLE_REGIONS.clear();
        if (frustum instanceof FrustumAccess access) {
            for (RenderRegion r : REGIONS.values()) {
                float minX = r.regionX() * 128.0f;
                float minY = r.regionY() * 64.0f;
                float minZ = r.regionZ() * 128.0f;
                if (access.metalmc$testAabb(minX, minY, minZ, minX + 128.0f, minY + 64.0f, minZ + 128.0f)) {
                    VISIBLE_REGIONS.add(r);
                }
            }
        }
    }

    public static void onNeedsUpdate() {
        terrainNeedsUpdate = true;
    }

    public static void onChunkLoaded(int chunkX, int chunkZ) {
        terrainNeedsUpdate = true;
    }

    public static void onChunkUnloaded(int chunkX, int chunkZ) {
        terrainNeedsUpdate = true;
    }

    public static void onBlockChanged(BlockPos pos) {
        terrainNeedsUpdate = true;
    }

    public static void setSectionDirty(int sectionX, int sectionY, int sectionZ, boolean urgent) {
        terrainNeedsUpdate = true;
    }

    public static List<RenderRegion> visibleRegions() {
        return VISIBLE_REGIONS;
    }

    public static void clearAllAreas(long ctx) {
        SectionBuilder.clearPending();
        for (RenderRegion region : REGIONS.values()) {
            region.close(ctx);
        }
        REGIONS.clear();
        VISIBLE_REGIONS.clear();
        activeFrustum = null;
        terrainNeedsUpdate = false;
    }

    public static int layerIndex(RenderType rt) {
        if (rt == RenderType.solid()) return 0;
        if (rt == RenderType.cutoutMipped()) return 1;
        if (rt == RenderType.cutout()) return 2;
        if (rt == RenderType.translucent()) return 3;
        return 4;
    }

    private static long packRegionKey(int rx, int ry, int rz) {
        return (((long) rx & 0x1FFFFFL) << 42)
             | (((long) ry & 0xFFFFFL) << 22)
             | ((long) rz & 0x3FFFFFL);
    }

    public static RenderRegion getOrCreateRegion(BlockPos origin) {
        int rx = SectionPos.blockToSectionCoord(origin.getX()) >> 3;
        int ry = SectionPos.blockToSectionCoord(origin.getY()) >> 2;
        int rz = SectionPos.blockToSectionCoord(origin.getZ()) >> 3;
        long key = packRegionKey(rx, ry, rz);
        RenderRegion region = REGIONS.get(key);
        if (region == null) {
            region = new RenderRegion(rx, ry, rz);
            REGIONS.put(key, region);
        }
        return region;
    }

    public static void freeSectionSlot(long ctx, SectionSlot slot) {
        if (slot == null) return;
        slot.areaBuf.free(slot.byteOffset, slot.byteSize);
        if (ctx != 0L && slot.customIboHandle > 0) {
            MetalNative.queueBufferDelete(ctx, slot.customIboHandle);
        }
    }

    public static boolean uploadSection(VertexBuffer vb, BufferBuilder.RenderedBuffer rendered) {
        if (!(vb instanceof SectionBufferAccess access) || !access.metalmc$isChunkSection()) {
            return false;
        }
        long ctx = MRenderSystem.ctx();
        if (ctx == 0L) return false;

        freeSectionSlot(ctx, access.metalmc$getSectionSlot());
        access.metalmc$setSectionSlot(null);

        if (rendered == null || rendered.isEmpty()) {
            return true;
        }

        BufferBuilder.DrawState ds = rendered.drawState();
        VertexFormat format = ds.format();
        ByteBuffer vBuf = rendered.vertexBuffer().slice();
        int vBytes = vBuf.remaining();
        int indexCount = ds.indexCount();
        if (vBytes <= 0 || indexCount <= 0) {
            return true;
        }

        boolean useCompact = (format.getVertexSize() == TerrainVertexFormat.VANILLA_STRIDE) && ds.sequentialIndex();
        int stride = useCompact ? TerrainVertexFormat.STRIDE : Math.max(4, format.getVertexSize());
        int allocBytes = useCompact ? ((vBytes / TerrainVertexFormat.VANILLA_STRIDE) * TerrainVertexFormat.STRIDE) : vBytes;

        BlockPos origin = access.metalmc$getSectionOrigin();
        int layer = access.metalmc$getSectionLayer();
        RenderRegion region = getOrCreateRegion(origin);
        int[] outOffset = new int[1];
        MAreaBuffer areaBuf = region.allocateBuffer(ctx, layer, allocBytes, stride, outOffset);
        if (areaBuf == null) {
            return false;
        }

        int byteOffset = outOffset[0];
        if (useCompact) {
            int vertexCount = vBytes / TerrainVertexFormat.VANILLA_STRIDE;
            ByteBuffer compactBuf = TerrainVertexFormat.compact(vBuf, vertexCount);
            SectionBuilder.submitUpload(areaBuf.bufferHandle(), byteOffset, compactBuf, allocBytes);
        } else {
            MetalNative.uploadAreaSubRange(ctx, areaBuf.bufferHandle(), byteOffset, vBuf, vBytes);
        }

        int customIbo = 0;
        if (!ds.sequentialIndex()) {
            ByteBuffer iBuf = rendered.indexBuffer().slice();
            if (iBuf.remaining() > 0) {
                customIbo = MetalNative.createOrUpdateBuffer(ctx, 0, iBuf, iBuf.remaining());
            }
        }

        int baseVertex = byteOffset / stride;
        access.metalmc$setSectionSlot(new SectionSlot(
            areaBuf, byteOffset, allocBytes, baseVertex, indexCount, customIbo, format, useCompact,
            (float) origin.getX(), (float) origin.getY(), (float) origin.getZ()
        ));
        return true;
    }

    public static void renderBatchedSections(
        long ctx, List<SectionSlot> sections, PoseStack poseStack,
        double camX, double camY, double camZ, Matrix4f projectionMatrix
    ) {
        if (ctx == 0L || sections.isEmpty()) return;
        ShaderInstance shader = RenderSystem.getShader();
        if (shader == null) return;

        // Flush all pending section blit uploads before encoding the render pass
        SectionBuilder.flushPendingUploads(ctx);

        RenderSystem.setupShaderLights(shader);
        shader.apply();
        Matrix4f mv = poseStack.last().pose();

        SectionSlot first = sections.get(0);
        VertexFormat fmt = first.format;
        MPipeline pipeline = MPipeline.from(shader, fmt);
        int slot = MDrawer.ensureActiveSlot(ctx);
        MRenderSystem.syncDrawStateQueued(
            mv, projectionMatrix, shader, pipeline, false,
            MRenderSystem.getScaledWidth(), MRenderSystem.getScaledHeight(),
            MDrawer.ring(), slot
        );

        Map<MAreaBuffer, List<SectionSlot>> byArea = new IdentityHashMap<>();
        for (int i = 0; i < sections.size(); i++) {
            SectionSlot s = sections.get(i);
            byArea.computeIfAbsent(s.areaBuf, k -> new ArrayList<>()).add(s);
        }

        MRingBuffer ring = MDrawer.ring();
        ByteBuffer ringBuf = ring.slice(slot);
        if (ringBuf == null) return;

        int compactFmtId = TerrainVertexFormat.getOrRegister(ctx);
        int stdFmtId = MDrawer.getOrRegisterVertexFormat(ctx, fmt);
        int stdShaderKind = pipeline.shaderProgramId();

        for (Map.Entry<MAreaBuffer, List<SectionSlot>> entry : byArea.entrySet()) {
            MAreaBuffer areaBuf = entry.getKey();
            List<SectionSlot> list = entry.getValue();
            int count = list.size();
            int offsetsBytes = count * 16;
            int cmdsBytes = count * 16;
            int offsetsOff = ring.allocate(slot, offsetsBytes, 16);
            int cmdsOff = ring.allocate(slot, cmdsBytes, 16);
            if (offsetsOff < 0 || cmdsOff < 0) continue;

            boolean isCompact = list.get(0).compact;
            for (int i = 0; i < count; i++) {
                SectionSlot s = list.get(i);
                int oPos = offsetsOff + i * 16;
                ringBuf.putFloat(oPos, (float) (s.originX - camX));
                ringBuf.putFloat(oPos + 4, (float) (s.originY - camY));
                ringBuf.putFloat(oPos + 8, (float) (s.originZ - camZ));
                ringBuf.putFloat(oPos + 12, 0.0f);

                int cPos = cmdsOff + i * 16;
                ringBuf.putInt(cPos, s.indexCount);
                ringBuf.putInt(cPos + 4, s.baseVertex);
                ringBuf.putInt(cPos + 8, i);
                ringBuf.putInt(cPos + 12, s.customIboHandle);
            }

            int areaShader = isCompact ? TerrainVertexFormat.SHADER_KIND_COMPACT : stdShaderKind;
            int areaFmt = isCompact ? compactFmtId : stdFmtId;
            MRenderSystem.bindPipelineAndStateQueued(areaShader, areaFmt);
            MCommandEncoder.recordDrawChunkArea(
                ctx, areaBuf.bufferHandle(), slot, offsetsOff, cmdsOff, count,
                areaShader, areaFmt
            );
        }

        // Single JNI flush per terrain layer
        MCommandEncoder.flush(ctx);
    }
}
