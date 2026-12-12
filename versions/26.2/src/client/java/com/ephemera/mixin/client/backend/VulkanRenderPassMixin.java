package com.ephemera.mixin.client.backend;

import com.ephemera.EphemeraCommon;
import com.ephemera.render.backend.DispatchSettings;
import com.ephemera.render.backend.VulkanDescriptorBindings;
import com.ephemera.render.backend.VulkanDescriptorPlan;
import com.ephemera.render.backend.VulkanRenderPassBridge;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.IndexType;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vulkan.VulkanBindGroupLayout;
import com.mojang.blaze3d.vulkan.VulkanCommandEncoder;
import com.mojang.blaze3d.vulkan.VulkanDevice;
import com.mojang.blaze3d.vulkan.VulkanGpuBuffer;
import com.mojang.blaze3d.vulkan.VulkanGpuSampler;
import com.mojang.blaze3d.vulkan.VulkanGpuTextureView;
import com.mojang.blaze3d.vulkan.VulkanRenderPass;
import com.mojang.blaze3d.vulkan.VulkanRenderPipeline;
import java.util.HashMap;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkRect2D;
import org.lwjgl.vulkan.VkViewport;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(VulkanRenderPass.class)
abstract class VulkanRenderPassMixin implements VulkanRenderPassBridge {
	@Shadow protected VulkanRenderPipeline pipeline;
	@Shadow @Final private VulkanDevice device;
	@Shadow @Final private VulkanCommandEncoder encoder;
	@Shadow @Final private VkCommandBuffer commandBuffer;
	@Shadow @Final private int outputWidth;
	@Shadow @Final private int outputHeight;
	@Shadow @Final private boolean hasDepth;
	@Shadow protected int pushedDebugGroups;
	@Shadow private boolean anyDescriptorDirty;
	@Shadow @Final protected HashMap<String, GpuBufferSlice> uniforms;
	@Shadow @Final protected HashMap<String, ?> textures;
	@Shadow protected abstract VkCommandBuffer commandBuffer();
	@Shadow public abstract void disableScissor();

	@Unique private static final int EPHEMERA_TRACKED_VERTEX_SLOTS = 16;
	// Render-thread persistent 16-byte off-heap scratch for zero-MemoryStack vkCmdBindVertexBuffers.
	@Unique private static final long EPHEMERA$RT_VB_SCRATCH = MemoryUtil.nmemCalloc(1L, 16L);
	@Unique private static VkViewport.Buffer ephemera$rtViewport;
	@Unique private static VkRect2D.Buffer ephemera$rtScissor;
	@Unique private static long ephemera$rtScissorAddr;
	@Unique private boolean ephemera$cacheEnabled;
	@Unique private boolean ephemera$descriptorCacheEnabled;
	@Unique private boolean ephemera$pooledMaps;
	@Unique private VulkanRenderPipeline ephemera$boundPipeline;
	@Unique private VulkanDescriptorBindings ephemera$bindings;
	@Unique private VulkanBindGroupLayout ephemera$descriptorLayout;
	@Unique private VulkanDescriptorPlan ephemera$descriptorPlan;
	@Unique private long ephemera$vb0Handle;
	@Unique private long ephemera$vb0Offset;
	@Unique private long[] ephemera$vertexBindings;
	@Unique private int ephemera$knownVertexSlots;
	@Unique private long ephemera$indexBuffer;
	@Unique private IndexType ephemera$indexType;
	@Unique private boolean ephemera$scissorKnown;
	@Unique private int ephemera$scissorX;
	@Unique private int ephemera$scissorY;
	@Unique private int ephemera$scissorWidth;
	@Unique private int ephemera$scissorHeight;

	/**
	 * @author Ephemera
	 * @reason Eliminates redundant {@code vkCmdBindPipeline} calls and MixinExtras {@code @WrapMethod}
	 *         {@code Operation} closure allocations on every pipeline bind while preserving exact
	 *         vanilla validation and bind semantics.
	 */
	@Overwrite
	public void setPipeline(RenderPipeline requested) {
		if (ephemera$descriptorCacheEnabled
				&& pipeline != null && pipeline == ephemera$boundPipeline && pipeline.info() == requested) {
			return;
		}
		ephemera$boundPipeline = null;
		VulkanRenderPipeline compiled = ((VulkanDevicePipelineInvoker) (Object) this.device)
			.ephemera$invokeGetOrCompilePipeline(requested);
		this.pipeline = compiled;
		if (!compiled.isValid()) {
			throw new IllegalStateException("Pipeline is not valid (may contain invalid shaders?)");
		}
		this.anyDescriptorDirty = true;
		VK12.vkCmdBindPipeline(this.commandBuffer(), VK12.VK_PIPELINE_BIND_POINT_GRAPHICS,
			this.hasDepth ? compiled.withDepthPipeline() : compiled.withoutDepthPipeline());
		if (ephemera$descriptorCacheEnabled) {
			ephemera$boundPipeline = compiled;
		}
	}

	@Inject(method = "bindTexture", at = @At("HEAD"), cancellable = true)
	private void ephemera$fastBindTexture(String name, GpuTextureView view, GpuSampler sampler, CallbackInfo ci) {
		VulkanDescriptorBindings bindings = ephemera$activeBindings();
		if (bindings == null) {
			return;
		}
		int slot = VulkanDescriptorBindings.slot(name);
		if (slot < 0) {
			return;
		}
		if (view == null && sampler == null) {
			bindings.clearTexture(slot);
			ci.cancel();
			return;
		}
		if (view == null || sampler == null) {
			// Let vanilla throw IllegalArgumentException.
			return;
		}
		VulkanGpuTextureView vkView = (VulkanGpuTextureView) view;
		VulkanGpuSampler vkSampler = (VulkanGpuSampler) sampler;
		if (bindings.textureView(slot) != vkView || bindings.textureSampler(slot) != vkSampler) {
			bindings.setTexture(slot, vkView, vkSampler);
			anyDescriptorDirty = true;
		}
		ci.cancel();
	}

	@Inject(method = "setUniform(Ljava/lang/String;Lcom/mojang/blaze3d/buffers/GpuBuffer;)V",
		at = @At("HEAD"), cancellable = true)
	private void ephemera$unchangedBuffer(String name, GpuBuffer buffer, CallbackInfo ci) {
		VulkanDescriptorBindings bindings = ephemera$activeBindings();
		if (bindings != null && buffer != null) {
			int slot = VulkanDescriptorBindings.slot(name);
			if (slot >= 0) {
				if (!DispatchSettings.sameSlice(bindings.uniform(slot), buffer, 0L, buffer.size())) {
					bindings.uniform(slot, buffer.slice());
					anyDescriptorDirty = true;
				}
				ci.cancel();
			}
		}
	}

	@Inject(method = "setUniform(Ljava/lang/String;Lcom/mojang/blaze3d/buffers/GpuBufferSlice;)V",
		at = @At("HEAD"), cancellable = true)
	private void ephemera$unchangedSlice(String name, GpuBufferSlice slice, CallbackInfo ci) {
		VulkanDescriptorBindings bindings = ephemera$activeBindings();
		if (bindings != null) {
			int slot = VulkanDescriptorBindings.slot(name);
			if (slot >= 0) {
				if (!DispatchSettings.sameSlice(bindings.uniform(slot), slice)) {
					bindings.uniform(slot, slice);
					anyDescriptorDirty = true;
				}
				ci.cancel();
			}
		}
	}

	@Inject(method = "pushDescriptors", at = @At(value = "INVOKE",
		target = "Lcom/mojang/blaze3d/vulkan/VulkanRenderPipeline;layout()Lcom/mojang/blaze3d/vulkan/VulkanBindGroupLayout;"),
		cancellable = true)
	private void ephemera$pushDescriptors(CallbackInfo ci) {
		VulkanDescriptorBindings bindings = ephemera$activeBindings();
		if (bindings == null) {
			return;
		}
		VulkanBindGroupLayout layout = pipeline.layout();
		if (ephemera$descriptorLayout != layout) {
			ephemera$descriptorPlan = VulkanDescriptorPlan.of(layout);
			ephemera$descriptorLayout = layout;
		}
		ephemera$descriptorPlan.push(commandBuffer, pipeline.pipelineLayout(), device, encoder, bindings, uniforms, textures);
		anyDescriptorDirty = false;
		ci.cancel();
	}

	@Unique
	private VulkanDescriptorBindings ephemera$activeBindings() {
		if (!ephemera$descriptorCacheEnabled) {
			ephemera$releaseBindings();
			return null;
		}
		if (ephemera$bindings == null) {
			ephemera$bindings = VulkanDescriptorBindings.acquire(uniforms, textures);
		}
		return ephemera$bindings;
	}

	/**
	 * @author Ephemera
	 * @reason Eliminates redundant vkCmdBindVertexBuffers calls and MixinExtras @WrapMethod Operation
	 *         lambda allocations on every terrain/entity/UI draw.
	 */
	@Overwrite
	public void setVertexBuffer(int slot, GpuBufferSlice slice) {
		if (slice == null) {
			if (slot >= 0 && slot < EPHEMERA_TRACKED_VERTEX_SLOTS) {
				ephemera$knownVertexSlots &= ~(1 << slot);
			}
			return;
		}
		long handle = ((VulkanGpuBuffer) slice.buffer()).vkBuffer();
		long offset = slice.offset();
		if (ephemera$cacheEnabled && slot >= 0 && slot < EPHEMERA_TRACKED_VERTEX_SLOTS) {
			if (slot == 0) {
				if ((ephemera$knownVertexSlots & 1) != 0
						&& ephemera$vb0Handle == handle && ephemera$vb0Offset == offset) {
					return;
				}
				ephemera$knownVertexSlots &= ~1;
				ephemera$bindVkVertexBuffer(slot, handle, offset);
				ephemera$vb0Handle = handle;
				ephemera$vb0Offset = offset;
				ephemera$knownVertexSlots |= 1;
				return;
			}
			int bit = 1 << slot;
			int index = slot * 2;
			if ((ephemera$knownVertexSlots & bit) != 0
					&& ephemera$vertexBindings[index] == handle && ephemera$vertexBindings[index + 1] == offset) {
				return;
			}
			ephemera$knownVertexSlots &= ~bit;
			ephemera$bindVkVertexBuffer(slot, handle, offset);
			if (ephemera$vertexBindings == null) {
				ephemera$vertexBindings = new long[EPHEMERA_TRACKED_VERTEX_SLOTS * 2];
			}
			ephemera$vertexBindings[index] = handle;
			ephemera$vertexBindings[index + 1] = offset;
			ephemera$knownVertexSlots |= bit;
			return;
		}
		ephemera$knownVertexSlots = 0;
		ephemera$bindVkVertexBuffer(slot, handle, offset);
	}

	@Unique
	private void ephemera$bindVkVertexBuffer(int slot, long handle, long offset) {
		if (EPHEMERA$RT_VB_SCRATCH != 0L && RenderSystem.isOnRenderThread()) {
			MemoryUtil.memPutLong(EPHEMERA$RT_VB_SCRATCH, handle);
			MemoryUtil.memPutLong(EPHEMERA$RT_VB_SCRATCH + 8L, offset);
			VK12.nvkCmdBindVertexBuffers(commandBuffer(), slot, 1, EPHEMERA$RT_VB_SCRATCH, EPHEMERA$RT_VB_SCRATCH + 8L);
			return;
		}
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VK12.vkCmdBindVertexBuffers(commandBuffer(), slot, stack.longs(handle), stack.longs(offset));
		}
	}

	/**
	 * @author Ephemera
	 * @reason Eliminates redundant vkCmdBindIndexBuffer calls and MixinExtras @WrapMethod Operation
	 *         lambda allocations on every indexed draw.
	 */
	@Overwrite
	public void setIndexBuffer(GpuBuffer buffer, IndexType type) {
		int vkType = switch (type) {
			case SHORT -> VK12.VK_INDEX_TYPE_UINT16;
			case INT -> VK12.VK_INDEX_TYPE_UINT32;
		};
		long handle = ((VulkanGpuBuffer) buffer).vkBuffer();
		if (ephemera$cacheEnabled && ephemera$indexType == type && ephemera$indexBuffer == handle) {
			return;
		}
		ephemera$indexType = null;
		VK12.vkCmdBindIndexBuffer(commandBuffer(), handle, 0L, vkType);
		if (ephemera$cacheEnabled) {
			ephemera$indexBuffer = handle;
			ephemera$indexType = type;
		}
	}

	@Redirect(method = "<init>", at = @At(value = "NEW", target = "()Ljava/util/HashMap;"))
	private HashMap<?, ?> ephemera$acquirePassMap() {
		if (RenderSystem.isOnRenderThread()
			&& !VulkanRenderPass.VALIDATION
			&& EphemeraCommon.config().backendVulkanDispatchCache
			&& ((Object) this).getClass() == VulkanRenderPass.class) {
			ephemera$pooledMaps = true;
			return VulkanDescriptorBindings.acquireMap();
		}
		return new HashMap<>();
	}

	@Inject(method = "<init>", at = @At("RETURN"))
	private void ephemera$initialScissor(CallbackInfo ci, @Local(argsOnly = true) RenderPass.RenderArea area) {
		ephemera$cacheEnabled = EphemeraCommon.config().backendVulkanDispatchCache;
		ephemera$descriptorCacheEnabled = ephemera$cacheEnabled && !VulkanRenderPass.VALIDATION
			&& ((Object) this).getClass() == VulkanRenderPass.class;
		if (area != null) {
			ephemera$rememberScissor(area.x(), area.y(), area.width(), area.height());
		}
	}

	@Redirect(method = "<init>", at = @At(value = "INVOKE",
		target = "Lorg/lwjgl/vulkan/VkViewport;calloc(ILorg/lwjgl/system/MemoryStack;)Lorg/lwjgl/vulkan/VkViewport$Buffer;"))
	private VkViewport.Buffer ephemera$reuseViewportBuffer(int capacity, MemoryStack stack) {
		if (capacity == 1 && RenderSystem.isOnRenderThread()) {
			VkViewport.Buffer buf = ephemera$rtViewport;
			if (buf == null) {
				long addr = MemoryUtil.nmemCalloc(1, VkViewport.SIZEOF);
				if (addr == 0L) {
					return VkViewport.calloc(capacity, stack);
				}
				buf = VkViewport.create(addr, 1);
				ephemera$rtViewport = buf;
			}
			return buf;
		}
		return VkViewport.calloc(capacity, stack);
	}

	@Redirect(method = "setScissor", at = @At(value = "INVOKE",
		target = "Lorg/lwjgl/vulkan/VkRect2D;calloc(ILorg/lwjgl/system/MemoryStack;)Lorg/lwjgl/vulkan/VkRect2D$Buffer;"))
	private static VkRect2D.Buffer ephemera$reuseScissorBuffer(int capacity, MemoryStack stack) {
		if (capacity == 1 && RenderSystem.isOnRenderThread()) {
			VkRect2D.Buffer buf = ephemera$getRtScissor();
			if (buf != null) {
				return buf;
			}
		}
		return VkRect2D.calloc(capacity, stack);
	}

	@Unique
	private static VkRect2D.Buffer ephemera$getRtScissor() {
		VkRect2D.Buffer buf = ephemera$rtScissor;
		if (buf == null) {
			long addr = MemoryUtil.nmemCalloc(1, VkRect2D.SIZEOF);
			if (addr == 0L) {
				return null;
			}
			ephemera$rtScissorAddr = addr;
			buf = VkRect2D.create(addr, 1);
			ephemera$rtScissor = buf;
		}
		return buf;
	}

	/**
	 * @author Ephemera
	 * @reason Eliminates redundant {@code vkCmdSetScissor}, {@code MemoryStack.stackPush()},
	 *         {@code VkRect2D.Buffer}, and MixinExtras {@code Operation} allocations on scissor updates.
	 */
	@Overwrite
	public void enableScissor(int x, int y, int width, int height) {
		if (ephemera$cacheEnabled && ephemera$scissorKnown
				&& x == ephemera$scissorX && y == ephemera$scissorY
				&& width == ephemera$scissorWidth && height == ephemera$scissorHeight) {
			return;
		}
		ephemera$scissorKnown = false;
		if (RenderSystem.isOnRenderThread() && ephemera$getRtScissor() != null) {
			long addr = ephemera$rtScissorAddr;
			MemoryUtil.memPutInt(addr + VkRect2D.OFFSET, x);
			MemoryUtil.memPutInt(addr + VkRect2D.OFFSET + 4, y);
			MemoryUtil.memPutInt(addr + VkRect2D.EXTENT, width);
			MemoryUtil.memPutInt(addr + VkRect2D.EXTENT + 4, height);
			VK12.nvkCmdSetScissor(commandBuffer(), 0, 1, addr);
		} else {
			try (MemoryStack stack = MemoryStack.stackPush()) {
				VkRect2D.Buffer rect = VkRect2D.calloc(1, stack);
				rect.offset().set(x, y);
				rect.extent().set(width, height);
				VK12.vkCmdSetScissor(commandBuffer(), 0, rect);
			}
		}
		ephemera$rememberScissor(x, y, width, height);
	}

	@Unique
	private void ephemera$rememberScissor(int x, int y, int width, int height) {
		ephemera$scissorX = x;
		ephemera$scissorY = y;
		ephemera$scissorWidth = width;
		ephemera$scissorHeight = height;
		ephemera$scissorKnown = true;
	}

	@Override
	public VulkanDevice ephemera$device() {
		return device;
	}

	@Override
	public VulkanCommandEncoder ephemera$encoder() {
		return encoder;
	}

	@Override
	public VkCommandBuffer ephemera$commandBuffer() {
		return commandBuffer;
	}

	@Override
	public boolean ephemera$hasDepth() {
		return hasDepth;
	}

	@Override
	public void ephemera$invalidateAfterExternalDraw() {
		ephemera$boundPipeline = null;
		pipeline = null;
		anyDescriptorDirty = true;
		// External draws may bind their own vertex/index buffers; force the next vanilla bind.
		ephemera$knownVertexSlots = 0;
		ephemera$indexType = null;
	}

	@Override
	public boolean ephemera$canSuspend() {
		return pushedDebugGroups == 0;
	}

	@Override
	public void ephemera$prepareForReuse() {
		if (ephemera$scissorKnown
			&& (ephemera$scissorX != 0 || ephemera$scissorY != 0
				|| ephemera$scissorWidth != outputWidth || ephemera$scissorHeight != outputHeight)) {
			disableScissor();
		}
		if (!uniforms.isEmpty()) {
			uniforms.clear();
		}
		if (!textures.isEmpty()) {
			textures.clear();
		}
		if (ephemera$bindings != null) {
			ephemera$bindings.clear();
		}
		anyDescriptorDirty = true;
	}

	@Override
	public void ephemera$releaseBindings() {
		if (ephemera$bindings != null) {
			VulkanDescriptorBindings.release(ephemera$bindings);
			ephemera$bindings = null;
		}
		if (ephemera$pooledMaps) {
			ephemera$pooledMaps = false;
			VulkanDescriptorBindings.releaseMap(uniforms);
			VulkanDescriptorBindings.releaseMap(textures);
		}
	}
}
