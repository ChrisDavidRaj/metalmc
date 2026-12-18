package com.metalmc.world.build.task;

import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Priority multi-threaded chunk build and sort worker dispatcher.
 */
public final class TaskDispatcher {
    private final ConcurrentLinkedDeque<ChunkTask> taskQueue = new ConcurrentLinkedDeque<>();
    private final ConcurrentLinkedQueue<ChunkTask.Result> completedResults = new ConcurrentLinkedQueue<>();
    private final AtomicInteger queuedCount = new AtomicInteger(0);
    private final AtomicInteger activeWorkers = new AtomicInteger(0);
    private final Object wakeLock = new Object();

    private Thread[] workers;
    private volatile boolean stopped = false;

    public TaskDispatcher() {
        int cpus = Runtime.getRuntime().availableProcessors();
        int threadCount = Math.max(1, Math.min(4, cpus - 1));
        startThreads(threadCount);
    }

    private synchronized void startThreads(int count) {
        if (this.workers != null) return;
        this.stopped = false;
        this.workers = new Thread[count];
        for (int i = 0; i < count; i++) {
            final int id = i;
            Thread t = new Thread(() -> workerLoop(id), "MetalMC-ChunkWorker-" + id);
            t.setDaemon(true);
            t.start();
            this.workers[i] = t;
        }
    }

    private void workerLoop(int id) {
        BuildBuffers buffers = new BuildBuffers();
        try {
            while (!this.stopped) {
                ChunkTask task = this.taskQueue.pollFirst();
                if (task == null) {
                    synchronized (this.wakeLock) {
                        if (!this.stopped && this.taskQueue.isEmpty()) {
                            try {
                                this.wakeLock.wait(50L);
                            } catch (InterruptedException ignored) {
                                if (this.stopped) break;
                            }
                        }
                    }
                    continue;
                }

                this.queuedCount.decrementAndGet();
                if (task.isCancelled()) continue;

                this.activeWorkers.incrementAndGet();
                try {
                    task.runTask(buffers, this);
                } catch (Throwable ignored) {
                    // Keep worker thread alive on transient chunk errors during unload
                } finally {
                    this.activeWorkers.decrementAndGet();
                }
            }
        } finally {
            buffers.free();
        }
    }

    public void schedule(ChunkTask task) {
        if (task == null || this.stopped) return;
        if (this.workers == null) {
            int cpus = Runtime.getRuntime().availableProcessors();
            startThreads(Math.max(1, Math.min(4, cpus - 1)));
        }
        if (task.isHighPriority()) {
            this.taskQueue.addFirst(task);
        } else {
            this.taskQueue.addLast(task);
        }
        this.queuedCount.incrementAndGet();
        synchronized (this.wakeLock) {
            this.wakeLock.notifyAll();
        }
    }

    public void pushResult(ChunkTask.Result result) {
        if (result == null) return;
        if (this.stopped) {
            result.free();
            return;
        }
        this.completedResults.add(result);
    }

    public void pollResults(Consumer<ChunkTask.Result> consumer) {
        ChunkTask.Result r;
        while ((r = this.completedResults.poll()) != null) {
            consumer.accept(r);
        }
    }

    public int queuedCount() {
        return Math.max(0, this.queuedCount.get());
    }

    public boolean isIdle() {
        return this.taskQueue.isEmpty() && this.activeWorkers.get() == 0 && this.completedResults.isEmpty();
    }

    public void clearBatchQueue() {
        ChunkTask t;
        while ((t = this.taskQueue.pollFirst()) != null) {
            t.cancel();
        }
        this.queuedCount.set(0);

        ChunkTask.Result r;
        while ((r = this.completedResults.poll()) != null) {
            r.free();
        }
    }

    public void stopThreads() {
        this.stopped = true;
        clearBatchQueue();
        synchronized (this.wakeLock) {
            this.wakeLock.notifyAll();
        }
        Thread[] ws = this.workers;
        this.workers = null;
        if (ws != null) {
            for (Thread t : ws) {
                if (t != null) {
                    try {
                        t.join(500L);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }
        ChunkTask.Result r;
        while ((r = this.completedResults.poll()) != null) {
            r.free();
        }
    }
}
