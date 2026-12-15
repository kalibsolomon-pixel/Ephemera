package com.ephemera.mixin.client.backend;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.render.TransferRangeTracker;
import com.ephemera.render.backend.DispatchSettings;
import com.ephemera.render.backend.VulkanDescriptorPlan;
import com.ephemera.render.backend.VulkanEncoderBridge;
import com.ephemera.render.backend.VulkanRenderPassBridge;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPass;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPipeline;
import com.mojang.renderpearl.backend.vulkan.checkpoints.CheckpointExtension;
import com.mojang.renderpearl.util.TextureViewAndSampler;
import it.unimi.dsi.fastutil.objects.ReferenceList;
import java.util.function.Supplier;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkExtent2D;
import org.lwjgl.vulkan.VkOffset2D;
import org.lwjgl.vulkan.VkRect2D;
import org.lwjgl.vulkan.VkViewport;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Render-pass bind cache and pre-compiled off-heap descriptor pusher for 26.3's
 * slot-indexed {@link VulkanRenderPass}.
 */
@Mixin(VulkanRenderPass.class)
abstract class VulkanRenderPassMixin implements VulkanRenderPassBridge {
	@Shadow protected VulkanRenderPipeline pipeline;
	@Shadow @Final private VulkanDevice device;
	@Shadow @Final private VulkanCommandEncoder encoder;
	@Shadow @Final private CheckpointExtension.CheckpointStorage checkpointStorage;
	@Shadow @Final @Mutable private RenderPass.RenderArea renderArea;
	@Shadow @Final @Mutable private VkCommandBuffer commandBuffer;
	@Shadow @Final @Mutable private int outputWidth;
	@Shadow @Final @Mutable private int outputHeight;
	@Shadow @Final @Mutable private boolean hasDepth;
	@Shadow @Final @Mutable private Supplier<String> label;
	@Shadow protected int pushedDebugGroups;
	@Shadow private boolean anyDescriptorDirty;
	@Shadow @Final protected ReferenceList<Object> uniforms;
	@Shadow public abstract void disableScissor();

	@Unique private static final int EPHEMERA_TRACKED_VERTEX_SLOTS = 16;
	// Render-thread persistent 32-byte off-heap scratch: [0..7] vkBuffer, [8..15] offset, [16..31] VkRect2D.
	@Unique private static final long EPHEMERA$RT_SCRATCH = MemoryUtil.nmemCalloc(1L, 32L);
	@Unique private static final int EPHEMERA$RECT_OFFSET = 16;
	@Unique private static VkViewport.Buffer ephemera$rtViewport;
	@Unique private static VkRect2D.Buffer ephemera$rtScissor;

	@Unique private boolean ephemera$cacheEnabled;
	@Unique private VulkanRenderPipeline ephemera$boundPipeline;
	@Unique private VulkanRenderPipeline ephemera$planPipeline;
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
	@Unique private int ephemera$defaultScissorX;
	@Unique private int ephemera$defaultScissorY;
	@Unique private int ephemera$defaultScissorWidth;
	@Unique private int ephemera$defaultScissorHeight;
	@Unique private int ephemera$colorVkFormat;
	@Unique private int ephemera$depthVkFormat;
	@Unique private int ephemera$externalDrawSeq;

	@Inject(method = "<init>", at = @At("RETURN"))
	private void ephemera$initialState(CallbackInfo ci, @Local(argsOnly = true) RenderPass.RenderArea area) {
		ephemera$cacheEnabled = EphemeraCommon.config().backendVulkanDispatchCache;
		if (area != null) {
			ephemera$defaultScissorX = area.x();
			ephemera$defaultScissorY = area.y();
			ephemera$defaultScissorWidth = area.width();
			ephemera$defaultScissorHeight = area.height();
			ephemera$rememberScissor(area.x(), area.y(), area.width(), area.height());
		} else {
			ephemera$defaultScissorX = 0;
			ephemera$defaultScissorY = 0;
			ephemera$defaultScissorWidth = outputWidth;
			ephemera$defaultScissorHeight = outputHeight;
		}
	}

	/**
	 * @author Ephemera
	 * @reason Eliminates redundant {@code vkCmdBindPipeline} calls and MixinExtras {@code Operation}
	 *         allocations on every pipeline bind while preserving exact vanilla semantics when disabled.
	 */
	@Overwrite
	public void setPipeline(BackendRenderPipeline requested) {
		if (!(requested instanceof VulkanRenderPipeline vkPipeline)) {
			throw new IllegalArgumentException("Pipeline must be instance of VulkanRenderPipeline");
		}
		if (ephemera$cacheEnabled && pipeline != null && pipeline == ephemera$boundPipeline && pipeline == vkPipeline) {
			return;
		}
		ephemera$boundPipeline = null;
		this.pipeline = vkPipeline;
		this.anyDescriptorDirty = true;
		this.uniforms.clear();
		this.uniforms.size(vkPipeline.uniforms().size());
		VK12.vkCmdBindPipeline(this.commandBuffer, VK12.VK_PIPELINE_BIND_POINT_GRAPHICS,
			this.hasDepth ? vkPipeline.withDepthPipeline() : vkPipeline.withoutDepthPipeline());
		if (ephemera$cacheEnabled) {
			ephemera$boundPipeline = vkPipeline;
		}
	}

	/**
	 * @author Ephemera
	 * @reason Eliminates per-uniform {@code CallbackInfo} allocations and redundant dirty flags
	 *         when binding an identical buffer slice or texture/sampler pair.
	 */
	@Overwrite
	public void setUniform(int slot, Object value) {
		if (ephemera$cacheEnabled && slot >= 0 && slot < uniforms.size()) {
			Object prev = uniforms.get(slot);
			if (prev == value) {
				return;
			}
			if (prev instanceof GpuBufferSlice p && value instanceof GpuBufferSlice n && DispatchSettings.sameSlice(p, n)) {
				return;
			}
			if (prev instanceof TextureViewAndSampler p && value instanceof TextureViewAndSampler n
					&& p.view() == n.view() && p.sampler() == n.sampler()) {
				return;
			}
		}
		uniforms.set(slot, value);
		anyDescriptorDirty = true;
	}

	/**
	 * @author Ephemera
	 * @reason Eliminates per-draw {@code CallbackInfo} allocations (called before every draw/indirect)
	 *         and pushes descriptors via pre-compiled off-heap native templates when dispatch caching is on.
	 */
	@Overwrite
	private void pushDescriptors() {
		if (!anyDescriptorDirty) {
			return;
		}
		VulkanRenderPipeline current = pipeline;
		if (current == null) {
			throw new AssertionError();
		}
		if (ephemera$planPipeline != current) {
			ephemera$descriptorPlan = VulkanDescriptorPlan.of(current);
			ephemera$planPipeline = current;
		}
		ephemera$descriptorPlan.push(commandBuffer, current.pipelineLayout(), device, encoder, uniforms, ephemera$cacheEnabled);
		anyDescriptorDirty = false;
	}

	/**
	 * @author Ephemera
	 * @reason Eliminates redundant {@code vkCmdBindVertexBuffers}, {@code MemoryStack.stackPush()},
	 *         and MixinExtras {@code Operation} allocations on every vertex buffer bind.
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
				ephemera$emitBindVertexBuffer(slot, handle, offset);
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
			ephemera$emitBindVertexBuffer(slot, handle, offset);
			if (ephemera$vertexBindings == null) {
				ephemera$vertexBindings = new long[EPHEMERA_TRACKED_VERTEX_SLOTS * 2];
			}
			ephemera$vertexBindings[index] = handle;
			ephemera$vertexBindings[index + 1] = offset;
			ephemera$knownVertexSlots |= bit;
			return;
		}
		if (!ephemera$cacheEnabled) {
			ephemera$knownVertexSlots = 0;
		}
		ephemera$emitBindVertexBuffer(slot, handle, offset);
	}

	@Unique
	private void ephemera$emitBindVertexBuffer(int slot, long handle, long offset) {
		if ((Object) encoder instanceof VulkanEncoderBridge bridge) {
			bridge.ephemera$recordGraphicsBufferRead(handle, 0L, TransferRangeTracker.WHOLE);
		}
		if (EPHEMERA$RT_SCRATCH != 0L && RenderSystem.isOnRenderThread()) {
			MemoryUtil.memPutLong(EPHEMERA$RT_SCRATCH, handle);
			MemoryUtil.memPutLong(EPHEMERA$RT_SCRATCH + 8L, offset);
			VK12.nvkCmdBindVertexBuffers(commandBuffer, slot, 1, EPHEMERA$RT_SCRATCH, EPHEMERA$RT_SCRATCH + 8L);
			return;
		}
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VK12.vkCmdBindVertexBuffers(commandBuffer, slot, stack.longs(handle), stack.longs(offset));
		}
	}

	/**
	 * @author Ephemera
	 * @reason Eliminates redundant {@code vkCmdBindIndexBuffer} calls and MixinExtras {@code Operation}
	 *         allocations on every index buffer bind.
	 */
	@Overwrite
	public void setIndexBuffer(GpuBuffer buffer, IndexType type) {
		long handle = ((VulkanGpuBuffer) buffer).vkBuffer();
		if (ephemera$cacheEnabled && type != null && ephemera$indexType == type && ephemera$indexBuffer == handle) {
			return;
		}
		ephemera$indexType = null;
		int vkType = switch (type) {
			case SHORT -> VK12.VK_INDEX_TYPE_UINT16;
			case INT -> VK12.VK_INDEX_TYPE_UINT32;
		};
		if ((Object) encoder instanceof VulkanEncoderBridge bridge) {
			bridge.ephemera$recordGraphicsBufferRead(handle, 0L, TransferRangeTracker.WHOLE);
		}
		VK12.vkCmdBindIndexBuffer(commandBuffer, handle, 0L, vkType);
		if (ephemera$cacheEnabled) {
			ephemera$indexBuffer = handle;
			ephemera$indexType = type;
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
		if (capacity == 1 && EPHEMERA$RT_SCRATCH != 0L && RenderSystem.isOnRenderThread()) {
			VkRect2D.Buffer buf = ephemera$rtScissor;
			if (buf == null) {
				buf = VkRect2D.create(EPHEMERA$RT_SCRATCH + EPHEMERA$RECT_OFFSET, 1);
				ephemera$rtScissor = buf;
			}
			return buf;
		}
		return VkRect2D.calloc(capacity, stack);
	}

	/**
	 * @author Ephemera
	 * @reason Eliminates redundant {@code vkCmdSetScissor}, {@code MemoryStack.stackPush()},
	 *         {@code VkRect2D.Buffer}, and MixinExtras {@code Operation} allocations.
	 */
	@Overwrite
	public void enableScissor(int x, int y, int width, int height) {
		if (ephemera$cacheEnabled && ephemera$scissorKnown
				&& x == ephemera$scissorX && y == ephemera$scissorY
				&& width == ephemera$scissorWidth && height == ephemera$scissorHeight) {
			return;
		}
		ephemera$scissorKnown = false;
		if (EPHEMERA$RT_SCRATCH != 0L && RenderSystem.isOnRenderThread()) {
			long rect = EPHEMERA$RT_SCRATCH + EPHEMERA$RECT_OFFSET;
			MemoryUtil.memPutInt(rect + VkRect2D.OFFSET + VkOffset2D.X, x);
			MemoryUtil.memPutInt(rect + VkRect2D.OFFSET + VkOffset2D.Y, y);
			MemoryUtil.memPutInt(rect + VkRect2D.EXTENT + VkExtent2D.WIDTH, width);
			MemoryUtil.memPutInt(rect + VkRect2D.EXTENT + VkExtent2D.HEIGHT, height);
			VK12.nvkCmdSetScissor(commandBuffer, 0, 1, rect);
		} else {
			try (MemoryStack stack = MemoryStack.stackPush()) {
				VkRect2D.Buffer rect = VkRect2D.calloc(1, stack);
				rect.offset().set(x, y);
				rect.extent().set(width, height);
				VK12.vkCmdSetScissor(commandBuffer, 0, rect);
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
	public boolean ephemera$isPipelineValid() {
		return pipeline != null;
	}

	@Override
	public int ephemera$externalDrawSeq() {
		return ephemera$externalDrawSeq;
	}

	@Override
	public int ephemera$colorVkFormat() {
		return ephemera$colorVkFormat;
	}

	@Override
	public int ephemera$depthVkFormat() {
		return ephemera$depthVkFormat;
	}

	@Override
	public void ephemera$setAttachmentFormats(int colorVkFormat, int depthVkFormat) {
		ephemera$colorVkFormat = colorVkFormat;
		ephemera$depthVkFormat = depthVkFormat;
	}

	@Inject(method = {"drawIndirect", "drawIndexedIndirect"}, at = @At("HEAD"))
	private void ephemera$trackIndirectBufferRead(GpuBufferSlice slice, int drawCount, CallbackInfo ci) {
		if ((Object) encoder instanceof VulkanEncoderBridge bridge) {
			if (slice != null && slice.buffer() instanceof VulkanGpuBuffer vk) {
				bridge.ephemera$recordGraphicsBufferRead(vk.vkBuffer(), slice.offset(), slice.length());
			} else {
				bridge.ephemera$markUntrackedGraphicsRead();
			}
		}
	}

	@Override
	public void ephemera$invalidateAfterExternalDraw() {
		if ((Object) encoder instanceof VulkanEncoderBridge bridge) {
			bridge.ephemera$markUntrackedGraphicsRead();
		}
		ephemera$boundPipeline = null;
		pipeline = null;
		anyDescriptorDirty = true;
		ephemera$knownVertexSlots = 0;
		ephemera$indexType = null;
		ephemera$externalDrawSeq++;
	}

	@Override
	public boolean ephemera$canSuspend() {
		return pushedDebugGroups == 0;
	}

	@Override
	public void ephemera$prepareForReuse() {
		if (ephemera$scissorKnown
			&& (ephemera$scissorX != ephemera$defaultScissorX || ephemera$scissorY != ephemera$defaultScissorY
				|| ephemera$scissorWidth != ephemera$defaultScissorWidth
				|| ephemera$scissorHeight != ephemera$defaultScissorHeight)) {
			disableScissor();
		}
		for (int i = 0, n = uniforms.size(); i < n; i++) {
			if (uniforms.get(i) != null) {
				uniforms.set(i, null);
			}
		}
		anyDescriptorDirty = true;
	}

	@Override
	public void ephemera$releaseBindings() {
		// 26.3 binds directly into VulkanRenderPass.uniforms without pooled binding arrays.
	}

	@Override
	public boolean ephemera$canPool() {
		return ((Object) this).getClass() == VulkanRenderPass.class && pushedDebugGroups == 0;
	}

	@Override
	public void ephemera$parkForPool() {
		if (!uniforms.isEmpty()) {
			uniforms.clear();
		}
		pipeline = null;
		pushedDebugGroups = 0;
		anyDescriptorDirty = false;
		commandBuffer = null;
		renderArea = null;
		label = null;
		ephemera$boundPipeline = null;
		ephemera$planPipeline = null;
		ephemera$descriptorPlan = null;
		ephemera$knownVertexSlots = 0;
		ephemera$indexType = null;
		ephemera$scissorKnown = false;
		ephemera$colorVkFormat = 0;
		ephemera$depthVkFormat = 0;
		ephemera$externalDrawSeq = 0;
	}

	@Override
	public boolean ephemera$tryReinit(
		VulkanDevice dev,
		VulkanCommandEncoder enc,
		VkCommandBuffer cmdBuf,
		Object cpStorage,
		RenderPass.RenderArea area,
		int outWidth,
		int outHeight,
		boolean depth,
		Supplier<String> passLabel
	) {
		if (dev != this.device || enc != this.encoder || cpStorage != this.checkpointStorage
			|| ((Object) this).getClass() != VulkanRenderPass.class) {
			return false;
		}
		this.commandBuffer = cmdBuf;
		this.renderArea = area;
		this.outputWidth = outWidth;
		this.outputHeight = outHeight;
		this.hasDepth = depth;
		this.label = passLabel;
		this.pushedDebugGroups = 0;
		this.pipeline = null;
		this.anyDescriptorDirty = false;
		this.ephemera$boundPipeline = null;
		this.ephemera$planPipeline = null;
		this.ephemera$descriptorPlan = null;
		this.ephemera$knownVertexSlots = 0;
		this.ephemera$indexType = null;
		this.ephemera$scissorKnown = false;
		this.ephemera$colorVkFormat = 0;
		this.ephemera$depthVkFormat = 0;
		this.ephemera$externalDrawSeq = 0;
		this.ephemera$cacheEnabled = EphemeraCommon.config().backendVulkanDispatchCache;

		VkViewport.Buffer vp = ephemera$rtViewport;
		if (vp == null) {
			long addr = MemoryUtil.nmemCalloc(1, VkViewport.SIZEOF);
			if (addr != 0L) {
				vp = VkViewport.create(addr, 1);
				ephemera$rtViewport = vp;
			}
		}
		if (vp != null) {
			vp.x(0.0F).y(0.0F).width((float) outWidth).height((float) outHeight).minDepth(0.0F).maxDepth(1.0F);
			VK12.vkCmdSetViewport(cmdBuf, 0, vp);
		} else {
			try (MemoryStack stack = MemoryStack.stackPush()) {
				VkViewport.Buffer stackVp = VkViewport.calloc(1, stack)
					.x(0.0F).y(0.0F).width((float) outWidth).height((float) outHeight).minDepth(0.0F).maxDepth(1.0F);
				VK12.vkCmdSetViewport(cmdBuf, 0, stackVp);
			}
		}

		int sx = area != null ? area.x() : 0;
		int sy = area != null ? area.y() : 0;
		int sw = area != null ? area.width() : outWidth;
		int sh = area != null ? area.height() : outHeight;
		this.ephemera$defaultScissorX = sx;
		this.ephemera$defaultScissorY = sy;
		this.ephemera$defaultScissorWidth = sw;
		this.ephemera$defaultScissorHeight = sh;
		if (area != null) {
			if (EPHEMERA$RT_SCRATCH != 0L) {
				long rect = EPHEMERA$RT_SCRATCH + EPHEMERA$RECT_OFFSET;
				MemoryUtil.memPutInt(rect + VkRect2D.OFFSET + VkOffset2D.X, sx);
				MemoryUtil.memPutInt(rect + VkRect2D.OFFSET + VkOffset2D.Y, sy);
				MemoryUtil.memPutInt(rect + VkRect2D.EXTENT + VkExtent2D.WIDTH, sw);
				MemoryUtil.memPutInt(rect + VkRect2D.EXTENT + VkExtent2D.HEIGHT, sh);
				VK12.nvkCmdSetScissor(cmdBuf, 0, 1, rect);
			} else {
				try (MemoryStack stack = MemoryStack.stackPush()) {
					VkRect2D.Buffer rect = VkRect2D.calloc(1, stack);
					rect.offset().set(sx, sy);
					rect.extent().set(sw, sh);
					VK12.vkCmdSetScissor(cmdBuf, 0, rect);
				}
			}
			ephemera$rememberScissor(sx, sy, sw, sh);
		}
		return true;
	}
}
