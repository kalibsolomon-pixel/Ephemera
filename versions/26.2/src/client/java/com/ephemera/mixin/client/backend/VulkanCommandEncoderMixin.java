package com.ephemera.mixin.client.backend;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.pacing.VulkanReflexController;
import com.ephemera.core.render.SubmitDepth;
import com.ephemera.core.render.TransferRangeTracker;
import com.ephemera.platform.RenderPlatform;
import com.ephemera.platform.Win32DisplayRuntime;
import com.ephemera.render.backend.VulkanAsyncPresenter;
import com.ephemera.render.backend.VulkanDescriptorPlan;
import com.ephemera.render.backend.VulkanDiagTracker;
import com.ephemera.render.backend.VulkanDxgiAsyncPresenter;
import com.ephemera.render.backend.VulkanEncoderBridge;
import com.ephemera.render.backend.VulkanLowLatencyRuntime;
import com.ephemera.render.backend.VulkanNativeLowLatency;
import com.ephemera.render.backend.VulkanModernCapabilities;
import com.ephemera.render.backend.VulkanTimelinePacing;
import com.ephemera.render.backend.VulkanRenderPassBridge;
import com.ephemera.render.backend.VulkanSharedFence;
import com.ephemera.render.backend.VulkanSubmissionSingleStage;
import com.ephemera.render.backend.VulkanTransientMemoryFastAccess;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.ephemera.render.pacing.FrameStallDiagnostics;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.buffers.GpuFence;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderPassBackend;
import com.mojang.blaze3d.systems.RenderPassDescriptor;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vulkan.VulkanCommandEncoder;
import com.mojang.blaze3d.vulkan.VulkanDevice;
import com.mojang.blaze3d.vulkan.VulkanGpuBuffer;
import com.mojang.blaze3d.vulkan.VulkanGpuTexture;
import com.mojang.blaze3d.vulkan.VulkanQueue;
import com.mojang.blaze3d.vulkan.VulkanRenderPass;
import com.mojang.blaze3d.vulkan.VulkanTransientMemory;
import com.mojang.blaze3d.vulkan.VulkanUtils;
import com.mojang.blaze3d.vulkan.checkpoints.CheckpointExtension;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.EXTMeshShader;
import org.lwjgl.vulkan.KHRDynamicRendering;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkClearAttachment;
import org.lwjgl.vulkan.VkClearRect;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkMemoryBarrier2;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkQueryPoolCreateInfo;
import org.lwjgl.vulkan.VkQueueFamilyProperties;
import org.lwjgl.vulkan.VkRect2D;
import org.lwjgl.vulkan.VkRenderingAttachmentInfo;
import org.lwjgl.vulkan.VkRenderingInfo;
import org.lwjgl.vulkan.VkSemaphoreWaitInfo;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Replaces Blaze3D Vulkan's unconditional {@code ALL_COMMANDS | MEMORY_READ | MEMORY_WRITE}
 * full-GPU drain barriers after every single buffer/texture upload and render pass with
 * coalesced, stage-scoped Synchronization2 barriers (no redundant {@code MEMORY_READ} source
 * access flushes, and consecutive uploads coalesce into a single barrier before the next
 * render pass or dependent transfer). Buffer transfers are tracked by byte range, so uploads and
 * GPU copies into disjoint ranges of one buffer (the terrain vertex heap) share that barrier; only
 * overlapping writes, reads of a written range, or a full table flush early.
 *
 * <p>Also hands {@code vkQueueSubmit2KHR} to {@link VulkanAsyncPresenter}'s FIFO worker and
 * records barriers / semaphore polls through one preallocated off-heap scratch block per encoder
 * (no {@code MemoryStack} push or struct setup per call on the render thread).
 */
@Mixin(VulkanCommandEncoder.class)
abstract class VulkanCommandEncoderMixin implements VulkanEncoderBridge {
	@Unique
	private static final long EPHEMERA$STAGE_TRANSFER = KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR;
	@Unique
	private static final long EPHEMERA$STAGE_ALL_GRAPHICS = KHRSynchronization2.VK_PIPELINE_STAGE_2_ALL_GRAPHICS_BIT_KHR;
	@Unique
	private static final long EPHEMERA$STAGE_COMPUTE = KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR;
	@Unique
	private static final long EPHEMERA$STAGE_DRAW_INDIRECT = KHRSynchronization2.VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT_KHR;
	@Unique
	private static final long EPHEMERA$STAGE_MESH = EXTMeshShader.VK_PIPELINE_STAGE_MESH_SHADER_BIT_EXT;
	@Unique
	private static final long EPHEMERA$STAGE_TASK = EXTMeshShader.VK_PIPELINE_STAGE_TASK_SHADER_BIT_EXT;

	@Unique
	private static final long EPHEMERA$ACCESS_TRANSFER_WRITE = KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR;
	@Unique
	private static final long EPHEMERA$ACCESS_GRAPHICS_WRITE =
		KHRSynchronization2.VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT_KHR
			| KHRSynchronization2.VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT_KHR;
	@Unique
	private static final long EPHEMERA$ACCESS_TRANSFER_CONSUMERS =
		KHRSynchronization2.VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT_KHR
			| KHRSynchronization2.VK_ACCESS_2_INDEX_READ_BIT_KHR
			| KHRSynchronization2.VK_ACCESS_2_VERTEX_ATTRIBUTE_READ_BIT_KHR
			| KHRSynchronization2.VK_ACCESS_2_UNIFORM_READ_BIT_KHR
			| KHRSynchronization2.VK_ACCESS_2_SHADER_READ_BIT_KHR
			| KHRSynchronization2.VK_ACCESS_2_TRANSFER_READ_BIT_KHR
			| KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR;
	@Unique
	private static final long EPHEMERA$ACCESS_ALL_CONSUMERS =
		EPHEMERA$ACCESS_TRANSFER_CONSUMERS
			| KHRSynchronization2.VK_ACCESS_2_COLOR_ATTACHMENT_READ_BIT_KHR
			| KHRSynchronization2.VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT_KHR
			| KHRSynchronization2.VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_READ_BIT_KHR
			| KHRSynchronization2.VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT_KHR;

	// Scratch block layout: VkMemoryBarrier2 | VkDependencyInfo | uint64 semaphore counter | VkBufferCopy | uint64[2] gpu timestamps
	@Unique
	private static final int EPHEMERA$DEP_OFFSET = VkMemoryBarrier2.SIZEOF;
	@Unique
	private static final int EPHEMERA$SEM_VALUE_OFFSET = EPHEMERA$DEP_OFFSET + VkDependencyInfo.SIZEOF;
	@Unique
	private static final int EPHEMERA$COPY_OFFSET = EPHEMERA$SEM_VALUE_OFFSET + 8;
	@Unique
	private static final int EPHEMERA$TS_OFFSET = (EPHEMERA$COPY_OFFSET + VkBufferCopy.SIZEOF + 7) & ~7;
	@Unique
	private static final int EPHEMERA$SCRATCH_SIZE = (EPHEMERA$TS_OFFSET + 16 + 15) & ~15;

	@Shadow @Final private VulkanDevice device;
	@Shadow @Final private VulkanTransientMemory transientMemory;
	@Shadow @Final private long submitSemaphore;
	@Shadow private long currentSubmitIndex;
	@Shadow private long completedSubmitIndex;
	@Shadow private VkCommandBuffer currentCommandBuffer;
	@Shadow private VulkanRenderPass currentRenderPass;
	@Shadow private VulkanQueue.Submission submissionBuilder;
	@Shadow protected abstract VkCommandBuffer commandBuffer();
	@Shadow private void endCommandBuffer() { throw new AssertionError(); }
	@Shadow protected abstract void memoryBarrier(MemoryStack stack);
	@Shadow public abstract void waitSemaphore(long semaphore, long value, long stageMask);
	@Shadow public abstract void clearColorTextureUnsynced(MemoryStack stack, GpuTexture texture, org.joml.Vector4fc color);
	@Shadow public abstract void clearDepthTextureUnsynced(MemoryStack stack, GpuTexture texture, double depth);

	@Unique private static final boolean EPHEMERA$DIAG_TIMESTAMPS = Boolean.getBoolean("ephemera.diag.vkTimestamps");
	@Unique private static final boolean EPHEMERA$COALESCE_CLEARS = !"false".equals(System.getProperty("ephemera.vulkan.coalesceClears"));
	@Unique private static final boolean EPHEMERA$IN_PASS_DEPTH_CLEAR = Boolean.getBoolean("ephemera.vulkan.inPassDepthClear");
	@Unique private static final boolean EPHEMERA$SINGLE_STAGE_SUBMIT = !"false".equals(System.getProperty("ephemera.vulkan.singleStageSubmit"));
	@Unique private static final long EPHEMERA$ZERO_POLL_COALESCE_NS = 50_000L;

	// Deferred full-target clears folded into the next dynamic render pass's VK_ATTACHMENT_LOAD_OP_CLEAR.
	@Unique private GpuTexture ephemera$pendingClearColorTex;
	@Unique private float ephemera$pendingClearR;
	@Unique private float ephemera$pendingClearG;
	@Unique private float ephemera$pendingClearB;
	@Unique private float ephemera$pendingClearA;
	@Unique private GpuTexture ephemera$pendingClearDepthTex;
	@Unique private double ephemera$pendingClearDepth;
	@Unique private boolean ephemera$injectClearColor;
	@Unique private float ephemera$injectClearR;
	@Unique private float ephemera$injectClearG;
	@Unique private float ephemera$injectClearB;
	@Unique private float ephemera$injectClearA;
	@Unique private boolean ephemera$injectClearDepth;
	@Unique private float ephemera$injectClearDepthVal;

	@Unique private boolean ephemera$pendingGraphics;
	@Unique private boolean ephemera$pendingImageTransfer;
	@Unique private final TransferRangeTracker ephemera$transfers = new TransferRangeTracker();
	@Unique private final TransferRangeTracker ephemera$graphicsReads = new TransferRangeTracker();
	@Unique private long ephemera$zeroPollSubmitIndex = -1L;
	@Unique private long ephemera$zeroPollNs;
	@Unique private long ephemera$cachedFenceSubmitIndex = -1L;
	@Unique private VulkanSharedFence ephemera$cachedFence;
	@Unique private long ephemera$submitStartNs;
	@Unique private boolean ephemera$submitSawGpuBlock;
	@Unique private boolean ephemera$lastSubmitGpuBacklogged;
	@Unique private boolean ephemera$inPreFrameLowLatency;
	@Unique private long ephemera$waitStartNs;
	@Unique private long ephemera$scratch;
	@Unique private long ephemera$tsPool;
	@Unique private float ephemera$timestampPeriod;
	@Unique private boolean ephemera$tsUnsupported;
	@Unique private boolean ephemera$tsStartWritten;
	// 4-slot x 2-query timestamp ring (TOP_OF_PIPE at slot*2, BOTTOM_OF_PIPE in blit CB at slot*2+1).
	@Unique private final boolean[] ephemera$tsEndWritten = new boolean[4];
	@Unique private final long[] ephemera$tsSlotSubmit = new long[]{-1L, -1L, -1L, -1L};
	@Unique private long ephemera$lastRetiredEndTicks;
	@Unique private long ephemera$lastRetiredSubmitId = Long.MIN_VALUE;
	// Per-submit CPU lead tracking (4-slot ring matched to currentSubmitIndex & 3).
	@Unique private final long[] ephemera$submitWaitEndNs = new long[4];
	@Unique private final long[] ephemera$submitEnqueueNs = new long[4];
	@Unique private final boolean[] ephemera$submitWasTick = new boolean[4];
	@Unique private final boolean[] ephemera$submitReflexWaited = new boolean[4];
	@Unique private boolean ephemera$currentFrameReflexWaited;
	@Unique private static final boolean EPHEMERA$DXGI_ASYNC_SUBMIT =
		Boolean.getBoolean("ephemera.vulkan.dxgiAsyncSubmit");
	@Unique private int ephemera$waitDepth = SubmitDepth.VANILLA;
	/** Staging VkBuffer and offset of the last writeToBuffer copy. Render thread. */
	@Unique private final long[] ephemera$stagedAt = new long[2];
	@Unique private long ephemera$lastObservedArrivalId = Long.MIN_VALUE;
	@Unique private final long[] ephemera$awaitBlockSubmitId = new long[]{-1L, -1L, -1L, -1L};
	@Unique private final long[] ephemera$awaitBlockReturnNs = new long[4];
	// Lazy dynamic render-pass coalescing (defers vkCmdEndRenderingKHR across identical attachment passes).
	@Unique private VulkanRenderPass ephemera$suspendedPass;
	@Unique private VulkanRenderPass ephemera$pooledPass;
	@Unique private GpuTextureView ephemera$suspendedColorView;
	@Unique private GpuTextureView ephemera$suspendedDepthView;
	@Unique private RenderPass.RenderArea ephemera$suspendedRenderArea;
	@Unique private boolean ephemera$activeSingleColor;
	@Unique private GpuTextureView ephemera$activeColorView;
	@Unique private GpuTextureView ephemera$activeDepthView;
	@Unique private RenderPass.RenderArea ephemera$activeRenderArea;
	// Render-thread persistent off-heap scratch structs for createRenderPass (eliminates per-pass
	// LWJGL VkRenderingAttachmentInfo$Buffer, VkRenderingInfo, VkRect2D wrapper allocations).
	@Unique private static final int EPHEMERA$MAX_CACHED_COLOR_ATTACHMENTS = 8;
	@Unique private static long ephemera$rpScratchAddr;
	@Unique private static VkRect2D ephemera$rpRect;
	@Unique private static VkRenderingInfo ephemera$rpRenderingInfo;
	@Unique private static VkRenderingAttachmentInfo ephemera$rpDepthAttachment;
	@Unique private static VkRenderingAttachmentInfo.Buffer[] ephemera$rpColorBuffers;
	@Unique private static long ephemera$rpColorBaseAddr;
	@Unique private static long ephemera$rpDepthAddr;
	@Unique private static long ephemera$rpInfoAddr;
	@Unique private static VkClearAttachment ephemera$rpClearAttachment;
	@Unique private static VkClearRect ephemera$rpClearRect;
	@Unique private static long ephemera$rpClearAttAddr;
	@Unique private static long ephemera$rpClearRectAddr;

	@Override
	public VulkanDevice ephemera$device() {
		return device;
	}

	@Override
	public VkCommandBuffer ephemera$commandBuffer() {
		ephemera$finishSuspendedPass();
		ephemera$flushPendingClears(true);
		ephemera$graphicsReads.markUntracked();
		return commandBuffer();
	}

	@Override
	public long ephemera$submitSemaphore() {
		return submitSemaphore;
	}

	@Override
	public void ephemera$prepareForBlit() {
		ephemera$finishSuspendedPass();
		ephemera$flushPendingClears(false);
		ephemera$flushBarriers();
	}

	@Override
	public boolean ephemera$waitSemaphoreSingleStage(long semaphore, long value, long stageMask) {
		ephemera$finishSuspendedPass();
		ephemera$flushPendingClears(false);
		ephemera$flushBarriers();
		if (EPHEMERA$SINGLE_STAGE_SUBMIT
			&& currentRenderPass == null
			&& currentCommandBuffer != null
			&& (Object) submissionBuilder instanceof VulkanSubmissionSingleStage singleStage
			&& singleStage.ephemera$tryPrependWaitSemaphore(semaphore, value, stageMask)) {
			if (VulkanDiagTracker.ENABLED) {
				VulkanDiagTracker.recordSingleStageSubmit();
			}
			return true;
		}
		waitSemaphore(semaphore, value, stageMask);
		return false;
	}

	@Unique
	private void ephemera$flushPendingClears(boolean flushBarriersAfter) {
		GpuTexture colorTex = ephemera$pendingClearColorTex;
		GpuTexture depthTex = ephemera$pendingClearDepthTex;
		if (colorTex == null && depthTex == null) {
			return;
		}
		if (VulkanDiagTracker.ENABLED) {
			VulkanDiagTracker.recordFallbackClearFlush();
		}
		ephemera$pendingClearColorTex = null;
		ephemera$pendingClearDepthTex = null;
		ephemera$finishSuspendedPass();
		if (VulkanModernCapabilities.modernSyncActive()) {
			ephemera$flushBarriers();
		}
		try (MemoryStack stack = MemoryStack.stackPush()) {
			if (colorTex != null && !colorTex.isClosed()) {
				clearColorTextureUnsynced(stack, colorTex,
					new org.joml.Vector4f(ephemera$pendingClearR, ephemera$pendingClearG, ephemera$pendingClearB, ephemera$pendingClearA));
			}
			if (depthTex != null && !depthTex.isClosed()) {
				clearDepthTextureUnsynced(stack, depthTex, ephemera$pendingClearDepth);
			}
		}
		ephemera$markUntrackedTransfer();
		if (flushBarriersAfter && VulkanModernCapabilities.modernSyncActive()) {
			ephemera$flushBarriers();
		}
	}

	@Unique
	private static boolean ephemera$canDeferFullClear(GpuTexture texture) {
		return EPHEMERA$COALESCE_CLEARS
			&& VulkanModernCapabilities.modernSyncActive()
			&& texture != null
			&& !texture.isClosed()
			&& texture.getMipLevels() == 1
			&& texture.getDepthOrLayers() == 1;
	}

	@Unique
	private static boolean ephemera$isFullTextureArea(GpuTextureView view, RenderPass.RenderArea area) {
		if (view == null || area == null || view.baseMipLevel() != 0 || view.mipLevels() != 1) {
			return false;
		}
		GpuTexture tex = view.texture();
		return area.x() == 0 && area.y() == 0
			&& area.width() == tex.getWidth(0) && area.height() == tex.getHeight(0);
	}

	@Override
	public void ephemera$markTransferWrite() {
		ephemera$markUntrackedTransfer();
	}

	@Override
	public void ephemera$recordBufferTransferWrite(long buffer, long offset, long length) {
		if (!VulkanModernCapabilities.modernSyncActive()) {
			ephemera$markUntrackedTransfer();
			return;
		}
		ephemera$syncBeforeTransfer(-1L, 0L, buffer, offset, length, false);
	}

	@Override
	public void ephemera$recordGraphicsBufferRead(long bufferHandle, long offset, long length) {
		ephemera$graphicsReads.recordRead(bufferHandle, offset, length);
	}

	@Override
	public void ephemera$markUntrackedGraphicsRead() {
		ephemera$graphicsReads.markUntracked();
	}

	/**
	 * A transfer write whose destination is not recorded (texture copies, clears, mesh-arena
	 * uploads): the next transfer treats any target as a hazard and flushes instead of coalescing.
	 */
	@Unique
	private void ephemera$markUntrackedTransfer() {
		ephemera$transfers.markUntracked();
		ephemera$pendingImageTransfer = true;
	}

	@Override
	public void ephemera$flushBarriers() {
		boolean hadTransfer = ephemera$transfers.pending();
		if (!hadTransfer && !ephemera$pendingGraphics) {
			ephemera$pendingImageTransfer = false;
			return;
		}
		if (currentCommandBuffer == null) {
			ephemera$transfers.clear();
			ephemera$graphicsReads.clear();
			ephemera$pendingGraphics = false;
			ephemera$pendingImageTransfer = false;
			return;
		}
		long srcStage = 0L;
		long srcAccess = 0L;
		boolean hadGraphics = ephemera$pendingGraphics;
		boolean hadImageTransfer = ephemera$pendingImageTransfer;
		if (hadTransfer) {
			srcStage |= EPHEMERA$STAGE_TRANSFER;
			srcAccess |= EPHEMERA$ACCESS_TRANSFER_WRITE;
			ephemera$transfers.clear();
			ephemera$pendingImageTransfer = false;
		}
		if (hadGraphics) {
			srcStage |= EPHEMERA$STAGE_ALL_GRAPHICS;
			srcAccess |= EPHEMERA$ACCESS_GRAPHICS_WRITE;
			ephemera$pendingGraphics = false;
			ephemera$graphicsReads.clear();
		}
		long dstStage = EPHEMERA$STAGE_ALL_GRAPHICS | EPHEMERA$STAGE_DRAW_INDIRECT | EPHEMERA$STAGE_COMPUTE | EPHEMERA$STAGE_TRANSFER;
		if (VulkanModernCapabilities.get().meshShaderEnabled()) {
			dstStage |= EPHEMERA$STAGE_MESH | (VulkanModernCapabilities.get().taskShaderEnabled() ? EPHEMERA$STAGE_TASK : 0L);
		}
		long dstAccess = (hadGraphics || hadImageTransfer) ? EPHEMERA$ACCESS_ALL_CONSUMERS : EPHEMERA$ACCESS_TRANSFER_CONSUMERS;
		ephemera$emitBarrier(currentCommandBuffer, srcStage, srcAccess, dstStage, dstAccess);
	}

	@Override
	public void ephemera$barrierComputeToMeshDraw() {
		VkCommandBuffer cmd = commandBuffer();
		long dstStage = EPHEMERA$STAGE_DRAW_INDIRECT | EPHEMERA$STAGE_MESH
			| (VulkanModernCapabilities.get().taskShaderEnabled() ? EPHEMERA$STAGE_TASK : 0L);
		long dstAccess = KHRSynchronization2.VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT_KHR
			| KHRSynchronization2.VK_ACCESS_2_SHADER_STORAGE_READ_BIT_KHR;
		ephemera$emitBarrier(cmd, EPHEMERA$STAGE_COMPUTE, KHRSynchronization2.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT_KHR,
			dstStage, dstAccess);
	}

	@Unique
	private void ephemera$flushGraphicsOnly() {
		if (!ephemera$pendingGraphics || currentCommandBuffer == null) {
			ephemera$pendingGraphics = false;
			ephemera$graphicsReads.clear();
			return;
		}
		ephemera$pendingGraphics = false;
		ephemera$graphicsReads.clear();
		long dstStage = EPHEMERA$STAGE_ALL_GRAPHICS | EPHEMERA$STAGE_DRAW_INDIRECT | EPHEMERA$STAGE_TRANSFER | EPHEMERA$STAGE_COMPUTE;
		if (VulkanModernCapabilities.get().meshShaderEnabled()) {
			dstStage |= EPHEMERA$STAGE_MESH | (VulkanModernCapabilities.get().taskShaderEnabled() ? EPHEMERA$STAGE_TASK : 0L);
		}
		ephemera$emitBarrier(currentCommandBuffer, EPHEMERA$STAGE_ALL_GRAPHICS, EPHEMERA$ACCESS_GRAPHICS_WRITE,
			dstStage, EPHEMERA$ACCESS_ALL_CONSUMERS);
	}

	/** Render-thread-only scratch block (lazily allocated); 0 off the render thread or after destroy. */
	@Unique
	private long ephemera$scratch() {
		long scratch = ephemera$scratch;
		if (scratch != 0L || !RenderSystem.isOnRenderThread()) {
			return scratch;
		}
		scratch = MemoryUtil.nmemCalloc(1, EPHEMERA$SCRATCH_SIZE);
		if (scratch == 0L) {
			return 0L;
		}
		long dep = scratch + EPHEMERA$DEP_OFFSET;
		MemoryUtil.memPutInt(scratch + VkMemoryBarrier2.STYPE, KHRSynchronization2.VK_STRUCTURE_TYPE_MEMORY_BARRIER_2_KHR);
		MemoryUtil.memPutInt(dep + VkDependencyInfo.STYPE, KHRSynchronization2.VK_STRUCTURE_TYPE_DEPENDENCY_INFO_KHR);
		MemoryUtil.memPutInt(dep + VkDependencyInfo.MEMORYBARRIERCOUNT, 1);
		MemoryUtil.memPutAddress(dep + VkDependencyInfo.PMEMORYBARRIERS, scratch);
		ephemera$scratch = scratch;
		return scratch;
	}

	@Unique
	private void ephemera$emitBarrier(VkCommandBuffer cmd, long srcStage, long srcAccess, long dstStage, long dstAccess) {
		long scratch = ephemera$scratch();
		if (scratch != 0L) {
			MemoryUtil.memPutLong(scratch + VkMemoryBarrier2.SRCSTAGEMASK, srcStage);
			MemoryUtil.memPutLong(scratch + VkMemoryBarrier2.SRCACCESSMASK, srcAccess);
			MemoryUtil.memPutLong(scratch + VkMemoryBarrier2.DSTSTAGEMASK, dstStage);
			MemoryUtil.memPutLong(scratch + VkMemoryBarrier2.DSTACCESSMASK, dstAccess);
			KHRSynchronization2.nvkCmdPipelineBarrier2KHR(cmd, scratch + EPHEMERA$DEP_OFFSET);
			return;
		}
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkMemoryBarrier2.Buffer barrier = VkMemoryBarrier2.calloc(1, stack)
				.sType$Default()
				.srcStageMask(srcStage)
				.srcAccessMask(srcAccess)
				.dstStageMask(dstStage)
				.dstAccessMask(dstAccess);
			VkDependencyInfo dep = VkDependencyInfo.calloc(stack)
				.sType$Default()
				.pMemoryBarriers(barrier);
			KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, dep);
		}
	}

	/** Current {@code submitSemaphore} counter value, or -1 on failure. */
	@Unique
	private long ephemera$querySubmitCounter() {
		long scratch = ephemera$scratch();
		if (scratch != 0L) {
			long pValue = scratch + EPHEMERA$SEM_VALUE_OFFSET;
			int res = VK12.nvkGetSemaphoreCounterValue(device.vkDevice(), submitSemaphore, pValue);
			return res == VK12.VK_SUCCESS ? MemoryUtil.memGetLong(pValue) : -1L;
		}
		try (MemoryStack stack = MemoryStack.stackPush()) {
			LongBuffer pVal = stack.callocLong(1);
			int res = VK12.vkGetSemaphoreCounterValue(device.vkDevice(), submitSemaphore, pVal);
			return res == VK12.VK_SUCCESS ? pVal.get(0) : -1L;
		}
	}

	// --- Lazy dynamic render-pass coalescing & barrier flush ---

	@Unique
	private void ephemera$finishSuspendedPass() {
		VulkanRenderPass suspended = ephemera$suspendedPass;
		if (suspended == null) {
			return;
		}
		ephemera$suspendedPass = null;
		ephemera$suspendedColorView = null;
		ephemera$suspendedDepthView = null;
		ephemera$suspendedRenderArea = null;
		if (currentCommandBuffer != null) {
			KHRDynamicRendering.vkCmdEndRenderingKHR(currentCommandBuffer);
			device.instance().debug().endDebugGroup(currentCommandBuffer);
		}
		if (suspended instanceof VulkanRenderPassBridge bridge) {
			if (ephemera$pooledPass == null && RenderSystem.isOnRenderThread() && bridge.ephemera$canPool()) {
				bridge.ephemera$parkForPool();
				ephemera$pooledPass = suspended;
			} else {
				bridge.ephemera$releaseBindings();
			}
		}
		ephemera$pendingGraphics = true;
	}

	@Unique
	private static boolean ephemera$ensureRenderPassScratch() {
		if (ephemera$rpScratchAddr != 0L) {
			return true;
		}
		int rectSize = (VkRect2D.SIZEOF + 15) & ~15;
		int infoSize = (VkRenderingInfo.SIZEOF + 15) & ~15;
		int attSize = (VkRenderingAttachmentInfo.SIZEOF + 15) & ~15;
		int colorBytes = (VkRenderingAttachmentInfo.SIZEOF * EPHEMERA$MAX_CACHED_COLOR_ATTACHMENTS + 15) & ~15;
		int clearAttSize = (VkClearAttachment.SIZEOF + 15) & ~15;
		int clearRectSize = (VkClearRect.SIZEOF + 15) & ~15;
		long total = rectSize + infoSize + attSize + colorBytes + clearAttSize + clearRectSize;
		long addr = MemoryUtil.nmemCalloc(1L, total);
		if (addr == 0L) {
			return false;
		}
		long infoAddr = addr + rectSize;
		long depthAddr = infoAddr + infoSize;
		long colorAddr = depthAddr + attSize;
		long clearAttAddr = colorAddr + colorBytes;
		long clearRectAddr = clearAttAddr + clearAttSize;
		ephemera$rpRect = VkRect2D.create(addr);
		ephemera$rpRenderingInfo = VkRenderingInfo.create(infoAddr);
		ephemera$rpDepthAttachment = VkRenderingAttachmentInfo.create(depthAddr);
		VkRenderingAttachmentInfo.Buffer[] bufs = new VkRenderingAttachmentInfo.Buffer[EPHEMERA$MAX_CACHED_COLOR_ATTACHMENTS + 1];
		for (int i = 1; i <= EPHEMERA$MAX_CACHED_COLOR_ATTACHMENTS; i++) {
			bufs[i] = VkRenderingAttachmentInfo.create(colorAddr, i);
		}
		VkClearAttachment clearAtt = VkClearAttachment.create(clearAttAddr);
		clearAtt.aspectMask(VK10.VK_IMAGE_ASPECT_DEPTH_BIT);
		clearAtt.colorAttachment(0);
		VkClearRect clearRect = VkClearRect.create(clearRectAddr);
		clearRect.baseArrayLayer(0);
		clearRect.layerCount(1);
		ephemera$rpInfoAddr = infoAddr;
		ephemera$rpDepthAddr = depthAddr;
		ephemera$rpColorBaseAddr = colorAddr;
		ephemera$rpColorBuffers = bufs;
		ephemera$rpClearAttachment = clearAtt;
		ephemera$rpClearRect = clearRect;
		ephemera$rpClearAttAddr = clearAttAddr;
		ephemera$rpClearRectAddr = clearRectAddr;
		ephemera$rpScratchAddr = addr;
		return true;
	}

	@Redirect(
		method = "createRenderPass",
		at = @At(value = "INVOKE", target = "Lorg/lwjgl/vulkan/VkRect2D;calloc(Lorg/lwjgl/system/MemoryStack;)Lorg/lwjgl/vulkan/VkRect2D;")
	)
	private VkRect2D ephemera$reuseRenderPassRect(MemoryStack stack) {
		if (RenderSystem.isOnRenderThread() && ephemera$ensureRenderPassScratch()) {
			MemoryUtil.memSet(ephemera$rpScratchAddr, 0, VkRect2D.SIZEOF);
			return ephemera$rpRect;
		}
		return VkRect2D.calloc(stack);
	}

	@Redirect(
		method = "createRenderPass",
		at = @At(value = "INVOKE", target = "Lorg/lwjgl/vulkan/VkRenderingAttachmentInfo;calloc(ILorg/lwjgl/system/MemoryStack;)Lorg/lwjgl/vulkan/VkRenderingAttachmentInfo$Buffer;")
	)
	private VkRenderingAttachmentInfo.Buffer ephemera$reuseColorAttachments(int capacity, MemoryStack stack) {
		if (capacity >= 1 && capacity <= EPHEMERA$MAX_CACHED_COLOR_ATTACHMENTS
			&& RenderSystem.isOnRenderThread() && ephemera$ensureRenderPassScratch()) {
			MemoryUtil.memSet(ephemera$rpColorBaseAddr, 0, (long) capacity * VkRenderingAttachmentInfo.SIZEOF);
			VkRenderingAttachmentInfo.Buffer buf = ephemera$rpColorBuffers[capacity];
			buf.position(0).limit(capacity);
			return buf;
		}
		return VkRenderingAttachmentInfo.calloc(capacity, stack);
	}

	@Redirect(
		method = "createRenderPass",
		at = @At(value = "INVOKE", target = "Lorg/lwjgl/vulkan/VkRenderingInfo;calloc(Lorg/lwjgl/system/MemoryStack;)Lorg/lwjgl/vulkan/VkRenderingInfo;")
	)
	private VkRenderingInfo ephemera$reuseRenderingInfo(MemoryStack stack) {
		if (RenderSystem.isOnRenderThread() && ephemera$ensureRenderPassScratch()) {
			MemoryUtil.memSet(ephemera$rpInfoAddr, 0, VkRenderingInfo.SIZEOF);
			return ephemera$rpRenderingInfo;
		}
		return VkRenderingInfo.calloc(stack);
	}

	@Redirect(
		method = "createRenderPass",
		at = @At(value = "INVOKE", target = "Lorg/lwjgl/vulkan/VkRenderingAttachmentInfo;calloc(Lorg/lwjgl/system/MemoryStack;)Lorg/lwjgl/vulkan/VkRenderingAttachmentInfo;")
	)
	private VkRenderingAttachmentInfo ephemera$reuseDepthAttachment(MemoryStack stack) {
		if (RenderSystem.isOnRenderThread() && ephemera$ensureRenderPassScratch()) {
			MemoryUtil.memSet(ephemera$rpDepthAddr, 0, VkRenderingAttachmentInfo.SIZEOF);
			return ephemera$rpDepthAttachment;
		}
		return VkRenderingAttachmentInfo.calloc(stack);
	}

	@Redirect(
		method = "createRenderPass",
		at = @At(value = "NEW", target = "com/mojang/blaze3d/vulkan/VulkanRenderPass")
	)
	private VulkanRenderPass ephemera$reusePooledPass(
		VulkanDevice dev,
		VulkanCommandEncoder enc,
		VkCommandBuffer cmdBuf,
		CheckpointExtension.CheckpointStorage cpStorage,
		RenderPass.RenderArea area,
		int outWidth,
		int outHeight,
		boolean depth,
		Supplier<String> label
	) {
		VulkanRenderPass pooled = ephemera$pooledPass;
		if (pooled != null && RenderSystem.isOnRenderThread()) {
			ephemera$pooledPass = null;
			if (pooled instanceof VulkanRenderPassBridge bridge
				&& bridge.ephemera$tryReinit(dev, enc, cmdBuf, cpStorage, area, outWidth, outHeight, depth, label)) {
				return pooled;
			}
			if (pooled instanceof VulkanRenderPassBridge bridge) {
				bridge.ephemera$releaseBindings();
			}
		}
		return new VulkanRenderPass(dev, enc, cmdBuf, cpStorage, area, outWidth, outHeight, depth, label);
	}

	// Keep the wrappers small so HotSpot can inline the continuation. Resuming a pass
	// needs neither a cancellable callback nor an argument array for the vanilla call.
	@WrapMethod(method = "createRenderPass")
	private RenderPassBackend ephemera$openPass(RenderPassDescriptor descriptor, Operation<RenderPassBackend> original) {
		boolean hadPendingClear = ephemera$pendingClearColorTex != null || ephemera$pendingClearDepthTex != null;
		if (!hadPendingClear) {
			VulkanRenderPass resumed = ephemera$coalesceOrFlushBeforeRenderPass(descriptor);
			if (resumed != null) {
				return resumed;
			}
			RenderPassBackend pass = original.call(descriptor);
			if (!(pass instanceof VulkanRenderPassBridge)) {
				ephemera$graphicsReads.markUntracked();
			}
			return pass;
		}
		return ephemera$openPassWithPendingClears(descriptor, original);
	}

	@Unique
	private VulkanRenderPass ephemera$tryResumeWithInPassDepthClear(
		GpuTextureView cView, GpuTextureView dView, RenderPass.RenderArea area, float depthVal
	) {
		VulkanRenderPass suspended = ephemera$suspendedPass;
		if (!EPHEMERA$IN_PASS_DEPTH_CLEAR || suspended == null || ephemera$transfers.pending()
			|| cView == null || dView == null || area == null || currentCommandBuffer == null
			|| cView != ephemera$suspendedColorView || dView != ephemera$suspendedDepthView
			|| !Objects.equals(area, ephemera$suspendedRenderArea)
			|| !RenderSystem.isOnRenderThread() || !ephemera$ensureRenderPassScratch()) {
			return null;
		}
		ephemera$suspendedPass = null;
		ephemera$suspendedColorView = null;
		ephemera$suspendedDepthView = null;
		ephemera$suspendedRenderArea = null;
		currentRenderPass = suspended;
		ephemera$activeSingleColor = true;
		ephemera$activeColorView = cView;
		ephemera$activeDepthView = dView;
		ephemera$activeRenderArea = area;
		if (suspended instanceof VulkanRenderPassBridge bridge) {
			bridge.ephemera$prepareForReuse();
		}
		ephemera$rpClearAttachment.clearValue().depthStencil().depth(depthVal).stencil(0);
		ephemera$rpClearRect.rect().offset().set(area.x(), area.y());
		ephemera$rpClearRect.rect().extent().set(area.width(), area.height());
		VK12.nvkCmdClearAttachments(currentCommandBuffer, 1, ephemera$rpClearAttAddr, 1, ephemera$rpClearRectAddr);
		if (VulkanDiagTracker.ENABLED) {
			VulkanDiagTracker.recordRenderPass(true);
			VulkanDiagTracker.recordFoldedClear(false, true);
		}
		return suspended;
	}

	@Unique
	private RenderPassBackend ephemera$openPassWithPendingClears(RenderPassDescriptor descriptor, Operation<RenderPassBackend> original) {
		List<RenderPassDescriptor.Attachment<java.util.Optional<org.joml.Vector4fc>>> colors = descriptor.colorAttachments();
		boolean singleColor = colors != null && colors.size() == 1
			&& colors.get(0) != null && colors.get(0).textureView() != null;
		GpuTextureView cView = singleColor ? colors.get(0).textureView() : null;
		boolean cNoClear = singleColor && colors.get(0).clearValue().isEmpty();
		RenderPassDescriptor.Attachment<java.util.OptionalDouble> dAtt = descriptor.depthAttachment();
		GpuTextureView dView = dAtt != null ? dAtt.textureView() : null;
		boolean dNoClear = dAtt == null || dAtt.clearValue().isEmpty();
		RenderPass.RenderArea area = RenderPlatform.renderArea(descriptor);

		boolean matchColor = ephemera$pendingClearColorTex != null
			&& singleColor && cNoClear
			&& cView.texture() == ephemera$pendingClearColorTex
			&& ephemera$isFullTextureArea(cView, area);
		boolean matchDepth = ephemera$pendingClearDepthTex != null
			&& dView != null && dNoClear
			&& dView.texture() == ephemera$pendingClearDepthTex
			&& ephemera$isFullTextureArea(dView, area);

		// Fast path: depth-only clear on the already-suspended dynamic render pass's exact attachments.
		// Resume the pass and issue vkCmdClearAttachments instead of ending & reopening rendering.
		if (matchDepth && !matchColor && ephemera$pendingClearColorTex == null && singleColor && cNoClear) {
			float depthVal = (float) ephemera$pendingClearDepth;
			VulkanRenderPass resumed = ephemera$tryResumeWithInPassDepthClear(cView, dView, area, depthVal);
			if (resumed != null) {
				ephemera$pendingClearDepthTex = null;
				return resumed;
			}
		}

		if (matchColor) {
			ephemera$pendingClearColorTex = null;
			ephemera$injectClearColor = true;
			ephemera$injectClearR = ephemera$pendingClearR;
			ephemera$injectClearG = ephemera$pendingClearG;
			ephemera$injectClearB = ephemera$pendingClearB;
			ephemera$injectClearA = ephemera$pendingClearA;
		}
		if (matchDepth) {
			ephemera$pendingClearDepthTex = null;
			ephemera$injectClearDepth = true;
			ephemera$injectClearDepthVal = (float) ephemera$pendingClearDepth;
		}
		// Flush any remaining unmatched pending clear before opening this pass.
		if (ephemera$pendingClearColorTex != null || ephemera$pendingClearDepthTex != null) {
			ephemera$flushPendingClears(false);
		}
		if (matchColor || matchDepth) {
			ephemera$finishSuspendedPass();
			if (VulkanDiagTracker.ENABLED) {
				VulkanDiagTracker.recordRenderPass(false);
				VulkanDiagTracker.recordFoldedClear(matchColor, matchDepth);
			}
			ephemera$activeSingleColor = singleColor;
			ephemera$activeColorView = cView;
			ephemera$activeDepthView = dView;
			ephemera$activeRenderArea = area;
			ephemera$flushBarriers();
			try {
				RenderPassBackend pass = original.call(descriptor);
				if (!(pass instanceof VulkanRenderPassBridge)) {
					ephemera$graphicsReads.markUntracked();
				}
				return pass;
			} finally {
				ephemera$injectClearColor = false;
				ephemera$injectClearDepth = false;
			}
		}
		VulkanRenderPass resumed = ephemera$coalesceOrFlushBeforeRenderPass(descriptor);
		if (resumed != null) {
			return resumed;
		}
		RenderPassBackend pass = original.call(descriptor);
		if (!(pass instanceof VulkanRenderPassBridge)) {
			ephemera$graphicsReads.markUntracked();
		}
		return pass;
	}

	@Redirect(
		method = "createRenderPass",
		at = @At(value = "INVOKE", target = "Lorg/lwjgl/vulkan/KHRDynamicRendering;vkCmdBeginRenderingKHR(Lorg/lwjgl/vulkan/VkCommandBuffer;Lorg/lwjgl/vulkan/VkRenderingInfo;)V")
	)
	private void ephemera$applyCoalescedLoadOpClears(VkCommandBuffer cmd, VkRenderingInfo info) {
		if (ephemera$injectClearColor) {
			VkRenderingAttachmentInfo.Buffer colors = info.pColorAttachments();
			if (colors != null && colors.remaining() > 0) {
				VkRenderingAttachmentInfo c0 = colors.get(colors.position());
				c0.loadOp(VK10.VK_ATTACHMENT_LOAD_OP_CLEAR);
				c0.clearValue().color()
					.float32(0, ephemera$injectClearR)
					.float32(1, ephemera$injectClearG)
					.float32(2, ephemera$injectClearB)
					.float32(3, ephemera$injectClearA);
			}
		}
		if (ephemera$injectClearDepth) {
			VkRenderingAttachmentInfo depth = info.pDepthAttachment();
			if (depth != null) {
				depth.loadOp(VK10.VK_ATTACHMENT_LOAD_OP_CLEAR);
				depth.clearValue().depthStencil().depth(ephemera$injectClearDepthVal).stencil(0);
			}
		}
		KHRDynamicRendering.vkCmdBeginRenderingKHR(cmd, info);
	}

	@Unique
	private VulkanRenderPass ephemera$coalesceOrFlushBeforeRenderPass(RenderPassDescriptor descriptor) {
		List<RenderPassDescriptor.Attachment<java.util.Optional<org.joml.Vector4fc>>> colors = descriptor.colorAttachments();
		boolean singleColor = colors != null && colors.size() == 1
			&& colors.get(0) != null && colors.get(0).textureView() != null;
		GpuTextureView cView = singleColor ? colors.get(0).textureView() : null;
		boolean cNoClear = singleColor && colors.get(0).clearValue().isEmpty();
		RenderPassDescriptor.Attachment<java.util.OptionalDouble> dAtt = descriptor.depthAttachment();
		GpuTextureView dView = dAtt != null ? dAtt.textureView() : null;
		boolean dNoClear = dAtt == null || dAtt.clearValue().isEmpty();
		RenderPass.RenderArea area = RenderPlatform.renderArea(descriptor);

		VulkanRenderPass suspended = ephemera$suspendedPass;
		if (suspended != null) {
			if (!ephemera$transfers.pending() && singleColor && cNoClear && dNoClear
				&& cView == ephemera$suspendedColorView
				&& dView == ephemera$suspendedDepthView
				&& Objects.equals(area, ephemera$suspendedRenderArea)
				&& currentCommandBuffer != null) {
				ephemera$suspendedPass = null;
				ephemera$suspendedColorView = null;
				ephemera$suspendedDepthView = null;
				ephemera$suspendedRenderArea = null;
				currentRenderPass = suspended;
				ephemera$activeSingleColor = true;
				ephemera$activeColorView = cView;
				ephemera$activeDepthView = dView;
				ephemera$activeRenderArea = area;
				if (suspended instanceof VulkanRenderPassBridge bridge) {
					bridge.ephemera$prepareForReuse();
				}
				if (VulkanDiagTracker.ENABLED) {
					VulkanDiagTracker.recordRenderPass(true);
				}
				return suspended;
			}
			if (singleColor && cNoClear && dView != null && !dNoClear) {
				VulkanRenderPass resumedClear = ephemera$tryResumeWithInPassDepthClear(
					cView, dView, area, (float) dAtt.clearValue().getAsDouble());
				if (resumedClear != null) {
					return resumedClear;
				}
			}
			ephemera$finishSuspendedPass();
		}
		if (VulkanDiagTracker.ENABLED) {
			VulkanDiagTracker.recordRenderPass(false);
		}
		ephemera$activeSingleColor = singleColor;
		ephemera$activeColorView = cView;
		ephemera$activeDepthView = dView;
		ephemera$activeRenderArea = area;
		ephemera$flushBarriers();
		return null;
	}

	@Inject(method = "endCommandBuffer", at = @At("HEAD"))
	private void ephemera$flushBeforeEndCommandBuffer(CallbackInfo ci) {
		ephemera$finishSuspendedPass();
		ephemera$flushPendingClears(false);
		ephemera$flushBarriers();
	}

	@Inject(method = {"waitSemaphore", "signalSemaphore", "execute", "writeTimestamp"}, at = @At("HEAD"))
	private void ephemera$finishSuspendedBeforeQueueOp(CallbackInfo ci) {
		ephemera$finishSuspendedPass();
		ephemera$flushPendingClears(false);
	}

	/**
	 * MC 26.2 {@code VulkanGpuTexture.<init>} records an {@code UNDEFINED -> GENERAL} image layout
	 * barrier directly onto {@code textureInitCommandBuffer()} (which delegates to {@code commandBuffer()}).
	 * End any lazily suspended dynamic render pass first so the barrier is never recorded illegally
	 * inside an open {@code vkCmdBeginRenderingKHR} (VUID-vkCmdPipelineBarrier-renderPass-06189).
	 */
	@Inject(method = {"textureInitCommandBuffer", "objectInitCommandBuffer"}, at = @At("HEAD"), require = 0)
	private void ephemera$finishSuspendedBeforeTextureInit(CallbackInfoReturnable<VkCommandBuffer> cir) {
		ephemera$finishSuspendedPass();
	}

	/**
	 * One allocation-free hook on every {@code commandBuffer()} return: NVIDIA Reflex marks the
	 * frame's first recorded command buffer (simulation end / render submit start), then the
	 * emulated Reflex writes its frame-start GPU timestamp.
	 */
	@ModifyReturnValue(method = "commandBuffer", at = @At("RETURN"))
	private VkCommandBuffer ephemera$onCommandBuffer(VkCommandBuffer cmd) {
		boolean nativeReflex = VulkanNativeLowLatency.onRenderStart();
		if (!nativeReflex || EPHEMERA$DIAG_TIMESTAMPS) ephemera$writeFrameStartTimestamp(cmd);
		return cmd;
	}

	@Unique
	private void ephemera$writeFrameStartTimestamp(VkCommandBuffer cmd) {
		if (ephemera$tsStartWritten || ephemera$tsUnsupported) {
			return;
		}
		if (!EPHEMERA$DIAG_TIMESTAMPS
			&& !VulkanLowLatencyRuntime.wantsHardwareGpuTimestamps(EphemeraCommon.config().backendVulkanLowLatency)) {
			// Skip hardware timestamp queries when no emulated Reflex path consumes them.
			return;
		}
		if (cmd == null) {
			return;
		}
		long pool = ephemera$ensureTimestampPool();
		if (pool == 0L) {
			return;
		}
		int slot = (int) (currentSubmitIndex & 3L);
		if (ephemera$tsSlotSubmit[slot] > completedSubmitIndex) {
			return;
		}
		int qStart = slot * 2;
		VK12.vkResetQueryPool(device.vkDevice(), pool, qStart, 2);
		KHRSynchronization2.vkCmdWriteTimestamp2KHR(
			cmd, KHRSynchronization2.VK_PIPELINE_STAGE_2_TOP_OF_PIPE_BIT_KHR, pool, qStart);
		ephemera$tsStartWritten = true;
		ephemera$tsEndWritten[slot] = false;
		ephemera$tsSlotSubmit[slot] = currentSubmitIndex;
	}

	@Override
	public void ephemera$writeFrameEndTimestamp(VkCommandBuffer cmd) {
		if (!ephemera$tsStartWritten || ephemera$tsPool == 0L || cmd == null) {
			return;
		}
		int slot = (int) (currentSubmitIndex & 3L);
		KHRSynchronization2.vkCmdWriteTimestamp2KHR(
			cmd, KHRSynchronization2.VK_PIPELINE_STAGE_2_BOTTOM_OF_PIPE_BIT_KHR, ephemera$tsPool, slot * 2 + 1);
		ephemera$tsEndWritten[slot] = true;
		ephemera$tsStartWritten = false;
	}

	@Unique
	private long ephemera$ensureTimestampPool() {
		if (ephemera$tsPool != 0L || ephemera$tsUnsupported) {
			return ephemera$tsPool;
		}
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkPhysicalDevice physDev = device.vkDevice().getPhysicalDevice();
			VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.calloc(stack);
			VK10.vkGetPhysicalDeviceProperties(physDev, props);
			float period = props.limits().timestampPeriod();
			if (period <= 0.0f || !Float.isFinite(period)) {
				ephemera$tsUnsupported = true;
				return 0L;
			}
			IntBuffer pCount = stack.callocInt(1);
			VK10.vkGetPhysicalDeviceQueueFamilyProperties(physDev, pCount, null);
			int count = pCount.get(0);
			int family = device.graphicsQueue().queueFamilyIndex();
			if (family < 0 || family >= count) {
				ephemera$tsUnsupported = true;
				return 0L;
			}
			VkQueueFamilyProperties.Buffer qProps = VkQueueFamilyProperties.calloc(count, stack);
			VK10.vkGetPhysicalDeviceQueueFamilyProperties(physDev, pCount, qProps);
			if (family >= pCount.get(0) || qProps.get(family).timestampValidBits() == 0) {
				ephemera$tsUnsupported = true;
				return 0L;
			}
			VkQueryPoolCreateInfo ci = VkQueryPoolCreateInfo.calloc(stack)
				.sType$Default()
				.queryType(VK10.VK_QUERY_TYPE_TIMESTAMP)
				.queryCount(8);
			LongBuffer pPool = stack.callocLong(1);
			int res = VK12.vkCreateQueryPool(device.vkDevice(), ci, null, pPool);
			if (res != VK10.VK_SUCCESS || pPool.get(0) == 0L) {
				ephemera$tsUnsupported = true;
				return 0L;
			}
			ephemera$tsPool = pPool.get(0);
			ephemera$timestampPeriod = period;
			VK12.vkResetQueryPool(device.vkDevice(), ephemera$tsPool, 0, 8);
			return ephemera$tsPool;
		} catch (Throwable ignored) {
			ephemera$tsUnsupported = true;
			return 0L;
		}
	}

	@Inject(method = "submit", at = @At("HEAD"))
	private void ephemera$diagSubmitStart(CallbackInfo ci) {
		ephemera$finishSuspendedPass();
		ephemera$flushPendingClears(false);
		VulkanLowLatencyRuntime.registerEncoder(this);
		// Fallback end timestamp if a frame submitted without blitFromTexture (e.g. minimized/headless).
		if (ephemera$tsStartWritten) {
			if (ephemera$tsPool != 0L && currentCommandBuffer != null) {
				int slot = (int) (currentSubmitIndex & 3L);
				KHRSynchronization2.vkCmdWriteTimestamp2KHR(
					currentCommandBuffer,
					KHRSynchronization2.VK_PIPELINE_STAGE_2_BOTTOM_OF_PIPE_BIT_KHR,
					ephemera$tsPool,
					slot * 2 + 1
				);
				ephemera$tsEndWritten[slot] = true;
			}
			ephemera$tsStartWritten = false;
		}
		int slot = (int) (currentSubmitIndex & 3L);
		long nowNs = System.nanoTime();
		// Measure full CPU lead from post-Reflex pre-pollEvents() timestamp so pollEvents() duration
		// is included in cpuLeadNs and Reflex does not systematically wake late.
		long pollInputNs = EphemeraPacerRuntime.runPollInputNs();
		ephemera$submitWaitEndNs[slot] = pollInputNs > 0L ? pollInputNs : EphemeraPacerRuntime.frameWorkStartNs();
		ephemera$submitEnqueueNs[slot] = nowNs;
		ephemera$submitWasTick[slot] = EphemeraPacerRuntime.frameHadGameTick();
		ephemera$submitReflexWaited[slot] = ephemera$currentFrameReflexWaited;
		int targetDepth = SubmitDepth.select(
			EphemeraCommon.config().backendVulkanThroughputQueue,
			VulkanModernCapabilities.modernSyncActive()
				&& VulkanAsyncPresenter.isDeepPipeline()
				&& EphemeraCommon.config().backendVulkanLowLatency != EphemeraConfig.VulkanLowLatencyMode.ULTRA
				&& EphemeraPacerRuntime.isUncappedThroughputFrame(),
			ephemera$currentFrameReflexWaited);
		// Recheck live blockers at submit. A cap or mode switch can occur during input.
		if (targetDepth == SubmitDepth.DEEP && VulkanNativeLowLatency.useSpareSlot()
				&& EphemeraCommon.config().backendVulkanLowLatency == EphemeraConfig.VulkanLowLatencyMode.REFLEX) {
			targetDepth = SubmitDepth.MAX;
		}
		ephemera$waitDepth = SubmitDepth.ramp(ephemera$waitDepth, targetDepth);
		ephemera$currentFrameReflexWaited = false;
		if (VulkanDiagTracker.ENABLED) {
			ephemera$submitStartNs = nowNs;
		}
	}

	@Override
	public boolean ephemera$isGpuBacklogged() {
		return ephemera$lastSubmitGpuBacklogged;
	}

	@Unique
	private void ephemera$publishSubmitArrival(long submitIndex, boolean prevDoneFallback) {
		if (submitIndex <= 0L || submitIndex == ephemera$lastObservedArrivalId) {
			return;
		}
		long arriveNs = VulkanAsyncPresenter.submitArrivalNs(submitIndex);
		int slot = (int) (submitIndex & 3L);
		boolean estimated = false;
		if (arriveNs <= 0L) {
			long enq = ephemera$submitEnqueueNs[slot];
			if (enq <= 0L) {
				return;
			}
			// Replaced in place next frame once the worker publishes the measured timestamp.
			arriveNs = VulkanLowLatencyRuntime.controller().provisionalArrivalNs(enq);
			estimated = true;
		} else {
			ephemera$lastObservedArrivalId = submitIndex;
		}
		int prevSlot = (int) ((submitIndex - 1L) & 3L);
		long awaitRetNs = ephemera$awaitBlockSubmitId[prevSlot] == (submitIndex - 1L)
			? ephemera$awaitBlockReturnNs[prevSlot]
			: 0L;
		VulkanLowLatencyRuntime.controller().observeSubmitArrival(
			submitIndex,
			arriveNs,
			estimated,
			ephemera$submitWaitEndNs[slot],
			ephemera$submitWasTick[slot],
			awaitRetNs,
			prevDoneFallback
		);
	}

	@Unique
	private boolean ephemera$isSubmitCompleteNonBlocking(long submitIndex) {
		if (completedSubmitIndex >= submitIndex) {
			return true;
		}
		if (!VulkanAsyncPresenter.isSubmitted(submitIndex)) {
			return false;
		}
		long completed = ephemera$querySubmitCounter();
		if (completed > completedSubmitIndex) {
			completedSubmitIndex = completed;
		}
		return completedSubmitIndex >= submitIndex;
	}

	@Unique
	private boolean ephemera$pollTimeline(long submit, long deadline, long interval) {
		long nextQuery = System.nanoTime();
		while (true) {
			long now = System.nanoTime();
			if (now >= deadline) return false;
			if (now >= nextQuery) {
				if (ephemera$isSubmitCompleteNonBlocking(submit)) return true;
				nextQuery = now + interval;
			}
			Thread.onSpinWait();
		}
	}

	@Unique
	private boolean ephemera$awaitTimelineSlot(long retire, long lastSubmit) {
		var timing = VulkanNativeLowLatency.timelineEstimator();
		// Only poll at a sustained high cadence and stop at the first completed value.
		// A slower frame falls back to the driver with the remaining time budget.
		long start = System.nanoTime();
		boolean poll = timing == null ? VulkanNativeLowLatency.pollFastSlot() : timing.shouldPoll(start);
		if (!poll || !ephemera$pollTimeline(retire, start + (timing == null ? 190_000L : 1_200_000L),
				timing == null ? 17_000L : 25_000L)) {
			long remaining = VulkanTimelinePacing.PRE_INPUT_WAIT_BUDGET_NS - (System.nanoTime() - start);
			if (remaining <= 0L || !awaitSubmitCompletion(retire, remaining)) {
				if (timing != null) timing.invalidateCompletion();
				return false;
			}
		}
		if (timing == null) return true;
		long done = System.nanoTime();
		long delay = timing.observeCompletion(start, done);
		if (delay > 0L) {
			long tickDeadline = EphemeraPacerRuntime.nextTickDeadlineNs();
			if (tickDeadline < Long.MAX_VALUE) {
				delay = Math.min(delay, Math.max(0L, tickDeadline - done - 250_000L));
			}
		}
		if (delay > 0L && completedSubmitIndex < lastSubmit && VulkanAsyncPresenter.isSubmitted(lastSubmit)) {
			// Stop immediately if the newer submission completes. Never wait for it to be published.
			ephemera$pollTimeline(lastSubmit, done + delay, 30_000L);
		}
		return true;
	}

	@Override
	public boolean ephemera$awaitPreFrameLowLatency(EphemeraConfig.VulkanLowLatencyMode mode, boolean nextFrameIsTick) {
		long lastSubmit = currentSubmitIndex - 1L;
		if (lastSubmit <= 0L) {
			return false;
		}
		if (mode == EphemeraConfig.VulkanLowLatencyMode.ULTRA) {
			boolean waited = false;
			if (!ephemera$isSubmitCompleteNonBlocking(lastSubmit)) {
				ephemera$inPreFrameLowLatency = true;
				try {
					awaitSubmitCompletion(lastSubmit, 5_000_000_000L);
				} finally {
					ephemera$inPreFrameLowLatency = false;
				}
				waited = true;
			}
			if (VulkanAsyncPresenter.awaitPresentDone()) {
				waited = true;
			}
			return waited;
		}
		if (mode != EphemeraConfig.VulkanLowLatencyMode.REFLEX) {
			return false;
		}
		if (VulkanDxgiAsyncPresenter.isPreInputRetirementEligible()) {
			ephemera$currentFrameReflexWaited = false;
			long budgetRemaining = VulkanTimelinePacing.PRE_INPUT_WAIT_BUDGET_NS
				- VulkanDxgiAsyncPresenter.lastPreInputSlotWaitNs();
			if (budgetRemaining <= 0L) {
				return false;
			}
			int depth = SubmitDepth.ramp(ephemera$waitDepth, SubmitDepth.DEEP);
			long retire = SubmitDepth.retireIndex(currentSubmitIndex + 1L, depth);
			if (retire <= completedSubmitIndex || VulkanAsyncPresenter.isSubmitFailed()
					|| !VulkanAsyncPresenter.isSubmitted(retire)) {
				return false;
			}
			ephemera$inPreFrameLowLatency = true;
			try {
				long start = System.nanoTime();
				long pollBudget = Math.min(VulkanDxgiAsyncPresenter.preInputRetirementPollNs(), budgetRemaining);
				if (!ephemera$pollTimeline(retire, start + pollBudget, 17_000L)) {
					long remaining = budgetRemaining - (System.nanoTime() - start);
					if (remaining <= 0L || !awaitSubmitCompletion(retire, remaining)) {
						VulkanDxgiAsyncPresenter.checkDevice(device.vkDevice());
						return false;
					}
				}
				return true;
			} finally {
				ephemera$inPreFrameLowLatency = false;
			}
		}
		if (VulkanNativeLowLatency.timelinePacing()) {
			// Wait before input for the slot needed at the end of this frame.
			// Never advance past the submit depth the encoder can actually reach.
			ephemera$currentFrameReflexWaited = false;
			int depth = SubmitDepth.ramp(ephemera$waitDepth, VulkanNativeLowLatency.preInputDepth());
			long retire = SubmitDepth.retireIndex(currentSubmitIndex + 1L, depth);
			if (retire <= completedSubmitIndex || !VulkanAsyncPresenter.isSubmitted(retire)) {
				return false;
			}
			ephemera$inPreFrameLowLatency = true;
			try {
				return ephemera$awaitTimelineSlot(retire, lastSubmit);
			} finally {
				ephemera$inPreFrameLowLatency = false;
			}
		}
		VulkanReflexController ctrl = VulkanLowLatencyRuntime.controller();
		// Publish previous frame's worker vkQueueSubmit2KHR arrival timestamp (and earlier frame if worker just finished).
		if (lastSubmit > 1L && ephemera$lastObservedArrivalId < lastSubmit - 1L) {
			ephemera$publishSubmitArrival(lastSubmit - 1L, true);
		}
		boolean prevDone = ephemera$isSubmitCompleteNonBlocking(lastSubmit);
		ephemera$publishSubmitArrival(lastSubmit, prevDone);

		long now = System.nanoTime();
		long waitNs = ctrl.computePreInputWaitNs(now, nextFrameIsTick, prevDone);
		long untilTickNs = EphemeraPacerRuntime.timeToNextTickNs();
		if (waitNs > 0L && untilTickNs < Long.MAX_VALUE) {
			// Never let Reflex pre-input wait cross a 20 Hz simulation tick deadline.
			long maxSafeWaitNs = Math.max(0L, untilTickNs - 250_000L);
			if (waitNs > maxSafeWaitNs) {
				waitNs = maxSafeWaitNs;
			}
		}
		if (waitNs <= 0L) {
			ephemera$currentFrameReflexWaited = false;
			return false;
		}
		ephemera$currentFrameReflexWaited = true;
		long deadline = now + waitNs;
		// Only park when wait comfortably exceeds measured Windows timer wake overshoot; high-FPS
		// sub-millisecond waits spin cleanly with zero OS oversleep and instant GPU-done early exit.
		long overshootNs = Math.max(250_000L, EphemeraPacerRuntime.pacer().adaptiveOvershootMicros() * 1_000L);
		long parkFloorNs = Math.max(1_200_000L, overshootNs + 600_000L);
		boolean completed = false;
		if (waitNs > parkFloorNs) {
			long parkReqNs = waitNs - overshootNs - 350_000L;
			long parkStartNs = System.nanoTime();
			Win32DisplayRuntime.parkNanos(parkReqNs);
			EphemeraPacerRuntime.pacer().observeParkOvershoot(parkReqNs, System.nanoTime() - parkStartNs);
			completed = ephemera$isSubmitCompleteNonBlocking(lastSubmit);
		}
		long lastPollNs = System.nanoTime();
		int spins = 0;
		while (!completed) {
			long cur = System.nanoTime();
			if (cur >= deadline) {
				break;
			}
			if (cur - lastPollNs >= 25_000L) {
				lastPollNs = cur;
				completed = ephemera$isSubmitCompleteNonBlocking(lastSubmit);
			}
			Thread.onSpinWait();
			if ((++spins & 7) == 0) {
				Thread.onSpinWait();
			}
		}
		if (completed) ctrl.observeGpuCompletion();
		if (VulkanDiagTracker.ENABLED) {
			VulkanDiagTracker.recordReflexWait(System.nanoTime() - now);
		}
		return true;
	}

	/**
	 * Hands {@code vkQueueSubmit2KHR} to the FIFO {@link VulkanAsyncPresenter} worker. At this
	 * point {@code currentSubmitIndex} is still the timeline value this submission signals.
	 */
	@WrapOperation(
		method = "submit",
		at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vulkan/VulkanQueue$Submission;close()V")
	)
	private void ephemera$asyncQueueSubmit(VulkanQueue.Submission submission, Operation<Void> original) {
		if (VulkanAsyncPresenter.isAsyncSubmitEnabled()
			&& (EPHEMERA$DXGI_ASYNC_SUBMIT || !VulkanDxgiAsyncPresenter.ownsCurrentFrame())) {
			try {
				VulkanAsyncPresenter.enqueueSubmit(submission, currentSubmitIndex);
			} catch (Throwable t) {
				if ((Object) submission instanceof VulkanSubmissionSingleStage stage) {
					stage.ephemera$abandonSubmission();
				}
				throw t;
			}
			return;
		}
		try {
			VulkanAsyncPresenter.awaitIdle();
		} catch (Throwable t) {
			if ((Object) submission instanceof VulkanSubmissionSingleStage stage) {
				stage.ephemera$abandonSubmission();
			}
			throw t;
		}
		original.call(submission);
		VulkanAsyncPresenter.recordDirectSubmitArrival(currentSubmitIndex, System.nanoTime());
	}

	@Inject(method = "submit", at = @At("RETURN"))
	private void ephemera$diagSubmitEnd(CallbackInfo ci) {
		VulkanNativeLowLatency.onRenderSubmitted();
		// Publish aggregated blocking-wait status for this submit (so unrelated already-complete
		// fence polls such as MappableRingBuffer.currentBuffer() never erase real GPU backlog).
		ephemera$lastSubmitGpuBacklogged = ephemera$submitSawGpuBlock;
		ephemera$submitSawGpuBlock = false;
		if (ephemera$tsPool != 0L) {
			// submit() just waited for this timeline value before recycling the command pool.
			long retiredSubmit = currentSubmitIndex - ephemera$waitDepth;
			if (retiredSubmit > 0L) {
				int readySlot = (int) (retiredSubmit & 3L);
				if (ephemera$tsEndWritten[readySlot] && ephemera$tsSlotSubmit[readySlot] == retiredSubmit
					&& retiredSubmit <= completedSubmitIndex) {
					ephemera$tsEndWritten[readySlot] = false;
					long scratch = ephemera$scratch();
					if (scratch != 0L) {
						long tsAddr = scratch + EPHEMERA$TS_OFFSET;
						int res = VK12.nvkGetQueryPoolResults(
							device.vkDevice(), ephemera$tsPool, readySlot * 2, 2, 16L, tsAddr, 8L,
							VK10.VK_QUERY_RESULT_64_BIT);
						if (res == VK10.VK_SUCCESS) {
							long t0 = MemoryUtil.memGetLong(tsAddr);
							long t1 = MemoryUtil.memGetLong(tsAddr + 8L);
							if (t1 > t0) {
								double period = (double) ephemera$timestampPeriod;
								long startTicks = t0;
								long gpuIdleNs = 0L;
								if (ephemera$lastRetiredSubmitId == retiredSubmit - 1L) {
									if (t0 > ephemera$lastRetiredEndTicks) {
										gpuIdleNs = Math.round((t0 - ephemera$lastRetiredEndTicks) * period);
									} else if (ephemera$lastRetiredEndTicks > t0) {
										// TOP_OF_PIPE can stamp before the previous frame finishes; clamp busy to non-overlapping execution.
										startTicks = ephemera$lastRetiredEndTicks;
									}
								}
								ephemera$lastRetiredEndTicks = t1;
								ephemera$lastRetiredSubmitId = retiredSubmit;
								if (t1 > startTicks) {
									long gpuBusyNs = Math.round((t1 - startTicks) * period);
									VulkanReflexController ctrl = VulkanLowLatencyRuntime.controller();
									ctrl.observeHardwareGpuSample(
										gpuBusyNs, gpuIdleNs, ephemera$submitReflexWaited[readySlot], System.nanoTime());
									if (VulkanDiagTracker.ENABLED) {
										VulkanDiagTracker.recordReflexGpu(gpuBusyNs, gpuIdleNs, ctrl.marginNs());
									}
								}
							}
						}
					}
				}
			}
		}
		if (VulkanDiagTracker.ENABLED) {
			VulkanDiagTracker.recordSubmit(System.nanoTime() - ephemera$submitStartNs);
		}
	}

	/** {@code destroy()} closes the submission + waits the queue; {@code getTimestampNow()} submits directly. */
	@Inject(method = "destroy", at = @At("HEAD"))
	private void ephemera$drainAsyncQueueOnDestroy(CallbackInfo ci) {
		ephemera$finishSuspendedPass();
		ephemera$pendingClearColorTex = null;
		ephemera$pendingClearDepthTex = null;
		VulkanLowLatencyRuntime.unregisterEncoder(this);
		Throwable drainErr = null;
		try {
			VulkanAsyncPresenter.awaitIdle();
		} catch (Throwable t) {
			drainErr = t;
		}
		// Stop and fence off the DXGI presenter worker BEFORE resetting submitted-index/failure flags
		// so a waiting worker always observes true submitFailed / gpuDrainTimedOut state and never
		// touches the encoder's timeline semaphore after vanilla destroy() frees it.
		try {
			VulkanDxgiAsyncPresenter.ensureWorkerVulkanStoppedForShutdown(com.ephemera.render.backend.VulkanQueueWait.TEARDOWN_WAIT_NS);
		} catch (Throwable stopErr) {
			if (drainErr != null) {
				stopErr.addSuppressed(drainErr);
			}
			throw stopErr;
		}
		if (VulkanAsyncPresenter.isIdle()) {
			VulkanAsyncPresenter.resetSubmittedIndex();
		}
		if (drainErr != null) {
			if (!VulkanAsyncPresenter.isIdle()) {
				if (drainErr instanceof RuntimeException re) throw re;
				if (drainErr instanceof Error e) throw e;
				throw new IllegalStateException("Vulkan async presenter did not go idle before encoder destroy", drainErr);
			}
			EphemeraCommon.LOGGER.warn("Vulkan encoder destroy observed prior async failure after lanes idled: {}", drainErr.toString());
		}
		// Vanilla destroy() immediately calls submissionBuilder.close() without ending any open
		// command buffer (e.g. a timestamp or upload recorded before Minecraft.close()), which
		// causes vkQueueSubmit2KHR to fail with VK_ERROR_UNKNOWN on recording-state command buffers.
		if (currentCommandBuffer != null && currentRenderPass == null) {
			endCommandBuffer();
		}
	}

	@Inject(method = "getTimestampNow", at = @At("HEAD"))
	private void ephemera$drainAsyncQueueOnTimestamp(CallbackInfoReturnable<Long> cir) {
		ephemera$finishSuspendedPass();
		ephemera$flushPendingClears(false);
		VulkanAsyncPresenter.awaitIdle();
	}

	@Inject(method = "destroy", at = @At("TAIL"))
	private void ephemera$freeScratch(CallbackInfo ci) {
		VulkanRenderPass pooled = ephemera$pooledPass;
		if (pooled != null) {
			ephemera$pooledPass = null;
			if (pooled instanceof VulkanRenderPassBridge bridge) {
				bridge.ephemera$releaseBindings();
			}
		}
		ephemera$cachedFence = null;
		ephemera$cachedFenceSubmitIndex = -1L;
		long pool = ephemera$tsPool;
		if (pool != 0L) {
			ephemera$tsPool = 0L;
			VK12.vkDestroyQueryPool(device.vkDevice(), pool, null);
		}
		long scratch = ephemera$scratch;
		if (scratch != 0L) {
			ephemera$scratch = 0L;
			MemoryUtil.nmemFree(scratch);
		}
		if (RenderSystem.isOnRenderThread()) {
			VulkanDescriptorPlan.clearRenderThreadCache();
		}
	}

	@Override
	public boolean ephemera$awaitSubmitCompletion(long submitIndex, long timeoutNs) {
		return awaitSubmitCompletion(submitIndex, timeoutNs);
	}

	@Override
	public long ephemera$currentSubmitIndex() {
		return currentSubmitIndex;
	}

	@Override
	public long ephemera$completedSubmitIndex() {
		return completedSubmitIndex;
	}

	@Override
	public long ephemera$pollCompletedSubmitIndex() {
		// A submit still queued on the async worker cannot have completed.
		long completed = ephemera$querySubmitCounter();
		if (completed > completedSubmitIndex) {
			completedSubmitIndex = completed;
		}
		return completedSubmitIndex;
	}

	@Override
	public long ephemera$submitWaitDepth() {
		return ephemera$waitDepth;
	}

	/**
	 * @author Ephemera
	 * @reason Shares one {@link VulkanSharedFence} per {@code currentSubmitIndex} on the render
	 *         thread across all {@code StagedVertexBuffer$GpuBufferPool.endFrame()} calls within a
	 *         frame (~2.1 MB / 6 s saved).
	 */
	@Overwrite
	public GpuFence createFence() {
		long idx = this.currentSubmitIndex;
		if (RenderSystem.isOnRenderThread()) {
			VulkanSharedFence cached = this.ephemera$cachedFence;
			if (cached != null && this.ephemera$cachedFenceSubmitIndex == idx) {
				return cached;
			}
			VulkanSharedFence fresh = new VulkanSharedFence(this, idx);
			this.ephemera$cachedFence = fresh;
			this.ephemera$cachedFenceSubmitIndex = idx;
			return fresh;
		}
		return new VulkanSharedFence(this, idx);
	}

	/**
	 * @author Ephemera
	 * @reason Zero-allocation timeline semaphore poll/wait (eliminates ~42.8 MB of
	 *         CallbackInfoReturnable allocations from 50-150x/frame buffer-pool fence polls,
	 *         coalesces zero-timeout queries per submit, and synchronizes with VulkanAsyncPresenter).
	 */
	@Overwrite
	private boolean awaitSubmitCompletion(long submitIndex, long timeoutNs) {
		long waitStartNs = VulkanDiagTracker.ENABLED ? System.nanoTime() : 0L;
		if (completedSubmitIndex >= submitIndex) {
			return true;
		}
		if (submitIndex >= currentSubmitIndex) {
			if (timeoutNs == 0L) {
				return false;
			}
			throw new IllegalStateException("Cannot wait on a fence for the current submit");
		}
		long awaitSubNs = 0L;
		if (timeoutNs != 0L) {
			// Never wait on a timeline value whose vkQueueSubmit2KHR is still queued on the worker.
			boolean recordSubWait = !ephemera$inPreFrameLowLatency && FrameStallDiagnostics.isEnabled() && RenderSystem.isOnRenderThread();
			long as0 = (VulkanDiagTracker.ENABLED || recordSubWait) ? System.nanoTime() : 0L;
			VulkanAsyncPresenter.awaitSubmitted(submitIndex);
			if (as0 != 0L) {
				awaitSubNs = System.nanoTime() - as0;
				if (recordSubWait && awaitSubNs > 0L) {
					FrameStallDiagnostics.addFenceWaitNs(awaitSubNs);
				}
			}
			// N-2 has usually retired already: one counter query skips MemoryStack + vkWaitSemaphores.
			long completed = ephemera$querySubmitCounter();
			if (completed > completedSubmitIndex) {
				completedSubmitIndex = completed;
			}
			if (completedSubmitIndex >= submitIndex) {
				if (VulkanDiagTracker.ENABLED) {
					VulkanDiagTracker.recordWaitSemSplit(System.nanoTime() - waitStartNs, awaitSubNs, 0L);
				}
				return true;
			}
		} else {
			if (!VulkanAsyncPresenter.isSubmitted(submitIndex)) {
				return false;
			}
			if (VulkanModernCapabilities.modernSyncActive()) {
				// Coalesce StagedVertexBuffer$GpuBufferPool's 50-150x/frame zero-timeout fence polls
				// over a 50 us window (matching GlCommandEncoderMixin), so JNI overhead drops without
				// latching a stale "incomplete" result for the entire rest of the frame.
				long nowNs = System.nanoTime();
				if (ephemera$zeroPollSubmitIndex != currentSubmitIndex
						|| nowNs - ephemera$zeroPollNs >= EPHEMERA$ZERO_POLL_COALESCE_NS) {
					long completed = ephemera$querySubmitCounter();
					if (completed >= 0L) {
						if (completed > completedSubmitIndex) {
							completedSubmitIndex = completed;
						}
						ephemera$zeroPollSubmitIndex = currentSubmitIndex;
						ephemera$zeroPollNs = nowNs;
						return completedSubmitIndex >= submitIndex;
					}
				} else {
					return completedSubmitIndex >= submitIndex;
				}
			}
		}
		long blockStartNs = timeoutNs != 0L ? System.nanoTime() : 0L;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkSemaphoreWaitInfo waitInfo = VkSemaphoreWaitInfo.calloc(stack)
				.sType$Default()
				.pSemaphores(stack.longs(submitSemaphore))
				.pValues(stack.longs(submitIndex))
				.semaphoreCount(1);
			int res = VK12.vkWaitSemaphores(device.vkDevice(), waitInfo, timeoutNs);
			VulkanUtils.crashIfFailure(device, res, "Failed to wait for semaphore");
			boolean done = res == VK12.VK_SUCCESS;
			long vkDoneNs = (timeoutNs != 0L || VulkanDiagTracker.ENABLED) ? System.nanoTime() : 0L;
			if (done) {
				if (timeoutNs != 0L) {
					long blockedNs = vkDoneNs - blockStartNs;
					if (blockedNs >= 100_000L && !ephemera$inPreFrameLowLatency) {
						ephemera$submitSawGpuBlock = true;
					}
					if (!ephemera$inPreFrameLowLatency && FrameStallDiagnostics.isEnabled() && RenderSystem.isOnRenderThread()) {
						FrameStallDiagnostics.addFenceWaitNs(blockedNs);
					}
					int wSlot = (int) (submitIndex & 3L);
					ephemera$awaitBlockSubmitId[wSlot] = submitIndex;
					ephemera$awaitBlockReturnNs[wSlot] = vkDoneNs;
				}
				if (submitIndex > completedSubmitIndex) {
					completedSubmitIndex = submitIndex;
				}
			} else if (timeoutNs != 0L && !ephemera$inPreFrameLowLatency
					&& FrameStallDiagnostics.isEnabled() && RenderSystem.isOnRenderThread()) {
				FrameStallDiagnostics.addFenceWaitNs(vkDoneNs - blockStartNs);
			}
			if (VulkanDiagTracker.ENABLED) {
				long vkDur = timeoutNs != 0L ? (vkDoneNs - blockStartNs) : 0L;
				VulkanDiagTracker.recordWaitSemSplit(vkDoneNs - waitStartNs, awaitSubNs, vkDur);
			}
			return done;
		}
	}

	// --- Render pass end: lazily suspend compatible passes or release pooled bindings & defer barrier ---

	@WrapMethod(method = "submitRenderPass")
	private void ephemera$closePass(Operation<Void> original) {
		if (ephemera$trySuspendPass()) {
			return;
		}
		VulkanRenderPass closing = currentRenderPass;
		original.call();
		if (closing instanceof VulkanRenderPassBridge bridge) {
			if (ephemera$pooledPass == null && RenderSystem.isOnRenderThread() && bridge.ephemera$canPool()) {
				bridge.ephemera$parkForPool();
				ephemera$pooledPass = closing;
			} else {
				bridge.ephemera$releaseBindings();
			}
		}
	}

	@Unique
	private boolean ephemera$trySuspendPass() {
		if (currentRenderPass != null
			&& ephemera$activeSingleColor
			&& currentCommandBuffer != null
			&& VulkanModernCapabilities.modernSyncActive()
			&& VulkanModernCapabilities.get().checkpointsBypassed()
			&& currentRenderPass instanceof VulkanRenderPassBridge bridge
			&& bridge.ephemera$canSuspend()) {
			ephemera$suspendedPass = currentRenderPass;
			ephemera$suspendedColorView = ephemera$activeColorView;
			ephemera$suspendedDepthView = ephemera$activeDepthView;
			ephemera$suspendedRenderArea = ephemera$activeRenderArea;
			currentRenderPass = null;
			return true;
		}
		return false;
	}

	@WrapOperation(
		method = "submitRenderPass",
		at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vulkan/VulkanCommandEncoder;memoryBarrier(Lorg/lwjgl/system/MemoryStack;)V")
	)
	private void ephemera$deferRenderPassBarrier(VulkanCommandEncoder self, MemoryStack stack, Operation<Void> original) {
		if (VulkanModernCapabilities.modernSyncActive()) {
			ephemera$pendingGraphics = true;
		} else {
			original.call(self, stack);
		}
	}

	// --- Transfers: coalesce disjoint ranges into one barrier, flush only on an overlapping hazard ---

	/**
	 * Makes pending transfers visible first when this access overlaps one of them (RAW/WAW/WAR,
	 * unknown target, or a full table). For buffer transfers ({@code !isImage}), pending render-pass
	 * barriers are only flushed early when the written buffer range overlaps a buffer read recorded
	 * by a prior render pass (WAR) or an untracked graphics access; disjoint uniform ring slices
	 * (e.g., multi-pass blur rings) defer and coalesce into one combined barrier at the next pass.
	 * {@code readHandle == -1} means the transfer reads only fresh staging memory.
	 */
	@Unique
	private void ephemera$syncBeforeTransfer(long readHandle, long readOffset, long writeHandle, long writeOffset,
		long length, boolean isImage) {
		TransferRangeTracker transfers = ephemera$transfers;
		boolean reads = readHandle != -1L;
		boolean transferConflict = (reads && transfers.conflicts(readHandle, readOffset, length, false))
			|| transfers.conflicts(writeHandle, writeOffset, length, true);
		if (transferConflict) {
			ephemera$flushBarriers();
		} else if (ephemera$pendingGraphics && (isImage
				|| ephemera$graphicsReads.conflicts(writeHandle, writeOffset, length, true)
				|| (reads && ephemera$graphicsReads.conflicts(readHandle, readOffset, length, false)))) {
			ephemera$flushGraphicsOnly();
		}
		if (reads) {
			transfers.recordRead(readHandle, readOffset, length);
		}
		transfers.recordWrite(writeHandle, writeOffset, length);
	}

	@Inject(method = "writeToBuffer", at = @At("HEAD"), cancellable = true)
	private void ephemera$syncBeforeWriteBuffer(GpuBufferSlice slice, ByteBuffer data, CallbackInfo ci) {
		VulkanGpuBuffer dst = slice != null && slice.buffer() instanceof VulkanGpuBuffer vk ? vk : null;
		long length = data != null ? data.remaining() : slice != null ? slice.length() : TransferRangeTracker.WHOLE;
		if (VulkanModernCapabilities.modernSyncActive() && dst != null && data != null && length == 0L && slice.length() >= 0L) {
			// VUID-VkBufferCopy-size-01988 forbids size == 0 in vkCmdCopyBuffer; a zero-byte write is a no-op
			// and must not unnecessarily close a lazily suspended dynamic render pass.
			ci.cancel();
			return;
		}
		ephemera$finishSuspendedPass();
		if (!VulkanModernCapabilities.modernSyncActive()) {
			return;
		}
		long dstHandle = dst != null ? dst.vkBuffer() : 0L;
		long dstOffset = slice != null ? slice.offset() : 0L;
		ephemera$syncBeforeTransfer(-1L, 0L, dstHandle, dstOffset, length, false);
		if (dst != null && data != null && length > 0L) {
			long scratch = ephemera$scratch();
			if (scratch != 0L) {
				long[] stagedAt = ephemera$stagedAt;
				long srcHandle;
				long srcOffset;
				if ((Object) transientMemory instanceof VulkanTransientMemoryFastAccess fast
					&& fast.ephemera$stageForCopy(data, 1L, stagedAt)) {
					srcHandle = stagedAt[0];
					srcOffset = stagedAt[1];
				} else {
					GpuBufferSlice staged = ((Object) transientMemory instanceof VulkanTransientMemoryFastAccess fast)
						? fast.ephemera$uploadStagingSingle(data, 1L, 16)
						: transientMemory.uploadStaging(data, 1L, 16);
					srcHandle = ((VulkanGpuBuffer) staged.buffer()).vkBuffer();
					srcOffset = staged.offset();
				}
				long copy = scratch + EPHEMERA$COPY_OFFSET;
				MemoryUtil.memPutLong(copy + VkBufferCopy.SRCOFFSET, srcOffset);
				MemoryUtil.memPutLong(copy + VkBufferCopy.DSTOFFSET, dstOffset);
				MemoryUtil.memPutLong(copy + VkBufferCopy.SIZE, length);
				VK12.nvkCmdCopyBuffer(commandBuffer(), srcHandle, dstHandle, 1, copy);
				ci.cancel();
			}
		}
	}

	@WrapOperation(
		method = "writeToBuffer",
		at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vulkan/VulkanCommandEncoder;memoryBarrier(Lorg/lwjgl/system/MemoryStack;)V")
	)
	private void ephemera$deferWriteBufferBarrier(VulkanCommandEncoder self, MemoryStack stack, Operation<Void> original) {
		// The write's range was recorded at HEAD; the barrier is emitted on the next hazard or pass.
		if (!VulkanModernCapabilities.modernSyncActive()) {
			original.call(self, stack);
		}
	}

	@Inject(method = "writeToTexture", at = @At("HEAD"))
	private void ephemera$syncBeforeWriteTexture(GpuTexture texture, ByteBuffer data, int mip, int depthOrLayer,
												 int x, int y, int width, int height, CallbackInfo ci) {
		ephemera$finishSuspendedPass();
		ephemera$flushPendingClears(false);
		if (VulkanModernCapabilities.modernSyncActive()) {
			// Whole image: sub-rectangle writes share one layout and are not split by range.
			long handle = texture instanceof VulkanGpuTexture vk ? vk.vkImage() : 0L;
			ephemera$syncBeforeTransfer(-1L, 0L, handle, 0L, TransferRangeTracker.WHOLE, true);
			ephemera$pendingImageTransfer = true;
		}
	}

	@WrapOperation(
		method = "writeToTexture",
		at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vulkan/VulkanCommandEncoder;memoryBarrier(Lorg/lwjgl/system/MemoryStack;)V")
	)
	private void ephemera$deferWriteTextureBarrier(VulkanCommandEncoder self, MemoryStack stack, Operation<Void> original) {
		if (!VulkanModernCapabilities.modernSyncActive()) {
			original.call(self, stack);
		}
	}

	/**
	 * Buffer-to-buffer copy: flushes only when the source overlaps a pending write (RAW) or the
	 * destination overlaps a pending access, so heap compaction / growth copies coalesce.
	 */
	@Inject(method = "copyToBuffer", at = @At("HEAD"), cancellable = true)
	private void ephemera$syncBeforeCopyBuffer(GpuBufferSlice src, GpuBufferSlice dst, CallbackInfo ci) {
		ephemera$finishSuspendedPass();
		if (!VulkanModernCapabilities.modernSyncActive()) {
			return;
		}
		VulkanGpuBuffer vkSrc = src != null && src.buffer() instanceof VulkanGpuBuffer vk ? vk : null;
		VulkanGpuBuffer vkDst = dst != null && dst.buffer() instanceof VulkanGpuBuffer vk ? vk : null;
		long srcHandle = vkSrc != null ? vkSrc.vkBuffer() : 0L;
		long dstHandle = vkDst != null ? vkDst.vkBuffer() : 0L;
		long srcOffset = src != null ? src.offset() : 0L;
		long dstOffset = dst != null ? dst.offset() : 0L;
		long length = src != null ? src.length() : TransferRangeTracker.WHOLE;
		if (vkSrc != null && vkDst != null && length == 0L) {
			ci.cancel();
			return;
		}
		ephemera$syncBeforeTransfer(srcHandle, srcOffset, dstHandle, dstOffset, length, false);
		if (vkSrc != null && vkDst != null && length > 0L) {
			long scratch = ephemera$scratch();
			if (scratch != 0L) {
				long copy = scratch + EPHEMERA$COPY_OFFSET;
				MemoryUtil.memPutLong(copy + VkBufferCopy.SRCOFFSET, srcOffset);
				MemoryUtil.memPutLong(copy + VkBufferCopy.DSTOFFSET, dstOffset);
				MemoryUtil.memPutLong(copy + VkBufferCopy.SIZE, length);
				VK12.nvkCmdCopyBuffer(commandBuffer(), srcHandle, dstHandle, 1, copy);
				ci.cancel();
			}
		}
	}

	@WrapOperation(
		method = "copyToBuffer",
		at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vulkan/VulkanCommandEncoder;memoryBarrier(Lorg/lwjgl/system/MemoryStack;)V")
	)
	private void ephemera$deferCopyBufferBarrier(VulkanCommandEncoder self, MemoryStack stack, Operation<Void> original) {
		// Both ranges were recorded at HEAD; the barrier is emitted on the next hazard or pass.
		if (!VulkanModernCapabilities.modernSyncActive()) {
			original.call(self, stack);
		}
	}

	// --- Texture copies & clears: coalesce full-target clears into next render pass loadOp=CLEAR ---

	@Inject(method = "clearColorTexture", at = @At("HEAD"), cancellable = true)
	private void ephemera$deferFullColorClear(GpuTexture texture, org.joml.Vector4fc color, CallbackInfo ci) {
		ephemera$finishSuspendedPass();
		if (ephemera$canDeferFullClear(texture) && currentRenderPass == null && color != null) {
			if (ephemera$pendingClearColorTex != null && ephemera$pendingClearColorTex != texture) {
				ephemera$flushPendingClears(false);
			}
			ephemera$pendingClearColorTex = texture;
			ephemera$pendingClearR = color.x();
			ephemera$pendingClearG = color.y();
			ephemera$pendingClearB = color.z();
			ephemera$pendingClearA = color.w();
			ci.cancel();
			return;
		}
		ephemera$flushPendingClears(false);
		if (VulkanModernCapabilities.modernSyncActive()) {
			ephemera$flushBarriers();
		}
	}

	@Inject(method = "clearDepthTexture", at = @At("HEAD"), cancellable = true)
	private void ephemera$deferFullDepthClear(GpuTexture texture, double depth, CallbackInfo ci) {
		if (ephemera$canDeferFullClear(texture) && currentRenderPass == null) {
			// Keep a compatible suspended pass open so the next matching pass can clear depth
			// in-place via vkCmdClearAttachments instead of ending and reopening dynamic rendering.
			boolean keepSuspended = EPHEMERA$IN_PASS_DEPTH_CLEAR
				&& ephemera$suspendedPass != null
				&& ephemera$pendingClearColorTex == null
				&& (ephemera$pendingClearDepthTex == null || ephemera$pendingClearDepthTex == texture)
				&& ephemera$suspendedDepthView != null
				&& ephemera$suspendedDepthView.texture() == texture
				&& ephemera$isFullTextureArea(ephemera$suspendedDepthView, ephemera$suspendedRenderArea);
			if (!keepSuspended) {
				ephemera$finishSuspendedPass();
			}
			if (ephemera$pendingClearDepthTex != null && ephemera$pendingClearDepthTex != texture) {
				ephemera$flushPendingClears(false);
			}
			ephemera$pendingClearDepthTex = texture;
			ephemera$pendingClearDepth = depth;
			ci.cancel();
			return;
		}
		ephemera$finishSuspendedPass();
		ephemera$flushPendingClears(false);
		if (VulkanModernCapabilities.modernSyncActive()) {
			ephemera$flushBarriers();
		}
	}

	@Inject(
		method = "clearColorAndDepthTextures(Lcom/mojang/blaze3d/textures/GpuTexture;Lorg/joml/Vector4fc;Lcom/mojang/blaze3d/textures/GpuTexture;D)V",
		at = @At("HEAD"),
		cancellable = true
	)
	private void ephemera$deferFullColorAndDepthClear(GpuTexture colorTex, org.joml.Vector4fc color,
													  GpuTexture depthTex, double depth, CallbackInfo ci) {
		ephemera$finishSuspendedPass();
		if (ephemera$canDeferFullClear(colorTex) && ephemera$canDeferFullClear(depthTex)
			&& currentRenderPass == null && color != null) {
			if ((ephemera$pendingClearColorTex != null && ephemera$pendingClearColorTex != colorTex)
				|| (ephemera$pendingClearDepthTex != null && ephemera$pendingClearDepthTex != depthTex)) {
				ephemera$flushPendingClears(false);
			}
			ephemera$pendingClearColorTex = colorTex;
			ephemera$pendingClearR = color.x();
			ephemera$pendingClearG = color.y();
			ephemera$pendingClearB = color.z();
			ephemera$pendingClearA = color.w();
			ephemera$pendingClearDepthTex = depthTex;
			ephemera$pendingClearDepth = depth;
			ci.cancel();
			return;
		}
		ephemera$flushPendingClears(false);
		if (VulkanModernCapabilities.modernSyncActive()) {
			ephemera$flushBarriers();
		}
	}

	@Inject(
		method = {"copyBufferToTexture", "copyTextureToTexture"},
		at = @At("HEAD")
	)
	private void ephemera$syncBeforeDependentTransfer(CallbackInfo ci) {
		ephemera$finishSuspendedPass();
		ephemera$flushPendingClears(false);
		if (VulkanModernCapabilities.modernSyncActive()) {
			ephemera$flushBarriers();
		}
	}

	@Inject(
		method = {
			"clearColorAndDepthTextures(Lcom/mojang/blaze3d/textures/GpuTexture;Lorg/joml/Vector4fc;Lcom/mojang/blaze3d/textures/GpuTexture;DIIII)V",
			"clearColorAndDepthTextures(Lcom/mojang/blaze3d/textures/GpuTexture;Lorg/joml/Vector4fc;Lcom/mojang/blaze3d/textures/GpuTexture;DIIIII)V"
		},
		at = @At("HEAD"),
		require = 0
	)
	private void ephemera$syncBeforeRectClear(CallbackInfo ci) {
		ephemera$finishSuspendedPass();
		ephemera$flushPendingClears(false);
		if (VulkanModernCapabilities.modernSyncActive()) {
			ephemera$flushBarriers();
		}
	}

	/**
	 * Sub-rectangle {@code clearColorAndDepthTextures} opens a pass on temporary {@code GpuTextureView}s
	 * and closes those views before returning; finish any suspended pass immediately so closed views
	 * are never kept alive inside an open {@code vkCmdBeginRenderingKHR}.
	 */
	@Inject(method = "clearColorAndDepthTextures", at = @At("RETURN"))
	private void ephemera$finishSuspendedAfterRectClear(CallbackInfo ci) {
		ephemera$finishSuspendedPass();
	}

	@WrapOperation(
		method = {"copyBufferToTexture", "copyTextureToTexture",
			"clearColorTexture", "clearDepthTexture",
			"clearColorAndDepthTextures(Lcom/mojang/blaze3d/textures/GpuTexture;Lorg/joml/Vector4fc;Lcom/mojang/blaze3d/textures/GpuTexture;D)V"},
		at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vulkan/VulkanCommandEncoder;memoryBarrier(Lorg/lwjgl/system/MemoryStack;)V")
	)
	private void ephemera$deferDependentTransferBarrier(VulkanCommandEncoder self, MemoryStack stack, Operation<Void> original) {
		if (VulkanModernCapabilities.modernSyncActive()) {
			ephemera$markUntrackedTransfer();
		} else {
			original.call(self, stack);
		}
	}

	// --- GPU-to-CPU readback (screenshots / pixel reads): flush first, then narrow transfer->host barrier ---

	@Inject(
		method = "copyTextureToBuffer(Lcom/mojang/blaze3d/textures/GpuTexture;Lcom/mojang/blaze3d/buffers/GpuBuffer;JLjava/lang/Runnable;IIIII)V",
		at = @At("HEAD")
	)
	private void ephemera$syncBeforeReadback(CallbackInfo ci) {
		ephemera$finishSuspendedPass();
		ephemera$flushPendingClears(false);
		if (VulkanModernCapabilities.modernSyncActive()) {
			ephemera$flushBarriers();
		}
	}

	@WrapOperation(
		method = "copyTextureToBuffer(Lcom/mojang/blaze3d/textures/GpuTexture;Lcom/mojang/blaze3d/buffers/GpuBuffer;JLjava/lang/Runnable;IIIII)V",
		at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vulkan/VulkanCommandEncoder;memoryBarrier(Lorg/lwjgl/system/MemoryStack;)V")
	)
	private void ephemera$narrowReadbackBarrier(VulkanCommandEncoder self, MemoryStack stack, Operation<Void> original) {
		if (VulkanModernCapabilities.modernSyncActive()) {
			ephemera$emitBarrier(commandBuffer(), EPHEMERA$STAGE_TRANSFER, EPHEMERA$ACCESS_TRANSFER_WRITE,
				KHRSynchronization2.VK_PIPELINE_STAGE_2_HOST_BIT_KHR | EPHEMERA$STAGE_TRANSFER | EPHEMERA$STAGE_ALL_GRAPHICS,
				KHRSynchronization2.VK_ACCESS_2_HOST_READ_BIT_KHR | EPHEMERA$ACCESS_ALL_CONSUMERS);
		} else {
			original.call(self, stack);
		}
	}
}
