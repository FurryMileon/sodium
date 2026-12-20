package net.caffeinemc.mods.sodium.client.render.chunk.vertex.builder;

import net.caffeinemc.mods.sodium.api.util.ColorARGB;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.ChunkVertexEncoder;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.impl.CompactChunkVertex;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.impl.Face40Codec;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/** Worker scratch: two geometry words and four palette indices. No full-size vertices for references. */
public final class ModelStream {
    private static final int WORDS = 6;
    private final CornerPalette palette;
    private int[] words = new int[WORDS * 32];
    private int limit;
    private ByteBuffer raw;
    private int[] targets = new int[8];
    public int models, cubes, shifted, rawCount, fallbackCubes;

    ModelStream(CornerPalette palette) {
        this.palette = palette;
    }

    void clear() {
        this.limit = 0;
        this.models = this.cubes = this.shifted = this.rawCount = this.fallbackCubes = 0;
    }

    private int reserve(int header, int data) {
        int pos = this.limit;
        if (pos == this.words.length) this.words = Arrays.copyOf(this.words, pos * 2);
        this.words[pos] = header;
        this.words[pos + 1] = data;
        this.limit = pos + WORDS;
        return pos + 2;
    }

    void push(int header, int data, ChunkVertexEncoder.Vertex[] vertices) {
        int first = this.reserve(header, data);
        for (int i = 0; i < 4; i++) {
            var v = vertices[i];
            this.words[first + i] = this.palette.index(ColorARGB.mulRGB(v.color, v.ao), CompactChunkVertex.encodeLight(v.light));
        }
        if ((header & 0x40000000) != 0) this.cubes++;
        else {
            this.models++;
            if ((data & 65535) != 0) this.shifted++;
        }
    }

    void fallback(ChunkVertexEncoder encoder, int material, ChunkVertexEncoder.Vertex[] v, int section) {
        int n = this.rawCount + this.fallbackCubes;
        if (this.raw == null) this.raw = ByteBuffer.allocateDirect(this.targets.length * 80).order(ByteOrder.nativeOrder());
        if (n == this.targets.length) {
            this.targets = Arrays.copyOf(this.targets, n * 2);
            var larger = ByteBuffer.allocateDirect(n * 160).order(ByteOrder.nativeOrder());
            larger.put(0, this.raw, 0, n * 80);
            this.raw = larger;
        }
        int offset = n * 80;
        encoder.write(MemoryUtil.memAddress(this.raw) + offset, material, v, section);
        int header = Face40Codec.getHeader(this.raw, offset);
        this.targets[n] = this.limit / WORDS;
        int first = this.reserve(header, 0);
        for (int i = 0; i < 4; i++, offset += 20) {
            this.words[first + i] = this.palette.index(this.raw.getInt(offset + 8), this.raw.getInt(offset + 16) & 65535);
        }
        if (header == Face40Codec.ESCAPE) this.rawCount++;
        else this.fallbackCubes++;
    }

    public static final class Tails {
        private int wideOffset;
        private int paletteOffset;
        private int raw, cube, rawEnd;

        /** [records][optional wide references][shade pairs][raw geometry][cube UVs]. */
        public int layout(int quads, int pairs, int rawFaces, int cubeFaces) {
            int heads = Math.multiplyExact(quads, Face40Codec.FACE_BYTES);
            // At the first face the furthest 8-byte reference is 2*quads + pairs - 1.
            // Keep 0xffff free so no ordinary pair of shorts can alias the wide sentinel.
            this.wideOffset = 2L * quads + pairs > 65535 ? heads : 0;
            this.paletteOffset = Math.addExact(heads, this.wideOffset);
            this.raw = Math.toIntExact(this.paletteOffset + ((pairs + 1L) & ~1L) * 8L);
            this.cube = this.rawEnd = Math.toIntExact(this.raw + 48L * rawFaces);
            return Math.toIntExact(this.cube + 8L * cubeFaces);
        }

        public void finish(ByteBuffer dst, int quads, CornerPalette palette, int bytes) {
            if (dst.position() != quads * Face40Codec.FACE_BYTES || this.raw != this.rawEnd || this.cube != bytes) {
                throw new IllegalStateException("Mismatched Model16 stream size");
            }
            palette.write(dst, this.paletteOffset);
        }
    }

    public void append(ByteBuffer dst, Tails tails) {
        int base = dst.position();
        int pos = base;
        int[] data = this.words;
        // Resolve references only after Sodium chooses the final facing order. Offsets survive arena moves.
        for (int i = 0; i < this.limit; i += WORDS, pos += Face40Codec.FACE_BYTES) {
            dst.putInt(pos, data[i]);
            dst.putInt(pos + 4, data[i + 1]);
            int distance = (tails.paletteOffset - pos) >>> 3;
            if (tails.wideOffset == 0) {
                dst.putInt(pos + 8, (distance + data[i + 2]) | ((distance + data[i + 3]) << 16));
                dst.putInt(pos + 12, (distance + data[i + 4]) | ((distance + data[i + 5]) << 16));
            } else {
                dst.putInt(pos + 8, -1);
                dst.putInt(pos + 12, tails.wideOffset >>> 4);
                for (int k = 0; k < 4; k++) dst.putInt(pos + tails.wideOffset + 4 * k, distance + data[i + 2 + k]);
            }
        }
        dst.position(pos);
        for (int i = 0, n = this.rawCount + this.fallbackCubes; i < n; i++) {
            int index = this.targets[i];
            int header = data[index * WORDS];
            boolean irregular = header == Face40Codec.ESCAPE;
            Face40Codec.writeFallback(this.raw, i * 80, header, dst, base + index * Face40Codec.FACE_BYTES,
                    irregular ? tails.raw : tails.cube);
            if (irregular) tails.raw += 48;
            else tails.cube += 8;
        }
    }
}
