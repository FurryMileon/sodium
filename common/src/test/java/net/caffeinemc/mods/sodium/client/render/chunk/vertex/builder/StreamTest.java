package net.caffeinemc.mods.sodium.client.render.chunk.vertex.builder;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;
import net.caffeinemc.mods.sodium.api.util.ColorARGB;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.ChunkVertexEncoder.Vertex;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.impl.CompactChunkVertex;

/** Read final worker values from the Model32 capture. Exercise Model16's real worker, not a second encoder. */
public final class StreamTest {
    private static final int[] ORDER = {6,3,5,0,1,4,2};
    private final CornerPalette palette = new CornerPalette();
    private final ModelStream[] slices = new ModelStream[7];
    private final ModelStream.Tails tails = new ModelStream.Tails();
    private final Vertex[] vertices = Vertex.uninitializedQuad();

    StreamTest() {
        Arrays.setAll(slices, i -> new ModelStream(palette));
    }

    private void begin() {
        palette.clear();
        for (ModelStream slice : slices) slice.clear();
    }

    private static ByteBuffer read(Path file) throws Exception {
        return ByteBuffer.wrap(Files.readAllBytes(file)).order(ByteOrder.LITTLE_ENDIAN);
    }

    private ByteBuffer assemble(int quads, int raw, int cubes) {
        int bytes = tails.layout(quads, palette.size(), raw, cubes);
        ByteBuffer dst = ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN);
        Arrays.fill(dst.array(), (byte) 0x5a);
        for (int i : ORDER) slices[i].append(dst, tails);
        tails.finish(dst, quads, palette, bytes);
        return dst;
    }

    private static int attribute(ByteBuffer data, int pos, int corner) {
        int rel = data.getInt(pos + 8) == -1
                ? data.getInt(pos + 16 * data.getInt(pos + 12) + corner * 4)
                : Short.toUnsignedInt(data.getShort(pos + 8 + corner * 2));
        return pos + 8 * rel;
    }

    private void replay(Path dir, int window) throws Exception {
        ByteBuffer source = read(dir.resolve("records"));
        ByteBuffer stock = read(dir.resolve("reference"));
        int count = source.capacity()/32;
        if (count * 80 != stock.capacity() || count < window) throw new AssertionError();
        int groups = 0;
        long bytes = 0, allocated = 0, entries = 0;
        for (int base = 0; base < count; base += window) {
            begin();
            int n = Math.min(window, count-base);
            for (int i = 0; i < n; i++) {
                int q = base + i;
                for (int j = 0; j < 4; j++) {
                    int p = q * 80 + j * 20;
                    int light = stock.getInt(p + 16);
                    Vertex v = vertices[j];
                    v.color = stock.getInt(p+8);
                    v.light = ((light & 255)-8) | ((((light >>> 8) & 255)-8) << 16);
                    v.ao = 1;
                }
                slices[i%7].push(source.getInt(q*32), source.getInt(q*32+4), vertices);
            }
            ByteBuffer data = assemble(n, 0, 0);
            int pos = 0;
            for (int slice : ORDER) for (int i = slice; i < n; i += 7, pos += 16) {
                int q = base + i;
                if (data.getLong(pos) != source.getLong(q*32)) throw new AssertionError("Header order");
                for (int j = 0; j < 4; j++) {
                    int offset = attribute(data, pos, j);
                    if (data.getInt(offset) != stock.getInt(q*80+j*20+8) || data.getInt(offset+4) != (stock.getInt(q*80+j*20+16)&65535)) {
                        throw new AssertionError("Captured corner " + q + ":" + j);
                    }
                }
            }
            if (pos != n*16) throw new AssertionError("Missing faces");
            groups++;
            bytes += data.capacity(); allocated += (data.capacity()+159)/160*160;
            entries += palette.size();
        }
        System.out.printf("%s,%d,%d,%d,%d,%d,%d%n",dir.getFileName(),window,groups,count,entries,bytes,allocated);
    }

    private void edges() {
        // Exact boundary, including a repeated all-ones ABGR value and signed-zero IDs.
        for (int n : new int[]{32767,32768,72000,1}) {
            begin();
            for (int i=0; i<n; i++) {
                for(int k=0;k<4;k++) {
                    Vertex v = vertices[k];
                    v.color = n==72000 ? (i*4+k) : -1;
                    v.ao = 1; v.light = 0x00f000f0;
                }
                slices[0].push(0x40000001, 42, vertices);
            }
            ByteBuffer buf = assemble(n, 0, 0);
            if ((buf.getInt(8)==-1)!=(n>=32768)) throw new AssertionError("Address width");
            for(int i=0;i<n;i++)for(int k=0;k<4;k++) {
                int q = attribute(buf,i*16,k);
                if (buf.getInt(q)!=(n==72000 ? i*4+k : -1) || buf.getInt(q+4)!=0xf8f8) throw new AssertionError("Wide reference");
            }
            if (n==1 && (palette.size()!=1 || buf.getLong(24)!=0L)) throw new AssertionError("Slot cleanup or odd padding");
        }
        begin();
        Random rnd = new Random(723);
        int n = 4097;
        long[] expected = new long[n*4];
        for(int i=0;i<n;i++){
            for (int j=0;j<4;j++) {
                var v=vertices[j];v.color=rnd.nextInt();v.ao=rnd.nextFloat();v.light=rnd.nextInt();
                expected[i*4+j]=Integer.toUnsignedLong(ColorARGB.mulRGB(v.color,v.ao))|((long)CompactChunkVertex.encodeLight(v.light)<<32);
            }
            slices[i%7].push(i, i, vertices);
        }
        ByteBuffer buf=assemble(n,0,0);
        if(!buf.equals(assemble(n,0,0)))throw new AssertionError("Non-repeatable assembly");
        for(int i=0;i<n;i++)for(int j=0;j<4;j++)if(buf.getLong(attribute(buf,i*16,j))!=expected[buf.getInt(i*16)*4+j])throw new AssertionError("Tint/AO");
    }

    public static void main(String[] args) throws Exception {
        StreamTest test=new StreamTest();test.edges();
        System.out.println("capture,window,groups,quads,pairs,bytes,aligned_bytes");
        for(String path:args)for(int n:new int[]{128,512,1024,4096,65536})test.replay(Path.of(path),n);
    }
}
