package net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.impl;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;

public final class CodecTest {
    private static final ByteOrder NATIVE = ByteOrder.nativeOrder();
    private static final int ESCAPE = Integer.MIN_VALUE;
    private static final int VERTEX_BYTES = 20;
    private static final int QUAD_BYTES = 80;
    private static final int RECORD_BYTES = 32;
    private static final int ARBITRARY_BYTES = 48;
    private static final int CUBE_UV_BYTES = 8;
    private static final int SECTION_ALIGNMENT = 160;
    private static final int GPU_QUADS = 8192;

    public static void main(String[] args) throws Exception {
        if (args.length > 1) {
            throw new IllegalArgumentException("Usage: CodecTest [fixture-prefix]");
        }

        equal(RECORD_BYTES, Face40Codec.FACE_BYTES, "record size", 0);
        equal(ESCAPE, Face40Codec.ESCAPE, "arbitrary classification", 0);

        Fixture gpuFixture = makeFixture(GPU_QUADS, 0xC0DEC0DEL, false, 5);
        ByteBuffer gpuPacked = verify(gpuFixture);
        if ((gpuPacked.getInt(0) & 0x3FC00000) == 0) {
            throw new AssertionError("GPU fixture does not exercise the upper cube UV offset");
        }
        if (args.length == 1) {
            Files.write(Path.of(args[0] + ".original"), bytes(gpuFixture.original()));
            Files.write(Path.of(args[0] + ".packed"), bytes(gpuPacked));
        }

        verify(makeFixture(100_000, 0x42B1A57L, true, 23));
        verify(makeFixture(0, 0, false, 23));
        verify(makeFixture(1, 0, false, 23));
        checkIndividualEscapes();
        checkInvalidInput();

        System.out.println("Face40 codec round trips passed (108,192 mixed quads plus edge cases)");
    }

    private static Fixture makeFixture(int count, long seed, boolean direct, int regularRun) {
        int sourceBytes = count * QUAD_BYTES;
        ByteBuffer original = direct
                ? ByteBuffer.allocateDirect(sourceBytes + 13).order(NATIVE)
                : allocate(sourceBytes + 13);
        original.limit(sourceBytes);
        original.position(Math.min(9, sourceBytes));

        Random random = new Random(seed);
        int[] expectedHeaders = new int[count];
        for (int quad = 0; quad < count; quad++) {
            int offset = quad * QUAD_BYTES;
            expectedHeaders[quad] = putRegularQuad(original, offset, random, quad);
            int irregular = (quad % (regularRun + 14)) - regularRun;
            if (irregular >= 0) {
                makeIrregular(original, offset, irregular, random);
                expectedHeaders[quad] = ESCAPE;
            }
        }

        return new Fixture(original.asReadOnlyBuffer().order(NATIVE), expectedHeaders);
    }

    private static int putRegularQuad(ByteBuffer original, int offset, Random random, int variant) {
        int axis1 = variant % 3;
        int axis3 = (axis1 + 1 + (variant / 3) % 2) % 3;
        int sign1 = ((variant / 6) & 1) == 0 ? 1 : -1;
        int sign3 = ((variant / 12) & 1) == 0 ? 1 : -1;
        boolean swapUv = ((variant / 24) & 1) != 0;
        boolean flipU = ((variant / 48) & 1) != 0;
        boolean flipV = ((variant / 96) & 1) != 0;

        int[] origin = new int[3];
        if (variant % 8 < 2) {
            origin[axis1] = sign1 > 0 ? 0 : 16;
            origin[axis3] = sign3 > 0 ? 15 : 1;
        } else {
            origin[axis1] = random.nextInt(16) + (sign1 < 0 ? 1 : 0);
            origin[axis3] = random.nextInt(16) + (sign3 < 0 ? 1 : 0);
        }
        origin[3 - axis1 - axis3] = switch ((variant / 192) % 3) {
            case 0 -> 0;
            case 1 -> 16;
            default -> random.nextInt(17);
        };

        int uLow = random.nextInt(0x7FFF);
        int vLow = random.nextInt(0x7FFF);
        int uHigh = (0x8000 | random.nextInt(uLow + 1, 0x8000));
        int vHigh = (0x8000 | random.nextInt(vLow + 1, 0x8000));
        int u0 = flipU ? uHigh : uLow;
        int u2 = flipU ? uLow : uHigh;
        int v0 = flipV ? vHigh : vLow;
        int v2 = flipV ? vLow : vHigh;
        if (variant % 11 == 0) {
            u2 = u0;
        }
        if (variant % 13 == 0) {
            v2 = v0;
        }
        int[] uv = {u0 | (v0 << 16),
                swapUv ? u0 | (v2 << 16) : u2 | (v0 << 16),
                u2 | (v2 << 16),
                swapUv ? u2 | (v0 << 16) : u0 | (v2 << 16)};

        int materialAndSection = random.nextInt() & 0xFFFF0000;
        for (int corner = 0; corner < 4; corner++) {
            int vertex = offset + corner * VERTEX_BYTES;
            int[] coordinates = origin.clone();
            if (corner == 1 || corner == 2) {
                coordinates[axis1] += sign1;
            }
            if (corner == 2 || corner == 3) {
                coordinates[axis3] += sign3;
            }
            original.putInt(vertex, packPositionHi(coordinates));
            original.putInt(vertex + 4, 0);
            original.putInt(vertex + 8, random.nextInt());
            original.putInt(vertex + 12, uv[corner]);
            original.putInt(vertex + 16, materialAndSection | random.nextInt(0x10000));
        }

        return origin[0] | (origin[1] << 5) | (origin[2] << 10)
                | (axis1 << 15) | (axis3 << 17)
                | (sign1 < 0 ? 1 << 19 : 0) | (sign3 < 0 ? 1 << 20 : 0)
                | (swapUv && (u0 != u2 || v0 != v2) ? 1 << 21 : 0);
    }

    private static int packPositionHi(int[] coordinates) {
        int packed = 0;
        for (int axis = 0; axis < 3; axis++) {
            packed |= ((coordinates[axis] + 8) * 32) << (axis * 10);
        }
        return packed;
    }

    private static void makeIrregular(ByteBuffer original, int offset, int irregular, Random random) {
        int vertex1 = offset + VERTEX_BYTES;
        int vertex2 = offset + 2 * VERTEX_BYTES;
        int vertex3 = offset + 3 * VERTEX_BYTES;
        switch (irregular) {
            case 0 -> original.putInt(offset + 4, 1);
            case 1 -> original.putInt(vertex1 + 4, 1 << 10);
            case 2 -> original.putInt(vertex2 + 4, 1 << 20);
            case 3 -> original.putInt(vertex3 + 4, 0x3FF);
            case 4 -> original.putInt(offset, original.getInt(offset) ^ 1);
            case 5 -> original.putInt(vertex1, original.getInt(offset));
            case 6 -> original.putInt(vertex2, original.getInt(vertex3));
            case 7 -> original.putInt(vertex3, original.getInt(vertex1));
            case 8 -> original.putInt(vertex1 + 12, original.getInt(vertex1 + 12) ^ 0x8000);
            case 9 -> original.putInt(vertex3 + 12, original.getInt(vertex3 + 12) ^ 0x80000000);
            case 10 -> {
                original.putInt(offset, packPositionHi(new int[]{-1, 0, 0}));
                original.putInt(vertex1, packPositionHi(new int[]{0, 0, 0}));
                original.putInt(vertex2, packPositionHi(new int[]{0, 1, 0}));
                original.putInt(vertex3, packPositionHi(new int[]{-1, 1, 0}));
            }
            case 11 -> {
                original.putInt(offset, packPositionHi(new int[]{16, 0, 0}));
                original.putInt(vertex1, packPositionHi(new int[]{17, 0, 0}));
                original.putInt(vertex2, packPositionHi(new int[]{17, 1, 0}));
                original.putInt(vertex3, packPositionHi(new int[]{16, 1, 0}));
            }
            case 12 -> {
                original.putInt(offset, packPositionHi(new int[]{14, 8, 8}));
                original.putInt(vertex1, packPositionHi(new int[]{16, 8, 8}));
                original.putInt(vertex2, packPositionHi(new int[]{16, 9, 8}));
                original.putInt(vertex3, packPositionHi(new int[]{14, 9, 8}));
            }
            case 13 -> {
                for (int vertex = offset; vertex < offset + QUAD_BYTES; vertex += VERTEX_BYTES) {
                    original.putInt(vertex, random.nextInt() & 0x3FFFFFFF);
                    original.putInt(vertex + 4, random.nextInt() & 0x3FFFFFFF);
                    original.putInt(vertex + 12, random.nextInt());
                }
            }
            default -> throw new AssertionError("Unknown irregular case");
        }
    }

    private static ByteBuffer pack(Fixture fixture, int sliceCount) {
        ByteBuffer source = fixture.original();
        int count = fixture.expectedHeaders().length;

        // Classify in reverse order, then write the slices with a shared pair of tails.
        ByteBuffer[] slices = new ByteBuffer[sliceCount];
        int[] headers = new int[count];
        int arbitraryCount = 0;
        for (int slice = sliceCount - 1; slice >= 0; slice--) {
            int begin = slice * count / sliceCount;
            int end = (slice + 1) * count / sliceCount;
            ByteBuffer sliceSource = source.slice(begin * QUAD_BYTES, (end - begin) * QUAD_BYTES).order(NATIVE);
            slices[slice] = sliceSource;
            for (int quad = begin; quad < end; quad++) {
                int header = Face40Codec.getHeader(sliceSource, (quad - begin) * QUAD_BYTES);
                equal(fixture.expectedHeaders()[quad], header, "geometry classification", quad);
                headers[quad] = header;
                if (header == ESCAPE) {
                    arbitraryCount++;
                }
            }
        }

        int arbitraryTail = count * RECORD_BYTES;
        int cubeTail = arbitraryTail + arbitraryCount * ARBITRARY_BYTES;
        int endOfArbitrary = cubeTail;
        int payloadBytes = cubeTail + (count - arbitraryCount) * CUBE_UV_BYTES;
        int packedBytes = (payloadBytes + SECTION_ALIGNMENT - 1) / SECTION_ALIGNMENT * SECTION_ALIGNMENT;

        ByteBuffer packed = source.isDirect()
                ? ByteBuffer.allocateDirect(packedBytes + 13).order(NATIVE)
                : allocate(packedBytes + 13);
        packed.putInt(packedBytes, 0x6A52EF7B);
        packed.limit(packedBytes);
        packed.position(Math.min(11, packedBytes));
        int packedPosition = packed.position();
        for (int slice = 0; slice < sliceCount; slice++) {
            int begin = slice * count / sliceCount;
            int end = (slice + 1) * count / sliceCount;
            ByteBuffer sliceSource = slices[slice];
            sliceSource.position(Math.min(7, sliceSource.limit()));
            int slicePosition = sliceSource.position();
            for (int quad = begin; quad < end; quad++) {
                int header = headers[quad];
                int tail = header == ESCAPE ? arbitraryTail : cubeTail;
                Face40Codec.writeFallback(sliceSource, (quad - begin) * QUAD_BYTES, header,
                        packed, quad * RECORD_BYTES, tail);
                if (header == ESCAPE) {
                    arbitraryTail += ARBITRARY_BYTES;
                } else {
                    cubeTail += CUBE_UV_BYTES;
                }
            }
            equal(slicePosition, sliceSource.position(), "source slice position", slice);
            equal((end - begin) * QUAD_BYTES, sliceSource.limit(), "source slice limit", slice);
        }

        equal(endOfArbitrary, arbitraryTail, "end of arbitrary tail", 0);
        equal(payloadBytes, cubeTail, "end of cube tails", 0);
        equal(packedPosition, packed.position(), "destination position after encoding", 0);
        equal(packedBytes, packed.limit(), "destination limit", 0);
        ByteBuffer full = packed.duplicate().order(NATIVE).clear();
        equal(0x6A52EF7B, full.getInt(packedBytes), "destination guard", 0);
        for (int offset = payloadBytes; offset < packedBytes; offset += 4) {
            equal(0, packed.getInt(offset), "section padding", 0);
        }

        return packed;
    }

    private static ByteBuffer verify(Fixture fixture) {
        ByteBuffer source = fixture.original();
        int sourcePosition = source.position();
        int count = fixture.expectedHeaders().length;
        ByteBuffer packed = pack(fixture, 1);
        ByteBuffer merged = pack(fixture, 7);
        if (!packed.duplicate().position(0).equals(merged.duplicate().position(0))) {
            throw new AssertionError("Merged section differs from single-buffer reference");
        }
        equal(sourcePosition, source.position(), "source position after encoding", 0);
        equal(count * QUAD_BYTES, source.limit(), "source limit", 0);

        int nextArbitrary = count * RECORD_BYTES;
        int nextCube = nextArbitrary;
        for (int header : fixture.expectedHeaders()) {
            if (header == ESCAPE) {
                nextCube += ARBITRARY_BYTES;
            }
        }

        for (int quad = 0; quad < count; quad++) {
            int record = quad * RECORD_BYTES;
            int header = packed.getInt(record);
            int data = packed.getInt(record + 4);
            int expectedHeader = fixture.expectedHeaders()[quad];
            boolean arbitrary = expectedHeader == ESCAPE;
            int tail;
            if (arbitrary) {
                equal(2, header >>> 30, "arbitrary tag", quad);
                equal(0, data & 0xFFFF, "reserved material bits", quad);
                tail = record + (header & 0x3FFFFFFF) * 16;
                equal(nextArbitrary, tail, "arbitrary tail offset", quad);
                nextArbitrary += ARBITRARY_BYTES;
            } else {
                equal(3, header >>> 30, "cube tag", quad);
                equal(expectedHeader, header & 0x3FFFFF, "cube geometry bits", quad);
                int relativePair = ((header & 0x3FC00000) >>> 6) | (data & 0xFFFF);
                tail = record + relativePair * 8;
                equal(nextCube, tail, "cube UV tail offset", quad);
                nextCube += CUBE_UV_BYTES;
            }

            for (int corner = 0; corner < 4; corner++) {
                int vertex = quad * QUAD_BYTES + corner * VERTEX_BYTES;
                int posHi;
                int posLo;
                int uv;
                if (arbitrary) {
                    posHi = packed.getInt(tail + corner * 8);
                    posLo = packed.getInt(tail + corner * 8 + 4);
                    uv = packed.getInt(tail + 32 + corner * 4);
                } else {
                    posHi = decodePositionHi(header, corner);
                    posLo = 0;
                    uv = decodeUv(header, packed.getInt(tail), packed.getInt(tail + 4), corner);
                }

                int color = packed.getInt(record + 16 + corner * 4);
                int lights = packed.getInt(record + 8 + (corner / 2) * 4);
                int lightAndData = (data & 0xFFFF0000) | ((lights >>> ((corner % 2) * 16)) & 0xFFFF);

                equal(source.getInt(vertex), posHi, "position high", quad);
                equal(source.getInt(vertex + 4), posLo, "position low", quad);
                equal(source.getInt(vertex + 8), color, "color", quad);
                equal(source.getInt(vertex + 12), uv, "UV", quad);
                equal(source.getInt(vertex + 16), lightAndData, "light and data", quad);
            }
        }

        return packed;
    }

    private static int decodePositionHi(int header, int corner) {
        int[] coordinates = {header & 31, (header >>> 5) & 31, (header >>> 10) & 31};
        int axis1 = (header >>> 15) & 3;
        int axis3 = (header >>> 17) & 3;
        if (corner == 1 || corner == 2) {
            coordinates[axis1] += (header & (1 << 19)) == 0 ? 1 : -1;
        }
        if (corner == 2 || corner == 3) {
            coordinates[axis3] += (header & (1 << 20)) == 0 ? 1 : -1;
        }
        return packPositionHi(coordinates);
    }

    private static int decodeUv(int header, int uv0, int uv2, int corner) {
        boolean swap = (header & (1 << 21)) != 0;
        boolean useU2 = corner == 2 || (swap ? corner == 3 : corner == 1);
        boolean useV2 = corner == 2 || (swap ? corner == 1 : corner == 3);
        return ((useU2 ? uv2 : uv0) & 0xFFFF) | ((useV2 ? uv2 : uv0) & 0xFFFF0000);
    }

    private static void checkIndividualEscapes() {
        Random random = new Random(9137);
        for (int index = 0; index < 3; index++) {
            for (int irregular = 0; irregular < 14; irregular++) {
                ByteBuffer source = allocate(3 * QUAD_BYTES);
                int[] headers = new int[3];
                for (int quad = 0; quad < 3; quad++) {
                    headers[quad] = putRegularQuad(source, quad * QUAD_BYTES, random, irregular);
                }
                makeIrregular(source, index * QUAD_BYTES, irregular, random);
                headers[index] = ESCAPE;
                verify(new Fixture(source, headers));
            }
        }

        ByteBuffer source = allocate(QUAD_BYTES);
        putRegularQuad(source, 0, random, 9);
        source.putInt(2 * VERTEX_BYTES, source.getInt(2 * VERTEX_BYTES) | 0x80000000);
        source.putInt(3 * VERTEX_BYTES + 4, 0xC0000000);
        verify(new Fixture(source, new int[]{ESCAPE}));
    }

    private static void checkInvalidInput() {
        ByteBuffer truncated = allocate(QUAD_BYTES - 1);
        ByteBuffer destination = allocate(160);
        expectInvalid(() -> Face40Codec.getHeader(truncated, 0));
        expectInvalid(() -> Face40Codec.writeFallback(truncated, 0, ESCAPE, destination, 0, 32));

        ByteOrder opposite = NATIVE == ByteOrder.LITTLE_ENDIAN ? ByteOrder.BIG_ENDIAN : ByteOrder.LITTLE_ENDIAN;
        ByteBuffer source = allocate(QUAD_BYTES);
        int header = putRegularQuad(source, 0, new Random(1), 5);
        ByteBuffer wrongOrder = source.duplicate().order(opposite);
        ByteBuffer wrongDestinationOrder = destination.duplicate().order(opposite);
        expectInvalid(() -> Face40Codec.getHeader(wrongOrder, 0));
        expectInvalid(() -> Face40Codec.getHeader(source, -QUAD_BYTES));
        expectInvalid(() -> Face40Codec.getHeader(source, QUAD_BYTES));
        expectInvalid(() -> Face40Codec.getHeader(source, VERTEX_BYTES));
        expectInvalid(() -> Face40Codec.writeFallback(wrongOrder, 0, header, destination, 0, 32));
        expectInvalid(() -> Face40Codec.writeFallback(source, 0, header, wrongDestinationOrder, 0, 32));
        expectInvalid(() -> Face40Codec.writeFallback(source, 0, header, destination, -32, 32));
        expectInvalid(() -> Face40Codec.writeFallback(source, 0, header, destination, 16, 48));
        expectInvalid(() -> Face40Codec.writeFallback(source, 0, header, destination, 0, 24));
        expectInvalid(() -> Face40Codec.writeFallback(source, 0, header, destination, 0, 36));
        expectInvalid(() -> Face40Codec.writeFallback(source, 0, ESCAPE, destination, 0, 40));
        expectInvalid(() -> Face40Codec.writeFallback(source, 0, header | (1 << 22), destination, 0, 32));
        expectInvalid(() -> Face40Codec.writeFallback(source, 0, header, allocate(39), 0, 32));
        expectInvalid(() -> Face40Codec.writeFallback(source, 0, ESCAPE, allocate(79), 0, 32));

        for (int corner = 1; corner < 4; corner++) {
            int field = corner * VERTEX_BYTES + 16;
            int data = source.getInt(field);
            for (int bit : new int[]{1 << 16, 1 << 24}) {
                source.putInt(field, data ^ bit);
                expectInvalid(() -> Face40Codec.writeFallback(source, 0, header, destination, 0, 32));
                expectInvalid(() -> Face40Codec.writeFallback(source, 0, ESCAPE, destination, 0, 32));
            }
            source.putInt(field, data);
        }

        for (int offset = 0; offset < destination.limit(); offset += 4) {
            equal(0, destination.getInt(offset), "destination following a rejected write", 0);
        }
    }

    private static void expectInvalid(Runnable operation) {
        try {
            operation.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("Codec accepted invalid input");
    }

    private static ByteBuffer allocate(int bytes) {
        return ByteBuffer.allocate(bytes).order(NATIVE);
    }

    private static byte[] bytes(ByteBuffer buffer) {
        byte[] bytes = new byte[buffer.limit()];
        buffer.duplicate().position(0).get(bytes);
        return bytes;
    }

    private static void equal(int expected, int actual, String field, int quad) {
        if (expected != actual) {
            throw new AssertionError(field + " in quad " + quad + ": expected 0x"
                    + Integer.toHexString(expected) + ", found 0x" + Integer.toHexString(actual));
        }
    }

    private record Fixture(ByteBuffer original, int[] expectedHeaders) {
    }
}
