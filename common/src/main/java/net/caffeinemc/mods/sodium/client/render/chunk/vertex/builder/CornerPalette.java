package net.caffeinemc.mods.sodium.client.render.chunk.vertex.builder;

import java.nio.ByteBuffer;
import java.util.Arrays;

/** One worker, section and terrain pass. Shared by all seven facing streams, never by two builds. */
public final class CornerPalette {
    private long[] values = new long[128];
    private int[] slots = new int[256];
    private int shift = 56;
    private int size;

    public void clear() {
        if (this.size != 0) {
            Arrays.fill(this.slots, 0);
            this.size = 0;
        }
    }

    private int bucket(long key) {
        return (int) ((key * 0x9e3779b97f4a7c15L) >>> this.shift);
    }

    int index(int abgr, int light) {
        long key = Integer.toUnsignedLong(abgr) | ((long) light << 32);
        int i = this.bucket(key);
        for (int id; (id = this.slots[i]) != 0; i = (i + 1) & (this.slots.length - 1)) {
            if (this.values[id - 1] == key) return id - 1;
        }
        if (this.size == this.values.length) {
            this.grow();
            i = this.emptySlot(key);
        }
        this.values[this.size] = key;
        this.slots[i] = this.size + 1;
        return this.size++;
    }

    private int emptySlot(long key) {
        int i = this.bucket(key);
        while (this.slots[i] != 0) i = (i + 1) & (this.slots.length - 1);
        return i;
    }

    private void grow() {
        this.values = Arrays.copyOf(this.values, this.size * 2);
        this.slots = new int[this.slots.length * 2];
        this.shift--;
        for (int i = 0; i < this.size; i++) this.slots[this.emptySlot(this.values[i])] = i + 1;
    }

    public int size() {
        return this.size;
    }

    /** The last texel must be fully initialized even if only its low pair is addressed. */
    public void write(ByteBuffer dst, int offset) {
        for (int i = 0; i < this.size; i++) dst.putLong(offset + i * Long.BYTES, this.values[i]);
        if ((this.size & 1) != 0) dst.putLong(offset + this.size * Long.BYTES, 0L);
    }
}
