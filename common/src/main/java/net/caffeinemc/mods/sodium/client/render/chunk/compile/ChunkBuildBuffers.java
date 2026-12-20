package net.caffeinemc.mods.sodium.client.render.chunk.compile;

import com.mojang.blaze3d.vertex.SectionBufferBuilder;
import it.unimi.dsi.fastutil.objects.Reference2ReferenceOpenHashMap;
import net.caffeinemc.mods.sodium.client.model.quad.properties.ModelQuadFacing;
import net.caffeinemc.mods.sodium.client.render.chunk.Face40;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.buffers.BakedChunkModelBuilder;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.buffers.ChunkModelBuilder;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.buffers.ChunkVertexConsumer;
import net.caffeinemc.mods.sodium.client.render.chunk.data.BuiltSectionInfo;
import net.caffeinemc.mods.sodium.client.render.chunk.data.BuiltSectionMeshParts;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.material.Material;
import net.caffeinemc.mods.sodium.client.render.chunk.translucent_sorting.TranslucentGeometryCollector;
import net.caffeinemc.mods.sodium.client.render.chunk.translucent_sorting.bsp_tree.UpdatedQuadsList;
import net.caffeinemc.mods.sodium.client.render.chunk.translucent_sorting.data.TranslucentData;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.builder.ChunkMeshBufferBuilder;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.builder.CornerPalette;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.ChunkVertexType;
import net.caffeinemc.mods.sodium.client.render.chunk.ModelTable;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.builder.ModelStream;
import net.caffeinemc.mods.sodium.client.util.NativeBuffer;
import net.minecraft.client.renderer.block.FluidRenderer;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * A collection of temporary buffers for each worker thread which will be used to build chunk meshes for given render
 * passes. This makes a best-effort attempt to pick a suitable size for each scratch buffer, but will never try to
 * shrink a buffer.
 */
public class ChunkBuildBuffers {
    private static final int UNASSIGNED_SEGMENT_INDEX = ModelQuadFacing.UNASSIGNED.ordinal() << 1;

    private final Reference2ReferenceOpenHashMap<TerrainRenderPass, BakedChunkModelBuilder> builders = new Reference2ReferenceOpenHashMap<>();
    private final ChunkVertexConsumer fallbackVertexConsumer = new ChunkVertexConsumer(this);

    private final ChunkVertexType vertexType;
    private final ModelTable table;
    public final ModelTable.Lookup models;
    private final ModelStream.Tails tails = new ModelStream.Tails();
    private final CornerPalette[] palettes = new CornerPalette[DefaultTerrainRenderPasses.ALL.length];

    public ChunkBuildBuffers(ChunkVertexType vertexType) {
        this(vertexType, null);
    }

    public ChunkBuildBuffers(ChunkVertexType vertexType, ModelTable table) {
        this.vertexType = vertexType;
        this.table = table;
        this.models = table == null ? null : new ModelTable.Lookup(table);
        for (TerrainRenderPass pass : DefaultTerrainRenderPasses.ALL) {
            var vertexBuffers = new ChunkMeshBufferBuilder[ModelQuadFacing.COUNT];
            var palette = Face40.use(pass, vertexType) ? new CornerPalette() : null;
            this.palettes[DefaultTerrainRenderPasses.getPassIndex(pass)] = palette;

            for (int facing = 0; facing < ModelQuadFacing.COUNT; facing++) {
                vertexBuffers[facing] = new ChunkMeshBufferBuilder(this.vertexType, 128 * 1024, palette);
            }

            this.builders.put(pass, new BakedChunkModelBuilder(vertexBuffers));
        }
    }

    public void init(BuiltSectionInfo.Builder renderData, int sectionIndex) {
        for (var palette : this.palettes) {
            if (palette != null) palette.clear();
        }
        for (var builder : this.builders.values()) {
            builder.begin(renderData, sectionIndex);
        }
    }

    public ChunkModelBuilder get(Material material) {
        return this.builders.get(material.pass);
    }

    public ChunkModelBuilder get(TerrainRenderPass pass) {
        return this.builders.get(pass);
    }

    /**
     * <b>This method should not be used unless absolutely necessary!</b> It exists only for compatibility purposes.
     * Prefer using the other methods in this class instead as they are more efficient.
     *
     * <p>Returns a {@link FluidRenderer.Output} which adds geometry to this model builder.
     * The returned vertex consumer may be a reused object, so it must not be
     * stored or cached in any way by the caller.
     *
     * @return the fallback vertex consumer which adds geometry to this model builder
     */
    public FluidRenderer.Output asVanillaFluidOutput(TranslucentGeometryCollector collector) {
        this.fallbackVertexConsumer.setData(null, collector); // This should never be an issue.
        return this.fallbackVertexConsumer;
    }

    /**
     * <b>This method should not be used unless absolutely necessary!</b> It exists only for compatibility purposes.
     * Prefer using the other methods in this class instead as they are more efficient.
     *
     * <p>Returns a {@link SectionBufferBuilder} which adds geometry to this model builder.
     * The returned vertex consumer may be a reused object, so it must not be
     * stored or cached in any way by the caller.
     *
     * @return the fallback vertex consumer which adds geometry to this model builder
     */
    public SectionBufferBuilder asVanillaSectionBuilder(Material material, TranslucentGeometryCollector collector) {
        this.fallbackVertexConsumer.setData(material, collector); // This should never be an issue.
        return this.fallbackVertexConsumer;
    }

    public static int[] makeVertexSegments() {
        return new int[ModelQuadFacing.COUNT << 1];
    }

    /**
     * Creates immutable baked chunk meshes from all non-empty scratch buffers. This is used after all blocks
     * have been rendered to pass the finished meshes over to the graphics card. This function can be called multiple
     * times to return multiple copies.
     */
    public BuiltSectionMeshParts createMesh(TerrainRenderPass pass, int visibleSlices, boolean forceUnassigned, boolean sliceReordering) {
        var builder = this.builders.get(pass);
        int[] vertexSegments = makeVertexSegments();
        int vertexTotal = 0;
        var palette = this.palettes[DefaultTerrainRenderPasses.getPassIndex(pass)];
        boolean face40 = palette != null;
        int models = 0, cubes = 0, shifted = 0, raw = 0, fallbackCubes = 0;
        for (ModelQuadFacing facing : ModelQuadFacing.VALUES) {
            var source = builder.getVertexBuffer(facing);
            vertexTotal += source.count();
            if (face40) {
                var records = source.records;
                models += records.models;
                cubes += records.cubes;
                shifted += records.shifted;
                raw += records.rawCount;
                fallbackCubes += records.fallbackCubes;
            }
        }
        if (vertexTotal == 0) return null;

        int bytes = face40 ? this.tails.layout(vertexTotal / 4, palette.size(), raw, fallbackCubes)
                : vertexTotal * this.vertexType.getVertexFormat().getVertexSize();
        var mergedBuffer = new NativeBuffer(Face40.align(bytes));
        var mergedBufferBuilder = mergedBuffer.getDirectBuffer().order(ByteOrder.nativeOrder());

        if (sliceReordering) {
            // sliceReordering implies !forceUnassigned

            // write all currently visible slices first, and then the rest.
            // start with unassigned as it will never become invisible
            var unassignedBuffer = builder.getVertexBuffer(ModelQuadFacing.UNASSIGNED);
            int vertexSegmentCount = 0;
            vertexSegments[vertexSegmentCount++] = unassignedBuffer.count();
            vertexSegments[vertexSegmentCount++] = ModelQuadFacing.UNASSIGNED.ordinal();
            if (!unassignedBuffer.isEmpty()) {
                appendSlice(mergedBufferBuilder, unassignedBuffer);
            }

            // write all visible and then invisible slices
            for (var step = 0; step < 2; step++) {
                for (ModelQuadFacing facing : ModelQuadFacing.VALUES) {
                    var facingIndex = facing.ordinal();
                    if (facing == ModelQuadFacing.UNASSIGNED || ((visibleSlices >> facingIndex) & 1) == step) {
                        continue;
                    }

                    var buffer = builder.getVertexBuffer(facing);

                    // generate empty ranges to prevent SectionRenderData storage from making up indexes for null ranges
                    vertexSegments[vertexSegmentCount++] = buffer.count();
                    vertexSegments[vertexSegmentCount++] = facingIndex;

                    if (!buffer.isEmpty()) {
                        appendSlice(mergedBufferBuilder, buffer);
                    }
                }
            }
        } else {
            // forceUnassigned implies !sliceReordering

            if (forceUnassigned) {
                vertexSegments[UNASSIGNED_SEGMENT_INDEX] = vertexTotal;
                vertexSegments[UNASSIGNED_SEGMENT_INDEX + 1] = ModelQuadFacing.UNASSIGNED.ordinal();
            }

            for (ModelQuadFacing facing : ModelQuadFacing.VALUES) {
                var buffer = builder.getVertexBuffer(facing);
                if (!buffer.isEmpty()) {
                    if (!forceUnassigned) {
                        var facingIndex = facing.ordinal();
                        var segmentIndex = facingIndex << 1;
                        vertexSegments[segmentIndex] = buffer.count();
                        vertexSegments[segmentIndex + 1] = facingIndex;
                    }
                    appendSlice(mergedBufferBuilder, buffer);
                }
            }
        }

        if (face40) this.tails.finish(mergedBufferBuilder, vertexTotal / 4, palette, bytes);
        // Do not upload uninitialized native padding.
        mergedBufferBuilder.position(bytes);
        while (mergedBufferBuilder.hasRemaining()) mergedBufferBuilder.putLong(0L);
        if (table != null) table.record(models, cubes, shifted, fallbackCubes, raw, face40 ? 0 : vertexTotal / 4,
                mergedBuffer.getLength());
        return new BuiltSectionMeshParts(mergedBuffer, vertexSegments);
    }

    private void appendSlice(ByteBuffer dst, ChunkMeshBufferBuilder source) {
        if (source.records == null) dst.put(source.slice());
        else source.records.append(dst, this.tails);
    }

    public BuiltSectionMeshParts createModifiedTranslucentMesh(UpdatedQuadsList updatedQuads) {
        // mesh modification assumes non-empty mesh with predetermined size

        var builder = this.builders.get(DefaultTerrainRenderPasses.TRANSLUCENT);

        var stride = this.vertexType.getVertexFormat().getVertexSize();
        var vertexTotal = TranslucentData.quadCountToVertexCount(updatedQuads.getMeshQuadCount());
        int bytes = vertexTotal * stride;
        var mergedBuffer = new NativeBuffer(Face40.align(bytes));
        var mergedBufferBuilder = mergedBuffer.getDirectBuffer();
        for (int i = bytes; i < mergedBufferBuilder.limit(); i += 8) mergedBufferBuilder.putLong(i, 0L);
        mergedBufferBuilder.limit(bytes);

        for (ModelQuadFacing facing : ModelQuadFacing.VALUES) {
            var buffer = builder.getVertexBuffer(facing);
            if (!buffer.isEmpty()) {
                mergedBufferBuilder.put(buffer.slice());
            }
        }

        updatedQuads.applyBufferUpdates(builder.getVertexBuffer(ModelQuadFacing.UNASSIGNED), mergedBufferBuilder);

        int[] vertexSegments = makeVertexSegments();
        vertexSegments[UNASSIGNED_SEGMENT_INDEX] = vertexTotal;
        vertexSegments[UNASSIGNED_SEGMENT_INDEX + 1] = ModelQuadFacing.UNASSIGNED.ordinal();

        return new BuiltSectionMeshParts(mergedBuffer, vertexSegments);
    }

    public void destroy() {
        for (var builder : this.builders.values()) {
            builder.destroy();
        }
    }
}
