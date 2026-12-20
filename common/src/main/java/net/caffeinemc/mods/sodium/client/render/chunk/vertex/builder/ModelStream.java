package net.caffeinemc.mods.sodium.client.render.chunk.vertex.builder;

import net.caffeinemc.mods.sodium.api.util.ColorARGB;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.ChunkVertexEncoder;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.impl.CompactChunkVertex;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.impl.Face40Codec;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/** Dense draw records in original order, plus sparse data for unsupported quads only. */
public final class ModelStream {
    private ByteBuffer main = ByteBuffer.allocate(512).order(ByteOrder.nativeOrder());
    private ByteBuffer raw;
    private int[] targets = new int[8];
    public int models, cubes, shifted, rawCount, fallbackCubes;

    void clear() {
        main.clear();
        models = cubes = shifted = rawCount = fallbackCubes = 0;
    }

    private void ensureFace() {
        if (main.remaining() < 32) {
            var larger = ByteBuffer.allocate(main.capacity() * 2).order(ByteOrder.nativeOrder());
            larger.put(main.flip());
            main = larger;
        }
    }

    void push(int header, int data, ChunkVertexEncoder.Vertex[] vertices) {
        ensureFace();
        main.putInt(header).putInt(data);
        for (int i = 0; i < 4; i += 2) {
            int lo = CompactChunkVertex.encodeLight(vertices[i].light);
            int hi = CompactChunkVertex.encodeLight(vertices[i + 1].light);
            main.putInt(lo | (hi << 16));
        }
        for (var v : vertices) main.putInt(ColorARGB.mulRGB(v.color, v.ao));
        if ((header & 0x40000000) != 0) {
            cubes++;
        } else {
            models++;
            if ((data & 65535) != 0) shifted++;
        }
    }

    void fallback(ChunkVertexEncoder encoder, int material, ChunkVertexEncoder.Vertex[] v, int section) {
        ensureFace();
        int n = rawCount + fallbackCubes;
        if (raw == null) raw = ByteBuffer.allocateDirect(targets.length * 80).order(ByteOrder.nativeOrder());
        if (n == targets.length) {
            targets = Arrays.copyOf(targets, n * 2);
            var larger = ByteBuffer.allocateDirect(n * 160).order(ByteOrder.nativeOrder());
            larger.put(0, raw, 0, n * 80);
            raw = larger;
        }
        encoder.write(MemoryUtil.memAddress(raw) + 80L * n, material, v, section);
        int header = Face40Codec.getHeader(raw, n * 80);
        targets[n] = main.position();
        main.putInt(main.position(), header);
        main.position(main.position() + 32);
        if (header == Face40Codec.ESCAPE) rawCount++;
        else fallbackCubes++;
    }

    public static final class Tails {
        public int raw, cube;
    }

    public void append(ByteBuffer dst, Tails tails) {
        int base = dst.position();
        int end = main.position();
        dst.put(base, main, 0, end);
        dst.position(base + end);
        for (int i = 0, n = rawCount + fallbackCubes; i < n; i++) {
            int pos = targets[i];
            int header = main.getInt(pos);
            boolean irregular = header == Face40Codec.ESCAPE;
            Face40Codec.writeFallback(raw, i * 80, header, dst, base + pos, irregular ? tails.raw : tails.cube);
            if (irregular) tails.raw += 48;
            else tails.cube += 8;
        }
    }
}
