package com.ephemera.render.backend;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.pacing.VulkanReflexController;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.ephemera.render.pacing.FrameStallDiagnostics;

/**
 * Render-thread coordinator for Vulkan low-latency queue control: driver-native NVIDIA Reflex
 * ({@link VulkanNativeLowLatency}) or Radeon Anti-Lag 2 ({@link VulkanAntiLag}) when the device exposes it, otherwise Ephemera's Reflex-style
 * emulation and Ultra 1-frame-in-flight mode.
 */
public final class VulkanLowLatencyRuntime {
	private static final int DXGI_BACKLOG_ENGAGE_STREAK = 4;
	private static final int DXGI_BACKLOG_RELEASE_STREAK = 16;

	private static final VulkanReflexController CONTROLLER = new VulkanReflexController();
	private static VulkanEncoderBridge activeEncoder;
	private static EphemeraConfig.VulkanLowLatencyMode lastMode = EphemeraConfig.VulkanLowLatencyMode.OFF;
	private static boolean lastDxgiOwned;
	private static boolean dxgiReflexEngaged;
	private static boolean dxgiLastFrameReflexWaited;
	private static int dxgiBacklogStreak;
	private static int dxgiIdleStreak;

	private VulkanLowLatencyRuntime() {}

	public static VulkanReflexController controller() {
		return CONTROLLER;
	}

	public static boolean hasEncoder() {
		return activeEncoder != null;
	}

	public static void registerEncoder(VulkanEncoderBridge encoder) {
		if (activeEncoder != encoder) {
			activeEncoder = encoder;
			reset();
			FrameStallDiagnostics.setBackendSnapshotter(VulkanLowLatencyRuntime::populateStallSnapshot);
		}
	}

	public static void unregisterEncoder(VulkanEncoderBridge encoder) {
		if (activeEncoder == encoder) {
			activeEncoder = null;
			reset();
			FrameStallDiagnostics.setBackendSnapshotter(null);
		}
	}

	public static void reset() {
		CONTROLLER.reset();
		lastDxgiOwned = false;
		dxgiReflexEngaged = false;
		dxgiLastFrameReflexWaited = false;
		dxgiBacklogStreak = 0;
		dxgiIdleStreak = 0;
	}

	/** Resets stale GPU/CPU Reflex timing whenever DXGI takes over or releases presentation ownership. */
	public static void onPresentationPathChanged() {
		reset();
		lastDxgiOwned = VulkanDxgiAsyncPresenter.ownsCurrentFrame();
	}

	private static void syncDxgiOwnershipState(boolean dxgiOwned) {
		if (dxgiOwned != lastDxgiOwned) {
			reset();
			lastDxgiOwned = dxgiOwned;
		}
	}

	private static void populateStallSnapshot(long[] out) {
		VulkanEncoderBridge enc = activeEncoder;
		if (enc != null) {
			long cur = enc.ephemera$currentSubmitIndex();
			out[0] = cur > 0L ? cur - 1L : 0L;
			out[1] = enc.ephemera$pollCompletedSubmitIndex();
		}
		if (VulkanDxgiAsyncPresenter.isActive()) {
			out[2] = VulkanDxgiAsyncPresenter.renderSeq();
			out[3] = VulkanDxgiAsyncPresenter.enqueuedSeq();
			out[4] = VulkanDxgiAsyncPresenter.presentedSeq();
			out[5] = VulkanDxgiAsyncPresenter.cachedCompletedD3dFence();
		}
	}

	/**
	 * Whether hardware Vulkan GPU timestamps should be recorded on this frame for Ephemera's
	 * emulated Reflex controller or capped-frame GPU-busy submit pacing. Separate from
	 * {@link #driverPacesFrame()} so capped/VSync frames on Radeon Anti-Lag keep GPU-time-aware
	 * submit pacing, and DXGI frames under sustained GPU backlog or low FPS receive real hardware
	 * GPU timing instead of relying solely on the timer-free fallback, while keeping zero timestamp
	 * overhead at unbacklogged high FPS.
	 */
	public static boolean wantsHardwareGpuTimestamps(EphemeraConfig.VulkanLowLatencyMode mode) {
		VulkanEncoderBridge enc = activeEncoder;
		return wantsHardwareGpuTimestamps(
			mode,
			VulkanNativeLowLatency.blocksDxgi(),
			VulkanAntiLag.available(),
			EphemeraPacerRuntime.isUncappedThroughputFrame(),
			VulkanDxgiAsyncPresenter.ownsCurrentFrame(),
			VulkanDxgiAsyncPresenter.isLowFpsMode(),
			VulkanAsyncPresenter.isDualQueueActive(),
			enc != null && enc.ephemera$isGpuBacklogged()
		);
	}

	/** Package-private decision matrix for deterministic unit testing without native drivers. */
	static boolean wantsHardwareGpuTimestamps(
		EphemeraConfig.VulkanLowLatencyMode mode,
		boolean nativeReflexAvailable,
		boolean antiLagAvailable,
		boolean uncappedThroughput,
		boolean dxgiOwned,
		boolean dxgiLowFps,
		boolean dualQueueActive,
		boolean gpuBacklogged
	) {
		if (mode != EphemeraConfig.VulkanLowLatencyMode.REFLEX) {
			return false;
		}
		if (nativeReflexAvailable) {
			return false;
		}
		// Capped / VSync frames are timed by Ephemera's frame pacer (even on Radeon Anti-Lag),
		// which reads estimatedGpuBusyNs() to schedule submissions before VBlank.
		if (!uncappedThroughput) {
			return true;
		}
		if (antiLagAvailable) {
			return false;
		}
		if (dxgiOwned) {
			return dxgiReflexEngaged || dxgiLowFps || gpuBacklogged;
		}
		if (dualQueueActive) {
			return gpuBacklogged;
		}
		return true;
	}

	/** Package-private test helper exercising DXGI ownership transitions and backlog hysteresis. */
	static boolean updateDxgiReflexStateForTest(boolean dxgiOwned, boolean backlogged, boolean lowFps) {
		return updateDxgiReflexStateForTest(dxgiOwned, backlogged, lowFps, dxgiLastFrameReflexWaited);
	}

	static boolean updateDxgiReflexStateForTest(boolean dxgiOwned, boolean backlogged, boolean lowFps, boolean prevFrameWaited) {
		syncDxgiOwnershipState(dxgiOwned);
		boolean engaged = dxgiOwned && updateDxgiBacklogHysteresis(backlogged, lowFps, prevFrameWaited);
		if (!engaged) {
			dxgiLastFrameReflexWaited = false;
		}
		return engaged;
	}

	static void onModeChangedForTest(EphemeraConfig.VulkanLowLatencyMode mode) {
		EphemeraConfig.VulkanLowLatencyMode effective = mode != null ? mode : EphemeraConfig.VulkanLowLatencyMode.OFF;
		if (effective != lastMode) {
			reset();
			lastMode = effective;
		}
	}

	private static boolean updateDxgiBacklogHysteresis(boolean backlogged, boolean lowFps, boolean prevFrameWaited) {
		if (lowFps) {
			dxgiReflexEngaged = true;
			dxgiBacklogStreak = DXGI_BACKLOG_ENGAGE_STREAK;
			dxgiIdleStreak = 0;
			return true;
		}
		if (backlogged) {
			dxgiIdleStreak = 0;
			if (++dxgiBacklogStreak >= DXGI_BACKLOG_ENGAGE_STREAK) {
				dxgiReflexEngaged = true;
			}
		} else if (dxgiReflexEngaged && prevFrameWaited) {
			// Reflex actively paced the previous frame and kept the GPU queue shallow: hold
			// engagement until the GPU genuinely finishes ahead of input without a Reflex wait.
			dxgiBacklogStreak = 0;
			dxgiIdleStreak = 0;
		} else {
			dxgiBacklogStreak = 0;
			if (dxgiReflexEngaged && ++dxgiIdleStreak >= DXGI_BACKLOG_RELEASE_STREAK) {
				dxgiReflexEngaged = false;
				dxgiIdleStreak = 0;
			}
		}
		return dxgiReflexEngaged;
	}

	/** Which low-latency path is pacing frames, for the Diagnostics page. */
	public static String statusLabel(EphemeraConfig.VulkanLowLatencyMode mode) {
		if (!VulkanModernCapabilities.isVulkanActive()) {
			return "n/a (OpenGL)";
		}
		String nativeLabel = VulkanNativeLowLatency.statusLabel(mode);
		if (nativeLabel != null && !VulkanDxgiAsyncPresenter.ownsCurrentFrame()) {
			return nativeLabel;
		}
		if (mode == null || mode == EphemeraConfig.VulkanLowLatencyMode.OFF) {
			return "Off";
		}
		if (mode == EphemeraConfig.VulkanLowLatencyMode.REFLEX) {
			if (VulkanDxgiAsyncPresenter.ownsCurrentFrame()) {
				return "DXGI Async + Ephemera Reflex (auto)";
			}
			if (VulkanAsyncPresenter.isDualQueueActive()) {
				return "Dual-Queue + Ephemera Reflex (auto)";
			}
		}
		return mode == EphemeraConfig.VulkanLowLatencyMode.ULTRA ? "Ultra 1-frame (emulated)" : "Ephemera Reflex (emulated)";
	}

	/** Whether native NVIDIA Reflex is available, including Boost and capped play. */
	public static boolean nativeActive() {
		return VulkanNativeLowLatency.available();
	}

	/** True when the driver times the current frame. Radeon Anti-Lag leaves capped frames to the frame pacer. */
	public static boolean driverPacesFrame() {
		return (VulkanNativeLowLatency.available() && !VulkanNativeLowLatency.timelinePacing())
			|| (VulkanAntiLag.available() || VulkanAsyncPresenter.isDualQueueActive() || VulkanDxgiAsyncPresenter.ownsCurrentFrame())
				&& EphemeraPacerRuntime.isUncappedThroughputFrame();
	}

	/** In place of {@link #awaitPreFrame} for capped frames. */
	public static void skipPreFrame() {
		VulkanAntiLag.newFrame();
	}

	/**
	 * Invoked inside {@code Minecraft.run()} immediately before {@code RenderSystem.pollEvents(...)}.
	 * Returns {@code true} if the render thread waited on Vulkan GPU/queue sync.
	 */
	public static boolean awaitPreFrame(boolean nextFrameIsTick, boolean uncappedGameplay) {
		VulkanAntiLag.newFrame();
		EphemeraConfig.VulkanLowLatencyMode mode = EphemeraCommon.config().backendVulkanLowLatency;
		if (VulkanNativeLowLatency.available()) {
			if (VulkanNativeLowLatency.selectDxgi(uncappedGameplay, mode)) {
				awaitEmulated(mode, nextFrameIsTick, uncappedGameplay);
				// The caller records only driver-owned waits as native Reflex pacing.
				return false;
			}
			VulkanEncoderBridge encoder = activeEncoder;
			boolean deep = uncappedGameplay && encoder != null && VulkanModernCapabilities.modernSyncActive()
				&& EphemeraCommon.config().backendVulkanThroughputQueue && VulkanAsyncPresenter.isDeepPipeline()
				&& !VulkanAsyncPresenter.isDualQueueActive() && !VulkanDxgiAsyncPresenter.ownsCurrentFrame();
			if (VulkanNativeLowLatency.selectTimelinePacing(deep, mode)) {
				encoder.ephemera$awaitPreFrameLowLatency(mode, false);
				// No native Reflex markers or sleep on this frame.
				return false;
			}
			// Runs for OFF too, so turning Reflex off reaches the driver.
			return VulkanNativeLowLatency.sleep(mode);
		}
		if (VulkanAntiLag.available()) {
			VulkanEncoderBridge encoder = activeEncoder;
			boolean backlogged = encoder != null && encoder.ephemera$isGpuBacklogged();
			return VulkanAntiLag.sleep(backlogged);
		}
		return awaitEmulated(mode, nextFrameIsTick, uncappedGameplay);
	}

	private static boolean awaitEmulated(EphemeraConfig.VulkanLowLatencyMode mode, boolean nextFrameIsTick,
			boolean uncappedGameplay) {
		if (mode == null || mode == EphemeraConfig.VulkanLowLatencyMode.OFF) {
			if (lastMode != EphemeraConfig.VulkanLowLatencyMode.OFF) {
				reset();
				lastMode = EphemeraConfig.VulkanLowLatencyMode.OFF;
			}
			return false;
		}
		if (mode != lastMode) {
			reset();
			lastMode = mode;
		}
		boolean dxgiOwned = VulkanDxgiAsyncPresenter.ownsCurrentFrame();
		syncDxgiOwnershipState(dxgiOwned);
		if (dxgiOwned && mode == EphemeraConfig.VulkanLowLatencyMode.REFLEX) {
			VulkanEncoderBridge encoder = activeEncoder;
			if (uncappedGameplay && encoder != null && VulkanDxgiAsyncPresenter.isPreInputRetirementEligible()) {
				dxgiLastFrameReflexWaited = false;
				return encoder.ephemera$awaitPreFrameLowLatency(mode, nextFrameIsTick);
			}
			boolean backlogged = encoder != null && encoder.ephemera$isGpuBacklogged();
			if (!updateDxgiBacklogHysteresis(backlogged, VulkanDxgiAsyncPresenter.isLowFpsMode(), dxgiLastFrameReflexWaited)) {
				dxgiLastFrameReflexWaited = false;
				return false;
			}
			// Sustained GPU backlog or low-FPS while DXGI owns frames: engage Ephemera's
			// hardware-timestamped emulated Reflex pre-input wait.
		} else if (VulkanAsyncPresenter.isDualQueueActive() && mode == EphemeraConfig.VulkanLowLatencyMode.REFLEX) {
			dxgiLastFrameReflexWaited = false;
			VulkanEncoderBridge encoder = activeEncoder;
			if (encoder == null || !encoder.ephemera$isGpuBacklogged()) {
				return false;
			}
		} else {
			dxgiLastFrameReflexWaited = false;
		}
		VulkanEncoderBridge encoder = activeEncoder;
		if (encoder == null) {
			dxgiLastFrameReflexWaited = false;
			return false;
		}
		boolean waited = encoder.ephemera$awaitPreFrameLowLatency(mode, nextFrameIsTick);
		if (dxgiOwned && mode == EphemeraConfig.VulkanLowLatencyMode.REFLEX) {
			dxgiLastFrameReflexWaited = waited;
		}
		return waited;
	}
}
