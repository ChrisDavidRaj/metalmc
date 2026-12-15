package com.metalmc.world.util;

import java.util.Arrays;

/**
 * Fixed/growable array-backed FIFO queue for allocation-free iteration over RenderSections.
 */
public final class StaticQueue<T> {
    private Object[] data;
    private int size;

    public StaticQueue(int initialCapacity) {
        this.data = new Object[Math.max(16, initialCapacity)];
        this.size = 0;
    }

    public void add(T item) {
        if (this.size == this.data.length) {
            this.data = Arrays.copyOf(this.data, this.data.length << 1);
        }
        this.data[this.size++] = item;
    }

    @SuppressWarnings("unchecked")
    public T get(int index) {
        return (T) this.data[index];
    }

    public int size() {
        return this.size;
    }

    public boolean isEmpty() {
        return this.size == 0;
    }

    public void clear() {
        Arrays.fill(this.data, 0, this.size, null);
        this.size = 0;
    }
}
