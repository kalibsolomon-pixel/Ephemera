package com.ephemera.render.backend;

import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.render.SubmitDepth;
import com.ephemera.platform.BorderlessFlipWindow;
import com.ephemera.platform.Win32DisplayRuntime;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import net.minecraft.client.Minecraft;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.NVLowLatency2;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VKCapabilitiesDevice;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkLatencySleepInfoNV;
import org.lwjgl.vulkan.VkLatencySleepModeInfoNV;
import org.lwjgl.vulkan.VkSemaphoreCreateInfo;
import org.lwjgl.vulkan.VkSemaphoreTypeCreateInfo;
import org.lwjgl.vulkan.VkSemaphoreWaitInfo;
import org.lwjgl.vulkan.VkSetLatencyMarkerInfoNV;

import java.nio.LongBuffer;

/**
 * Driver-native NVIDIA Reflex through {@code VK_NV_low_latency2}, used in place of Ephemera's
 * queue controller except on selected uncapped laptop configurations.
 *
 * <p>Unlike the emulation, the driver sees the real GPU queue and display timing, so the sleep is
 * safe under VSync, G-SYNC/VRR, and FPS caps (where the emulation stands down). Ephemera's Reflex
 * mode maps to Reflex On and Ultra to Reflex On + Boost (higher GPU clocks under light load).
 *
 * <p>Per frame on the render thread: {@link #sleep} right before input polling (the driver delays
 * the CPU through a timeline semaphore), then SIMULATION / RENDERSUBMIT markers, then the frame's
 * present carries the same id through {@code VkPresentIdKHR} with PRESENT markers around it. Marker
 * calls are thread-safe for the extension; only swapchain destruction is serialized, and the
 * surface drains the async presenter before that.
 */
public final class VulkanNativeLowLatency {
	/** A sleep that does not signal within this long means the driver path is broken; fall back. */
	private static final long SLEEP_TIMEOUT_NS = 1_000_000_000L;

	private static VkDevice device;
	private static volatile long swapchain;
	private static long semaphore;
	private static long semaphoreValue;
	private static volatile boolean failed;
	private static int appliedMode = -1;
	private static final VulkanTimelinePacing TIMING = new VulkanTimelinePacing();
	private static boolean largeSurface;
	private static boolean preferTimelinePacing;
	private static boolean timelinePacing;
	private static boolean yieldedToDxgi;

	private static long frameId;
	private static boolean frameOpen;
	private static boolean renderStarted;
	private static boolean renderSubmitted;

	private VulkanNativeLowLatency() {}

	// Stay within the measured range. Larger surfaces need a later input sample.
	static boolean withinTimelineBudget(int width, int height) {
		return width > 0 && height > 0 && (long) width * height <= 2560 * 1440;
	}

	static boolean preferTimelinePacing(boolean windows, int vendor, String deviceName, String override) {
		return windows && vendor == VulkanModernCapabilities.VENDOR_NVIDIA && override == null
			&& deviceName != null && deviceName.contains("RTX 4060 Laptop GPU");
	}

	static boolean useTimelinePacing(boolean preferred, boolean uncapped, EphemeraConfig.VulkanLowLatencyMode mode,
			VulkanModernCapabilities.PresentMode presentation) {
		return preferred && uncapped && mode == EphemeraConfig.VulkanLowLatencyMode.REFLEX
			&& presentation == VulkanModernCapabilities.PresentMode.IMMEDIATE;
	}

	/** Select a single owner before sampling input. In-flight presents keep their own marker IDs. */
	static boolean selectTimelinePacing(boolean uncapped, EphemeraConfig.VulkanLowLatencyMode mode) {
		boolean next = useTimelinePacing(preferTimelinePacing, uncapped, mode, VulkanModernCapabilities.presentMode());
		if (next && largeSurface && !timelinePacing) {
			next = TIMING.warmedUp(System.nanoTime());
		}
		if (next && !timelinePacing) {
			TIMING.reset();
			sleep(EphemeraConfig.VulkanLowLatencyMode.OFF);
		}
		timelinePacing = next;
		return timelinePacing();
	}

	/** Sample once, before input. The encoder reuses this decision when it submits. */
	public static int preInputDepth() {
		TIMING.observeFrame(System.nanoTime(), largeSurface);
		return useSpareSlot() ? SubmitDepth.MAX : SubmitDepth.DEEP;
	}

	public static boolean pollFastSlot() {
		return TIMING.pollFastSlot();
	}

	public static boolean useSpareSlot() {
		return timelinePacing() && TIMING.useSpareSlot();
	}

	public static VulkanTimelinePacing timelineEstimator() {
		return largeSurface ? TIMING : null;
	}

	public static boolean timelinePacing() {
		// A marker for a queued present can fail on the worker after the handoff.
		return timelinePacing && !failed;
	}

	/** True when the device enabled {@code VK_NV_low_latency2} and a latency-enabled swapchain exists. */
	public static boolean available() {
		return !failed && swapchain != 0L && VulkanModernCapabilities.get().nvLowLatencyEnabled();
	}

	/** An enabled extension alone does not own input timing after a confirmed sleep-mode OFF. */
	public static boolean blocksDxgi() {
		return available() && (!yieldedToDxgi || appliedMode != 0 || frameOpen);
	}

	static boolean canYieldToDxgi(boolean preferred, EphemeraConfig.VulkanLowLatencyMode mode,
			VulkanModernCapabilities.PresentMode present, boolean open, boolean gameplay,
			boolean owned, boolean transientFrame) {
		return !open && useTimelinePacing(preferred, gameplay || (owned && transientFrame), mode, present);
	}

	/** Render thread, before input. Keep Reflex available on the original WSI swapchain. */
	static boolean selectDxgi(boolean uncapped, EphemeraConfig.VulkanLowLatencyMode mode) {
		yieldedToDxgi = false;
		if (!preferTimelinePacing || !VulkanDxgiAsyncPresenter.canTakeOverReflex()) return false;
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || (!Win32DisplayRuntime.isBorderlessActive()
				&& (Object) mc.getWindow() instanceof BorderlessFlipWindow window
				&& window.ephemera$isExclusiveFullscreen())) return false;
		boolean owned = VulkanDxgiAsyncPresenter.ownsCurrentFrame();
		boolean gameplay = uncapped && !EphemeraPacerRuntime.isTransientDxgiState(mc);
		if (!canYieldToDxgi(preferTimelinePacing, mode, VulkanModernCapabilities.presentMode(), frameOpen,
				gameplay, owned, !gameplay && owned && EphemeraPacerRuntime.canStayOnDxgiForTransientFrame(mc))) {
			return false;
		}
		timelinePacing = false;
		if (appliedMode != 0) sleep(EphemeraConfig.VulkanLowLatencyMode.OFF);
		yieldedToDxgi = available() && appliedMode == 0 && !frameOpen;
		return yieldedToDxgi;
	}

	/** Whether presents carry their id to the driver. Radeon Anti-Lag gets it from its own call. */
	public static boolean chainsPresentIds() {
		return swapchain != 0L;
	}

	/** Whether swapchains should be created latency-enabled (the device extension is on). */
	public static boolean wantsLatencySwapchain() {
		return !failed && VulkanModernCapabilities.get().nvLowLatencyEnabled();
	}

	/** Short label for diagnostics. */
	public static String statusLabel(EphemeraConfig.VulkanLowLatencyMode mode) {
		if (!VulkanModernCapabilities.get().nvLowLatencyEnabled()) {
			return VulkanAntiLag.available() ? "Radeon Anti-Lag 2" : null;
		}
		if (timelinePacing() && mode == EphemeraConfig.VulkanLowLatencyMode.REFLEX) {
			return "Ephemera Reflex (submission timeline)";
		}
		if (failed) {
			return "NVIDIA Reflex unavailable (emulated)";
		}
		if (mode == null || mode == EphemeraConfig.VulkanLowLatencyMode.OFF) {
			return "NVIDIA Reflex (off)";
		}
		return mode == EphemeraConfig.VulkanLowLatencyMode.ULTRA ? "NVIDIA Reflex + Boost" : "NVIDIA Reflex";
	}

	/** Called after any swapchain was created. */
	public static void onDevice(VkDevice vkDevice) {
		VulkanAntiLag.attach(vkDevice);
	}

	/** Called after a swapchain was created with {@code VkSwapchainLatencyCreateInfoNV}. */
	public static void onSwapchainCreated(VkDevice vkDevice, long handle, int width, int height) {
		if (device != vkDevice) {
			onSurfaceClosed();
			device = vkDevice;
		}
		if (failed) {
			return;
		}
		VKCapabilitiesDevice caps = vkDevice.getCapabilities();
		if (!caps.VK_NV_low_latency2 || caps.vkLatencySleepNV == 0L || caps.vkSetLatencySleepModeNV == 0L
			|| caps.vkSetLatencyMarkerNV == 0L) {
			fail("driver did not load the VK_NV_low_latency2 entry points");
			return;
		}
		appliedMode = -1;
		yieldedToDxgi = false;
		frameOpen = false;
		if (semaphore == 0L && !createSemaphore(vkDevice)) {
			fail("could not create the Reflex timeline semaphore");
			return;
		}
		var capsInfo = VulkanModernCapabilities.get();
		largeSurface = (long) width * height > 1280 * 720;
		preferTimelinePacing = withinTimelineBudget(width, height)
			&& preferTimelinePacing(Win32DisplayRuntime.IS_WINDOWS, capsInfo.vendorId(), capsInfo.deviceName(),
				System.getProperty("ephemera.vulkan.nvLowLatency"));
		timelinePacing = false;
		swapchain = handle;
	}

	/** Called before the swapchain is destroyed (after the async presenter drained). */
	public static void onSwapchainDestroyed() {
		swapchain = 0L;
		yieldedToDxgi = false;
		timelinePacing = false;
		frameOpen = false;
	}

	/** Called when the surface closes; the device is still alive. */
	public static void onSurfaceClosed() {
		VulkanAntiLag.detach();
		onSwapchainDestroyed();
		if (semaphore != 0L && device != null) {
			VK12.vkDestroySemaphore(device, semaphore, null);
		}
		semaphore = 0L;
		semaphoreValue = 0L;
		device = null;
	}

	/** Releases the timeline semaphore while its owning device is still alive. */
	public static void onDeviceClosed(VkDevice closing) {
		try {
			// A present may still be on its way to the driver.
			VulkanAsyncPresenter.awaitIdle();
		} catch (RuntimeException e) {
			VulkanModernCapabilities.LOGGER.warn("A present failed while the graphics device was closing", e);
		}
		if (device == closing || device == null) {
			onSurfaceClosed();
			failed = false;
		}
	}

	/**
	 * Render thread, right before input polling. Applies the sleep mode and, when Reflex is on,
	 * lets the driver hold the CPU until the latency-optimal frame start. Returns true if it slept.
	 */
	public static boolean sleep(EphemeraConfig.VulkanLowLatencyMode mode) {
		long sc = swapchain;
		if (!available() || device == null) {
			return false;
		}
		boolean on = mode != null && mode != EphemeraConfig.VulkanLowLatencyMode.OFF;
		boolean boost = mode == EphemeraConfig.VulkanLowLatencyMode.ULTRA;
		int encoded = (on ? 1 : 0) | (boost ? 2 : 0);
		try (MemoryStack stack = MemoryStack.stackPush()) {
			if (encoded != appliedMode) {
				VkLatencySleepModeInfoNV info = VkLatencySleepModeInfoNV.calloc(stack)
					.sType$Default()
					.lowLatencyMode(on)
					.lowLatencyBoost(boost)
					.minimumIntervalUs(0);
				int res = NVLowLatency2.vkSetLatencySleepModeNV(device, sc, info);
				if (res != VK12.VK_SUCCESS) {
					fail("vkSetLatencySleepModeNV returned " + res);
					return false;
				}
				appliedMode = encoded;
				VulkanModernCapabilities.LOGGER.info("NVIDIA Reflex (VK_NV_low_latency2) sleep mode: lowLatency={}, boost={}", on, boost);
			}
			if (!on) {
				frameOpen = false;
				return false;
			}
			long value = ++semaphoreValue;
			VkLatencySleepInfoNV sleepInfo = VkLatencySleepInfoNV.calloc(stack)
				.sType$Default()
				.signalSemaphore(semaphore)
				.value(value);
			int res = NVLowLatency2.vkLatencySleepNV(device, sc, sleepInfo);
			if (res != VK12.VK_SUCCESS) {
				fail("vkLatencySleepNV returned " + res);
				return false;
			}
			VkSemaphoreWaitInfo wait = VkSemaphoreWaitInfo.calloc(stack)
				.sType$Default()
				.semaphoreCount(1)
				.pSemaphores(stack.longs(semaphore))
				.pValues(stack.longs(value));
			res = VK12.vkWaitSemaphores(device, wait, SLEEP_TIMEOUT_NS);
			if (res != VK12.VK_SUCCESS) {
				fail("Reflex sleep semaphore did not signal (" + res + ")");
				return false;
			}
			frameId++;
			frameOpen = true;
			renderStarted = false;
			renderSubmitted = false;
			marker(stack, sc, frameId, NVLowLatency2.VK_LATENCY_MARKER_SIMULATION_START_NV);
			marker(stack, sc, frameId, NVLowLatency2.VK_LATENCY_MARKER_INPUT_SAMPLE_NV);
			return true;
		} catch (RuntimeException e) {
			fail(e.toString());
			return false;
		}
	}

	/**
	 * Marks the first command buffer and returns whether Reflex owns this frame. Every subsequent
	 * command buffer can skip the emulated controller's timestamp checks until the frame closes.
	 */
	public static boolean onRenderStart() {
		if (!frameOpen || renderStarted) {
			return frameOpen;
		}
		renderStarted = true;
		long sc = swapchain;
		if (sc == 0L) {
			return false;
		}
		try (MemoryStack stack = MemoryStack.stackPush()) {
			marker(stack, sc, frameId, NVLowLatency2.VK_LATENCY_MARKER_SIMULATION_END_NV);
			marker(stack, sc, frameId, NVLowLatency2.VK_LATENCY_MARKER_RENDERSUBMIT_START_NV);
		} catch (RuntimeException e) {
			fail(e.toString());
		}
		return frameOpen;
	}

	/** Render thread, after the frame's submit was issued or queued. */
	public static void onRenderSubmitted() {
		if (!frameOpen || !renderStarted || renderSubmitted) {
			return;
		}
		renderSubmitted = true;
		long sc = swapchain;
		if (sc == 0L) {
			return;
		}
		try (MemoryStack stack = MemoryStack.stackPush()) {
			marker(stack, sc, frameId, NVLowLatency2.VK_LATENCY_MARKER_RENDERSUBMIT_END_NV);
		} catch (RuntimeException e) {
			fail(e.toString());
		}
	}

	/**
	 * Render thread, when the frame hands off its present: the id to chain through
	 * {@code VkPresentIdKHR}, or 0 when Reflex is not tracking this frame. Closes the frame.
	 */
	public static long takePresentId() {
		if (!frameOpen) {
			return VulkanAntiLag.takeFrame();
		}
		frameOpen = false;
		return swapchain != 0L ? frameId : 0L;
	}

	/** Render thread, when the frame ends without a present. */
	public static void skipPresent() {
		frameOpen = false;
		VulkanAntiLag.newFrame();
	}

	/**
	 * Any thread, immediately around {@code vkQueuePresentKHR} for a frame that had a present id.
	 * Never throws, so a marker problem can not take the present down with it.
	 */
	public static void markPresent(long presentId, boolean start) {
		long sc = swapchain;
		if (presentId != 0L && sc == 0L && start) {
			VulkanAntiLag.beforePresent(presentId);
			return;
		}
		if (presentId == 0L || sc == 0L || failed) {
			return;
		}
		try (MemoryStack stack = MemoryStack.stackPush()) {
			marker(stack, sc, presentId, start
				? NVLowLatency2.VK_LATENCY_MARKER_PRESENT_START_NV
				: NVLowLatency2.VK_LATENCY_MARKER_PRESENT_END_NV);
		} catch (RuntimeException e) {
			fail(e.toString());
		}
	}

	private static void marker(MemoryStack stack, long sc, long id, int marker) {
		VkDevice dev = device;
		if (dev == null) {
			return;
		}
		VkSetLatencyMarkerInfoNV info = VkSetLatencyMarkerInfoNV.calloc(stack)
			.sType$Default()
			.presentID(id)
			.marker(marker);
		NVLowLatency2.vkSetLatencyMarkerNV(dev, sc, info);
	}

	private static boolean createSemaphore(VkDevice vkDevice) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkSemaphoreTypeCreateInfo type = VkSemaphoreTypeCreateInfo.calloc(stack)
				.sType$Default()
				.semaphoreType(VK12.VK_SEMAPHORE_TYPE_TIMELINE)
				.initialValue(0L);
			VkSemaphoreCreateInfo info = VkSemaphoreCreateInfo.calloc(stack)
				.sType$Default()
				.pNext(type.address());
			LongBuffer out = stack.mallocLong(1);
			if (VK12.vkCreateSemaphore(vkDevice, info, null, out) != VK12.VK_SUCCESS) {
				return false;
			}
			semaphore = out.get(0);
			semaphoreValue = 0L;
			return true;
		}
	}

	/** Disables the native path for the session; the CPU emulation takes over on the next frame. */
	public static void disable(String reason) {
		fail(reason);
	}

	private static void fail(String reason) {
		if (!failed) {
			failed = true;
			frameOpen = false;
			VulkanModernCapabilities.LOGGER.warn("NVIDIA Reflex (VK_NV_low_latency2) disabled, falling back to Ephemera's emulated Reflex: {}", reason);
		}
	}
}
