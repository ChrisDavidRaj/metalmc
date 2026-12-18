package com.metalmc.world.build.task;

import com.metalmc.world.RenderSection;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Base asynchronous background chunk meshing or translucent sorting task.
 */
public abstract class ChunkTask {
    public interface Result {
        ChunkTask task();
        RenderSection renderSection();
        void free();
    }

    protected final RenderSection renderSection;
    protected final boolean highPriority;
    private final AtomicBoolean cancelled = new AtomicBoolean(false);

    protected ChunkTask(RenderSection renderSection, boolean highPriority) {
        this.renderSection = renderSection;
        this.highPriority = highPriority;
    }

    public RenderSection renderSection() {
        return this.renderSection;
    }

    public boolean isHighPriority() {
        return this.highPriority;
    }

    public void cancel() {
        this.cancelled.set(true);
    }

    public boolean isCancelled() {
        return this.cancelled.get() || this.renderSection.isDisposed();
    }

    public abstract void runTask(BuildBuffers buffers, TaskDispatcher dispatcher);
}
