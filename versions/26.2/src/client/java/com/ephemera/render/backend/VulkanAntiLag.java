package com.ephemera.render.backend;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.config.EphemeraConfig;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.AMDAntiLag;
import org.lwjgl.vulkan.VkAntiLagDataAMD;
import org.lwjgl.vulkan.VkAntiLagPresentationInfoAMD;
import org.lwjgl.vulkan.VkDevice;

/**
 * Radeon Anti-Lag 2 through {@code VK_AMD_anti_lag}, the counterpart of {@link VulkanNativeLowLatency}'s
 * NVIDIA path. The driver holds the CPU right before input is read, for as long as the GPU still has
 * work to do. Used for the Reflex mode of uncapped frames only: Ultra keeps Ephemera's own one-frame
 * limit, and an FPS cap or VSync leaves nothing queued to wait for.
 *
 * <p>The input call runs on the render thread. The matching present call runs wherever the frame is
 * presented, so each thread has its own structs.
 */
public final class VulkanAntiLag {
	private static final boolean ALWAYS_ACTIVE = Boolean.getBoolean("ephemera.vulkan.alwaysAntiLag");
	/** Consecutive GPU-backlogged frames required before engaging Radeon Anti-Lag 2 on uncapped throughput frames. */
	private static final int BACKLOG_ENGAGE_STREAK = 16;
	/** Consecutive unbacklogged frames required before disengaging Radeon Anti-Lag 2. */
	private static final int BACKLOG_RELEASE_STREAK = 32;
	/** Minimum Anti-Lag STAGE_INPUT wait duration that counts as meaningful GPU-bound pacing (vs fixed ~50 us driver call cost). */
	private static final long ACTIVE_PACING_THRESHOLD_NS = 250_000L;
	private static volatile VkDevice device;
	private static volatile boolean failed;
	/** Handed to the present after the last paced one: the driver has to stop, but only once that one is through. */
	private static final long OFF = -1L;
	private static boolean engaged;
	private static boolean logged;
	private static long frame;
	private static boolean frameOpen;
	private static boolean backlogEngaged;
	private static int backlogStreak;
	private static int idleStreak;

	private static final class Data {
		final VkAntiLagDataAMD data = VkAntiLagDataAMD.calloc().sType$Default();
		final VkAntiLagPresentationInfoAMD info = VkAntiLagPresentationInfoAMD.calloc().sType$Default();

		void update(VkDevice device, int mode, int stage, long frame) {
			info.stage(stage).frameIndex(frame);
			data.mode(mode).maxFPS(0).pPresentationInfo(info);
			AMDAntiLag.vkAntiLagUpdateAMD(device, data);
		}

		void off(VkDevice device) {
			data.mode(AMDAntiLag.VK_ANTI_LAG_MODE_OFF_AMD).maxFPS(0);
			MemoryUtil.memPutAddress(data.address() + VkAntiLagDataAMD.PPRESENTATIONINFO, 0L);
			AMDAntiLag.vkAntiLagUpdateAMD(device, data);
		}
	}

	/** One per presenting thread, for as long as the game runs. */
	private static final ThreadLocal<Data> DATA = ThreadLocal.withInitial(Data::new);

	private VulkanAntiLag() {}

	/** Whether the driver supports Anti-Lag for the current configuration (never active alongside dual-queue or DXGI present). */
	public static boolean available() {
		return device != null && !failed
			&& !VulkanAsyncPresenter.isDualQueueActive()
			&& !VulkanDxgiAsyncPresenter.ownsCurrentFrame()
			&& EphemeraCommon.config().backendVulkanLowLatency == EphemeraConfig.VulkanLowLatencyMode.REFLEX;
	}

	/** Whether Radeon Anti-Lag 2 is actively pacing frames right now (engaged on a GPU-backlogged stream). */
	public static boolean pacingActive() {
		return available() && (ALWAYS_ACTIVE || engaged || backlogEngaged);
	}

	/** Called for every new swapchain. */
	static void attach(VkDevice vkDevice) {
		if (!VulkanModernCapabilities.get().amdAntiLagEnabled() || vkDevice == device) return;
		if (vkDevice.getCapabilities().vkAntiLagUpdateAMD == 0L) {
			fail("the driver did not load its entry point");
			return;
		}
		failed = false;
		engaged = false;
		frameOpen = false;
		backlogEngaged = false;
		backlogStreak = 0;
		idleStreak = 0;
		device = vkDevice;
	}

	static void detach() {
		device = null;
		engaged = false;
		frameOpen = false;
		backlogEngaged = false;
		backlogStreak = 0;
		idleStreak = 0;
	}

	/**
	 * Render thread, right before input is read. When the GPU has no submission backlog (CPU or
	 * presentation bound uncapped throughput), standing down avoids Radeon Anti-Lag 2's ~40-60 us
	 * driver-side input stall while automatically engaging with hysteresis whenever the GPU queue
	 * starts building up.
	 */
	static boolean sleep(boolean gpuBacklogged) {
		VkDevice current = device;
		if (current == null || VulkanAsyncPresenter.isDualQueueActive() || VulkanDxgiAsyncPresenter.ownsCurrentFrame()) return false;
		boolean gated = !ALWAYS_ACTIVE && EphemeraCommon.config().backendVulkanThroughputQueue;
		if (gated && !backlogEngaged) {
			if (gpuBacklogged) {
				idleStreak = 0;
				if (++backlogStreak >= BACKLOG_ENGAGE_STREAK) {
					backlogEngaged = true;
				}
			} else {
				backlogStreak = 0;
			}
			if (!backlogEngaged) {
				// Leaving frameOpen false makes takeFrame() emit a clean VK_ANTI_LAG_MODE_OFF_AMD
				// transition on the next present if Anti-Lag was previously engaged.
				return false;
			}
		}
		// An earlier request to stop may still wait for its present.
		if (!engaged) VulkanAsyncPresenter.awaitPresentDone();
		long inputStartNs = gated ? System.nanoTime() : 0L;
		try {
			DATA.get().update(current, AMDAntiLag.VK_ANTI_LAG_MODE_ON_AMD, AMDAntiLag.VK_ANTI_LAG_STAGE_INPUT_AMD, ++frame);
		} catch (RuntimeException e) {
			fail(e.toString());
			return false;
		}
		frameOpen = true;
		engaged = true;
		if (gated) {
			long inputWaitNs = System.nanoTime() - inputStartNs;
			if (gpuBacklogged || inputWaitNs >= ACTIVE_PACING_THRESHOLD_NS) {
				idleStreak = 0;
			} else if (++idleStreak >= BACKLOG_RELEASE_STREAK) {
				backlogEngaged = false;
				backlogStreak = 0;
				idleStreak = 0;
				if (VulkanDiagTracker.ENABLED) {
					VulkanModernCapabilities.LOGGER.info("Radeon Anti-Lag 2 standing down (GPU unbacklogged)");
				}
			}
		}
		if (!logged) {
			logged = true;
			VulkanModernCapabilities.LOGGER.info("Radeon Anti-Lag 2 (VK_AMD_anti_lag) active");
		}
		return true;
	}

	/** Render thread: immediately sends OFF to the driver while lanes are idle (before switching to dual-queue). */
	public static void disengageSync() {
		VkDevice current = device;
		backlogEngaged = false;
		backlogStreak = 0;
		idleStreak = 0;
		frameOpen = false;
		if (current == null || failed || !engaged) {
			engaged = false;
			return;
		}
		engaged = false;
		try {
			DATA.get().off(current);
		} catch (RuntimeException e) {
			fail(e.toString());
		}
	}

	/** Render thread, before input of every frame: a frame that was never presented is over. */
	static void newFrame() {
		frameOpen = false;
	}

	/**
	 * Render thread, when the frame hands off its present: its number, 0 when it has none, or a request to
	 * stop once frames are capped or another mode is chosen. Presents run in order, so that one comes last.
	 */
	static long takeFrame() {
		if (frameOpen) {
			frameOpen = false;
			return frame;
		}
		if (!engaged) return 0L;
		engaged = false;
		return OFF;
	}

	/** Any thread, right before the frame is presented. Never throws. */
	static void beforePresent(long presented) {
		VkDevice current = device;
		if (current == null || failed) return;
		try {
			if (presented == OFF) DATA.get().off(current);
			else DATA.get().update(current, AMDAntiLag.VK_ANTI_LAG_MODE_ON_AMD, AMDAntiLag.VK_ANTI_LAG_STAGE_PRESENT_AMD, presented);
		} catch (RuntimeException e) {
			fail(e.toString());
		}
	}

	private static void fail(String reason) {
		if (failed) return;
		failed = true;
		VulkanModernCapabilities.LOGGER.warn("Radeon Anti-Lag 2 (VK_AMD_anti_lag) disabled, using Ephemera's own pacing: {}", reason);
	}
}
