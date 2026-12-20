package net.caffeinemc.mods.sodium.client.render.chunk;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import net.caffeinemc.mods.sodium.client.model.quad.ModelQuadView;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.ChunkVertexEncoder;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.impl.CompactChunkVertex;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.impl.Face40Codec;
import net.caffeinemc.mods.sodium.client.render.helper.ModelHelper;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.block.dispatch.SingleVariant;
import net.minecraft.client.renderer.block.dispatch.WeightedVariants;
import net.minecraft.client.renderer.block.dispatch.multipart.MultiPartModel;
import net.minecraft.client.resources.model.SimpleModelWrapper;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.world.level.levelgen.SingleThreadedRandomSource;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/**
 * An append-only atlas shared by the meshing workers of ONE RenderSectionManager.
 * A whole immutable model part occupies one contiguous span irrespective of culling.
 * IDs are the model base plus a precomputed offset, avoiding a second GPU lookup.
 * A new renderer gets a fresh table. Release only after its workers have stopped.
 */
public final class ModelTable {
    private static final int LIMIT = 65536;
    private static final int TEXEL = 16;
    private final IdentityHashMap<BakedQuad, Face> faces = new IdentityHashMap<>();
    private final IdentityHashMap<SimpleModelWrapper, Boolean> parts = new IdentityHashMap<>();
    private final Map<Shift, Integer> shifts = new HashMap<>();
    private final ByteBuffer scratch = ByteBuffer.allocateDirect(80).order(ByteOrder.nativeOrder());
    private final ChunkVertexEncoder.Vertex[] local = ChunkVertexEncoder.Vertex.uninitializedQuad();
    private final ChunkVertexEncoder encoder = new CompactChunkVertex().getEncoder();
    private ByteBuffer atlas = ByteBuffer.allocateDirect(4096).order(ByteOrder.nativeOrder());
    private volatile int published = 1; // texel zero denotes the identity translation
    private int uploaded;
    private GpuBuffer gpu;
    private final LongAdder[] counts = new LongAdder[8];

    public ModelTable() {
        for (int i = 0; i < counts.length; i++) counts[i] = new LongAdder();
    }

    private record Shift(float x, float y, float z) {}

    public record Face(int modelBase, int quadOffset, int cubeHeader) {
        public int address() { return modelBase + quadOffset; }
    }

    private static final Face MISS = new Face(-1, 0, Face40Codec.ESCAPE);

    /** Local identity lookups on the hot path. The atlas lock is only for new entries. */
    public static final class Lookup {
        private final ModelTable table;
        private final IdentityHashMap<BakedQuad, Face> local = new IdentityHashMap<>();
        private final Map<Shift, Integer> shifts = new HashMap<>();
        public Lookup(ModelTable table) { this.table = table; }

        public int shift(float x, float y, float z) {
            if (x == 0 && y == 0 && z == 0) return 0;
            if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)) return -1;
            Shift key = new Shift(x, y, z);
            Integer id = shifts.get(key);
            if (id == null) {
                id = table.registerShift(key);
                if (id >= 0) shifts.put(key, id);
            }
            return id;
        }

        public Face resolve(BlockStateModel model, BakedQuad source, long seed, ChunkVertexEncoder.Vertex[] v,
                            float x, float y, float z) {
            if (source == null || model == null) return null;
            Face face = local.get(source);
            if (face == null) {
                var type = model.getClass();
                if (type != SingleVariant.class && type != WeightedVariants.class && type != MultiPartModel.class) return null;
                face = table.find(model, source, seed);
                if (local.size() < LIMIT) local.put(source, face);
            }
            if (face == MISS) return null;
            // FRAPI can edit a baked quad. Never reuse geometry on the basis of identity alone.
            ModelQuadView q = (ModelQuadView) (Object) source;
            for (int i = 0; i < 4; i++) {
                var a = v[i];
                if (a.x < -8 || a.x > 24 || a.y < -8 || a.y > 24 || a.z < -8 || a.z > 24) return null;
                if (a.x != q.sodium$getX(i) + x || a.y != q.sodium$getY(i) + y || a.z != q.sodium$getZ(i) + z
                        || a.u != q.sodium$getTexU(i) || a.v != q.sodium$getTexV(i)) return null;
            }
            return face;
        }
    }

    private Face find(BlockStateModel model, BakedQuad source, long seed) {
        synchronized (this) {
            Face cached = faces.get(source);
            if (cached != null) return cached;
            if (published == LIMIT) return MISS;
        }
        // A cold lookup replays only variant selection with a private RNG. Never emit a
        // second time, touch the caller's random stream, or index a list of visible faces.
        var selected = new ArrayList<BlockStateModelPart>();
        model.collectParts(new SingleThreadedRandomSource(seed), selected);
        synchronized (this) {
            for (var part : selected) {
                if (part instanceof SimpleModelWrapper simple && !parts.containsKey(simple)) {
                    register(simple);
                }
            }
            return faces.getOrDefault(source, MISS);
        }
    }

    private void ensure(int end) {
        if (end * TEXEL <= atlas.capacity()) return;
        int bytes = Math.min(LIMIT * TEXEL, Math.max(end * TEXEL, atlas.capacity() * 2));
        var next = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
        next.put(0, atlas, 0, published * TEXEL);
        atlas = next;
    }

    private synchronized int registerShift(Shift key) {
        Integer old = shifts.get(key);
        if (old != null) return old;
        int slot = published;
        if (slot == LIMIT || shifts.size() >= 8192) return -1;
        ensure(slot + 1);
        int pos = slot * TEXEL;
        atlas.putFloat(pos, key.x).putFloat(pos + 4, key.y).putFloat(pos + 8, key.z).putInt(pos + 12, 0);
        shifts.put(key, slot);
        published = slot + 1;
        return slot;
    }

    private void register(SimpleModelWrapper part) {
        var all = new ArrayList<BakedQuad>();
        for (int i = 0; i <= ModelHelper.NULL_FACE_ID; i++) {
            all.addAll(part.getQuads(ModelHelper.faceFromIndex(i)));
        }
        int base = published;
        if (all.isEmpty() || all.size() > (LIMIT - base) / 4) return;
        ensure(base + all.size() * 4);
        int cursor = base;
        for (BakedQuad source : all) {
            var q = (ModelQuadView) (Object) source;
            boolean unit = true;
            for (int i = 0; i < 4; i++) {
                var v = local[i];
                v.x = q.sodium$getX(i);
                v.y = q.sodium$getY(i);
                v.z = q.sodium$getZ(i);
                v.u = q.sodium$getTexU(i);
                v.v = q.sodium$getTexV(i);
                unit &= (v.x == 0 || v.x == 1) && (v.y == 0 || v.y == 1) && (v.z == 0 || v.z == 1);
            }
            // Canonical UV rounding, texture shrink and corner order, once per baked quad.
            encoder.write(MemoryUtil.memAddress(scratch), 0, local, 0);
            int header = unit ? Face40Codec.getHeader(scratch, 0) : Face40Codec.ESCAPE;
            int pos = cursor * TEXEL;
            if (header != Face40Codec.ESCAPE) {
                atlas.putInt(pos, scratch.getInt(12)).putInt(pos + 4, scratch.getInt(52));
                atlas.putInt(pos + 8, header).putInt(pos + 12, 0);
            } else {
                for (int i = 0; i < 4; i++) {
                    var v = local[i];
                    int offset = pos + i * TEXEL;
                    atlas.putFloat(offset, v.x).putFloat(offset + 4, v.y).putFloat(offset + 8, v.z)
                            .putInt(offset + 12, scratch.getInt(20 * i + 12));
                }
            }
            faces.putIfAbsent(source, new Face(base, cursor - base, header));
            cursor += header == Face40Codec.ESCAPE ? 4 : 1;
        }
        parts.put(part, true);
        published = cursor;
    }

    /** Called on the render thread after uploads and before any draw using this frame's sections. */
    public void upload() {
        if (uploaded == published) return;
        synchronized (this) {
            int end = published;
            if (gpu == null || gpu.size() < end * TEXEL) {
                var old = gpu;
                gpu = RenderSystem.getDevice().createBuffer(() -> "Sodium model templates",
                        GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER, atlas.capacity());
                uploaded = 0;
                if (old != null) old.close();
            }
            int start = uploaded * TEXEL;
            int size = (end - uploaded) * TEXEL;
            RenderSystem.getDevice().createCommandEncoder().writeToBuffer(gpu.slice(start, size), atlas.slice(start, size));
            uploaded = end;
        }
    }

    public GpuBuffer buffer() { return gpu; }

    public void record(int models, int cubes, int jitter, int fallbackCubes, int raw, int bypass, int size) {
        counts[0].add(models);
        counts[1].add(cubes);
        counts[2].add(jitter);
        counts[3].add(fallbackCubes);
        counts[4].add(raw);
        counts[5].add(bypass);
        counts[6].add(size);
        counts[7].increment();
        if ((counts[7].longValue() & 1023) == 0) log();
    }

    private void log() {
        Face40.LOG.info("Model32 modelRefs={} cubeRefs={} shiftedRefs={} fallbackCubes={} raw={} bypass={} bytes={}",
                counts[0].sum(), counts[1].sum(), counts[2].sum(), counts[3].sum(), counts[4].sum(),
                counts[5].sum(), counts[6].sum());
    }

    public void close() {
        log();
        Face40.LOG.info("Model32 parts={} templates={} offsets={} atlasUsed={} atlasCapacity={}",
                parts.size(), faces.size(), shifts.size(), uploaded * TEXEL, gpu == null ? 0 : gpu.size());
        if (gpu != null) gpu.close();
    }
}
