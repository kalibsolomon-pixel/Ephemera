package com.ephemera.mixin.client.backend;

import com.ephemera.EphemeraCommon;
import com.ephemera.render.backend.PendingAcquire;
import com.ephemera.core.pacing.CapturePacingPolicy;
import com.ephemera.core.pacing.LatestReadyOverlap;
import com.ephemera.platform.BorderlessFlipWindow;
import com.ephemera.platform.Win32DisplayRuntime;
import com.ephemera.render.backend.VulkanAsyncPresenter;
import com.ephemera.render.backend.VulkanEncoderBridge;
import com.ephemera.render.backend.VulkanLowLatencyRuntime;
import com.ephemera.render.pacing.CaptureOptimizationService;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.ephemera.render.backend.VulkanDiagTracker;
import com.ephemera.render.backend.VulkanModernCapabilities;
import com.ephemera.render.backend.VulkanNativeLowLatency;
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
import com.mojang.blaze3d.vulkan.VulkanUtils;
import com.mojang.blaze3d.vulkan.checkpoints.CheckpointExtension;
import it.unimi.dsi.fastutil.longs.LongList;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.List;
import java.util.Set;
import net.minecraft.client.Minecraft;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.EXTFullScreenExclusive;
import org.lwjgl.vulkan.KHRPresentModeFifoLatestReady;
import org.lwjgl.vulkan.KHRSurface;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK10;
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
	@Shadow @Final private Set<GpuSurface.PresentMode> supportedPresentModes;

	@Unique private static final long EPHEMERA$ACQUIRE_BLOCK_THRESHOLD_NS = 150_000L;
	@Unique private static final long EPHEMERA$SUBOPTIMAL_COOLDOWN_NS = 2_000_000_000L;

	@Unique private long ephemera$t0;
	@Unique private long ephemera$acquireStartNs;
	@Unique private boolean ephemera$uncappedMode;
	@Unique private final LatestReadyOverlap ephemera$overlap = new LatestReadyOverlap();
	@Unique private final PendingAcquire ephemera$pendingAcquire = new PendingAcquire();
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

	// Two submitted frames plus at most one acquired image. Keep spare semaphores across resize.
	@ModifyConstant(method = "<init>", constant = @Constant(intValue = 2, ordinal = 0))
	private int ephemera$expandAcquireSemaphoreRing(int vanillaCount) {
		return 6;
	}

	@Unique
	private void ephemera$drainAcquire() {
		VulkanAsyncPresenter.awaitIdle();
		if (ephemera$pendingAcquire.pending()) {
			VulkanAsyncPresenter.harvest();
			long sem = ephemera$pendingAcquire.finish(VulkanAsyncPresenter.acquired(), VulkanAsyncPresenter.acquireResult());
			if (sem != 0L) {
				// No blit will consume this binary semaphore. Drain it before the next acquire.
				try (MemoryStack stack = MemoryStack.stackPush()) {
					VkSemaphoreSubmitInfo.Buffer wait = VkSemaphoreSubmitInfo.calloc(1, stack)
						.sType$Default().semaphore(sem)
						.stageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT_KHR);
					VkSubmitInfo2.Buffer submit = VkSubmitInfo2.calloc(1, stack)
						.sType$Default().pWaitSemaphoreInfos(wait);
					int result = KHRSynchronization2.vkQueueSubmit2KHR(device.graphicsQueue().vkQueue(), submit, 0L);
					VulkanUtils.crashIfFailure(device, result, "Failed to drain acquired image");
					device.graphicsQueue().waitIdle();
				}
			}
		}
		ephemera$deferredAcquire = false;
	}

	@Inject(method = {"destroySwapchain", "close"}, at = @At("HEAD"))
	private void ephemera$drainAsyncBeforeDestroy(CallbackInfo ci) {
		ephemera$drainAcquire();
		ephemera$skipPresent = false;
		ephemera$lastRequestedImageCount = 0;
		ephemera$overlap.reset();
		ephemera$uncappedMode = false;
		ephemera$effectiveFifoLatestReady = false;
		VulkanModernCapabilities.setPresentMode(VulkanModernCapabilities.PresentMode.UNKNOWN);
		VulkanAsyncPresenter.setSurfaceActive(false, false);
		VulkanNativeLowLatency.onSwapchainDestroyed();
	}

	@Inject(method = "close", at = @At("TAIL"))
	private void ephemera$releaseNativeLowLatency(CallbackInfo ci) {
		VulkanNativeLowLatency.onSurfaceClosed();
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
		VkImageMemoryBarrier2 bIn = VkImageMemoryBarrier2.create(mem + offBarrierIn)
			.sType$Default()
			.srcStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR)
			.srcAccessMask(0L)
			.dstStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR)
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
			.srcStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR)
			.srcAccessMask(KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR)
			.dstStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_NONE_KHR)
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
			.srcStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR)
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
		int effectiveMode = requestedMode;
		if (canFifoLatestReady) {
			if (requestedMode == KHRSurface.VK_PRESENT_MODE_FIFO_KHR) {
				// Prefer the newest ready frame at VBlank. The driver or compositor
				// can still hold a frame for more than one refresh.
				effectiveMode = KHRPresentModeFifoLatestReady.VK_PRESENT_MODE_FIFO_LATEST_READY_KHR;
			} else if (requestedMode == KHRSurface.VK_PRESENT_MODE_IMMEDIATE_KHR
				&& EphemeraCommon.config().backendVulkanMailboxUncapped
				&& !supportedPresentModes.contains(GpuSurface.PresentMode.MAILBOX)
				&& !Boolean.getBoolean("ephemera.bench.uncappedPresentation")) {
				// AMD Windows Vulkan omits MAILBOX and exposes FIFO_LATEST_READY as its native tear-free replacement.
				effectiveMode = KHRPresentModeFifoLatestReady.VK_PRESENT_MODE_FIFO_LATEST_READY_KHR;
			}
		}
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
			long withoutLatency = createInfo.pNext();
			boolean latencySwapchain = VulkanNativeLowLatency.wantsLatencySwapchain();
			if (latencySwapchain) {
				// Lets the driver pace this swapchain with NVIDIA Reflex (VK_NV_low_latency2).
				VkSwapchainLatencyCreateInfoNV latencyInfo = VkSwapchainLatencyCreateInfoNV.calloc(stack)
					.sType$Default()
					.pNext(withoutLatency)
					.latencyModeEnable(true);
				createInfo.pNext(latencyInfo.address());
			}
			int res = original.call(vkDevice, createInfo, allocator, pSwapchain);
			if (res != VK12.VK_SUCCESS && latencySwapchain) {
				VulkanNativeLowLatency.disable("latency-enabled swapchain creation returned " + res);
				latencySwapchain = false;
				createInfo.pNext(withoutLatency);
				res = original.call(vkDevice, createInfo, allocator, pSwapchain);
			}
			if (res == VK12.VK_SUCCESS && latencySwapchain) {
				VulkanNativeLowLatency.onSwapchainCreated(vkDevice, pSwapchain.get(pSwapchain.position()));
			}
			if (res == VK12.VK_SUCCESS) {
				var configuredMode = VulkanModernCapabilities.PresentMode.fromVulkan(effectiveMode);
				ephemera$effectiveFifoLatestReady = configuredMode == VulkanModernCapabilities.PresentMode.FIFO_LATEST_READY;
				VulkanModernCapabilities.setPresentMode(configuredMode, VulkanModernCapabilities.mailboxChoiceApplies(
					VulkanModernCapabilities.PresentMode.fromVulkan(requestedMode),
					supportedPresentModes.contains(GpuSurface.PresentMode.IMMEDIATE),
					supportedPresentModes.contains(GpuSurface.PresentMode.MAILBOX), canFifoLatestReady));
				VulkanModernCapabilities.LOGGER.info(
					"Vulkan swapchain configured: {}x{}, minImages={}, presentMode={}({}), supported={}, fifoLatestReadySurface={}, fseDisallowed={}, nvReflex={}, borderless={}, capture={}",
					createInfo.imageExtent().width(), createInfo.imageExtent().height(),
					createInfo.minImageCount(), configuredMode, effectiveMode,
					supportedPresentModes, ephemera$surfaceSupportsFifoLatestReady, disallowFse, latencySwapchain,
					Win32DisplayRuntime.isBorderlessActive(), CaptureOptimizationService.isCaptureActive()
				);
			}
			return res;
		} finally {
			createInfo.pNext(prevPNext);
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

	@Inject(method = "configure", at = @At("RETURN"))
	private void ephemera$noteConfigure(GpuSurface.Configuration config, CallbackInfo ci) {
		GpuSurface.PresentMode mode = config.presentMode();
		// Start Latest Ready synchronously until presents demonstrate an uncapped cadence.
		ephemera$overlap.reset();
		ephemera$lastSuboptimalReconfigNs = System.nanoTime();
		ephemera$uncappedMode = !ephemera$effectiveFifoLatestReady
			&& (mode == GpuSurface.PresentMode.IMMEDIATE || mode == GpuSurface.PresentMode.MAILBOX);
		VulkanAsyncPresenter.setSurfaceActive(ephemera$uncappedMode, swapchain != 0L && !swapchainOutOfDate);
		VulkanLowLatencyRuntime.reset();
		EphemeraPacerRuntime.onSurfaceConfigured();
		if (VulkanDiagTracker.ENABLED) {
			VulkanDiagTracker.notePresentMode(VulkanModernCapabilities.presentMode().name(), swapchainImages.size(),
				"requested=" + mode + ", supported=" + supportedPresentModes);
		}
	}

	@Inject(method = "acquireNextTexture", at = @At("HEAD"), cancellable = true)
	private void ephemera$deferAcquireWhenAsyncPresentActive(CallbackInfo ci) {
		long startNs = System.nanoTime();
		ephemera$acquireStartNs = startNs;
		if (VulkanDiagTracker.ENABLED) ephemera$t0 = startNs;
		ephemera$skipPresent = false;
		// Coalesce capture transitions on the render thread and reconfigure only if desired image count changes.
		boolean captureNow = CaptureOptimizationService.isCaptureActive();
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
		if (eatenException == null && !swapchainOutOfDate && !swapchainSuboptimal
			&& ephemera$pendingAcquire.pending()) {
			// Image is already pre-acquired (or being pre-acquired) off-thread;
			// defer harvesting until blitFromTexture() so CPU frame extraction/rendering runs in parallel!
			ephemera$deferredAcquire = true;
			if (VulkanDiagTracker.ENABLED) {
				VulkanDiagTracker.recordAcquire(System.nanoTime() - ephemera$t0);
			}
			ci.cancel();
			return;
		}
		ephemera$drainAcquire();
	}

	@Inject(method = "acquireNextTexture", at = @At("RETURN"))
	private void ephemera$diagAcquireEnd(CallbackInfo ci) {
		long elapsed = System.nanoTime() - ephemera$acquireStartNs;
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
		if (ephemera$deferredAcquire) {
			ephemera$deferredAcquire = false;

			long harvestStartNs = System.nanoTime();
			VulkanAsyncPresenter.harvest();
			ephemera$pendingAcquire.finish(VulkanAsyncPresenter.acquired(), VulkanAsyncPresenter.acquireResult());
			long harvestWaitNs = System.nanoTime() - harvestStartNs;
			if (harvestWaitNs >= EPHEMERA$ACQUIRE_BLOCK_THRESHOLD_NS) {
				EphemeraPacerRuntime.recordSurfaceAcquireWait(harvestWaitNs);
			}
			int presRes = VulkanAsyncPresenter.presentResult();
			if (presRes == KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR) {
				swapchainSuboptimal = true;
				swapchainOutOfDate = true;
				VulkanAsyncPresenter.setSurfaceActive(false, false);
				eatenException = new SurfaceException("Failed to present image, swapchain out of date");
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
				List<CheckpointExtension.QueueCheckpoints> cps = device.checkpointExtension().retrieveCheckpoints(false);
				throw new IllegalStateException("Timeout acquiring swapchain image: " + VulkanUtils.formatCheckpoints(cps));
			}
			currentImageIndex = VulkanAsyncPresenter.acquiredImageIndex();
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
			VkCommandBuffer cmd = bridge.ephemera$commandBuffer();
			bridge.ephemera$flushBarriers();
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
			vkEncoder.waitSemaphore(
				acquireSemaphores[currentAcquireSemaphore],
				0L,
				KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR
			);
			vkEncoder.signalSemaphore(
				presentSemaphores[currentImageIndex],
				0L,
				KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR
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
		if (VulkanDiagTracker.ENABLED) ephemera$t0 = System.nanoTime();
		if (ephemera$skipPresent) {
			ephemera$skipPresent = false;
			currentImageIndex = -1;
			VulkanNativeLowLatency.takePresentId();
			if (VulkanDiagTracker.ENABLED) VulkanDiagTracker.recordPresent(System.nanoTime() - ephemera$t0);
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
				EphemeraPacerRuntime.lateRenderWithoutAcquireWait());
			if (overlap != ephemera$uncappedMode) {
				ephemera$uncappedMode = overlap;
				VulkanAsyncPresenter.setSurfaceActive(overlap, ready);
			}
		}
		if (ephemera$uncappedMode && VulkanAsyncPresenter.isEnabled()
			&& !swapchainOutOfDate && !swapchainSuboptimal
			&& swapchain != 0L && currentImageIndex >= 0 && currentImageIndex < presentSemaphores.length) {
			int imgIdx = currentImageIndex;
			long presentSem = presentSemaphores[imgIdx];
			currentImageIndex = -1;

			// Keep the present result paired with exactly one subsequent image.
			currentAcquireSemaphore = (currentAcquireSemaphore + 1) % acquireSemaphores.length;
			long sem = acquireSemaphores[currentAcquireSemaphore];
			ephemera$pendingAcquire.reserve(sem);
			VulkanAsyncPresenter.dispatch(device.vkDevice(), presentQueue, swapchain, presentSem, imgIdx,
				sem, VulkanNativeLowLatency.takePresentId());
			if (VulkanDiagTracker.ENABLED) VulkanDiagTracker.recordPresent(System.nanoTime() - ephemera$t0);
			ci.cancel();
			return;
		}
		// VSync / fallback: vanilla vkQueuePresentKHR runs here, so drain queued submits first.
		VulkanAsyncPresenter.awaitIdle();
	}

	/** VSync / fallback present on the render thread: tags it for NVIDIA Reflex like the async path does. */
	@WrapOperation(
		method = "present",
		at = @At(value = "INVOKE", target = "Lorg/lwjgl/vulkan/KHRSwapchain;vkQueuePresentKHR(Lorg/lwjgl/vulkan/VkQueue;Lorg/lwjgl/vulkan/VkPresentInfoKHR;)I")
	)
	private int ephemera$tagReflexPresent(VkQueue queue, VkPresentInfoKHR info, Operation<Integer> original) {
		long presentId = VulkanNativeLowLatency.takePresentId();
		if (presentId == 0L) {
			return original.call(queue, info);
		}
		long prevPNext = info.pNext();
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkPresentIdKHR ids = VkPresentIdKHR.calloc(stack)
				.sType$Default()
				.pNext(prevPNext)
				.swapchainCount(1)
				.pPresentIds(stack.longs(presentId));
			info.pNext(ids.address());
			VulkanNativeLowLatency.markPresent(presentId, true);
			int res = original.call(queue, info);
			VulkanNativeLowLatency.markPresent(presentId, false);
			return res;
		} finally {
			info.pNext(prevPNext);
		}
	}

	@Inject(method = "present", at = @At("RETURN"))
	private void ephemera$diagPresentEnd(CallbackInfo ci) {
		if (VulkanDiagTracker.ENABLED) VulkanDiagTracker.recordPresent(System.nanoTime() - ephemera$t0);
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
		return original.call(barrier, VulkanModernCapabilities.modernSyncActive()
			? KHRSynchronization2.VK_PIPELINE_STAGE_2_NONE_KHR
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
