package com.metalmc.world.build.task;

import com.metalmc.world.TerrainVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.core.Vec3i;
import net.minecraft.util.Mth;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Direct off-heap 20-byte TerrainVertexFormat builder (SHORT4_NORM pos, UBYTE4_NORM color,
 * USHORT2_NORM uv0, SHORT2 uv2) with translucent quad centroid tracking.
 */
public final class TerrainBufferBuilder implements VertexConsumer {
    private static final int STRIDE = TerrainVertexFormat.STRIDE; // 20 bytes
    private static final int INITIAL_CAP_BYTES = 16384 * STRIDE;

    private ByteBuffer buffer;
    private long basePtr;
    private int capacityBytes;
    private int vertexCount = 0;

    private boolean trackCentroids = false;
    private float[] centroids = new float[256 * 3];
    private float sumX, sumY, sumZ;

    private float posX, posY, posZ;
    private int colorR = 255, colorG = 255, colorB = 255, colorA = 255;
    private float texU, texV;
    private int lightU = 0, lightV = 0;
    private boolean hasDefaultColor = false;
    private int defR = 255, defG = 255, defB = 255, defA = 255;

    private final Vector4f tmpVec = new Vector4f();
    private final Vector3f tmpNorm = new Vector3f();

    public TerrainBufferBuilder() {
        this.capacityBytes = INITIAL_CAP_BYTES;
        this.buffer = MemoryUtil.memAlloc(this.capacityBytes).order(ByteOrder.nativeOrder());
        this.basePtr = MemoryUtil.memAddress(this.buffer);
    }

    public void reset(boolean trackCentroids) {
        this.vertexCount = 0;
        this.trackCentroids = trackCentroids;
        this.sumX = 0.0f;
        this.sumY = 0.0f;
        this.sumZ = 0.0f;
        this.hasDefaultColor = false;
        this.colorR = 255;
        this.colorG = 255;
        this.colorB = 255;
        this.colorA = 255;
    }

    private void ensureCapacity(int additionalVertices) {
        int needed = (this.vertexCount + additionalVertices) * STRIDE;
        if (needed <= this.capacityBytes) return;
        int newCap = Math.max(needed, this.capacityBytes * 2);
        this.buffer = MemoryUtil.memRealloc(this.buffer, newCap).order(ByteOrder.nativeOrder());
        this.basePtr = MemoryUtil.memAddress(this.buffer);
        this.capacityBytes = newCap;
    }

    private static short encodePos(float v) {
        int iv = Math.round(v * 1024.0f);
        if (iv < -32767) iv = -32767;
        else if (iv > 32767) iv = 32767;
        return (short) iv;
    }

    private static short encodeUv(float uv) {
        int iv = Math.round(uv * 65535.0f);
        if (iv < 0) iv = 0;
        else if (iv > 65535) iv = 65535;
        return (short) iv;
    }

    private static int packRgba(int r, int g, int b, int a) {
        return ((a & 0xFF) << 24)
             | ((b & 0xFF) << 16)
             | ((g & 0xFF) << 8)
             | (r & 0xFF);
    }

    private void writeVertex(float x, float y, float z, int abgrColor, float u, float v, int packedLight) {
        ensureCapacity(1);
        long ptr = this.basePtr + (long) this.vertexCount * STRIDE;
        MemoryUtil.memPutShort(ptr,     encodePos(x));
        MemoryUtil.memPutShort(ptr + 2, encodePos(y));
        MemoryUtil.memPutShort(ptr + 4, encodePos(z));
        MemoryUtil.memPutShort(ptr + 6, (short) 0);
        MemoryUtil.memPutInt(ptr + 8,   abgrColor);
        MemoryUtil.memPutShort(ptr + 12, encodeUv(u));
        MemoryUtil.memPutShort(ptr + 14, encodeUv(v));
        MemoryUtil.memPutInt(ptr + 16,  packedLight);

        if (this.trackCentroids) {
            this.sumX += x;
            this.sumY += y;
            this.sumZ += z;
            if ((this.vertexCount & 3) == 3) {
                int quadIdx = this.vertexCount >>> 2;
                int needed = (quadIdx + 1) * 3;
                if (needed > this.centroids.length) {
                    this.centroids = Arrays.copyOf(this.centroids, Math.max(needed, this.centroids.length * 2));
                }
                int base = quadIdx * 3;
                this.centroids[base]     = this.sumX * 0.25f;
                this.centroids[base + 1] = this.sumY * 0.25f;
                this.centroids[base + 2] = this.sumZ * 0.25f;
                this.sumX = 0.0f;
                this.sumY = 0.0f;
                this.sumZ = 0.0f;
            }
        }
        this.vertexCount++;
    }

    public int vertexCount() {
        return this.vertexCount;
    }

    public int quadCount() {
        return this.vertexCount >>> 2;
    }

    public int byteSize() {
        return this.vertexCount * STRIDE;
    }

    public ByteBuffer copyVertexBytes() {
        int bytes = byteSize();
        if (bytes <= 0) return null;
        ByteBuffer copy = MemoryUtil.memAlloc(bytes).order(ByteOrder.nativeOrder());
        MemoryUtil.memCopy(this.basePtr, MemoryUtil.memAddress(copy), bytes);
        copy.position(0).limit(bytes);
        return copy;
    }

    public float[] copyCentroids() {
        int q = quadCount();
        if (!this.trackCentroids || q <= 0) return null;
        return Arrays.copyOf(this.centroids, q * 3);
    }

    public void free() {
        if (this.buffer != null) {
            MemoryUtil.memFree(this.buffer);
            this.buffer = null;
            this.basePtr = 0L;
        }
    }

    @Override
    public VertexConsumer vertex(double x, double y, double z) {
        this.posX = (float) x;
        this.posY = (float) y;
        this.posZ = (float) z;
        return this;
    }

    @Override
    public VertexConsumer color(int r, int g, int b, int a) {
        this.colorR = r;
        this.colorG = g;
        this.colorB = b;
        this.colorA = a;
        return this;
    }

    @Override
    public VertexConsumer uv(float u, float v) {
        this.texU = u;
        this.texV = v;
        return this;
    }

    @Override
    public VertexConsumer overlayCoords(int u, int v) {
        return this;
    }

    @Override
    public VertexConsumer uv2(int u, int v) {
        this.lightU = u & 0xFFFF;
        this.lightV = v & 0xFFFF;
        return this;
    }

    @Override
    public VertexConsumer normal(float x, float y, float z) {
        return this;
    }

    @Override
    public void endVertex() {
        int r = this.hasDefaultColor ? this.defR : this.colorR;
        int g = this.hasDefaultColor ? this.defG : this.colorG;
        int b = this.hasDefaultColor ? this.defB : this.colorB;
        int a = this.hasDefaultColor ? this.defA : this.colorA;
        int abgr = packRgba(r, g, b, a);
        int packedLight = (this.lightV << 16) | (this.lightU & 0xFFFF);
        writeVertex(this.posX, this.posY, this.posZ, abgr, this.texU, this.texV, packedLight);
    }

    @Override
    public void defaultColor(int r, int g, int b, int a) {
        this.defR = r;
        this.defG = g;
        this.defB = b;
        this.defA = a;
        this.hasDefaultColor = true;
    }

    @Override
    public void unsetDefaultColor() {
        this.hasDefaultColor = false;
    }

    @Override
    public void putBulkData(
        PoseStack.Pose pose,
        BakedQuad quad,
        float[] brightness,
        float red,
        float green,
        float blue,
        int[] lightmap,
        int packedOverlay,
        boolean readExistingColor
    ) {
        putBulkData(pose, quad, brightness, red, green, blue, 1.0f, lightmap, packedOverlay, readExistingColor);
    }

    @Override
    public void putBulkData(
        PoseStack.Pose pose,
        BakedQuad quad,
        float[] brightness,
        float red,
        float green,
        float blue,
        float alpha,
        int[] lightmap,
        int packedOverlay,
        boolean readExistingColor
    ) {
        int[] verts = quad.getVertices();
        Vec3i faceNormal = quad.getDirection().getNormal();
        Matrix4f mat = pose.pose();
        Matrix3f normalMat = pose.normal();
        this.tmpNorm.set((float) faceNormal.getX(), (float) faceNormal.getY(), (float) faceNormal.getZ()).mul(normalMat);

        int quadVerts = verts.length / 8;
        ensureCapacity(quadVerts);
        for (int i = 0; i < quadVerts; i++) {
            int base = i * 8;
            float vx = Float.intBitsToFloat(verts[base]);
            float vy = Float.intBitsToFloat(verts[base + 1]);
            float vz = Float.intBitsToFloat(verts[base + 2]);
            this.tmpVec.set(vx, vy, vz, 1.0f).mul(mat);

            float shade = brightness[i];
            float r, g, b, a;
            if (readExistingColor) {
                int c = verts[base + 3];
                float cr = ((c) & 0xFF) / 255.0f;
                float cg = ((c >> 8) & 0xFF) / 255.0f;
                float cb = ((c >> 16) & 0xFF) / 255.0f;
                float ca = ((c >> 24) & 0xFF) / 255.0f;
                r = cr * shade * red;
                g = cg * shade * green;
                b = cb * shade * blue;
                a = ca * alpha;
            } else {
                r = shade * red;
                g = shade * green;
                b = shade * blue;
                a = alpha;
            }

            int abgr = packRgba(
                Mth.clamp((int) (r * 255.0f), 0, 255),
                Mth.clamp((int) (g * 255.0f), 0, 255),
                Mth.clamp((int) (b * 255.0f), 0, 255),
                Mth.clamp((int) (a * 255.0f), 0, 255)
            );
            float u = Float.intBitsToFloat(verts[base + 4]);
            float v = Float.intBitsToFloat(verts[base + 5]);
            int lm = lightmap[i];
            writeVertex(this.tmpVec.x, this.tmpVec.y, this.tmpVec.z, abgr, u, v, lm);
        }
    }
}
