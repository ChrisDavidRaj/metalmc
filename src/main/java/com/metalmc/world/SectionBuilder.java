package com.metalmc.world;

import com.metalmc.nativebridge.MetalNative;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Async section vertex compaction worker + main-thread blit upload queue.
 */
public final class SectionBuilder {
    public static final class PendingUpload {
        public final int areaBufHandle;
        public final int byteOffset;
        public final ByteBuffer compactData;
        public final int byteSize;

        public PendingUpload(int areaBufHandle, int byteOffset, ByteBuffer compactData, int byteSize) {
            this.areaBufHandle = areaBufHandle;
            this.byteOffset = byteOffset;
            this.compactData = compactData;
            this.byteSize = byteSize;
        }
    }

    private static final int WORKER_THREADS = Math.max(1, Runtime.getRuntime().availableProcessors() - 1);
    private static final ExecutorService WORKERS = Executors.newFixedThreadPool(WORKER_THREADS, r -> {
        Thread t = new Thread(r, "MetalMC-SectionBuilder");
        t.setDaemon(true);
        return t;
    });
    private static final ConcurrentLinkedQueue<PendingUpload> PENDING_UPLOADS = new ConcurrentLinkedQueue<>();

    private SectionBuilder() {}

    public static void submitUpload(int areaBufHandle, int byteOffset, ByteBuffer compactData, int byteSize) {
        if (compactData != null && byteSize > 0) {
            PENDING_UPLOADS.add(new PendingUpload(areaBufHandle, byteOffset, compactData, byteSize));
        }
    }

    public static void executeAsync(Runnable task) {
        WORKERS.execute(task);
    }

    /**
     * Drains pending section uploads onto the active frame's MTLBlitCommandEncoder.
     */
    public static void flushPendingUploads(long ctx) {
        if (ctx == 0L) return;
        PendingUpload u;
        while ((u = PENDING_UPLOADS.poll()) != null) {
            try {
                if (u.areaBufHandle > 0 && u.byteSize > 0) {
                    MetalNative.uploadAreaSubRange(ctx, u.areaBufHandle, u.byteOffset, u.compactData, u.byteSize);
                }
            } finally {
                MemoryUtil.memFree(u.compactData);
            }
        }
    }

    public static void clearPending() {
        PendingUpload u;
        while ((u = PENDING_UPLOADS.poll()) != null) {
            MemoryUtil.memFree(u.compactData);
        }
    }
}
