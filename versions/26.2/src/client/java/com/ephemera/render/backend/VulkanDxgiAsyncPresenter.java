package com.ephemera.render.backend;

import com.ephemera.render.pacing.CaptureOptimizationService;
import com.mojang.blaze3d.vulkan.VulkanDevice;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import org.lwjgl.glfw.GLFWNativeWin32;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.system.Platform;
import org.lwjgl.vulkan.KHRExternalMemoryWin32;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkExternalImageFormatProperties;
import org.lwjgl.vulkan.VkExternalMemoryImageCreateInfo;
import org.lwjgl.vulkan.VkFormatProperties;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkImageFormatProperties2;
import org.lwjgl.vulkan.VkImportMemoryWin32HandleInfoKHR;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkMemoryDedicatedAllocateInfo;
import org.lwjgl.vulkan.VkMemoryRequirements;
import org.lwjgl.vulkan.VkMemoryWin32HandlePropertiesKHR;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceExternalImageFormatInfo;
import org.lwjgl.vulkan.VkPhysicalDeviceIDProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceImageFormatInfo2;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2;
import org.lwjgl.vulkan.VkSemaphoreWaitInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Windows asynchronous Vulkan-to-DXGI Flip-Model presenter built on {@link Win32DxgiFlipCore}.
 *
 * <p>Bypasses Windows Vulkan WSI {@code vkAcquireNextImageKHR}/{@code vkQueuePresentKHR} latency
 * and tail jitter on uncapped frames by blitting into a resolution-scaled ring (8 slots up to
 * 1440p, 4 slots at 4K+) of shared {@code ID3D11Texture2D} surfaces imported into Vulkan via
 * {@code VK_KHR_external_memory_win32} ({@code VK_EXTERNAL_MEMORY_HANDLE_TYPE_D3D11_TEXTURE_BIT})
 * with dedicated allocations.
 *
 * <p>Uses timeline-retired handoff: Vulkan releases each blitted image to
 * {@code VK_QUEUE_FAMILY_EXTERNAL} in {@code VK_IMAGE_LAYOUT_GENERAL} and signals the encoder's
 * existing timeline semaphore on Lane 0 ({@code Ephemera-VkPresent}). {@code Ephemera-DxgiPresent}
 * waits directly on that Vulkan timeline semaphore ({@code vkGetSemaphoreCounterValue} short spin
 * + finite {@code vkWaitSemaphores}), then copies and presents 1:1 via DXGI Flip-Discard
 * Allow-Tearing — zero render-thread acquire/present waits and zero extra kernel semaphores.
 */
public final class VulkanDxgiAsyncPresenter {
	private static final Logger LOGGER = LoggerFactory.getLogger("Ephemera/VkDxgi");
	private static final String PROP = System.getProperty("ephemera.vulkan.dxgiPresent");
	private static final boolean ENABLED = Platform.get() == Platform.WINDOWS && !"false".equalsIgnoreCase(PROP);
	private static final boolean POLL_ON_RENDER = !"worker".equalsIgnoreCase(System.getProperty("ephemera.vulkan.dxgiPollMode"));
	private static final int MAX_QUEUED_PROP = Integer.getInteger("ephemera.vulkan.dxgiMaxQueued", 6);
	private static final long SEM_SPIN_NS = Math.max(0L, Long.getLong("ephemera.vulkan.dxgiSemSpinUs", 250L)) * 1_000L;
	private static final long VK_DRAIN_DEADLINE_NS = 1_500_000_000L;
	private static final boolean DIAG = Boolean.getBoolean("ephemera.diag.vulkan");

	private static boolean permanentFallback;
	private static Win32DxgiFlipCore core;
	private static long ownerGlfwWindow;
	private static VulkanDevice ownerDevice;
	private static VkDevice vkDevice;

	private static long[] vkImages;
	private static long[] vkMemories;
	private static long[] slotLastSeq;
	private static long[] slotTimelineSems;
	private static long[] slotTimelineVals;
	private static long renderSeq;
	private static long nextToDxgi = 1L;
	// Render-thread-only zero-allocation spin hook for awaitSlotReady.
	private static Win32DxgiFlipCore spinCore;
	private static boolean spinOk;
	private static final Runnable SPIN_POLL_HOOK = VulkanDxgiAsyncPresenter::onAwaitSlotSpin;

	// Worker-private native scratch for zero-alloc vkGetSemaphoreCounterValue + vkWaitSemaphores.
	// Layout: [0..7] counterOut, [8..15] semHandle, [16..23] waitValue, [24..] VkSemaphoreWaitInfo
	private static long workerScratchAddr;
	private static long workerCounterAddr;
	private static long workerSemAddr;
	private static long workerValAddr;
	private static long workerWaitInfoAddr;

	// Optional diagnostics
	private static long diagLastReportNs;
	private static long diagFrames;
	private static long diagVkWaitNs;

	private VulkanDxgiAsyncPresenter() {}

	public static boolean isEnabled() {
		return ENABLED && !permanentFallback
			&& VulkanModernCapabilities.externalMemoryWin32Enabled()
			&& VulkanModernCapabilities.modernSyncActive();
	}

	public static boolean isActive() {
		Win32DxgiFlipCore c = core;
		return c != null && !permanentFallback && !c.hasFailed();
	}

	public static boolean isChildVisible() {
		Win32DxgiFlipCore c = core;
		return c != null && c.isChildVisible();
	}

	public static long vkImage(int slot) {
		long[] imgs = vkImages;
		return imgs != null && slot >= 0 && slot < imgs.length ? imgs[slot] : 0L;
	}

	/** Render thread: non-blocking poll promoting GPU-completed Vulkan frames to {@code Ephemera-DxgiPresent}. */
	public static void pollReadyFrames() {
		if (!POLL_ON_RENDER) {
			return;
		}
		Win32DxgiFlipCore c = core;
		if (c == null || permanentFallback || c.hasFailed()) {
			return;
		}
		if (!pollReadyFramesInternal(c)) {
			LOGGER.warn("Vulkan timeline poll failed; falling back to native WSI");
			destroyInternal(true);
			return;
		}
		c.syncChildVisibility();
	}

	/**
	 * Render thread: acquires the next shared DXGI slot for Vulkan blitting, waiting only if the
	 * DXGI ring is full or D3D11 has not yet retired the slot's previous copy.
	 * Returns slot index {@code >= 0}, or {@code -1} to fall back to native Vulkan WSI.
	 */
	public static int prepareFrame(long glfwWindow, VulkanDevice device, int width, int height) {
		if (!isEnabled() || glfwWindow == 0L || device == null || width <= 0 || height <= 0
			|| CaptureOptimizationService.isCaptureActive()) {
			return -1;
		}
		Win32DxgiFlipCore c = core;
		if (c != null && c.hasFailed()) {
			LOGGER.warn("Ephemera-DxgiPresent (Vulkan) failed ({}); falling back to native WSI", c.failureReason());
			destroyInternal(true);
			return -1;
		}
		if (c == null || ownerGlfwWindow != glfwWindow || ownerDevice != device
			|| c.ringSize() != Win32DxgiFlipCore.chooseRingSize(width, height)) {
			if (!initForWindow(glfwWindow, device, width, height)) {
				return -1;
			}
			c = core;
		} else if (c.width() != width || c.height() != height) {
			if (!resize(device, width, height)) {
				return -1;
			}
			c = core;
		}

		c.syncChildVisibility();
		long nextSeq = renderSeq + 1L;
		int slot = (int) ((nextSeq - 1L) & c.ringMask());
		long prevSeq = slotLastSeq[slot];
		int maxQueued = Math.max(2, Math.min(c.ringSize() - 1, MAX_QUEUED_PROP));

		long t0 = DIAG ? System.nanoTime() : 0L;
		if (POLL_ON_RENDER) {
			if (!pollReadyFramesInternal(c)) {
				LOGGER.warn("Vulkan timeline poll failed; falling back to native WSI");
				destroyInternal(true);
				return -1;
			}
			long neededFence = c.coveringFenceFor(prevSeq);
			if (neededFence > 0L && nextToDxgi <= neededFence) {
				VulkanAsyncPresenter.awaitIdle();
				if (!drainVulkanThrough(c, neededFence)) {
					LOGGER.warn("Vulkan timeline drain failed; falling back to native WSI");
					destroyInternal(true);
					return -1;
				}
			}
			spinCore = c;
			spinOk = true;
			boolean ready = c.awaitSlotReady(nextSeq, prevSeq, maxQueued, SPIN_POLL_HOOK);
			spinCore = null;
			if (!ready || !spinOk) {
				LOGGER.warn("Vulkan->DXGI backpressure failed ({}); falling back to native WSI", c.failureReason());
				destroyInternal(true);
				return -1;
			}
		} else {
			if (!c.awaitSlotReady(nextSeq, prevSeq, maxQueued, null)) {
				LOGGER.warn("Vulkan->DXGI backpressure failed ({}); falling back to native WSI", c.failureReason());
				destroyInternal(true);
				return -1;
			}
		}
		if (DIAG) {
			diagVkWaitNs += System.nanoTime() - t0;
		}
		return slot;
	}

	/**
	 * Render thread: enqueues the blitted shared Vulkan slot to {@code Ephemera-DxgiPresent}.
	 * Called after {@code VulkanCommandEncoder.submit()} has submitted (or queued on Lane 0) the
	 * command buffer that signals {@code timelineSem} to {@code timelineVal}.
	 */
	public static void commitFrame(int slot, long timelineSem, long timelineVal) {
		Win32DxgiFlipCore c = core;
		if (c == null || permanentFallback || c.hasFailed() || slot < 0 || slot >= c.ringSize()) {
			return;
		}
		long seq = ++renderSeq;
		slotLastSeq[slot] = seq;
		slotTimelineSems[slot] = timelineSem;
		slotTimelineVals[slot] = timelineVal;
		c.armShowAfter(seq);
		if (POLL_ON_RENDER) {
			if (!pollReadyFramesInternal(c)) {
				LOGGER.warn("Vulkan timeline poll failed on commit; falling back to native WSI");
				destroyInternal(true);
				return;
			}
		} else {
			c.enqueue(slot, seq, timelineVal);
		}
		c.syncChildVisibility();

		if (DIAG) {
			diagFrames++;
			long now = System.nanoTime();
			if (diagLastReportNs == 0L) {
				diagLastReportNs = now;
			} else if (now - diagLastReportNs >= 2_000_000_000L) {
				long elapsed = now - diagLastReportNs;
				long f = diagFrames;
				long[] dx = c.consumeDiagTotals();
				long df = dx[0];
				LOGGER.info("VkDxgiDiag: fps={} vkWait={}us dxTot={}us [vkSem={}us copy={}us pres={}us] (rendered={} presented={} fence={})",
					String.format("%.1f", f * 1e9 / elapsed),
					f > 0 ? diagVkWaitNs / f / 1000L : 0L,
					df > 0 ? dx[1] / df / 1000L : 0L,
					df > 0 ? dx[2] / df / 1000L : 0L,
					df > 0 ? dx[3] / df / 1000L : 0L,
					df > 0 ? dx[4] / df / 1000L : 0L,
					renderSeq, c.presentedSeq(), c.completedD3dFence());
				diagLastReportNs = now;
				diagFrames = 0L;
				diagVkWaitNs = 0L;
			}
		}
	}

	/** Drains queued Vulkan submits and DXGI presents, then hides the child HWND for native WSI. */
	public static void hideAndDrain() {
		Win32DxgiFlipCore c = core;
		if (c == null) {
			return;
		}
		// Ensure Lane 0 has issued every queued vkQueueSubmit2KHR before waiting on timeline values.
		VulkanAsyncPresenter.awaitIdle();
		boolean ok = (!POLL_ON_RENDER || drainVulkanThrough(c, renderSeq)) && c.quiesceAndDrain(renderSeq);
		c.showChildNow(false);
		if (!ok) {
			LOGGER.warn("Vulkan->DXGI drain failed ({}); disabling DXGI presenter", c.failureReason());
			destroyInternal(true);
		}
	}

	private static void onAwaitSlotSpin() {
		Win32DxgiFlipCore c = spinCore;
		if (c != null && nextToDxgi <= renderSeq) {
			if (!pollReadyFramesInternal(c)) {
				spinOk = false;
			}
		}
	}

	private static boolean pollReadyFramesInternal(Win32DxgiFlipCore c) {
		VkDevice dev = vkDevice;
		if (dev == null || workerScratchAddr == 0L) {
			return false;
		}
		int ringMask = c.ringMask();
		long queriedSem = 0L;
		long completedVal = 0L;
		while (nextToDxgi <= renderSeq) {
			int ks = (int) ((nextToDxgi - 1L) & ringMask);
			long sem = slotTimelineSems[ks];
			long val = slotTimelineVals[ks];
			if (sem == 0L || val <= 0L) {
				slotTimelineSems[ks] = 0L;
				slotTimelineVals[ks] = 0L;
				c.enqueue(ks, nextToDxgi, 0L);
				nextToDxgi++;
				continue;
			}
			if (sem != queriedSem) {
				int r = VK12.nvkGetSemaphoreCounterValue(dev, sem, workerCounterAddr);
				if (r != VK10.VK_SUCCESS) {
					return false;
				}
				queriedSem = sem;
				completedVal = MemoryUtil.memGetLong(workerCounterAddr);
			}
			if (completedVal >= val) {
				slotTimelineSems[ks] = 0L;
				slotTimelineVals[ks] = 0L;
				c.enqueue(ks, nextToDxgi, 0L);
				nextToDxgi++;
			} else {
				break;
			}
		}
		return true;
	}

	private static boolean drainVulkanThrough(Win32DxgiFlipCore c, long targetSeq) {
		VkDevice dev = vkDevice;
		if (dev == null || workerScratchAddr == 0L) {
			return false;
		}
		int ringMask = c.ringMask();
		long deadline = System.nanoTime() + VK_DRAIN_DEADLINE_NS;
		while (nextToDxgi <= targetSeq && nextToDxgi <= renderSeq) {
			int ks = (int) ((nextToDxgi - 1L) & ringMask);
			long sem = slotTimelineSems[ks];
			long val = slotTimelineVals[ks];
			if (sem != 0L && val > 0L) {
				int r0 = VK12.nvkGetSemaphoreCounterValue(dev, sem, workerCounterAddr);
				if (r0 != VK10.VK_SUCCESS) {
					return false;
				}
				if (MemoryUtil.memGetLong(workerCounterAddr) < val) {
					MemoryUtil.memPutLong(workerSemAddr, sem);
					MemoryUtil.memPutLong(workerValAddr, val);
					while (true) {
						long remaining = deadline - System.nanoTime();
						if (remaining <= 0L) {
							return false;
						}
						int r = VK12.nvkWaitSemaphores(dev, workerWaitInfoAddr, Math.min(remaining, 50_000_000L));
						if (r == VK10.VK_SUCCESS) {
							break;
						}
						if (r != VK10.VK_TIMEOUT) {
							return false;
						}
					}
				}
			}
			slotTimelineSems[ks] = 0L;
			slotTimelineVals[ks] = 0L;
			c.enqueue(ks, nextToDxgi, 0L);
			nextToDxgi++;
		}
		return true;
	}

	/** Full shutdown cleanup (call from {@code VulkanGpuSurface.close()}). */
	public static void destroy() {
		destroyInternal(false);
	}

	/** Worker-thread hook: waits for Vulkan's timeline semaphore to reach {@code vkTimelineVal}. */
	private static boolean awaitVulkanTimeline(int slot, long seq, long vkTimelineVal, AtomicBoolean stopFlag) {
		VkDevice dev = vkDevice;
		long[] sems = slotTimelineSems;
		if (dev == null || sems == null || slot < 0 || slot >= sems.length || workerScratchAddr == 0L) {
			return false;
		}
		long sem = sems[slot];
		if (sem == 0L || vkTimelineVal <= 0L) {
			return true;
		}
		// Immediate non-blocking check first (zero syscall wait when GPU already retired the frame).
		int r0 = VK12.nvkGetSemaphoreCounterValue(dev, sem, workerCounterAddr);
		if (r0 != VK10.VK_SUCCESS) {
			return false;
		}
		if (MemoryUtil.memGetLong(workerCounterAddr) >= vkTimelineVal) {
			return true;
		}
		// Bounded spin with sparse counter polling (~8 us cadence) to avoid kernel sleep/wake jitter
		// on sub-250 us GPU frames without hammering the driver mutex.
		if (SEM_SPIN_NS > 0L) {
			long spinStart = System.nanoTime();
			long lastPoll = spinStart;
			while (!stopFlag.get()) {
				Thread.onSpinWait();
				long now = System.nanoTime();
				if (now - lastPoll >= 8_000L) {
					lastPoll = now;
					int r = VK12.nvkGetSemaphoreCounterValue(dev, sem, workerCounterAddr);
					if (r != VK10.VK_SUCCESS) {
						return false;
					}
					if (MemoryUtil.memGetLong(workerCounterAddr) >= vkTimelineVal) {
						return true;
					}
					if (now - spinStart >= SEM_SPIN_NS) {
						break;
					}
				}
			}
		}
		// Blocking timeline wait with bounded 50 ms slices so stop/device-loss never hangs.
		MemoryUtil.memPutLong(workerSemAddr, sem);
		MemoryUtil.memPutLong(workerValAddr, vkTimelineVal);
		long deadline = System.nanoTime() + 1_500_000_000L;
		while (!stopFlag.get()) {
			int r = VK12.nvkWaitSemaphores(dev, workerWaitInfoAddr, 50_000_000L);
			if (r == VK10.VK_SUCCESS) {
				return true;
			}
			if (r != VK10.VK_TIMEOUT) {
				return false;
			}
			if (System.nanoTime() >= deadline) {
				return false;
			}
		}
		return false;
	}

	private static boolean initForWindow(long glfwWindow, VulkanDevice device, int width, int height) {
		destroyInternal(false);
		if (!Win32DxgiFlipCore.ensureLibraries()) {
			permanentFallback = true;
			return false;
		}
		try {
			long hwnd = GLFWNativeWin32.glfwGetWin32Window(glfwWindow);
			if (hwnd == 0L) {
				permanentFallback = true;
				return false;
			}
			VkDevice dev = device.vkDevice();
			VkPhysicalDevice phys = dev.getPhysicalDevice();

			long vkLuid;
			try (MemoryStack stack = MemoryStack.stackPush()) {
				// 1. Verify Vulkan physical device LUID for exact same-GPU D3D11 pairing.
				VkPhysicalDeviceIDProperties idProps = VkPhysicalDeviceIDProperties.calloc(stack).sType$Default();
				VkPhysicalDeviceProperties2 props2 = VkPhysicalDeviceProperties2.calloc(stack)
					.sType$Default()
					.pNext(idProps.address());
				VK11.vkGetPhysicalDeviceProperties2(phys, props2);
				if (!idProps.deviceLUIDValid()) {
					LOGGER.info("Vulkan physical device has no valid LUID; using native WSI");
					permanentFallback = true;
					return false;
				}
				vkLuid = idProps.deviceLUID().getLong(0);

				// 2. Verify D3D11_TEXTURE_BIT importability & BLIT_DST support for R8G8B8A8_UNORM OPTIMAL.
				VkFormatProperties fmtProps = VkFormatProperties.calloc(stack);
				VK10.vkGetPhysicalDeviceFormatProperties(phys, VK10.VK_FORMAT_R8G8B8A8_UNORM, fmtProps);
				if ((fmtProps.optimalTilingFeatures() & VK10.VK_FORMAT_FEATURE_BLIT_DST_BIT) == 0) {
					LOGGER.info("Vulkan R8G8B8A8_UNORM OPTIMAL lacks BLIT_DST; using native WSI");
					permanentFallback = true;
					return false;
				}

				VkPhysicalDeviceExternalImageFormatInfo extFmtInfo = VkPhysicalDeviceExternalImageFormatInfo.calloc(stack)
					.sType$Default()
					.handleType(VK11.VK_EXTERNAL_MEMORY_HANDLE_TYPE_D3D11_TEXTURE_BIT);
				VkPhysicalDeviceImageFormatInfo2 imgFmtInfo = VkPhysicalDeviceImageFormatInfo2.calloc(stack)
					.sType$Default()
					.pNext(extFmtInfo.address())
					.format(VK10.VK_FORMAT_R8G8B8A8_UNORM)
					.type(VK10.VK_IMAGE_TYPE_2D)
					.tiling(VK10.VK_IMAGE_TILING_OPTIMAL)
					.usage(VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT)
					.flags(0);
				VkExternalImageFormatProperties extImgProps = VkExternalImageFormatProperties.calloc(stack).sType$Default();
				VkImageFormatProperties2 imgFmtProps = VkImageFormatProperties2.calloc(stack)
					.sType$Default()
					.pNext(extImgProps.address());
				int res = VK11.vkGetPhysicalDeviceImageFormatProperties2(phys, imgFmtInfo, imgFmtProps);
				int extFeats = extImgProps.externalMemoryProperties().externalMemoryFeatures();
				if (res != VK10.VK_SUCCESS || (extFeats & VK11.VK_EXTERNAL_MEMORY_FEATURE_IMPORTABLE_BIT) == 0) {
					LOGGER.info("Vulkan D3D11_TEXTURE_BIT import unsupported (res={}, feats=0x{}); using native WSI",
						res, Integer.toHexString(extFeats));
					permanentFallback = true;
					return false;
				}
			}

			allocWorkerScratch();
			vkDevice = dev;
			ownerDevice = device;
			ownerGlfwWindow = glfwWindow;

			Win32DxgiFlipCore newCore = new Win32DxgiFlipCore(
				"Vulkan", hwnd, vkLuid, width, height, DIAG,
				POLL_ON_RENDER ? null : VulkanDxgiAsyncPresenter::awaitVulkanTimeline);
			core = newCore;
			int ring = newCore.ringSize();
			vkImages = new long[ring];
			vkMemories = new long[ring];
			slotLastSeq = new long[ring];
			slotTimelineSems = new long[ring];
			slotTimelineVals = new long[ring];
			renderSeq = 0L;
			nextToDxgi = 1L;

			importSharedTextures(newCore, dev, phys, width, height);

			LOGGER.info("Enabled Windows async Vulkan->DXGI Flip-Model presenter ({}x{}, ring={}, maxQ={}, poll={}, LUID=0x{})",
				width, height, ring, Math.max(2, Math.min(ring - 1, MAX_QUEUED_PROP)),
				POLL_ON_RENDER ? "render" : "worker", Long.toHexString(vkLuid));
			return true;
		} catch (Throwable t) {
			LOGGER.warn("Vulkan->DXGI async presenter init failed ({}); using native WSI", t.toString());
			destroyInternal(true);
			return false;
		}
	}

	private static void importSharedTextures(Win32DxgiFlipCore c, VkDevice dev, VkPhysicalDevice phys, int width, int height) {
		int ring = c.ringSize();
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkPhysicalDeviceMemoryProperties memProps = VkPhysicalDeviceMemoryProperties.calloc(stack);
			VK10.vkGetPhysicalDeviceMemoryProperties(phys, memProps);

			VkExternalMemoryImageCreateInfo extImgCreate = VkExternalMemoryImageCreateInfo.calloc(stack)
				.sType$Default()
				.handleTypes(VK11.VK_EXTERNAL_MEMORY_HANDLE_TYPE_D3D11_TEXTURE_BIT);
			VkImageCreateInfo imgCreate = VkImageCreateInfo.calloc(stack)
				.sType$Default()
				.pNext(extImgCreate.address())
				.imageType(VK10.VK_IMAGE_TYPE_2D)
				.format(VK10.VK_FORMAT_R8G8B8A8_UNORM)
				.mipLevels(1)
				.arrayLayers(1)
				.samples(VK10.VK_SAMPLE_COUNT_1_BIT)
				.tiling(VK10.VK_IMAGE_TILING_OPTIMAL)
				.usage(VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT)
				.sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
				.initialLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED);
			imgCreate.extent().set(width, height, 1);

			LongBuffer pImg = stack.mallocLong(1);
			LongBuffer pMem = stack.mallocLong(1);
			VkMemoryRequirements memReqs = VkMemoryRequirements.calloc(stack);
			VkMemoryWin32HandlePropertiesKHR handleProps = VkMemoryWin32HandlePropertiesKHR.calloc(stack).sType$Default();

			for (int i = 0; i < ring; i++) {
				int res = VK10.vkCreateImage(dev, imgCreate, null, pImg);
				if (res != VK10.VK_SUCCESS) throw new IllegalStateException("vkCreateImage[" + i + "] res=" + res);
				long img = pImg.get(0);
				vkImages[i] = img; // register immediately for clean teardown

				VK10.vkGetImageMemoryRequirements(dev, img, memReqs);
				long ntHandle = c.sharedHandle(i);
				res = KHRExternalMemoryWin32.vkGetMemoryWin32HandlePropertiesKHR(
					dev, VK11.VK_EXTERNAL_MEMORY_HANDLE_TYPE_D3D11_TEXTURE_BIT, ntHandle, handleProps);
				if (res != VK10.VK_SUCCESS) {
					throw new IllegalStateException("vkGetMemoryWin32HandlePropertiesKHR[" + i + "] res=" + res);
				}
				int typeMask = memReqs.memoryTypeBits() & handleProps.memoryTypeBits();
				int memType = pickMemoryType(memProps, typeMask);
				if (memType < 0) {
					throw new IllegalStateException("No compatible Vulkan memory type (img=0x"
						+ Integer.toHexString(memReqs.memoryTypeBits()) + ", handle=0x"
						+ Integer.toHexString(handleProps.memoryTypeBits()) + ")");
				}

				VkMemoryDedicatedAllocateInfo dedInfo = VkMemoryDedicatedAllocateInfo.calloc(stack)
					.sType$Default()
					.image(img);
				VkImportMemoryWin32HandleInfoKHR importInfo = VkImportMemoryWin32HandleInfoKHR.calloc(stack)
					.sType$Default()
					.pNext(dedInfo.address())
					.handleType(VK11.VK_EXTERNAL_MEMORY_HANDLE_TYPE_D3D11_TEXTURE_BIT)
					.handle(ntHandle);
				VkMemoryAllocateInfo allocInfo = VkMemoryAllocateInfo.calloc(stack)
					.sType$Default()
					.pNext(importInfo.address())
					.allocationSize(memReqs.size())
					.memoryTypeIndex(memType);

				res = VK10.vkAllocateMemory(dev, allocInfo, null, pMem);
				if (res != VK10.VK_SUCCESS) throw new IllegalStateException("vkAllocateMemory[" + i + "] res=" + res);
				long mem = pMem.get(0);
				vkMemories[i] = mem;

				res = VK10.vkBindImageMemory(dev, img, mem, 0L);
				if (res != VK10.VK_SUCCESS) throw new IllegalStateException("vkBindImageMemory[" + i + "] res=" + res);
			}
		}
	}

	private static int pickMemoryType(VkPhysicalDeviceMemoryProperties memProps, int typeMask) {
		int count = memProps.memoryTypeCount();
		int fallback = -1;
		for (int i = 0; i < count; i++) {
			if ((typeMask & (1 << i)) != 0) {
				if ((memProps.memoryTypes(i).propertyFlags() & VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) != 0) {
					return i;
				}
				if (fallback < 0) {
					fallback = i;
				}
			}
		}
		return fallback;
	}

	private static void releaseVulkanImports(VkDevice dev) {
		if (dev != null) {
			if (vkImages != null) {
				for (int i = 0; i < vkImages.length; i++) {
					if (vkImages[i] != 0L) {
						VK10.vkDestroyImage(dev, vkImages[i], null);
						vkImages[i] = 0L;
					}
				}
			}
			if (vkMemories != null) {
				for (int i = 0; i < vkMemories.length; i++) {
					if (vkMemories[i] != 0L) {
						VK10.vkFreeMemory(dev, vkMemories[i], null);
						vkMemories[i] = 0L;
					}
				}
			}
		}
		if (slotLastSeq != null) {
			for (int i = 0; i < slotLastSeq.length; i++) {
				slotLastSeq[i] = 0L;
				slotTimelineSems[i] = 0L;
				slotTimelineVals[i] = 0L;
			}
		}
	}

	private static boolean resize(VulkanDevice device, int width, int height) {
		Win32DxgiFlipCore c = core;
		if (c == null) {
			return false;
		}
		try {
			VulkanAsyncPresenter.awaitIdle();
			if (POLL_ON_RENDER && !drainVulkanThrough(c, renderSeq)) {
				throw new IllegalStateException("Timeline drain before resize failed");
			}
			if (!c.quiesceAndDrain(renderSeq)) {
				throw new IllegalStateException("Quiesce before resize failed: " + c.failureReason());
			}
			device.graphicsQueue().waitIdle();
			VkDevice dev = device.vkDevice();
			releaseVulkanImports(dev);
			c.resizeAfterQuiesce(width, height);
			importSharedTextures(c, dev, dev.getPhysicalDevice(), width, height);
			return true;
		} catch (Throwable t) {
			LOGGER.warn("Vulkan->DXGI resize ({}x{}) failed ({}); falling back to native WSI", width, height, t.toString());
			destroyInternal(true);
			return false;
		}
	}

	private static void destroyInternal(boolean permanent) {
		if (permanent) {
			permanentFallback = true;
		}
		VulkanAsyncPresenter.awaitIdle();
		Win32DxgiFlipCore c = core;
		core = null;
		if (c != null) {
			c.destroy();
		}
		VulkanDevice od = ownerDevice;
		VkDevice dev = vkDevice;
		if (od != null && dev != null) {
			try {
				od.graphicsQueue().waitIdle();
			} catch (Throwable ignored) {
			}
			releaseVulkanImports(dev);
		}
		freeWorkerScratch();
		vkImages = null;
		vkMemories = null;
		slotLastSeq = null;
		slotTimelineSems = null;
		slotTimelineVals = null;
		renderSeq = 0L;
		nextToDxgi = 1L;
		ownerDevice = null;
		vkDevice = null;
		ownerGlfwWindow = 0L;
	}

	private static void allocWorkerScratch() {
		freeWorkerScratch();
		int total = 24 + VkSemaphoreWaitInfo.SIZEOF;
		long base = MemoryUtil.nmemCalloc(1L, total);
		workerScratchAddr = base;
		workerCounterAddr = base;
		workerSemAddr = base + 8L;
		workerValAddr = base + 16L;
		workerWaitInfoAddr = base + 24L;
		VkSemaphoreWaitInfo info = VkSemaphoreWaitInfo.create(workerWaitInfoAddr)
			.sType$Default()
			.pNext(0L)
			.flags(0)
			.semaphoreCount(1);
		// Point pSemaphores and pValues directly into our persistent scratch block.
		MemoryUtil.memPutAddress(workerWaitInfoAddr + VkSemaphoreWaitInfo.PSEMAPHORES, workerSemAddr);
		MemoryUtil.memPutAddress(workerWaitInfoAddr + VkSemaphoreWaitInfo.PVALUES, workerValAddr);
	}

	private static void freeWorkerScratch() {
		long addr = workerScratchAddr;
		if (addr != 0L) {
			workerScratchAddr = 0L;
			workerCounterAddr = 0L;
			workerSemAddr = 0L;
			workerValAddr = 0L;
			workerWaitInfoAddr = 0L;
			MemoryUtil.nmemFree(addr);
		}
	}
}
