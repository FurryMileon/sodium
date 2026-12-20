package net.caffeinemc.mods.sodium.client.render.chunk;

import com.mojang.blaze3d.systems.RenderSystem;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.ChunkMeshFormats;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.ChunkVertexType;
import net.caffeinemc.mods.sodium.client.services.PlatformRuntimeInformation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** All decisions are fixed for a renderer's lifetime. No JVM options are needed. */
public final class Face40 {
    static final Logger LOG = LoggerFactory.getLogger("Sodium/Model16");
    public static final long MAX_VIEW_BYTES = viewLimit();
    public static final boolean ENABLED = MAX_VIEW_BYTES != 0;

    private Face40() {}

    private static long viewLimit() {
        if (ChunkMeshFormats.getCurrent() != ChunkMeshFormats.COMPACT) return 0;
        if (java.nio.ByteOrder.nativeOrder() != java.nio.ByteOrder.LITTLE_ENDIAN) return 0;
        var platform = PlatformRuntimeInformation.getInstance();
        for (String id : new String[] {"meshelium", "iris", "vitrail", "kilnrender"}) {
            if (platform.isModInLoadingList(id)) {
                LOG.warn("Model16 disabled because {} may replace the terrain draw path", id);
                return 0;
            }
        }
        var device = RenderSystem.getDevice().getDeviceInfo();
        long bytes = Integer.toUnsignedLong(device.limits().maxTexelBufferElements()) * 16L;
        if (bytes < (256L << 20)) {
            LOG.warn("Model16 disabled, texel buffer limit only {} bytes", bytes);
            return 0;
        }
        LOG.info("Model16 enabled, backend={}, texel limit={} bytes", device.backendName(), bytes);
        return bytes / 160 * 160;
    }

    public static boolean use(TerrainRenderPass pass, ChunkVertexType type) {
        return ENABLED && type == ChunkMeshFormats.COMPACT
                && (pass == DefaultTerrainRenderPasses.SOLID || pass == DefaultTerrainRenderPasses.CUTOUT);
    }

    public static int align(int bytes) {
        // Keep Model32's allocation granularity for comparison and mixed-pass relocation.
        return ENABLED ? Math.toIntExact((bytes + 159L) / 160 * 160) : bytes;
    }
}
