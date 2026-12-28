package com.ephemera.mixin.client.backend;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.render.AcquireSemaphorePool;
import com.ephemera.core.render.SubmitDepth;
import com.ephemera.core.render.SwapchainAcquireQueue;
import com.ephemera.core.pacing.CapturePacingPolicy;
import com.ephemera.core.pacing.LatestReadyOverlap;
import com.ephemera.platform.BorderlessFlipWindow;
import com.ephemera.platform.Win32DisplayRuntime;
import com.ephemera.render.backend.VulkanAsyncPresenter;
import com.ephemera.render.backend.VulkanDxgiAsyncPresenter;
import com.ephemera.render.backend.VulkanEncoderBridge;
import com.ephemera.render.backend.VulkanLowLatencyRuntime;
import com.ephemera.render.pacing.CaptureOptimizationService;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.ephemera.render.pacing.FrameStallDiagnostics;
import com.ephemera.render.backend.VulkanDiagTracker;
import com.ephemera.render.backend.VulkanMailboxMonitor;
import com.ephemera.render.backend.VulkanModernCapabilities;
import com.ephemera.render.backend.VulkanNativeLowLatency;
import com.ephemera.render.backend.VulkanQueueWait;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.systems.CommandEncoderBackend;
import com.mojang.blaze3d.systems.GpuSurface;
import com.mojang.blaze3d.systems.SurfaceException;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vulkan.VulkanCommandEncoder;
import com.mojang.blaze3d.vulkan.VulkanDevice;
import com.mojang.blaze3d.vulkan.VulkanGpuSurface;
import com.mojang.blaze3d.vulkan.VulkanGpuTexture;
import com.mojang.blaze3d.vulkan.VulkanQueue;
import com.mojang.blaze3d.vulkan.VulkanUtils;
import com.mojang.blaze3d.vulkan.checkpoints.CheckpointExtension;
import it.unimi.dsi.fastutil.longs.LongList;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.List;
import java.util.Set;
import java.util.function.IntConsumer;
import net.minecraft.client.Minecraft;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.EXTFullScreenExclusive;
import org.lwjgl.vulkan.KHRPresentModeFifoLatestReady;
import org.lwjgl.vulkan.KHRSurface;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkAllocationCallbacks;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkImageBlit;
import org.lwjgl.vulkan.VkImageMemoryBarrier2;
import org.lwjgl.vulkan.VkMemoryBarrier2;
import org.lwjgl.vulkan.VkPresentIdKHR;
import org.lwjgl.vulkan.VkPresentInfoKHR;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkSemaphoreSubmitInfo;
import org.lwjgl.vulkan.VkSubmitInfo2;
import org.lwjgl.vulkan.VkSurfaceCapabilitiesKHR;
import org.lwjgl.vulkan.VkSurfaceFullScreenExclusiveInfoEXT;
import org.lwjgl.vulkan.VkSwapchainCreateInfoKHR;
import org.lwjgl.vulkan.VkSwapchainLatencyCreateInfoNV;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Modernizes Vulkan swapchain presentation and blit synchronization:
 * <ul>
 *   <li>Overlaps blocking Windows/WDDM {@code vkQueuePresentKHR} + next-frame
 *       {@code vkAcquireNextImageKHR} (~290 us/frame on RX 9070 XT) with next-frame CPU rendering
 *       on a dedicated {@link VulkanAsyncPresenter} worker thread when VSync is off
 *       ({@code IMMEDIATE} / {@code MAILBOX}), while preserving strict Vulkan external
 *       synchronization.</li>
 *   <li>Waits on {@code acquireSemaphore} at {@code VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR}
 *       instead of {@code ALL_COMMANDS}.</li>
 *   <li>Transitions swapchain image to {@code PRESENT_SRC_KHR} with {@code dstStageMask = NONE}
 *       and replaces the trailing global cache-flushing barrier with a pure execution dependency
 *       ({@code TRANSFER -> COLOR_ATTACHMENT_OUTPUT | TRANSFER}, access masks 0).</li>
 * </ul>
 */
@Mixin(VulkanGpuSurface.class)
abstract class VulkanGpuSurfaceMixin {
	@Shadow @Final private VulkanDevice device;
	@Shadow @Final private VkQueue presentQueue;
	@Shadow private long swapchain;
	@Shadow private int swapchainWidth;
	@Shadow private int swapchainHeight;
	@Shadow @Final private LongList swapchainImages;
	@Shadow @Final private long[] acquireSemaphores;
	@Shadow private int currentAcquireSemaphore;
	@Shadow private long[] presentSemaphores;
	@Shadow private int currentImageIndex;
	@Shadow private SurfaceException eatenException;
	@Shadow private boolean swapchainSuboptimal;
	@Shadow private boolean swapchainOutOfDate;
	@Shadow @Final private long surface;
	@Shadow @Final private Set<GpuSurface.PresentMode> supportedPresentModes;
	@Shadow public abstract void acquireNextTexture() throws SurfaceException;

	@Unique private static final long EPHEMERA$ACQUIRE_BLOCK_THRESHOLD_NS = 150_000L;
	@Unique private static final long EPHEMERA$SUBOPTIMAL_COOLDOWN_NS = 2_000_000_000L;
	@Unique private static final boolean EPHEMERA$BLIT_WAIT_STAGE =
		!"false".equals(System.getProperty("ephemera.vulkan.blitWaitStage"));
	@Unique private static final int EPHEMERA$DEEP_ACQUIRE_DEPTH =
		Math.max(2, Math.min(3, Integer.getInteger("ephemera.vulkan.deepAcquireDepth", 3)));

	@Unique private long ephemera$t0;
	@Unique private long ephemera$acquireStartNs;
	@Unique private long ephemera$presentStartNs;
	@Unique private boolean ephemera$uncappedMode;
	@Unique private final LatestReadyOverlap ephemera$overlap = new LatestReadyOverlap();
	@Unique private VulkanMailboxMonitor ephemera$mailboxMonitor;
	/** Which acquire semaphores are free; sized lazily to {@code acquireSemaphores}. */
	@Unique private AcquireSemaphorePool ephemera$semaphores;
	/** Acquired images no blit will consume: their semaphores are waited on at the next drain. */
	@Unique private VulkanQueueWait.AcquireDrainBuffer ephemera$acquireDrain;
	@Unique private final IntConsumer ephemera$drainSink = this::ephemera$queueDrain;
	/** Encoder of the latest blit, for submit indices. */
	@Unique private VulkanEncoderBridge ephemera$encoder;
	/** Second present-capable queue chosen while creating the swapchain, or null. */
	@Unique private VkQueue ephemera$plannedDualQueue;
	@Unique private IntBuffer ephemera$sharedFamilies;
	@Unique private boolean ephemera$deferredAcquire;
	@Unique private boolean ephemera$skipPresent;
	@Unique private int ephemera$lastSurfaceMinImages;
	@Unique private int ephemera$lastSurfaceMaxImages;
	@Unique private int ephemera$lastVanillaRequestedImages;
	@Unique private int ephemera$lastRequestedImageCount;
	@Unique private boolean ephemera$requestedUncapped;
	@Unique private boolean ephemera$lastCaptureActive;
	@Unique private long ephemera$lastSuboptimalReconfigNs;
	@Unique private boolean ephemera$surfaceSupportsFifoLatestReady;
	@Unique private boolean ephemera$effectiveFifoLatestReady;
	// Persistent off-heap scratch block for zero-alloc in-place swapchain blit (no transient CB or MemoryStack).
	@Unique private long ephemera$blitScratch;
	@Unique private long ephemera$blitDepInAddr;
	@Unique private long ephemera$blitRegionAddr;
	@Unique private long ephemera$blitDepOutAddr;
	@Unique private VkImageMemoryBarrier2 ephemera$blitBarrierIn;
	@Unique private VkImageMemoryBarrier2 ephemera$blitBarrierOut;
	@Unique private VkImageBlit ephemera$blitRegion;
	@Unique private int ephemera$lastBlitW = -1;
	@Unique private int ephemera$lastBlitH = -1;
	@Unique private int ephemera$lastBlitMip = -1;
	@Unique private boolean ephemera$blitDiagRecorded;
	// Windows Vulkan -> DXGI Flip-Model async presentation state + off-heap external-release scratch.
	@Unique private boolean ephemera$dxgiActiveThisFrame;
	// Prepare/commit can retire the core before we consume earlier WSI acquires.
	@Unique private boolean ephemera$dxgiHandoffPending;
	@Unique private boolean ephemera$dxgiBlitRecorded;
	@Unique private boolean ephemera$forceNativeAcquire;
	@Unique private int ephemera$dxgiMismatchStreak;
	@Unique private int ephemera$dxgiSlot = -1;
	@Unique private long ephemera$dxgiTimelineSem;
	@Unique private long ephemera$dxgiSubmitIndex;
	@Unique private long ephemera$dxBlitScratch;
	@Unique private long ephemera$dxBlitDepInAddr;
	@Unique private long ephemera$dxBlitDepOutAddr;
	@Unique private VkImageMemoryBarrier2 ephemera$dxBlitBarrierIn;
	@Unique private VkImageMemoryBarrier2 ephemera$dxBlitBarrierOut;
	@Unique private int ephemera$dxBlitQueueFamily = -1;

	/**
	 * Vanilla's {@code convertPresentModes} ignores non-core present modes such as
	 * {@code VK_PRESENT_MODE_FIFO_LATEST_READY_KHR} (1000361000). Detect it directly from the raw
	 * Vulkan surface mode list so modern AMD/NVIDIA drivers can use tear-free latest-ready scanout.
	 */
	@Inject(method = "convertPresentModes", at = @At("HEAD"))
	private void ephemera$detectFifoLatestReadyMode(IntBuffer modes, CallbackInfoReturnable<Set<GpuSurface.PresentMode>> cir) {
		boolean found = false;
		if (modes != null) {
			for (int i = modes.position(); i < modes.limit(); i++) {
				if (modes.get(i) == KHRPresentModeFifoLatestReady.VK_PRESENT_MODE_FIFO_LATEST_READY_KHR) {
					found = true;
					break;
				}
			}
		}
		ephemera$surfaceSupportsFifoLatestReady = found;
	}

	// Three submitted frames, two images acquired ahead and one being acquired. AcquireSemaphorePool
	// only hands out semaphores whose last wait has completed. Kept across resize.
	@ModifyConstant(method = "<init>", constant = @Constant(intValue = 2, ordinal = 0))
	private int ephemera$expandAcquireSemaphoreRing(int vanillaCount) {
		return 8;
	}

	@Unique
	private AcquireSemaphorePool ephemera$semaphores() {
		AcquireSemaphorePool pool = ephemera$semaphores;
		if (pool == null || pool.size() != acquireSemaphores.length) {
			pool = new AcquireSemaphorePool(acquireSemaphores.length);
			ephemera$semaphores = pool;
		}
		return pool;
	}

	@Unique
	private long ephemera$completedSubmit(boolean poll) {
		VulkanEncoderBridge encoder = ephemera$encoder;
		if (encoder == null) {
			return Long.MIN_VALUE;
		}
		return poll ? encoder.ephemera$pollCompletedSubmitIndex() : encoder.ephemera$completedSubmitIndex();
	}

	@Unique
	private VulkanQueueWait.AcquireDrainBuffer ephemera$acquireDrainBuffer() {
		VulkanQueueWait.AcquireDrainBuffer buf = ephemera$acquireDrain;
		if (buf == null) {
			buf = new VulkanQueueWait.AcquireDrainBuffer();
			ephemera$acquireDrain = buf;
		}
		return buf;
	}

	@Unique
	private void ephemera$queueDrain(int semaphoreIndex) {
		ephemera$acquireDrainBuffer().record(semaphoreIndex);
	}

	/** Pre-acquiring extra images needs matching spare images beyond the surface minimum. */
	@Unique
	private int ephemera$deepAcquireDepth() {
		if (!ephemera$deepAcquire()) {
			return 1;
		}
		if (EPHEMERA$DEEP_ACQUIRE_DEPTH >= 3
			&& !ephemera$effectiveFifoLatestReady
			&& ephemera$lastSurfaceMinImages > 0
			&& Math.min(ephemera$lastRequestedImageCount, swapchainImages.size()) - ephemera$lastSurfaceMinImages >= 3) {
			return 3;
		}
		return 2;
	}

	/** Pre-acquiring a second image needs one more than the surface's minimum spare images. */
	@Unique
	private boolean ephemera$deepAcquire() {
		EphemeraConfig cfg = EphemeraCommon.config();
		return SubmitDepth.ALLOWED && cfg.backendVulkanThroughputQueue
			&& cfg.backendVulkanLowLatency != EphemeraConfig.VulkanLowLatencyMode.ULTRA
			&& EphemeraPacerRuntime.isUncappedThroughputFrame()
			&& SubmitDepth.supportsDeepAcquire(ephemera$effectiveFifoLatestReady, ephemera$lastSurfaceMinImages,
				Math.min(ephemera$lastRequestedImageCount, swapchainImages.size()));
	}

	/**
	 * Drains both presenter lanes and every pre-acquired image no blit will consume, then points
	 * vanilla's acquire cursor at a semaphore nothing waits on. Uses {@link VulkanQueueWait} for
	 * bounded, result-checked fence waits with independent deferred fence ownership. Returns the
	 * number of drained stale acquires ({@code >= 0}), or {@code -1} if a bounded queue wait fails
	 * or times out (leaving the semaphore pool conservatively un-idled until completion is proven).
	 */
	@Unique
	private int ephemera$drainAcquire(long timeoutNs) {
		VulkanAsyncPresenter.setDeepPipeline(false);
		AcquireSemaphorePool pool = ephemera$semaphores();
		VulkanQueueWait.AcquireDrainBuffer drainBuf = ephemera$acquireDrainBuffer();
		VulkanAsyncPresenter.drainAcquires(ephemera$drainSink, sem -> pool.acquired(sem, false));
		int count = drainBuf.drain(device.vkDevice(), device.graphicsQueue().vkQueue(), acquireSemaphores, timeoutNs, pool);
		if (count < 0) {
			ephemera$deferredAcquire = false;
			return -1;
		}
		int free = pool.nextFree(ephemera$completedSubmit(false));
		if (free < 0) {
			free = pool.nextFree(ephemera$completedSubmit(true));
		}
		if (free < 0) {
			if (VulkanAsyncPresenter.isWorkerTimedOut() || VulkanAsyncPresenter.isGpuDrainTimedOut() || !drainBuf.canIdlePool()) {
				ephemera$deferredAcquire = false;
				return -1;
			}
			VulkanQueueWait.Result res = VulkanQueueWait.waitQueueBounded(
				device.vkDevice(), device.graphicsQueue().vkQueue(), null,
				timeoutNs, "Vulkan acquire semaphore pool idle");
			if (res != VulkanQueueWait.Result.OK || !drainBuf.canIdlePool()) {
				ephemera$deferredAcquire = false;
				return -1;
			}
			pool.idle();
			free = 0;
		}
		currentAcquireSemaphore = pool.vanillaCursorFor(free);
		ephemera$deferredAcquire = false;
		return count;
	}

	@WrapMethod(method = "destroySwapchain")
	private void ephemera$wrapDestroySwapchain(Operation<Void> original) {
		boolean ownsBudget = VulkanQueueWait.beginTeardownBudget(VulkanQueueWait.TEARDOWN_WAIT_NS);
		try {
			ephemera$drainAsyncBeforeDestroy();
			original.call();
			ephemera$afterDestroySwapchain();
		} finally {
			VulkanQueueWait.endTeardownBudget(ownsBudget);
		}
	}

	@WrapMethod(method = "close")
	private void ephemera$wrapClose(Operation<Void> original) {
		boolean ownsBudget = VulkanQueueWait.beginTeardownBudget(VulkanQueueWait.TEARDOWN_WAIT_NS);
		try {
			ephemera$drainAsyncBeforeDestroy();
			original.call();
			ephemera$releaseNativeLowLatency();
		} finally {
			VulkanQueueWait.endTeardownBudget(ownsBudget);
		}
	}

	@Unique
	private void ephemera$drainAsyncBeforeDestroy() {
		ephemera$mailboxMonitor = null;
		ephemera$dxgiActiveThisFrame = false;
		ephemera$dxgiBlitRecorded = false;
		ephemera$dxgiSlot = -1;
		Throwable failure = null;
		try {
			VulkanDxgiAsyncPresenter.hideAndDrain();
		} catch (Throwable t) {
			failure = t;
		}
		try {
			if (ephemera$drainAcquire(VulkanQueueWait.TEARDOWN_WAIT_NS) < 0) {
				throw new IllegalStateException("Timed out draining Vulkan acquire semaphores before swapchain teardown");
			}
		} catch (Throwable t) {
			if (failure == null) failure = t;
			else failure.addSuppressed(t);
		}
		try {
			VulkanAsyncPresenter.setDualQueue(null);
		} catch (Throwable t) {
			if (failure == null) failure = t;
			else failure.addSuppressed(t);
		} finally {
			ephemera$dxgiMismatchStreak = 0;
			ephemera$skipPresent = false;
			ephemera$lastRequestedImageCount = 0;
			ephemera$overlap.reset();
			ephemera$uncappedMode = false;
			ephemera$effectiveFifoLatestReady = false;
			VulkanModernCapabilities.setPresentMode(VulkanModernCapabilities.PresentMode.UNKNOWN);
			VulkanAsyncPresenter.setSurfaceActive(false, false);
			VulkanNativeLowLatency.onSwapchainDestroyed();
		}
		if (failure != null) {
			if (failure instanceof RuntimeException re) throw re;
			if (failure instanceof Error e) throw e;
			throw new IllegalStateException("Failed to drain async Vulkan surface state before destroy", failure);
		}
	}

	@Unique
	private void ephemera$afterDestroySwapchain() {
		VulkanQueueWait.reapPendingFences();
		if (ephemera$acquireDrainBuffer().canIdlePool()) {
			ephemera$semaphores().idle();
		}
	}

	@Unique
	private void ephemera$releaseNativeLowLatency() {
		VulkanDxgiAsyncPresenter.destroy();
		VulkanNativeLowLatency.onSurfaceClosed();
		long dxScratch = ephemera$dxBlitScratch;
		if (dxScratch != 0L) {
			ephemera$dxBlitScratch = 0L;
			ephemera$dxBlitDepInAddr = 0L;
			ephemera$dxBlitDepOutAddr = 0L;
			ephemera$dxBlitBarrierIn = null;
			ephemera$dxBlitBarrierOut = null;
			ephemera$dxBlitQueueFamily = -1;
			MemoryUtil.nmemFree(dxScratch);
		}
		long scratch = ephemera$blitScratch;
		if (scratch != 0L) {
			ephemera$blitScratch = 0L;
			ephemera$blitDepInAddr = 0L;
			ephemera$blitRegionAddr = 0L;
			ephemera$blitDepOutAddr = 0L;
			ephemera$blitBarrierIn = null;
			ephemera$blitBarrierOut = null;
			ephemera$blitRegion = null;
			ephemera$lastBlitW = -1;
			ephemera$lastBlitH = -1;
			ephemera$lastBlitMip = -1;
			MemoryUtil.nmemFree(scratch);
		}
		IntBuffer families = ephemera$sharedFamilies;
		if (families != null) {
			ephemera$sharedFamilies = null;
			MemoryUtil.memFree(families);
		}
		ephemera$encoder = null;
	}

	@Unique
	private boolean ephemera$ensureBlitScratch() {
		if (ephemera$blitScratch != 0L) {
			return true;
		}
		int offBarrierIn = 0;
		int offDepIn = (offBarrierIn + VkImageMemoryBarrier2.SIZEOF + 7) & ~7;
		int offBlit = (offDepIn + VkDependencyInfo.SIZEOF + 7) & ~7;
		int offBarrierOut = (offBlit + VkImageBlit.SIZEOF + 7) & ~7;
		int offMemBarrierOut = (offBarrierOut + VkImageMemoryBarrier2.SIZEOF + 7) & ~7;
		int offDepOut = (offMemBarrierOut + VkMemoryBarrier2.SIZEOF + 7) & ~7;
		int totalSize = (offDepOut + VkDependencyInfo.SIZEOF + 15) & ~15;

		long mem = MemoryUtil.nmemCalloc(1L, totalSize);
		if (mem == 0L) {
			return false;
		}
		long blitStage = EPHEMERA$BLIT_WAIT_STAGE
			? KHRSynchronization2.VK_PIPELINE_STAGE_2_BLIT_BIT_KHR
			: KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR;
		VkImageMemoryBarrier2 bIn = VkImageMemoryBarrier2.create(mem + offBarrierIn)
			.sType$Default()
			.srcStageMask(blitStage)
			.srcAccessMask(0L)
			.dstStageMask(blitStage)
			.dstAccessMask(KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR)
			.oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED)
			.newLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
			.srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
			.dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED);
		bIn.subresourceRange()
			.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
			.baseMipLevel(0)
			.levelCount(1)
			.baseArrayLayer(0)
			.layerCount(1);

		long depInAddr = mem + offDepIn;
		VkDependencyInfo.create(depInAddr)
			.sType$Default()
			.pImageMemoryBarriers(VkImageMemoryBarrier2.create(mem + offBarrierIn, 1));

		long regionAddr = mem + offBlit;
		VkImageBlit region = VkImageBlit.create(regionAddr);
		region.srcSubresource()
			.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
			.mipLevel(0)
			.baseArrayLayer(0)
			.layerCount(1);
		region.dstSubresource()
			.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
			.mipLevel(0)
			.baseArrayLayer(0)
			.layerCount(1);
		region.srcOffsets(0).set(0, 0, 0);
		region.srcOffsets(1).set(0, 0, 1);
		region.dstOffsets(0).set(0, 0, 0);
		region.dstOffsets(1).set(0, 0, 1);

		VkImageMemoryBarrier2 bOut = VkImageMemoryBarrier2.create(mem + offBarrierOut)
			.sType$Default()
			.srcStageMask(blitStage)
			.srcAccessMask(KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR)
			// Chain the PRESENT_SRC layout transition into the subsequent present-semaphore signal.
			.dstStageMask(blitStage)
			.dstAccessMask(0L)
			.oldLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
			.newLayout(KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR)
			.srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
			.dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED);
		bOut.subresourceRange()
			.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
			.baseMipLevel(0)
			.levelCount(1)
			.baseArrayLayer(0)
			.layerCount(1);

		VkMemoryBarrier2.create(mem + offMemBarrierOut)
			.sType$Default()
			.srcStageMask(blitStage)
			.srcAccessMask(0L)
			.dstStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT_KHR
				| KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR)
			.dstAccessMask(0L);

		long depOutAddr = mem + offDepOut;
		VkDependencyInfo.create(depOutAddr)
			.sType$Default()
			.pImageMemoryBarriers(VkImageMemoryBarrier2.create(mem + offBarrierOut, 1))
			.pMemoryBarriers(VkMemoryBarrier2.create(mem + offMemBarrierOut, 1));

		ephemera$blitScratch = mem;
		ephemera$blitDepInAddr = depInAddr;
		ephemera$blitRegionAddr = regionAddr;
		ephemera$blitDepOutAddr = depOutAddr;
		ephemera$blitBarrierIn = bIn;
		ephemera$blitBarrierOut = bOut;
		ephemera$blitRegion = region;
		ephemera$lastBlitW = -1;
		ephemera$lastBlitH = -1;
		ephemera$lastBlitMip = -1;
		return true;
	}

	@Unique
	private boolean ephemera$ensureDxBlitScratch(int graphicsQueueFamily) {
		if (ephemera$dxBlitScratch != 0L && ephemera$dxBlitQueueFamily == graphicsQueueFamily) {
			return true;
		}
		if (ephemera$dxBlitScratch != 0L) {
			MemoryUtil.nmemFree(ephemera$dxBlitScratch);
			ephemera$dxBlitScratch = 0L;
		}
		int offBarrierIn = 0;
		int offDepIn = (offBarrierIn + VkImageMemoryBarrier2.SIZEOF + 7) & ~7;
		int offBarrierOut = (offDepIn + VkDependencyInfo.SIZEOF + 7) & ~7;
		int offMemBarrierOut = (offBarrierOut + VkImageMemoryBarrier2.SIZEOF + 7) & ~7;
		int offDepOut = (offMemBarrierOut + VkMemoryBarrier2.SIZEOF + 7) & ~7;
		int totalSize = (offDepOut + VkDependencyInfo.SIZEOF + 15) & ~15;

		long mem = MemoryUtil.nmemCalloc(1L, totalSize);
		if (mem == 0L) {
			return false;
		}
		long blitStage = KHRSynchronization2.VK_PIPELINE_STAGE_2_BLIT_BIT_KHR;
		// Discard previous contents (UNDEFINED -> TRANSFER_DST_OPTIMAL): no EXTERNAL -> graphics acquire needed.
		VkImageMemoryBarrier2 bIn = VkImageMemoryBarrier2.create(mem + offBarrierIn)
			.sType$Default()
			.srcStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_NONE_KHR)
			.srcAccessMask(0L)
			.dstStageMask(blitStage)
			.dstAccessMask(KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR)
			.oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED)
			.newLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
			.srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
			.dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED);
		bIn.subresourceRange()
			.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
			.baseMipLevel(0)
			.levelCount(1)
			.baseArrayLayer(0)
			.layerCount(1);

		long depInAddr = mem + offDepIn;
		VkDependencyInfo.create(depInAddr)
			.sType$Default()
			.pImageMemoryBarriers(VkImageMemoryBarrier2.create(mem + offBarrierIn, 1));

		// Release shared image to VK_QUEUE_FAMILY_EXTERNAL in GENERAL layout; ordered before encoder's ALL_COMMANDS timeline signal.
		VkImageMemoryBarrier2 bOut = VkImageMemoryBarrier2.create(mem + offBarrierOut)
			.sType$Default()
			.srcStageMask(blitStage)
			.srcAccessMask(KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR)
			.dstStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_NONE_KHR)
			.dstAccessMask(0L)
			.oldLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
			.newLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
			.srcQueueFamilyIndex(graphicsQueueFamily)
			.dstQueueFamilyIndex(VK11.VK_QUEUE_FAMILY_EXTERNAL);
		bOut.subresourceRange()
			.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
			.baseMipLevel(0)
			.levelCount(1)
			.baseArrayLayer(0)
			.layerCount(1);

		VkMemoryBarrier2.create(mem + offMemBarrierOut)
			.sType$Default()
			.srcStageMask(blitStage)
			.srcAccessMask(0L)
			.dstStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT_KHR
				| KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR)
			.dstAccessMask(0L);

		long depOutAddr = mem + offDepOut;
		VkDependencyInfo.create(depOutAddr)
			.sType$Default()
			.pImageMemoryBarriers(VkImageMemoryBarrier2.create(mem + offBarrierOut, 1))
			.pMemoryBarriers(VkMemoryBarrier2.create(mem + offMemBarrierOut, 1));

		ephemera$dxBlitScratch = mem;
		ephemera$dxBlitDepInAddr = depInAddr;
		ephemera$dxBlitDepOutAddr = depOutAddr;
		ephemera$dxBlitBarrierIn = bIn;
		ephemera$dxBlitBarrierOut = bOut;
		ephemera$dxBlitQueueFamily = graphicsQueueFamily;
		return true;
	}

	@Unique
	private boolean ephemera$canUseDxgiPresent() {
		boolean nativeRequired = ephemera$forceNativeAcquire
			|| !VulkanDxgiAsyncPresenter.isEnabled()
			|| !ephemera$uncappedMode
			|| ephemera$effectiveFifoLatestReady
			|| eatenException != null
			|| swapchainOutOfDate
			|| swapchainSuboptimal
			|| swapchain == 0L
			|| ephemera$isExclusiveFullscreen()
			|| CaptureOptimizationService.isCaptureActive()
			|| (VulkanNativeLowLatency.blocksDxgi()
				&& EphemeraCommon.config().backendVulkanLowLatency != EphemeraConfig.VulkanLowLatencyMode.OFF)
			|| EphemeraCommon.config().backendVulkanLowLatency == EphemeraConfig.VulkanLowLatencyMode.ULTRA;
		if (nativeRequired) {
			return false;
		}
		Minecraft mc = Minecraft.getInstance();
		if (VulkanDxgiAsyncPresenter.ownsCurrentFrame()) {
			return EphemeraPacerRuntime.isUncappedThroughputFrame()
				|| EphemeraPacerRuntime.canStayOnDxgiForTransientFrame(mc);
		}
		return EphemeraPacerRuntime.canEnterDxgiFresh(mc);
	}

	/**
	 * Safely relinquishes DXGI window ownership BEFORE any native Vulkan WSI acquire or present:
	 * hides the DXGI child HWND first, drains outstanding DXGI work, and drops any stale
	 * pre-acquired WSI images while scheduling clean swapchain recreation so images are neither
	 * reused stale nor stranded.
	 */
	@Unique
	private void ephemera$handoffDxgiToNativeBeforeWsi(String reason) {
		if (!ephemera$dxgiHandoffPending && !VulkanDxgiAsyncPresenter.needsDrainForNative()) {
			VulkanDxgiAsyncPresenter.checkDevice(device.vkDevice());
			VulkanDxgiAsyncPresenter.noteNativeFrame();
			return;
		}
		long t0 = System.nanoTime();
		VulkanDxgiAsyncPresenter.hideAndDrain();
		VulkanDxgiAsyncPresenter.checkDevice(device.vkDevice());
		ephemera$dxgiHandoffPending = false;
		long drainNs = System.nanoTime() - t0;
		int drainedStale = 0;
		if (VulkanAsyncPresenter.hasPendingAcquire()
			&& !VulkanAsyncPresenter.isWorkerTimedOut()) {
			drainedStale = ephemera$drainAcquire(VulkanQueueWait.LIVE_DRAIN_WAIT_NS);
			VulkanDxgiAsyncPresenter.checkDevice(device.vkDevice());
			if (drainedStale < 0) {
				swapchainSuboptimal = true;
				swapchainOutOfDate = true;
				VulkanAsyncPresenter.setSurfaceActive(false, false);
				if (eatenException == null) {
					eatenException = new SurfaceException("Timed out draining stale Vulkan acquire semaphores during DXGI handoff");
				}
			} else if (drainedStale > 0) {
				swapchainSuboptimal = true;
				Minecraft mc = Minecraft.getInstance();
				if (mc != null) {
					mc.invalidateSurfaceConfiguration();
				}
				if (VulkanAsyncPresenter.shouldInvalidateSwapchainAfterDrain(
					drainedStale, swapchainImages.size(), ephemera$lastSurfaceMinImages)) {
					swapchainOutOfDate = true;
					VulkanAsyncPresenter.setSurfaceActive(false, false);
					if (eatenException == null) {
						eatenException = new SurfaceException("Vulkan swapchain invalidated after DXGI handoff");
					}
				}
			}
		}
		if (drainNs >= 50_000_000L) {
			VulkanModernCapabilities.LOGGER.warn("Slow Vulkan DXGI->WSI handoff ({}): drain={} ms, drainedStaleAcquires={}",
				reason, String.format(java.util.Locale.ROOT, "%.1f", drainNs / 1e6), drainedStale);
		} else if (VulkanDiagTracker.ENABLED) {
			VulkanModernCapabilities.LOGGER.info("Vulkan DXGI->WSI handoff ({}): drain={} us, drainedStaleAcquires={}",
				reason, drainNs / 1000L, drainedStale);
		}
	}

	@Unique
	private String ephemera$dxgiHandoffReason() {
		if (ephemera$forceNativeAcquire) return "blitFallback";
		if (!VulkanDxgiAsyncPresenter.isEnabled()) return "dxgiDisabled";
		if (!ephemera$uncappedMode) return "vsync";
		if (ephemera$effectiveFifoLatestReady) return "fifoLatestReady";
		if (eatenException != null || swapchainOutOfDate || swapchainSuboptimal || swapchain == 0L) return "swapchainReconfig";
		if (ephemera$isExclusiveFullscreen()) return "exclusiveFullscreen";
		if (CaptureOptimizationService.isCaptureActive()) return "capture";
		Minecraft mc = Minecraft.getInstance();
		if (mc != null && com.ephemera.platform.RenderPlatform.isWindowMinimized(mc)) return "minimized";
		if (VulkanNativeLowLatency.blocksDxgi()
			&& EphemeraCommon.config().backendVulkanLowLatency != EphemeraConfig.VulkanLowLatencyMode.OFF) return "nvReflex";
		if (EphemeraCommon.config().backendVulkanLowLatency == EphemeraConfig.VulkanLowLatencyMode.ULTRA) return "ultra";
		if (EphemeraPacerRuntime.isUserGameplayFpsCapActive(mc)) return "userCap";
		if (!VulkanDxgiAsyncPresenter.ownsCurrentFrame()) return "notEnteredFresh";
		return "nonTransientCapped";
	}

	/**
	 * Uncapped present modes in borderless fullscreen or under a capture hook: the compositor or
	 * capture layer also holds the just-presented image, so a fourth image keeps
	 * {@code vkAcquireNextImageKHR} from stalling. FIFO keeps vanilla's count (no added latency).
	 */
	@WrapOperation(method = "configure", at = @At(value = "INVOKE",
		target = "Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;minImageCount(I)Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;"))
	private VkSwapchainCreateInfoKHR ephemera$swapchainHeadroom(VkSwapchainCreateInfoKHR info, int count,
			Operation<VkSwapchainCreateInfoKHR> original, @Local(argsOnly = true) GpuSurface.Configuration config,
			@Local VkSurfaceCapabilitiesKHR caps) {
		GpuSurface.PresentMode mode = config.presentMode();
		boolean uncapped = mode == GpuSurface.PresentMode.IMMEDIATE || mode == GpuSurface.PresentMode.MAILBOX;
		boolean captureActive = CaptureOptimizationService.isCaptureActive();
		int desired = CapturePacingPolicy.preferredVulkanSwapchainImages(caps.minImageCount(),
			caps.maxImageCount(), count, uncapped, Win32DisplayRuntime.isBorderlessActive(), captureActive);
		Integer imgOverride = Integer.getInteger("ephemera.vulkan.swapchainImages");
		if (uncapped && imgOverride != null && imgOverride > 0) {
			int minImg = Math.max(1, caps.minImageCount());
			int maxImg = caps.maxImageCount();
			desired = Math.max(minImg, imgOverride);
			if (maxImg > 0) {
				desired = Math.min(desired, maxImg);
			}
		}
		ephemera$lastSurfaceMinImages = caps.minImageCount();
		ephemera$lastSurfaceMaxImages = caps.maxImageCount();
		ephemera$lastVanillaRequestedImages = count;
		ephemera$requestedUncapped = uncapped;
		ephemera$lastRequestedImageCount = desired;
		ephemera$lastCaptureActive = captureActive;
		return original.call(info, desired);
	}

	/**
	 * Chains {@code VK_FULL_SCREEN_EXCLUSIVE_DISALLOWED_EXT} when creating a non-exclusive swapchain
	 * on Windows so exact-monitor-size borderless windows qualify for Windows DWM Hardware
	 * Independent Flip without ever triggering legacy Fullscreen Exclusive black-screen switches
	 * or capture dropouts on Alt-Tab.
	 */
	@WrapOperation(
		method = "configure",
		at = @At(
			value = "INVOKE",
			target = "Lorg/lwjgl/vulkan/KHRSwapchain;vkCreateSwapchainKHR(Lorg/lwjgl/vulkan/VkDevice;Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;Lorg/lwjgl/vulkan/VkAllocationCallbacks;Ljava/nio/LongBuffer;)I"
		)
	)
	private int ephemera$disallowImplicitFseInBorderless(VkDevice vkDevice,
														 VkSwapchainCreateInfoKHR createInfo,
														 VkAllocationCallbacks allocator,
														 LongBuffer pSwapchain,
														 Operation<Integer> original) {
		boolean optimizeFlip = EphemeraCommon.config().borderlessFlipOptimization;
		boolean exclusive = ephemera$isExclusiveFullscreen();
		boolean disallowFse = Win32DisplayRuntime.IS_WINDOWS
			&& optimizeFlip
			&& !exclusive
			&& VulkanModernCapabilities.get().fullScreenExclusiveEnabled();
		boolean canFifoLatestReady = ephemera$surfaceSupportsFifoLatestReady
			&& VulkanModernCapabilities.get().fifoLatestReadyEnabled();
		int requestedMode = createInfo.presentMode();
		var requested = VulkanModernCapabilities.PresentMode.fromVulkan(requestedMode);
		boolean mailbox = supportedPresentModes.contains(GpuSurface.PresentMode.MAILBOX);
		boolean benchmark = Boolean.getBoolean("ephemera.bench.uncappedPresentation");
		int effectiveMode = VulkanModernCapabilities.useLatestReady(requested, mailbox, canFifoLatestReady,
			EphemeraCommon.config().backendVulkanTearFreeUncapped, benchmark)
			? KHRPresentModeFifoLatestReady.VK_PRESENT_MODE_FIFO_LATEST_READY_KHR : requestedMode;
		var gpu = VulkanModernCapabilities.get();
		boolean monitor = EphemeraCommon.config().backendVulkanMailboxUncapped
			&& requested == VulkanModernCapabilities.PresentMode.MAILBOX && mailbox
			&& VulkanMailboxMonitor.supported(Win32DisplayRuntime.IS_WINDOWS, gpu.vendorId(), gpu.deviceName(),
				exclusive, EphemeraCommon.config().backendVulkanTearFreeUncapped,
				supportedPresentModes.contains(GpuSurface.PresentMode.IMMEDIATE));
		var candidate = monitor ? new VulkanMailboxMonitor() : null;
		if (effectiveMode != requestedMode) {
			createInfo.presentMode(effectiveMode);
		}
		long prevPNext = createInfo.pNext();
		try (MemoryStack stack = MemoryStack.stackPush()) {
			if (disallowFse) {
				VkSurfaceFullScreenExclusiveInfoEXT fseInfo = VkSurfaceFullScreenExclusiveInfoEXT.calloc(stack)
					.sType$Default()
					.pNext(createInfo.pNext())
					.fullScreenExclusive(EXTFullScreenExclusive.VK_FULL_SCREEN_EXCLUSIVE_DISALLOWED_EXT);
				createInfo.pNext(fseInfo.address());
			}
			long baseChain = createInfo.pNext();
			if (candidate != null) candidate.prepare(vkDevice, createInfo, stack, disallowFse, ephemera$lastSurfaceMinImages);
			long withoutLatency = createInfo.pNext();
			boolean latencySwapchain = VulkanNativeLowLatency.wantsLatencySwapchain();
			VkSwapchainLatencyCreateInfoNV latencyInfo = null;
			if (latencySwapchain) {
				// Lets the driver pace this swapchain with NVIDIA Reflex (VK_NV_low_latency2).
				latencyInfo = VkSwapchainLatencyCreateInfoNV.calloc(stack)
					.sType$Default()
					.pNext(withoutLatency)
					.latencyModeEnable(true);
				createInfo.pNext(latencyInfo.address());
			}
			int res = original.call(vkDevice, createInfo, allocator, pSwapchain);
			// A failed creation retires oldSwapchain. Never retry with a retired handle
			// or mask a terminal device/surface failure as an optional feature failure.
			boolean retry = createInfo.oldSwapchain() == 0L && res != VK12.VK_ERROR_DEVICE_LOST
				&& res != KHRSurface.VK_ERROR_SURFACE_LOST_KHR;
			if (res != VK12.VK_SUCCESS && retry && candidate != null && candidate.mode() >= 0) {
				VulkanModernCapabilities.LOGGER.warn("Dynamic presentation unavailable ({}), retrying fixed Mailbox", res);
				candidate.useFixedMode();
				withoutLatency = baseChain;
				createInfo.presentMode(effectiveMode);
				if (latencyInfo != null) latencyInfo.pNext(baseChain);
				else createInfo.pNext(baseChain);
				res = original.call(vkDevice, createInfo, allocator, pSwapchain);
			}
			if (res != VK12.VK_SUCCESS && latencySwapchain && createInfo.oldSwapchain() == 0L
					&& res != VK12.VK_ERROR_DEVICE_LOST && res != KHRSurface.VK_ERROR_SURFACE_LOST_KHR) {
				VulkanNativeLowLatency.disable("latency-enabled swapchain creation returned " + res);
				latencySwapchain = false;
				createInfo.pNext(withoutLatency);
				res = original.call(vkDevice, createInfo, allocator, pSwapchain);
			}
			if (res == VK12.VK_SUCCESS) VulkanNativeLowLatency.onDevice(vkDevice);
			if (res == VK12.VK_SUCCESS && latencySwapchain) {
				VulkanNativeLowLatency.onSwapchainCreated(vkDevice, pSwapchain.get(pSwapchain.position()), createInfo.imageExtent().width(), createInfo.imageExtent().height());
			}
			if (res == VK12.VK_SUCCESS) {
				ephemera$mailboxMonitor = candidate;
				var configuredMode = VulkanModernCapabilities.PresentMode.fromVulkan(effectiveMode);
				ephemera$effectiveFifoLatestReady = configuredMode == VulkanModernCapabilities.PresentMode.FIFO_LATEST_READY;
				boolean immediate = supportedPresentModes.contains(GpuSurface.PresentMode.IMMEDIATE);
				VulkanModernCapabilities.setPresentMode(configuredMode,
					VulkanModernCapabilities.mailboxChoiceApplies(requested, immediate, mailbox),
					immediate && VulkanModernCapabilities.useLatestReady(requested, mailbox, canFifoLatestReady, true, benchmark)
						&& requested == VulkanModernCapabilities.PresentMode.IMMEDIATE);
				EphemeraConfig surfaceCfg = EphemeraCommon.config();
				// Static half of ephemera$deepAcquire(): the per-frame half also needs an uncapped frame.
				boolean deepAcquireReady = SubmitDepth.ALLOWED && surfaceCfg.backendVulkanThroughputQueue
					&& surfaceCfg.backendVulkanLowLatency != EphemeraConfig.VulkanLowLatencyMode.ULTRA
					&& SubmitDepth.supportsDeepAcquire(ephemera$effectiveFifoLatestReady, ephemera$lastSurfaceMinImages, createInfo.minImageCount());
				VulkanModernCapabilities.LOGGER.info(
					"Vulkan swapchain configured: {}x{}, minImages={}, surfaceMin={}, surfaceMax={}, deepAcquire={}, presentMode={}({}), supported={}, fifoLatestReadySurface={}, fseDisallowed={}, nvReflex={}, borderless={}, capture={}",
					createInfo.imageExtent().width(), createInfo.imageExtent().height(),
					createInfo.minImageCount(), ephemera$lastSurfaceMinImages, ephemera$lastSurfaceMaxImages,
					deepAcquireReady, configuredMode, effectiveMode,
					supportedPresentModes, ephemera$surfaceSupportsFifoLatestReady, disallowFse, latencySwapchain,
					Win32DisplayRuntime.isBorderlessActive(), CaptureOptimizationService.isCaptureActive()
				);
			}
			return res;
		} finally {
			createInfo.pNext(prevPNext);
			createInfo.presentMode(requestedMode);
		}
	}

	@Unique
	private static boolean ephemera$isExclusiveFullscreen() {
		if (Win32DisplayRuntime.isBorderlessActive()) {
			return false;
		}
		Minecraft mc = Minecraft.getInstance();
		return mc != null && (Object) mc.getWindow() instanceof BorderlessFlipWindow window
			&& window.ephemera$isExclusiveFullscreen();
	}

	/**
	 * Experimental dual-queue present: a present-capable queue other than the graphics queue lets
	 * presents and acquires run beside submits. Images from another queue family are shared
	 * concurrently so presenting from it needs no ownership transfer.
	 */
	@WrapOperation(method = "configure", at = @At(value = "INVOKE",
		target = "Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;imageSharingMode(I)Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;"))
	private VkSwapchainCreateInfoKHR ephemera$shareWithPresentLane(VkSwapchainCreateInfoKHR info, int mode,
			Operation<VkSwapchainCreateInfoKHR> original, @Local(argsOnly = true) GpuSurface.Configuration config) {
		VkQueue lane = ephemera$findDualQueue(config);
		ephemera$plannedDualQueue = lane;
		if (lane == null) {
			return original.call(info, mode);
		}
		int graphicsFamily = device.graphicsQueue().queueFamilyIndex();
		int laneFamily = device.computeQueue().queueFamilyIndex();
		if (graphicsFamily == laneFamily) {
			return original.call(info, mode);
		}
		IntBuffer families = ephemera$sharedFamilies;
		if (families == null) {
			families = MemoryUtil.memAllocInt(2);
			ephemera$sharedFamilies = families;
		}
		families.put(0, graphicsFamily).put(1, laneFamily);
		return original.call(info, VK10.VK_SHARING_MODE_CONCURRENT).pQueueFamilyIndices(families);
	}

	@Unique
	private VkQueue ephemera$findDualQueue(GpuSurface.Configuration config) {
		EphemeraConfig cfg = EphemeraCommon.config();
		if (!cfg.backendVulkanDualQueuePresent || !VulkanModernCapabilities.modernSyncActive()
			|| cfg.backendVulkanLowLatency == EphemeraConfig.VulkanLowLatencyMode.ULTRA) {
			return null;
		}
		GpuSurface.PresentMode mode = config.presentMode();
		if (mode != GpuSurface.PresentMode.IMMEDIATE && mode != GpuSurface.PresentMode.MAILBOX) {
			return null;
		}
		VulkanQueue lane = device.computeQueue();
		VulkanQueue graphics = device.graphicsQueue();
		if (lane == null || lane.vkQueue() == null || graphics == null
			|| lane.vkQueue().address() == graphics.vkQueue().address()) {
			return null;
		}
		try (MemoryStack stack = MemoryStack.stackPush()) {
			IntBuffer supported = stack.callocInt(1);
			int result = KHRSurface.vkGetPhysicalDeviceSurfaceSupportKHR(
				device.vkDevice().getPhysicalDevice(), lane.queueFamilyIndex(), surface, supported);
			return result == VK10.VK_SUCCESS && supported.get(0) == VK10.VK_TRUE ? lane.vkQueue() : null;
		} catch (Throwable t) {
			return null;
		}
	}

	@Inject(method = "configure", at = @At("RETURN"))
	private void ephemera$noteConfigure(GpuSurface.Configuration config, CallbackInfo ci) {
		GpuSurface.PresentMode mode = config.presentMode();
		// Start Latest Ready synchronously until presents demonstrate an uncapped cadence.
		ephemera$overlap.reset();
		ephemera$lastSuboptimalReconfigNs = System.nanoTime();
		ephemera$uncappedMode = !ephemera$effectiveFifoLatestReady
			&& (mode == GpuSurface.PresentMode.IMMEDIATE || mode == GpuSurface.PresentMode.MAILBOX);
		VulkanAsyncPresenter.setSurfaceActive(ephemera$uncappedMode, swapchain != 0L && !swapchainOutOfDate);
		VkQueue lane = ephemera$plannedDualQueue;
		VkQueue activeDual = ephemera$uncappedMode && !ephemera$effectiveFifoLatestReady ? lane : null;
		if (activeDual != null) {
			VulkanAsyncPresenter.awaitIdle();
			com.ephemera.render.backend.VulkanAntiLag.disengageSync();
		}
		VulkanAsyncPresenter.setDualQueue(activeDual);
		if (lane != null && VulkanAsyncPresenter.isDualQueueActive()) {
			VulkanModernCapabilities.LOGGER.info("Vulkan dual-queue present active on queue family {}", device.computeQueue().queueFamilyIndex());
		}
		VulkanLowLatencyRuntime.reset();
		EphemeraPacerRuntime.onSurfaceConfigured();
		if (VulkanDiagTracker.ENABLED) {
			VulkanDiagTracker.notePresentMode(VulkanModernCapabilities.presentMode().name(), swapchainImages.size(),
				"requested=" + mode + ", supported=" + supportedPresentModes);
		}
	}

	@Inject(method = "acquireNextTexture", at = @At("HEAD"), cancellable = true)
	private void ephemera$deferAcquireWhenAsyncPresentActive(CallbackInfo ci) {
		VulkanDxgiAsyncPresenter.checkDevice(device.vkDevice());
		long startNs = System.nanoTime();
		ephemera$acquireStartNs = startNs;
		if (VulkanDiagTracker.ENABLED) ephemera$t0 = startNs;
		ephemera$skipPresent = false;
		ephemera$dxgiActiveThisFrame = false;
		ephemera$dxgiBlitRecorded = false;
		ephemera$dxgiSlot = -1;
		boolean captureNow = CaptureOptimizationService.isCaptureActive();
		if (ephemera$mailboxMonitor != null) {
			ephemera$mailboxMonitor.observe(startNs, !captureNow && !swapchainOutOfDate && !swapchainSuboptimal && swapchain != 0L);
		}
		// Coalesce capture transitions on the render thread and reconfigure only if desired image count changes.
		if (captureNow != ephemera$lastCaptureActive && ephemera$lastSurfaceMinImages > 0 && swapchain != 0L && !swapchainOutOfDate) {
			ephemera$lastCaptureActive = captureNow;
			int desired = CapturePacingPolicy.preferredVulkanSwapchainImages(
				ephemera$lastSurfaceMinImages, ephemera$lastSurfaceMaxImages,
				ephemera$lastVanillaRequestedImages, ephemera$requestedUncapped,
				Win32DisplayRuntime.isBorderlessActive(), captureNow);
			if (desired != ephemera$lastRequestedImageCount) {
				Minecraft mc = Minecraft.getInstance();
				if (mc != null) {
					mc.invalidateSurfaceConfiguration();
				}
			}
		}
		if (ephemera$canUseDxgiPresent()) {
			Minecraft mc = Minecraft.getInstance();
			long winHandle = mc != null && mc.getWindow() != null ? mc.getWindow().handle() : 0L;
			if (!VulkanDxgiAsyncPresenter.ownsCurrentFrame()) {
				// Finish in-flight WSI worker ops without discarding pre-acquired WSI images;
				// SwapchainAcquireQueue retains them so returning to WSI never strands images.
				VulkanAsyncPresenter.awaitIdle();
				if (com.ephemera.render.backend.VulkanAntiLag.pacingActive()) {
					com.ephemera.render.backend.VulkanAntiLag.disengageSync();
				}
			}
			int slot = VulkanDxgiAsyncPresenter.prepareFrame(winHandle, device, swapchainWidth, swapchainHeight);
			if (slot >= 0) {
				ephemera$dxgiSlot = slot;
				ephemera$dxgiActiveThisFrame = true;
				ephemera$dxgiHandoffPending = true;
				VulkanAsyncPresenter.setDeepPipeline(true);
				long elapsed = System.nanoTime() - startNs;
				if (FrameStallDiagnostics.isEnabled()) {
					FrameStallDiagnostics.addAcquireNs(elapsed);
				}
				if (elapsed >= EPHEMERA$ACQUIRE_BLOCK_THRESHOLD_NS) {
					EphemeraPacerRuntime.recordSurfaceAcquireWait(elapsed);
				}
				if (VulkanDiagTracker.ENABLED) {
					VulkanDiagTracker.recordAcquire(elapsed);
				}
				ci.cancel();
				return;
			}
		}
		ephemera$handoffDxgiToNativeBeforeWsi(ephemera$dxgiHandoffReason());
		if (eatenException == null && !swapchainOutOfDate && !swapchainSuboptimal
			&& VulkanAsyncPresenter.hasPendingAcquire()) {
			// Image is already pre-acquired (or being pre-acquired) off-thread;
			// defer harvesting until blitFromTexture() so CPU frame extraction/rendering runs in parallel!
			ephemera$deferredAcquire = true;
			if (VulkanDiagTracker.ENABLED) {
				VulkanDiagTracker.recordAcquire(System.nanoTime() - ephemera$t0);
			}
			ci.cancel();
			return;
		}
		if (ephemera$drainAcquire(VulkanQueueWait.LIVE_DRAIN_WAIT_NS) < 0) {
			swapchainSuboptimal = true;
			swapchainOutOfDate = true;
			VulkanAsyncPresenter.setSurfaceActive(false, false);
			if (eatenException == null) {
				eatenException = new SurfaceException("Timed out draining Vulkan acquire semaphores");
			}
		}
	}

	/**
	 * Applies the same 1 s bounded timeout and recoverable {@link SurfaceException} recovery to
	 * synchronous vanilla {@code vkAcquireNextImageKHR} calls (matching 26.4+ behavior on 26.2/26.3,
	 * where vanilla otherwise throws fatal {@code IllegalStateException} after 5 s).
	 */
	@Redirect(
		method = "acquireNextTexture",
		at = @At(
			value = "INVOKE",
			target = "Lorg/lwjgl/vulkan/KHRSwapchain;vkAcquireNextImageKHR(Lorg/lwjgl/vulkan/VkDevice;JJJJLjava/nio/IntBuffer;)I"
		)
	)
	private int ephemera$boundedSyncAcquire(VkDevice vkDevice, long swapchainHandle, long timeoutNs,
			long semaphore, long fence, IntBuffer pImageIndex) {
		long boundedTimeout = Math.min(timeoutNs, VulkanAsyncPresenter.acquireTimeoutNs());
		int res = KHRSwapchain.vkAcquireNextImageKHR(vkDevice, swapchainHandle, boundedTimeout, semaphore, fence, pImageIndex);
		int mapped = VulkanAsyncPresenter.mapSyncAcquireResult(res);
		if (res == VK12.VK_TIMEOUT) {
			EphemeraCommon.LOGGER.warn("Timed out acquiring Vulkan swapchain image synchronously ({} ms); marking swapchain out of date for recovery",
				boundedTimeout / 1_000_000L);
			VulkanAsyncPresenter.setSurfaceActive(false, false);
		}
		return mapped;
	}

	@Inject(method = "acquireNextTexture", at = @At("RETURN"))
	private void ephemera$diagAcquireEnd(CallbackInfo ci) {
		long elapsed = System.nanoTime() - ephemera$acquireStartNs;
		if (FrameStallDiagnostics.isEnabled()) {
			FrameStallDiagnostics.addAcquireNs(elapsed);
		}
		if (elapsed >= EPHEMERA$ACQUIRE_BLOCK_THRESHOLD_NS) {
			EphemeraPacerRuntime.recordSurfaceAcquireWait(elapsed);
		}
		if (VulkanDiagTracker.ENABLED) VulkanDiagTracker.recordAcquire(elapsed);
	}

	@Inject(method = "blitFromTexture", at = @At("HEAD"), cancellable = true)
	private void ephemera$finishDeferredAcquireBeforeBlit(CommandEncoderBackend encoderBackend,
														  GpuTextureView source, CallbackInfo ci) {
		ephemera$blitDiagRecorded = false;
		if (VulkanDiagTracker.ENABLED) ephemera$t0 = System.nanoTime();
		if (!ephemera$dxgiActiveThisFrame) {
			VulkanAsyncPresenter.preWakeSubmitLane();
		}
		if (ephemera$dxgiActiveThisFrame && ephemera$dxgiSlot >= 0) {
			ephemera$dxgiBlitRecorded = false;
			VulkanDxgiAsyncPresenter.pollReadyFrames();
			long dxImg = VulkanDxgiAsyncPresenter.vkImage(ephemera$dxgiSlot);
			boolean extentMatches = source != null
				&& source.getWidth(0) == swapchainWidth
				&& source.getHeight(0) == swapchainHeight;
			if (dxImg != 0L
				&& extentMatches
				&& encoderBackend instanceof VulkanEncoderBridge bridge
				&& source.texture() instanceof VulkanGpuTexture vkSource
				&& ephemera$ensureBlitScratch()
				&& ephemera$ensureDxBlitScratch(device.graphicsQueue().queueFamilyIndex())) {
				long tlSem = bridge.ephemera$submitSemaphore();
				long tlIdx = bridge.ephemera$currentSubmitIndex();
				if (tlSem == 0L || tlIdx <= 0L) {
					VulkanDxgiAsyncPresenter.failAndDisable("invalid timeline semaphore/index (sem=" + tlSem + ", idx=" + tlIdx + ")");
				} else {
					bridge.ephemera$prepareForBlit();
					ephemera$encoder = bridge;
					VkCommandBuffer cmd = bridge.ephemera$commandBuffer();
					int w = swapchainWidth;
					int h = swapchainHeight;
					int mip = source.baseMipLevel();
					if (w != ephemera$lastBlitW || h != ephemera$lastBlitH || mip != ephemera$lastBlitMip) {
						VkImageBlit region = ephemera$blitRegion;
						region.srcSubresource().mipLevel(mip);
						region.srcOffsets(1).set(w, h, 1);
						region.dstOffsets(0).set(0, h, 0);
						region.dstOffsets(1).set(w, 0, 1);
						ephemera$lastBlitW = w;
						ephemera$lastBlitH = h;
						ephemera$lastBlitMip = mip;
					}
					ephemera$dxBlitBarrierIn.image(dxImg);
					ephemera$dxBlitBarrierOut.image(dxImg);
					KHRSynchronization2.nvkCmdPipelineBarrier2KHR(cmd, ephemera$dxBlitDepInAddr);
					VK12.nvkCmdBlitImage(
						cmd,
						vkSource.vkImage(),
						VK10.VK_IMAGE_LAYOUT_GENERAL,
						dxImg,
						VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
						1,
						ephemera$blitRegionAddr,
						VK10.VK_FILTER_NEAREST
					);
					KHRSynchronization2.nvkCmdPipelineBarrier2KHR(cmd, ephemera$dxBlitDepOutAddr);
					bridge.ephemera$writeFrameEndTimestamp(cmd);
					ephemera$dxgiSubmitIndex = tlIdx;
					ephemera$dxgiTimelineSem = tlSem;
					ephemera$dxgiBlitRecorded = true;
					ephemera$dxgiMismatchStreak = 0;
					ephemera$recordFastBlitDiag();
					ci.cancel();
					return;
				}
			} else if (dxImg == 0L || extentMatches) {
				// Extent mismatch (e.g. mod-resized render target during video export) is transient:
				// fall back to native WSI for this frame only without permanently disabling DXGI.
				ephemera$dxgiMismatchStreak = 0;
				VulkanDxgiAsyncPresenter.failAndDisable("blit preconditions not met");
			} else {
				// After 3 consecutive mismatched frames (sustained resize like video export), enter
				// a transient cooldown so subsequent frames stay directly on native WSI without
				// paying per-frame DXGI slot setup/drain overhead.
				if (++ephemera$dxgiMismatchStreak >= 3) {
					ephemera$dxgiMismatchStreak = 0;
					VulkanDxgiAsyncPresenter.enterTransientCooldown("sustained render target extent mismatch");
				}
			}
			ephemera$dxgiActiveThisFrame = false;
			ephemera$dxgiBlitRecorded = false;
			ephemera$dxgiSlot = -1;
			ephemera$handoffDxgiToNativeBeforeWsi("blitFallback");
			// Acquire a native swapchain image so this frame renders and presents cleanly instead of dropping.
			ephemera$forceNativeAcquire = true;
			try {
				acquireNextTexture();
			} catch (SurfaceException e) {
				eatenException = e;
				ephemera$skipPresent = true;
				ephemera$recordFastBlitDiag();
				ci.cancel();
				return;
			} finally {
				ephemera$forceNativeAcquire = false;
			}
		}
		if (ephemera$deferredAcquire) {
			ephemera$deferredAcquire = false;

			// Pops an image acquired a frame ago in two-deep mode, or waits for the oldest acquire.
			long harvestStartNs = System.nanoTime();
			VulkanAsyncPresenter.harvest();
			int acquiredSem = VulkanAsyncPresenter.acquiredSemIndex();
			int popped = VulkanAsyncPresenter.acquireResult();
			boolean signaled = VulkanAsyncPresenter.acquired()
				&& (popped == VK12.VK_SUCCESS || popped == KHRSwapchain.VK_SUBOPTIMAL_KHR);
			if (acquiredSem >= 0) {
				ephemera$semaphores().acquired(acquiredSem, signaled);
			}
			long harvestWaitNs = System.nanoTime() - harvestStartNs;
			if (VulkanDiagTracker.ENABLED) {
				VulkanDiagTracker.recordHarvest(harvestWaitNs);
			}
			if (harvestWaitNs >= EPHEMERA$ACQUIRE_BLOCK_THRESHOLD_NS) {
				EphemeraPacerRuntime.recordSurfaceAcquireWait(harvestWaitNs);
			}
			int presRes = VulkanAsyncPresenter.presentResult();
			if (presRes == KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR) {
				swapchainSuboptimal = true;
				swapchainOutOfDate = true;
				VulkanAsyncPresenter.setSurfaceActive(false, false);
				eatenException = new SurfaceException("Failed to present image, swapchain out of date");
				if (signaled) {
					// An image acquired before that present failed: wait its semaphore off at the drain.
					ephemera$queueDrain(acquiredSem);
				}
				ephemera$skipPresent = true;
				ephemera$recordFastBlitDiag();
				ci.cancel();
				return;
			}
			if (presRes == KHRSwapchain.VK_SUBOPTIMAL_KHR) {
				ephemera$noteSuboptimal();
			} else if (presRes != VK12.VK_SUCCESS) {
				VulkanUtils.crashIfFailure(device, presRes, "Failed to present image");
			}

			if (!VulkanAsyncPresenter.acquired()) {
				ephemera$skipPresent = true;
				ephemera$recordFastBlitDiag();
				ci.cancel();
				return;
			}

			int acqRes = VulkanAsyncPresenter.acquireResult();
			if (acqRes == VK12.VK_TIMEOUT) {
				// Match 26.4+ vanilla recovery: mark swapchain out of date instead of crashing on transient acquire timeout.
				EphemeraCommon.LOGGER.warn("Timed out acquiring Vulkan swapchain image; marking swapchain out of date for recovery");
				swapchainSuboptimal = true;
				swapchainOutOfDate = true;
				VulkanAsyncPresenter.setSurfaceActive(false, false);
				eatenException = new SurfaceException("Timed out whilst acquiring next image");
				currentImageIndex = -1;
				ephemera$skipPresent = true;
				ephemera$recordFastBlitDiag();
				ci.cancel();
				return;
			}
			currentImageIndex = VulkanAsyncPresenter.acquiredImageIndex();
			currentAcquireSemaphore = acquiredSem;
			if (acqRes == KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR) {
				swapchainSuboptimal = true;
				swapchainOutOfDate = true;
				VulkanAsyncPresenter.setSurfaceActive(false, false);
				eatenException = new SurfaceException("Failed to acquire image, swapchain out of date");
				currentImageIndex = -1;
				ephemera$skipPresent = true;
				ephemera$recordFastBlitDiag();
				ci.cancel();
				return;
			}
			if (acqRes == KHRSwapchain.VK_SUBOPTIMAL_KHR) {
				ephemera$noteSuboptimal();
			} else {
				VulkanUtils.crashIfFailure(device, acqRes, "Failed to acquire image");
			}
		}

		// Fast in-place blit directly onto the encoder's active command buffer using one persistent
		// native scratch block: avoids allocating/beginning/ending a second transient VkCommandBuffer
		// and 3 MemoryStack pushes on every frame while preserving exact Vulkan synchronization.
		if (VulkanModernCapabilities.modernSyncActive()
			&& !swapchainOutOfDate
			&& currentImageIndex >= 0
			&& currentImageIndex < swapchainImages.size()
			&& encoderBackend instanceof VulkanCommandEncoder vkEncoder
			&& encoderBackend instanceof VulkanEncoderBridge bridge
			&& source != null
			&& source.texture() instanceof VulkanGpuTexture vkSource
			&& ephemera$ensureBlitScratch()) {
			long swapImage = swapchainImages.getLong(currentImageIndex);
			ephemera$blitBarrierIn.image(swapImage);
			ephemera$blitBarrierOut.image(swapImage);
			int w = Math.min(swapchainWidth, source.getWidth(0));
			int h = Math.min(swapchainHeight, source.getHeight(0));
			int mip = source.baseMipLevel();
			if (w != ephemera$lastBlitW || h != ephemera$lastBlitH || mip != ephemera$lastBlitMip) {
				VkImageBlit region = ephemera$blitRegion;
				region.srcSubresource().mipLevel(mip);
				region.srcOffsets(1).set(w, h, 1);
				region.dstOffsets(0).set(0, h, 0);
				region.dstOffsets(1).set(w, 0, 1);
				ephemera$lastBlitW = w;
				ephemera$lastBlitH = h;
				ephemera$lastBlitMip = mip;
			}
			// Single-stage submit: attach the acquireSemaphore wait onto stage 0 so the blit
			// records directly onto the already-open frame command buffer (1 CB, submitCount = 1),
			// falling back cleanly to a second stage if stage 0 already has signals. Using BLIT_BIT
			// avoids stalling earlier COPY/CLEAR commands in the same batch on swapchain acquire.
			long blitStage = EPHEMERA$BLIT_WAIT_STAGE
				? KHRSynchronization2.VK_PIPELINE_STAGE_2_BLIT_BIT_KHR
				: KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR;
			bridge.ephemera$waitSemaphoreSingleStage(
				acquireSemaphores[currentAcquireSemaphore],
				0L,
				blitStage
			);
			ephemera$encoder = bridge;
			ephemera$semaphores().waitedBy(currentAcquireSemaphore, bridge.ephemera$currentSubmitIndex());
			VkCommandBuffer cmd = bridge.ephemera$commandBuffer();
			KHRSynchronization2.nvkCmdPipelineBarrier2KHR(cmd, ephemera$blitDepInAddr);
			VK12.nvkCmdBlitImage(
				cmd,
				vkSource.vkImage(),
				VK10.VK_IMAGE_LAYOUT_GENERAL,
				swapImage,
				VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
				1,
				ephemera$blitRegionAddr,
				VK10.VK_FILTER_NEAREST
			);
			KHRSynchronization2.nvkCmdPipelineBarrier2KHR(cmd, ephemera$blitDepOutAddr);
			bridge.ephemera$writeFrameEndTimestamp(cmd);
			vkEncoder.signalSemaphore(
				presentSemaphores[currentImageIndex],
				0L,
				KHRSynchronization2.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT_KHR
			);
			ephemera$recordFastBlitDiag();
			ci.cancel();
		}
	}

	@Unique
	private void ephemera$recordFastBlitDiag() {
		if (VulkanDiagTracker.ENABLED) {
			ephemera$blitDiagRecorded = true;
			VulkanDiagTracker.recordBlit(System.nanoTime() - ephemera$t0);
		}
	}

	@Unique
	private void ephemera$noteSuboptimal() {
		long now = System.nanoTime();
		if (now - ephemera$lastSuboptimalReconfigNs < EPHEMERA$SUBOPTIMAL_COOLDOWN_NS) {
			return;
		}
		ephemera$lastSuboptimalReconfigNs = now;
		swapchainSuboptimal = true;
		Minecraft mc = Minecraft.getInstance();
		if (mc != null) {
			mc.invalidateSurfaceConfiguration();
		}
	}

	/**
	 * Prevents transient Windows 11 DWM borderless/overlay {@code VK_SUBOPTIMAL_KHR} status flips
	 * from triggering back-to-back {@code destroySwapchain()} / {@code vkQueueWaitIdle()} stalls
	 * on every frame while still allowing genuine {@code VK_ERROR_OUT_OF_DATE_KHR} or resize
	 * invalidations to reconfigure immediately.
	 */
	@Inject(method = "isSuboptimal", at = @At("HEAD"), cancellable = true)
	private void ephemera$throttleSuboptimalReconfig(CallbackInfoReturnable<Boolean> cir) {
		if (swapchainSuboptimal && !swapchainOutOfDate
			&& System.nanoTime() - ephemera$lastSuboptimalReconfigNs < EPHEMERA$SUBOPTIMAL_COOLDOWN_NS) {
			cir.setReturnValue(false);
		}
	}

	@Inject(method = "blitFromTexture", at = @At("RETURN"))
	private void ephemera$diagBlitEnd(CallbackInfo ci) {
		if (VulkanDiagTracker.ENABLED && !ephemera$blitDiagRecorded) {
			VulkanDiagTracker.recordBlit(System.nanoTime() - ephemera$t0);
		}
	}

	/**
	 * Records the Reflex end-of-frame GPU timestamp right before the swapchain blit command buffer
	 * closes, inside the same submit batch and before the present semaphore signal.
	 */
	@WrapOperation(
		method = "blitFromTexture",
		at = @At(value = "INVOKE", target = "Lorg/lwjgl/vulkan/VK12;vkEndCommandBuffer(Lorg/lwjgl/vulkan/VkCommandBuffer;)I")
	)
	private int ephemera$writeEndTimestampBeforeBlitClose(VkCommandBuffer cmd, Operation<Integer> original,
														  @Local(argsOnly = true) CommandEncoderBackend encoderBackend) {
		if (encoderBackend instanceof VulkanEncoderBridge bridge) {
			bridge.ephemera$writeFrameEndTimestamp(cmd);
		}
		return original.call(cmd);
	}

	@Inject(method = "present", at = @At("HEAD"), cancellable = true)
	private void ephemera$asyncPresentAndPreAcquire(CallbackInfo ci) {
		long presStart = (VulkanDiagTracker.ENABLED || FrameStallDiagnostics.isEnabled()) ? System.nanoTime() : 0L;
		ephemera$presentStartNs = presStart;
		if (VulkanDiagTracker.ENABLED) ephemera$t0 = presStart;
		if (ephemera$dxgiActiveThisFrame) {
			ephemera$dxgiActiveThisFrame = false;
			int slot = ephemera$dxgiSlot;
			ephemera$dxgiSlot = -1;
			boolean recorded = ephemera$dxgiBlitRecorded;
			ephemera$dxgiBlitRecorded = false;
			if (recorded && slot >= 0 && ephemera$dxgiTimelineSem != 0L && ephemera$dxgiSubmitIndex > 0L) {
				boolean promptDisplay = EphemeraPacerRuntime.needsDxgiPromptDisplay(Minecraft.getInstance());
				VulkanDxgiAsyncPresenter.commitFrame(slot, ephemera$dxgiTimelineSem, ephemera$dxgiSubmitIndex, promptDisplay);
				VulkanAsyncPresenter.setDeepPipeline(true);
			} else {
				VulkanDxgiAsyncPresenter.noteNativeFrame();
				VulkanAsyncPresenter.setDeepPipeline(false);
			}
			if (presStart != 0L) {
				long elapsed = System.nanoTime() - presStart;
				if (FrameStallDiagnostics.isEnabled()) FrameStallDiagnostics.addCommitNs(elapsed);
				if (VulkanDiagTracker.ENABLED) VulkanDiagTracker.recordPresent(elapsed);
			}
			ci.cancel();
			return;
		}
		VulkanDxgiAsyncPresenter.checkDevice(device.vkDevice());
		if (ephemera$skipPresent) {
			VulkanAsyncPresenter.setDeepPipeline(false);
			ephemera$skipPresent = false;
			currentImageIndex = -1;
			VulkanNativeLowLatency.skipPresent();
			if (presStart != 0L) {
				long elapsed = System.nanoTime() - presStart;
				if (FrameStallDiagnostics.isEnabled()) FrameStallDiagnostics.addCommitNs(elapsed);
				if (VulkanDiagTracker.ENABLED) VulkanDiagTracker.recordPresent(elapsed);
			}
			ci.cancel();
			return;
		}
		// The preceding pre-acquire has been consumed by blit. Switching here
		// leaves that image and its semaphore alone. A synchronous present below
		// always drains this frame's queued submit before touching the queue.
		if (ephemera$effectiveFifoLatestReady && ephemera$requestedUncapped && VulkanAsyncPresenter.isEnabled()) {
			boolean ready = !swapchainOutOfDate && !swapchainSuboptimal && swapchain != 0L;
			int hz = ready ? EphemeraPacerRuntime.latestReadyOverlapRefreshHz() : 0;
			boolean overlap = ephemera$overlap.onPresent(hz > 0 ? System.nanoTime() : 0L, hz,
				EphemeraPacerRuntime.surfaceAcquireWaitNs());
			if (overlap != ephemera$uncappedMode) {
				ephemera$uncappedMode = overlap;
				EphemeraPacerRuntime.onLatestReadyOverlapChanged();
				VulkanAsyncPresenter.setSurfaceActive(overlap, ready);
			}
		}
		if (ephemera$uncappedMode && VulkanAsyncPresenter.isEnabled()
			&& !swapchainOutOfDate && !swapchainSuboptimal
			&& swapchain != 0L && currentImageIndex >= 0 && currentImageIndex < presentSemaphores.length) {
			int imgIdx = currentImageIndex;
			long presentSem = presentSemaphores[imgIdx];
			currentImageIndex = -1;

			// Keep one image acquired ahead, or two/three on uncapped throughput frames so the next
			// blit pops an image acquired earlier instead of waiting on this present.
			int desired = ephemera$deepAcquireDepth();
			int outstanding = VulkanAsyncPresenter.outstandingAcquires();
			AcquireSemaphorePool pool = ephemera$semaphores();
			int semIdx = outstanding < desired ? ephemera$reserveAcquireSemaphore(pool) : -1;
			VulkanAsyncPresenter.refreshArrivalRecording();
			VulkanAsyncPresenter.dispatch(device.vkDevice(), presentQueue, swapchain, presentSem, imgIdx,
				semIdx >= 0 ? acquireSemaphores[semIdx] : 0L, semIdx, VulkanNativeLowLatency.takePresentId(),
				ephemera$mailboxMonitor == null ? -1 : ephemera$mailboxMonitor.mode());
			if (semIdx >= 0) {
				outstanding++;
			}
			while (outstanding < desired) {
				int extra = ephemera$reserveAcquireSemaphore(pool);
				if (extra < 0) {
					break;
				}
				VulkanAsyncPresenter.enqueueAcquire(device.vkDevice(), swapchain, acquireSemaphores[extra], extra);
				outstanding++;
			}
			VulkanAsyncPresenter.setDeepPipeline(desired >= 2 && outstanding >= 2);
			if (presStart != 0L) {
				long elapsed = System.nanoTime() - presStart;
				if (FrameStallDiagnostics.isEnabled()) FrameStallDiagnostics.addCommitNs(elapsed);
				if (VulkanDiagTracker.ENABLED) VulkanDiagTracker.recordPresent(elapsed);
			}
			ci.cancel();
			return;
		}
		VulkanAsyncPresenter.setDeepPipeline(false);
		// VSync / fallback: vanilla vkQueuePresentKHR runs here, so drain queued submits first.
		VulkanAsyncPresenter.awaitIdle();
	}

	@Unique
	private int ephemera$reserveAcquireSemaphore(AcquireSemaphorePool pool) {
		int index = pool.reserve(ephemera$completedSubmit(false));
		return index >= 0 ? index : pool.reserve(ephemera$completedSubmit(true));
	}

	/** VSync / fallback present on the render thread: tags it for NVIDIA Reflex like the async path does. */
	@WrapOperation(
		method = "present",
		at = @At(value = "INVOKE", target = "Lorg/lwjgl/vulkan/KHRSwapchain;vkQueuePresentKHR(Lorg/lwjgl/vulkan/VkQueue;Lorg/lwjgl/vulkan/VkPresentInfoKHR;)I")
	)
	private int ephemera$tagReflexPresent(VkQueue queue, VkPresentInfoKHR info, Operation<Integer> original) {
		long presentId = VulkanNativeLowLatency.takePresentId();
		int mode = ephemera$mailboxMonitor == null ? -1 : ephemera$mailboxMonitor.mode();
		boolean tagId = presentId != 0 && VulkanNativeLowLatency.chainsPresentIds();
		if (mode < 0 && !tagId) {
			if (presentId != 0L) VulkanNativeLowLatency.markPresent(presentId, true);
			return original.call(queue, info);
		}
		long prevPNext = info.pNext();
		try (MemoryStack stack = MemoryStack.stackPush()) {
			if (tagId) {
				info.pNext(VkPresentIdKHR.calloc(stack).sType$Default().pNext(prevPNext)
					.swapchainCount(1).pPresentIds(stack.longs(presentId)).address());
			}
			if (mode >= 0) {
				info.pNext(org.lwjgl.vulkan.VkSwapchainPresentModeInfoKHR.calloc(stack).sType$Default()
					.pNext(info.pNext()).pPresentModes(stack.ints(mode)).address());
			}
			if (presentId != 0L) VulkanNativeLowLatency.markPresent(presentId, true);
			int res = original.call(queue, info);
			if (tagId) VulkanNativeLowLatency.markPresent(presentId, false);
			return res;
		} finally {
			info.pNext(prevPNext);
		}
	}

	@Inject(method = "present", at = @At("RETURN"))
	private void ephemera$diagPresentEnd(CallbackInfo ci) {
		if (!ephemera$dxgiActiveThisFrame && VulkanDxgiAsyncPresenter.needsDrainForNative()) {
			// Native WSI just updated the parent window; hide DXGI child cleanly with zero flash.
			VulkanDxgiAsyncPresenter.hideAndDrain();
		}
		long presStart = ephemera$presentStartNs;
		if (presStart != 0L) {
			long elapsed = System.nanoTime() - presStart;
			if (FrameStallDiagnostics.isEnabled()) FrameStallDiagnostics.addCommitNs(elapsed);
			if (VulkanDiagTracker.ENABLED) VulkanDiagTracker.recordPresent(elapsed);
		}
	}

	@WrapOperation(
		method = "blitFromTexture",
		at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vulkan/VulkanCommandEncoder;waitSemaphore(JJJ)V")
	)
	private void ephemera$narrowAcquireWaitStage(VulkanCommandEncoder encoder, long sem, long value, long stageMask, Operation<Void> original) {
		long narrowed = VulkanModernCapabilities.modernSyncActive()
			? KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR
			: stageMask;
		original.call(encoder, sem, value, narrowed);
		if ((Object) encoder instanceof VulkanEncoderBridge bridge) {
			ephemera$encoder = bridge;
			if (currentAcquireSemaphore >= 0 && currentAcquireSemaphore < acquireSemaphores.length
				&& acquireSemaphores[currentAcquireSemaphore] == sem) {
				ephemera$semaphores().waitedBy(currentAcquireSemaphore, bridge.ephemera$currentSubmitIndex());
			}
		}
	}

	@WrapOperation(
		method = "blitFromTexture",
		at = @At(value = "INVOKE", target = "Lorg/lwjgl/vulkan/VkImageMemoryBarrier2$Buffer;srcStageMask(J)Lorg/lwjgl/vulkan/VkImageMemoryBarrier2$Buffer;", ordinal = 0)
	)
	private VkImageMemoryBarrier2.Buffer ephemera$chainAcquireTransitionSrcStage(VkImageMemoryBarrier2.Buffer barrier, long srcStage, Operation<VkImageMemoryBarrier2.Buffer> original) {
		// Chains the UNDEFINED -> TRANSFER_DST layout transition after our TRANSFER acquire-semaphore wait.
		return original.call(barrier, VulkanModernCapabilities.modernSyncActive()
			? KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR
			: srcStage);
	}

	@WrapOperation(
		method = "blitFromTexture",
		at = @At(value = "INVOKE", target = "Lorg/lwjgl/vulkan/VkImageMemoryBarrier2$Buffer;dstStageMask(J)Lorg/lwjgl/vulkan/VkImageMemoryBarrier2$Buffer;", ordinal = 1)
	)
	private VkImageMemoryBarrier2.Buffer ephemera$narrowPresentTransitionDstStage(VkImageMemoryBarrier2.Buffer barrier, long dstStage, Operation<VkImageMemoryBarrier2.Buffer> original) {
		// Chain the PRESENT_SRC layout transition into vanilla's TRANSFER present-semaphore signal.
		return original.call(barrier, VulkanModernCapabilities.modernSyncActive()
			? KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR
			: dstStage);
	}

	@WrapOperation(
		method = "blitFromTexture",
		at = @At(value = "INVOKE", target = "Lorg/lwjgl/vulkan/VkMemoryBarrier2$Buffer;srcAccessMask(J)Lorg/lwjgl/vulkan/VkMemoryBarrier2$Buffer;")
	)
	private VkMemoryBarrier2.Buffer ephemera$narrowPostBlitSrcAccess(VkMemoryBarrier2.Buffer barrier, long srcAccess, Operation<VkMemoryBarrier2.Buffer> original) {
		return original.call(barrier, VulkanModernCapabilities.modernSyncActive() ? 0L : srcAccess);
	}

	@WrapOperation(
		method = "blitFromTexture",
		at = @At(value = "INVOKE", target = "Lorg/lwjgl/vulkan/VkMemoryBarrier2$Buffer;dstStageMask(J)Lorg/lwjgl/vulkan/VkMemoryBarrier2$Buffer;")
	)
	private VkMemoryBarrier2.Buffer ephemera$narrowPostBlitDstStage(VkMemoryBarrier2.Buffer barrier, long dstStage, Operation<VkMemoryBarrier2.Buffer> original) {
		return original.call(barrier, VulkanModernCapabilities.modernSyncActive()
			? (KHRSynchronization2.VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT_KHR
				| KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR)
			: dstStage);
	}

	@WrapOperation(
		method = "blitFromTexture",
		at = @At(value = "INVOKE", target = "Lorg/lwjgl/vulkan/VkMemoryBarrier2$Buffer;dstAccessMask(J)Lorg/lwjgl/vulkan/VkMemoryBarrier2$Buffer;")
	)
	private VkMemoryBarrier2.Buffer ephemera$narrowPostBlitDstAccess(VkMemoryBarrier2.Buffer barrier, long dstAccess, Operation<VkMemoryBarrier2.Buffer> original) {
		return original.call(barrier, VulkanModernCapabilities.modernSyncActive() ? 0L : dstAccess);
	}
}
