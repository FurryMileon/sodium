package net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.impl;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Packs fallback compact chunk quads into a 32-byte record and a geometry tail. */
public final class Face40Codec {
    private static final int VERTEX_BYTES = 20;
    private static final int QUAD_BYTES = 4 * VERTEX_BYTES;
    public static final int FACE_BYTES = 32;
    public static final int ESCAPE = Integer.MIN_VALUE;

    private static final int POSITION_LO = 4;
    private static final int COLOR = 8;
    private static final int UV = 12;
    private static final int LIGHT_AND_DATA = 16;
    private static final int LIGHT_MASK = 0xFFFF;
    private static final int DATA_MASK = 0xFFFF0000;

    private static final int X_STEP = 32;
    private static final int Y_STEP = X_STEP << 10;
    private static final int Z_STEP = X_STEP << 20;
    private static final int COORD_MASK = 0x3FF;
    private static final int GRID_MASK = (X_STEP - 1) | ((X_STEP - 1) << 10) | ((X_STEP - 1) << 20);
    private static final int MIN_COORD = 8; // CompactChunkVertex's biased representation of block coordinate 0
    private static final int MAX_COORD = MIN_COORD + 16;
    private static final int NEGATIVE_DIRECTION = 4;
    private static final int UV_SWAP = 1 << 21;

    private static final int TEXEL_BYTES = 16;
    private static final int ARBITRARY_BYTES = 3 * TEXEL_BYTES;
    private static final int CUBE_UV_BYTES = 8;
    private static final int CUBE_HEADER_MASK = 0x3FFFFF;
    private static final int CUBE_TAG = 0xC0000000;

    private Face40Codec() {
    }

    /** Writes the face and its tail at absolute byte offsets using a header from {@link #getHeader}. */
    public static void writeFallback(ByteBuffer src, int quad, int header, ByteBuffer dst, int face, int tail) {
        checkSource(src, quad);

        boolean arbitrary = header == ESCAPE;
        int tailAlignment = arbitrary ? TEXEL_BYTES : CUBE_UV_BYTES;
        int tailSize = arbitrary ? ARBITRARY_BYTES : CUBE_UV_BYTES;
        if ((!arbitrary && (header & ~CUBE_HEADER_MASK) != 0)
                || dst.order() != ByteOrder.nativeOrder()
                || face < 0 || face % FACE_BYTES != 0 || face > dst.limit() - FACE_BYTES
                || tail < face + FACE_BYTES || tail % tailAlignment != 0 || tail > dst.limit() - tailSize) {
            throw new IllegalArgumentException("Invalid Face40 fallback header or destination");
        }

        int relative = (tail - face) / tailAlignment;
        int data = getCommonData(src, quad);
        if (arbitrary) {
            header = ESCAPE | relative;
            writeArbitraryTail(src, quad, dst, tail);
        } else {
            if (relative > 0xFFFFFF) {
                throw new IllegalArgumentException("Face40 cube UV offset exceeds 24 bits");
            }
            header |= CUBE_TAG | ((relative >>> 16) << 22);
            data |= relative & 0xFFFF;
            dst.putInt(tail, src.getInt(quad + UV));
            dst.putInt(tail + 4, src.getInt(quad + 2 * VERTEX_BYTES + UV));
        }

        dst.putInt(face, header);
        dst.putInt(face + 4, data);
        dst.putInt(face + 8, packLights(src, quad));
        dst.putInt(face + 12, packLights(src, quad + 2 * VERTEX_BYTES));
        for (int corner = 0; corner < 4; corner++) {
            dst.putInt(face + 16 + corner * 4, src.getInt(quad + corner * VERTEX_BYTES + COLOR));
        }
    }

    private static void checkSource(ByteBuffer src, int quad) {
        if (src.order() != ByteOrder.nativeOrder()
                || quad < 0 || quad % QUAD_BYTES != 0 || quad > src.limit() - QUAD_BYTES) {
            throw new IllegalArgumentException("Invalid CompactChunkVertex quad offset or byte order");
        }
    }

    private static int getCommonData(ByteBuffer src, int quad) {
        int data = src.getInt(quad + LIGHT_AND_DATA) & DATA_MASK;
        for (int corner = 1; corner < 4; corner++) {
            if ((src.getInt(quad + corner * VERTEX_BYTES + LIGHT_AND_DATA) & DATA_MASK) != data) {
                throw new IllegalArgumentException("Quad vertices have different materials or sections");
            }
        }
        return data;
    }

    /** Returns the cube geometry bits, or {@link #ESCAPE} when the quad needs an arbitrary tail. */
    public static int getHeader(ByteBuffer src, int quad) {
        checkSource(src, quad);

        int lowBits = src.getInt(quad + POSITION_LO)
                | src.getInt(quad + VERTEX_BYTES + POSITION_LO)
                | src.getInt(quad + 2 * VERTEX_BYTES + POSITION_LO)
                | src.getInt(quad + 3 * VERTEX_BYTES + POSITION_LO);
        int pos0 = src.getInt(quad);
        if (lowBits != 0 || (pos0 & (GRID_MASK | 0xC0000000)) != 0) {
            return ESCAPE;
        }

        int x = (pos0 & COORD_MASK) / X_STEP;
        int y = ((pos0 >>> 10) & COORD_MASK) / X_STEP;
        int z = ((pos0 >>> 20) & COORD_MASK) / X_STEP;
        if (x < MIN_COORD || x > MAX_COORD || y < MIN_COORD || y > MAX_COORD
                || z < MIN_COORD || z > MAX_COORD) {
            return ESCAPE;
        }

        // The origin is far from a packed component boundary, so a unit step
        // changes exactly one component of the packed position.
        int delta1 = src.getInt(quad + VERTEX_BYTES) - pos0;
        int delta3 = src.getInt(quad + 3 * VERTEX_BYTES) - pos0;
        int direction1 = getDirection(delta1);
        int direction3 = getDirection(delta3);
        if (direction1 < 0 || direction3 < 0 || (direction1 & 3) == (direction3 & 3)
                || !isInsideSection(pos0, direction1) || !isInsideSection(pos0, direction3)
                || src.getInt(quad + 2 * VERTEX_BYTES) != pos0 + delta1 + delta3) {
            return ESCAPE;
        }

        int uv0 = src.getInt(quad + UV);
        int uv1 = src.getInt(quad + VERTEX_BYTES + UV);
        int uv2 = src.getInt(quad + 2 * VERTEX_BYTES + UV);
        int uv3 = src.getInt(quad + 3 * VERTEX_BYTES + UV);
        int u2v0 = (uv2 & 0xFFFF) | (uv0 & 0xFFFF0000);
        int u0v2 = (uv0 & 0xFFFF) | (uv2 & 0xFFFF0000);

        int header = (x - MIN_COORD)
                | ((y - MIN_COORD) << 5)
                | ((z - MIN_COORD) << 10)
                | ((direction1 & 3) << 15)
                | ((direction3 & 3) << 17)
                | ((direction1 & NEGATIVE_DIRECTION) << 17)
                | ((direction3 & NEGATIVE_DIRECTION) << 18);

        if (uv1 == u2v0 && uv3 == u0v2) {
            return header;
        }
        if (uv1 == u0v2 && uv3 == u2v0) {
            return header | UV_SWAP;
        }
        return ESCAPE;
    }

    private static int getDirection(int delta) {
        return switch (delta) {
            case X_STEP -> 0;
            case Y_STEP -> 1;
            case Z_STEP -> 2;
            case -X_STEP -> NEGATIVE_DIRECTION;
            case -Y_STEP -> NEGATIVE_DIRECTION | 1;
            case -Z_STEP -> NEGATIVE_DIRECTION | 2;
            default -> -1;
        };
    }

    private static boolean isInsideSection(int position, int direction) {
        int axis = direction & 3;
        int coord = ((position >>> (axis * 10)) & COORD_MASK) / X_STEP;
        return (direction & NEGATIVE_DIRECTION) == 0 ? coord < MAX_COORD : coord > MIN_COORD;
    }

    private static void writeArbitraryTail(ByteBuffer src, int quad, ByteBuffer dst, int tail) {
        for (int corner = 0; corner < 4; corner++) {
            int vertex = quad + corner * VERTEX_BYTES;
            dst.putInt(tail + corner * 8, src.getInt(vertex));
            dst.putInt(tail + corner * 8 + 4, src.getInt(vertex + POSITION_LO));
            dst.putInt(tail + 32 + corner * 4, src.getInt(vertex + UV));
        }
    }

    private static int packLights(ByteBuffer src, int vertex) {
        int even = src.getInt(vertex + LIGHT_AND_DATA) & LIGHT_MASK;
        int odd = src.getInt(vertex + VERTEX_BYTES + LIGHT_AND_DATA) & LIGHT_MASK;
        return even | (odd << 16);
    }
}
