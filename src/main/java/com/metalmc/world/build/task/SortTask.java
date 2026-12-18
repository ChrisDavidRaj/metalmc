package com.metalmc.world.build.task;

import com.metalmc.render.MIndexType;
import com.metalmc.world.CompiledSection;
import com.metalmc.world.RenderSection;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Asynchronous back-to-front translucent quad index sorter emitting UInt16 (<=16,383 quads) or UInt32 indices.
 */
public final class SortTask extends ChunkTask {
    public static final int MAX_U16_QUADS = 16383; // 16383 * 4 = 65532 vertices < 65536

    public static final class SortResult implements ChunkTask.Result {
        public final SortTask task;
        public final RenderSection renderSection;
        public final CompiledSection compiledSection;
        public final ByteBuffer indexData;
        public final int indexCount;
        public final int indexType;

        public SortResult(
            SortTask task, RenderSection renderSection, CompiledSection compiledSection,
            ByteBuffer indexData, int indexCount, int indexType
        ) {
            this.task = task;
            this.renderSection = renderSection;
            this.compiledSection = compiledSection;
            this.indexData = indexData;
            this.indexCount = indexCount;
            this.indexType = indexType;
        }

        @Override public ChunkTask task() { return task; }
        @Override public RenderSection renderSection() { return renderSection; }

        @Override
        public void free() {
            if (this.indexData != null) {
                MemoryUtil.memFree(this.indexData);
            }
        }
    }

    private final CompiledSection compiledSection;
    private final float camX;
    private final float camY;
    private final float camZ;

    public SortTask(
        RenderSection renderSection, CompiledSection compiledSection,
        float camX, float camY, float camZ, boolean highPriority
    ) {
        super(renderSection, highPriority);
        this.compiledSection = compiledSection;
        this.camX = camX;
        this.camY = camY;
        this.camZ = camZ;
    }

    @Override
    public void runTask(BuildBuffers buffers, TaskDispatcher dispatcher) {
        if (isCancelled()) return;
        float[] centroids = this.compiledSection.translucentCentroids();
        int quads = this.compiledSection.translucentVertexCount() >>> 2;
        if (centroids == null || quads <= 0 || centroids.length < quads * 3) {
            return;
        }

        float rx = this.camX - this.renderSection.xOffset();
        float ry = this.camY - this.renderSection.yOffset();
        float rz = this.camZ - this.renderSection.zOffset();

        int[] idxTypeOut = new int[1];
        ByteBuffer idxBuf = sortQuadIndices(centroids, quads, rx, ry, rz, idxTypeOut);
        if (idxBuf == null) return;

        if (isCancelled()) {
            MemoryUtil.memFree(idxBuf);
            return;
        }
        dispatcher.pushResult(new SortResult(this, this.renderSection, this.compiledSection, idxBuf, quads * 6, idxTypeOut[0]));
    }

    public static ByteBuffer sortQuadIndices(
        float[] centroids, int quads, float camRelX, float camRelY, float camRelZ, int[] indexTypeOut
    ) {
        if (quads <= 0) return null;

        float[] distSq = new float[quads];
        int[] order = new int[quads];
        int[] tmp = new int[quads];
        for (int q = 0; q < quads; q++) {
            int b = q * 3;
            float dx = centroids[b] - camRelX;
            float dy = centroids[b + 1] - camRelY;
            float dz = centroids[b + 2] - camRelZ;
            distSq[q] = dx * dx + dy * dy + dz * dz;
            order[q] = q;
        }

        if (quads > 1) {
            mergeSortDescending(order, tmp, distSq, 0, quads);
        }

        boolean useU16 = (quads <= MAX_U16_QUADS);
        indexTypeOut[0] = useU16 ? MIndexType.UINT16 : MIndexType.UINT32;
        int idxCount = quads * 6;
        int bytes = idxCount * (useU16 ? 2 : 4);
        ByteBuffer buf = MemoryUtil.memAlloc(bytes).order(ByteOrder.nativeOrder());
        long addr = MemoryUtil.memAddress(buf);

        if (useU16) {
            for (int i = 0; i < quads; i++) {
                int v = order[i] * 4;
                long p = addr + (long) i * 12L;
                MemoryUtil.memPutShort(p,      (short) v);
                MemoryUtil.memPutShort(p + 2,  (short) (v + 1));
                MemoryUtil.memPutShort(p + 4,  (short) (v + 2));
                MemoryUtil.memPutShort(p + 6,  (short) (v + 2));
                MemoryUtil.memPutShort(p + 8,  (short) (v + 3));
                MemoryUtil.memPutShort(p + 10, (short) v);
            }
        } else {
            for (int i = 0; i < quads; i++) {
                int v = order[i] * 4;
                long p = addr + (long) i * 24L;
                MemoryUtil.memPutInt(p,      v);
                MemoryUtil.memPutInt(p + 4,  v + 1);
                MemoryUtil.memPutInt(p + 8,  v + 2);
                MemoryUtil.memPutInt(p + 12, v + 2);
                MemoryUtil.memPutInt(p + 16, v + 3);
                MemoryUtil.memPutInt(p + 20, v);
            }
        }

        buf.position(0).limit(bytes);
        return buf;
    }

    private static void mergeSortDescending(int[] order, int[] tmp, float[] distSq, int lo, int hi) {
        int len = hi - lo;
        if (len <= 16) {
            for (int i = lo + 1; i < hi; i++) {
                int key = order[i];
                float kd = distSq[key];
                int j = i - 1;
                while (j >= lo && distSq[order[j]] < kd) {
                    order[j + 1] = order[j];
                    j--;
                }
                order[j + 1] = key;
            }
            return;
        }
        int mid = (lo + hi) >>> 1;
        mergeSortDescending(order, tmp, distSq, lo, mid);
        mergeSortDescending(order, tmp, distSq, mid, hi);
        if (distSq[order[mid - 1]] >= distSq[order[mid]]) {
            return;
        }
        System.arraycopy(order, lo, tmp, lo, len);
        int i = lo;
        int j = mid;
        int k = lo;
        while (i < mid && j < hi) {
            if (distSq[tmp[i]] >= distSq[tmp[j]]) {
                order[k++] = tmp[i++];
            } else {
                order[k++] = tmp[j++];
            }
        }
        while (i < mid) {
            order[k++] = tmp[i++];
        }
        while (j < hi) {
            order[k++] = tmp[j++];
        }
    }
}
