package com.metalmc.world.util;

import java.util.Arrays;

/**
 * Cursor-based FIFO queue used by SectionGraph BFS traversal.
 * Polling advances the read cursor while preserving visited elements 0..size-1 until clear().
 */
public final class ResettableQueue<T> {
    private Object[] data;
    private int head;
    private int size;

    public ResettableQueue(int initialCapacity) {
        this.data = new Object[Math.max(64, initialCapacity)];
        this.head = 0;
        this.size = 0;
    }

    public void add(T item) {
        if (this.size == this.data.length) {
            this.data = Arrays.copyOf(this.data, this.data.length << 1);
        }
        this.data[this.size++] = item;
    }

    public boolean hasNext() {
        return this.head < this.size;
    }

    @SuppressWarnings("unchecked")
    public T poll() {
        return (this.head < this.size) ? (T) this.data[this.head++] : null;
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

    public void resetCursor() {
        this.head = 0;
    }

    public void clear() {
        Arrays.fill(this.data, 0, this.size, null);
        this.head = 0;
        this.size = 0;
    }
}
