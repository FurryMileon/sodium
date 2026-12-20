package net.caffeinemc.mods.sodium.mixin.model32;

import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPass;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPipeline;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.nio.IntBuffer;

import static org.lwjgl.vulkan.VK12.VK_PIPELINE_BIND_POINT_GRAPHICS;
import static org.lwjgl.vulkan.VK12.vkCmdBindDescriptorSets;

/** Borrow immutable sets within a single RenderPearl pass. The encoder owns all views and sets. */
@Mixin(VulkanRenderPass.class)
abstract class VulkanRenderPassMixin {
    @Shadow @Final private VkCommandBuffer commandBuffer;
    @Shadow protected VulkanRenderPipeline pipeline;
    @Shadow private boolean anyDescriptorDirty;

    @Unique private int model32$binding = -1;
    @Unique private GpuBuffer[] model32$arenas;
    @Unique private long[] model32$sets;
    @Unique private int model32$count;
    @Unique private GpuBuffer model32$pending;

    @Inject(method = "nextSubpass", at = @At("HEAD"))
    private void model32$endScope(CallbackInfo ci) {
        this.model32$reset();
    }

    @Unique
    private void model32$reset() {
        this.model32$binding = -1;
        this.model32$count = 0;
        this.model32$pending = null;
    }

    @Inject(method = "setPipeline", at = @At("RETURN"))
    private void model32$selectPipeline(CallbackInfo ci) {
        this.model32$reset();
        var uniforms = this.pipeline.uniforms();
        int geometry = -1;
        boolean models = false;
        for (int i = 0; i < uniforms.size(); i++) {
            var u = uniforms.get(i);
            if (u.type() != UniformType.TEXEL_BUFFER || u.gpuFormat() != GpuFormat.RGBA32_UINT) continue;
            if ("u_Face40".equals(u.name())) geometry = u.binding();
            if ("u_Models".equals(u.name())) models = true;
        }
        if (models && geometry >= 0) this.model32$binding = geometry;
    }

    @Inject(method = "setUniform", at = @At("RETURN"))
    private void model32$reuse(int slot, Object value, CallbackInfo ci) {
        if (this.model32$binding < 0) return;
        // Any other binding change (even a new slice of the same UBO) invalidates every key.
        if (slot != this.model32$binding || !(value instanceof GpuBufferSlice slice)
                || slice.offset() != 0 || slice.length() != slice.buffer().size() || slice.buffer().isClosed()) {
            this.model32$count = 0;
            this.model32$pending = null;
            return;
        }
        var arena = slice.buffer();
        for (int i = 0; i < this.model32$count; i++) {
            if (this.model32$arenas[i] != arena) continue;
            try (var stack = MemoryStack.stackPush()) {
                vkCmdBindDescriptorSets(this.commandBuffer, VK_PIPELINE_BIND_POINT_GRAPHICS,
                        this.pipeline.pipelineLayout(), 0, stack.longs(this.model32$sets[i]), (IntBuffer) null);
            }
            this.anyDescriptorDirty = false;
            this.model32$pending = null;
            return;
        }
        this.model32$pending = arena;
    }

    // Capture only sets actually written and bound by the original 26.4 implementation.
    @Inject(method = "pushDescriptors", at = @At(value = "INVOKE", shift = At.Shift.AFTER,
            target = "Lorg/lwjgl/vulkan/VK12;vkCmdBindDescriptorSets(Lorg/lwjgl/vulkan/VkCommandBuffer;IJILjava/nio/LongBuffer;Ljava/nio/IntBuffer;)V"))
    private void model32$remember(CallbackInfo ci, @Local(ordinal = 0) long descriptorSet) {
        if (this.model32$pending == null) return;
        if (this.model32$arenas == null) {
            this.model32$arenas = new GpuBuffer[8];
            this.model32$sets = new long[8];
        }
        // Overflow is a normal uncached draw. Never recycle or update a live Vulkan set.
        if (this.model32$count < this.model32$arenas.length) {
            this.model32$arenas[this.model32$count] = this.model32$pending;
            this.model32$sets[this.model32$count++] = descriptorSet;
        }
        this.model32$pending = null;
    }
}
