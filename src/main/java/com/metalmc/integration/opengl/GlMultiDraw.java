package com.metalmc.integration.opengl;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.system.Pointer;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;

/**
 * Validation and expansion for range, multi-draw, and indirect draw calls backed by
 * {@link GlCallsiteDispatch}'s tracked buffer store.
 */
public final class GlMultiDraw {
    static final int GL_PARAMETER_BUFFER = 0x80EE;
    static final int GL_DRAW_INDIRECT_BUFFER = 0x8F3F;

    private static final int GL_UNSIGNED_BYTE = 5121;
    private static final int GL_UNSIGNED_SHORT = 5123;
    private static final int GL_UNSIGNED_INT = 5125;

    private GlMultiDraw() {
    }

    public static void drawRangeElements(int mode, int start, int end, int count, int type, long indices, int basevertex) {
        if (end < start) {
            error(GlDispatchSupport.GL_INVALID_VALUE);
            return;
        }
        GlCallsiteDispatch.glDrawElementsBaseVertex(mode, count, type, indices, basevertex);
    }

    public static void arrays(int mode, long firstPtr, long countPtr, int drawcount) {
        if (drawcount < 0 || (drawcount > 0 && (firstPtr == 0L || countPtr == 0L))) {
            error(GlDispatchSupport.GL_INVALID_VALUE);
            return;
        }
        for (int i = 0; i < drawcount; i++) {
            if (MemoryUtil.memGetInt(countPtr + 4L * i) < 0) {
                error(GlDispatchSupport.GL_INVALID_VALUE);
                return;
            }
        }
        for (int i = 0; i < drawcount; i++) {
            int first = MemoryUtil.memGetInt(firstPtr + 4L * i);
            int count = MemoryUtil.memGetInt(countPtr + 4L * i);
            GlCallsiteDispatch.glDrawArrays(mode, first, count);
        }
    }

    public static void arrays(int mode, IntBuffer first, IntBuffer count) {
        if (first == null || count == null || count.remaining() < first.remaining()) {
            error(GlDispatchSupport.GL_INVALID_VALUE);
            return;
        }
        int n = first.remaining();
        int[] firstArr = new int[n];
        int[] countArr = new int[n];
        first.get(first.position(), firstArr);
        count.get(count.position(), countArr);
        arrays(mode, firstArr, countArr);
    }

    public static void arrays(int mode, int[] first, int[] count) {
        if (first == null || count == null || count.length < first.length) {
            error(GlDispatchSupport.GL_INVALID_VALUE);
            return;
        }
        for (int i = 0; i < first.length; i++) {
            if (count[i] < 0) {
                error(GlDispatchSupport.GL_INVALID_VALUE);
                return;
            }
        }
        for (int i = 0; i < first.length; i++) {
            GlCallsiteDispatch.glDrawArrays(mode, first[i], count[i]);
        }
    }

    public static void elements(int mode, long countPtr, int type, long indicesPtr, int drawcount, long basevertexPtr) {
        if (drawcount < 0 || (drawcount > 0 && (countPtr == 0L || indicesPtr == 0L))) {
            error(GlDispatchSupport.GL_INVALID_VALUE);
            return;
        }
        int[] counts = new int[drawcount];
        long[] indices = new long[drawcount];
        int[] basevertices = new int[drawcount];
        for (int i = 0; i < drawcount; i++) {
            counts[i] = MemoryUtil.memGetInt(countPtr + 4L * i);
            indices[i] = MemoryUtil.memGetAddress(indicesPtr + (long) i * Pointer.POINTER_SIZE);
            basevertices[i] = basevertexPtr == 0L ? 0 : MemoryUtil.memGetInt(basevertexPtr + 4L * i);
        }
        elements(mode, counts, type, indices, basevertices);
    }

    public static void elements(int mode, IntBuffer count, int type, PointerBuffer indices, IntBuffer basevertex) {
        if (count == null || indices == null || indices.remaining() < count.remaining()
            || (basevertex != null && basevertex.remaining() < count.remaining())) {
            error(GlDispatchSupport.GL_INVALID_VALUE);
            return;
        }
        int n = count.remaining();
        int[] countArr = new int[n];
        count.get(count.position(), countArr);
        elements(mode, countArr, type, indices, basevertex == null ? null : toArray(basevertex, n));
    }

    public static void elements(int mode, int[] count, int type, PointerBuffer indices, int[] basevertex) {
        if (count == null || indices == null || indices.remaining() < count.length
            || (basevertex != null && basevertex.length < count.length)) {
            error(GlDispatchSupport.GL_INVALID_VALUE);
            return;
        }
        long[] indexArr = new long[count.length];
        int basePos = indices.position();
        for (int i = 0; i < indexArr.length; i++) {
            indexArr[i] = indices.get(basePos + i);
        }
        elements(mode, count, type, indexArr, basevertex == null ? new int[count.length] : basevertex);
    }

    private static void elements(int mode, int[] count, int type, long[] indices, int[] basevertex) {
        for (int i = 0; i < indices.length; i++) {
            if (count[i] < 0) {
                error(GlDispatchSupport.GL_INVALID_VALUE);
                return;
            }
        }
        for (int i = 0; i < indices.length; i++) {
            GlCallsiteDispatch.glDrawElementsBaseVertex(mode, count[i], type, indices[i], basevertex[i]);
        }
    }

    public static void arraysIndirect(int mode, long indirectOffset, int drawcount, int stride) {
        int[][] cmds = commands(indirectOffset, drawcount, stride, 4);
        if (cmds == null) {
            return;
        }
        for (int[] cmd : cmds) {
            // cmd = [count, instanceCount, first, baseInstance]
            GlCallsiteDispatch.glDrawArraysInstanced(mode, cmd[2], cmd[0], cmd[1]);
        }
    }

    public static void elementsIndirectCount(int mode, int type, long indirectOffset, long drawcountOffset, int maxdrawcount, int stride) {
        if (maxdrawcount < 0 || drawcountOffset < 0L || (drawcountOffset & 3L) != 0L) {
            error(GlDispatchSupport.GL_INVALID_VALUE);
            return;
        }
        int paramBuffer = GlCallsiteDispatch.getBoundBuffer(GL_PARAMETER_BUFFER);
        if (paramBuffer == 0 || drawcountOffset > GlCallsiteDispatch.getBufferSize(paramBuffer) - 4L) {
            error(GlDispatchSupport.GL_INVALID_OPERATION);
            return;
        }
        ByteBuffer view = GlCallsiteDispatch.getBufferDataView(GL_PARAMETER_BUFFER, drawcountOffset, 4L);
        if (view == null) {
            return;
        }
        int count = view.getInt(0);
        if (count < 0) {
            error(GlDispatchSupport.GL_INVALID_VALUE);
            return;
        }
        elementsIndirect(mode, type, indirectOffset, Math.min(maxdrawcount, count), stride);
    }

    public static void elementsIndirect(int mode, int type, long indirectOffset, int drawcount, int stride) {
        int indexBytes = switch (type) {
            case GL_UNSIGNED_BYTE -> 1;
            case GL_UNSIGNED_SHORT -> 2;
            case GL_UNSIGNED_INT -> 4;
            default -> 0;
        };
        if (indexBytes == 0) {
            error(GlDispatchSupport.GL_INVALID_ENUM);
            return;
        }
        int[][] cmds = commands(indirectOffset, drawcount, stride, 5);
        if (cmds == null) {
            return;
        }
        for (int[] cmd : cmds) {
            // cmd = [count, instanceCount, firstIndex, baseVertex, baseInstance]
            long indicesOffset = Integer.toUnsignedLong(cmd[2]) * indexBytes;
            GlCallsiteDispatch.glDrawElementsInstanced(mode, cmd[0], type, indicesOffset, cmd[1]);
        }
    }

    public static void rejectClientIndirect() {
        error(GlDispatchSupport.GL_INVALID_OPERATION);
    }

    private static int[][] commands(long offset, int drawcount, int stride, int intsPerCommand) {
        if (drawcount < 0 || stride < 0 || (stride % 4) != 0) {
            error(GlDispatchSupport.GL_INVALID_VALUE);
            return null;
        }
        if (offset < 0L || (offset % 4L) != 0L) {
            error(GlDispatchSupport.GL_INVALID_VALUE);
            return null;
        }
        int drawIndirectBuffer = GlCallsiteDispatch.getBoundBuffer(GL_DRAW_INDIRECT_BUFFER);
        if (drawIndirectBuffer == 0) {
            error(GlDispatchSupport.GL_INVALID_OPERATION);
            return null;
        }
        long bufferSize = GlCallsiteDispatch.getBufferSize(drawIndirectBuffer);
        long effectiveStride = stride == 0 ? 4L * intsPerCommand : stride;
        long requiredBytes = drawcount == 0 ? 0L : effectiveStride * (drawcount - 1L) + 4L * intsPerCommand;
        if (offset > bufferSize || requiredBytes > bufferSize - offset) {
            error(GlDispatchSupport.GL_INVALID_OPERATION);
            return null;
        }
        if (drawcount == 0) {
            return new int[0][];
        }
        ByteBuffer view = GlCallsiteDispatch.getBufferDataView(GL_DRAW_INDIRECT_BUFFER, offset, requiredBytes);
        if (view == null) {
            return null;
        }
        int[][] out = new int[drawcount][intsPerCommand];
        for (int i = 0; i < drawcount; i++) {
            int base = (int) (i * effectiveStride);
            for (int j = 0; j < intsPerCommand; j++) {
                out[i][j] = view.getInt(base + j * 4);
            }
        }
        return out;
    }

    private static int[] toArray(IntBuffer buffer, int length) {
        int[] arr = new int[length];
        buffer.get(buffer.position(), arr);
        return arr;
    }

    private static void error(int code) {
        GlDispatchSupport.recordError(code);
    }
}
