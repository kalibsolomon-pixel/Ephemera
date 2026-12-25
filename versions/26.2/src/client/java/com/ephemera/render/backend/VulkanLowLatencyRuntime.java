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
	 * emulated Reflex controller. Separate from {@link #driverPacesFrame()} so DXGI frames under
	 * sustained GPU backlog or low FPS receive real hardware GPU timing instead of relying solely
	 * on the timer-free fallback, while keeping zero timestamp overhead at unbacklogged high FPS.
	 */
	public static boolean wantsHardwareGpuTimestamps(EphemeraConfig.VulkanLowLatencyMode mode) {
		if (mode != EphemeraConfig.VulkanLowLatencyMode.REFLEX) {
			return false;
		}
		if (VulkanNativeLowLatency.available() || VulkanAntiLag.available()) {
			return false;
		}
		boolean dxgiOwned = VulkanDxgiAsyncPresenter.ownsCurrentFrame();
		if (dxgiOwned) {
			VulkanEncoderBridge enc = activeEncoder;
			return dxgiReflexEngaged
				|| VulkanDxgiAsyncPresenter.isLowFpsMode()
				|| (enc != null && enc.ephemera$isGpuBacklogged());
		}
		if (VulkanAsyncPresenter.isDualQueueActive() && EphemeraPacerRuntime.isUncappedThroughputFrame()) {
			VulkanEncoderBridge enc = activeEncoder;
			return enc != null && enc.ephemera$isGpuBacklogged();
		}
		return true;
	}

	/** Package-private test helper exercising DXGI ownership transitions and backlog hysteresis. */
	static boolean updateDxgiReflexStateForTest(boolean dxgiOwned, boolean backlogged, boolean lowFps) {
		syncDxgiOwnershipState(dxgiOwned);
		return dxgiOwned && updateDxgiBacklogHysteresis(backlogged, lowFps);
	}

	private static boolean updateDxgiBacklogHysteresis(boolean backlogged, boolean lowFps) {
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
		if (nativeLabel != null) {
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

	/** True when the driver paces frames itself, which stays safe under VSync, VRR, and FPS caps. */
	public static boolean nativeActive() {
		return VulkanNativeLowLatency.available();
	}

	/** True when the driver times the current frame. Radeon Anti-Lag leaves capped frames to the frame pacer. */
	public static boolean driverPacesFrame() {
		return VulkanNativeLowLatency.available()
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
	public static boolean awaitPreFrame(boolean nextFrameIsTick) {
		VulkanAntiLag.newFrame();
		EphemeraConfig.VulkanLowLatencyMode mode = EphemeraCommon.config().backendVulkanLowLatency;
		if (VulkanNativeLowLatency.available()) {
			// Runs for OFF too, so turning Reflex off reaches the driver.
			return VulkanNativeLowLatency.sleep(mode);
		}
		if (VulkanAntiLag.available()) {
			VulkanEncoderBridge encoder = activeEncoder;
			boolean backlogged = encoder != null && encoder.ephemera$isGpuBacklogged();
			return VulkanAntiLag.sleep(backlogged);
		}
		boolean dxgiOwned = VulkanDxgiAsyncPresenter.ownsCurrentFrame();
		syncDxgiOwnershipState(dxgiOwned);
		if (dxgiOwned && mode == EphemeraConfig.VulkanLowLatencyMode.REFLEX) {
			VulkanEncoderBridge encoder = activeEncoder;
			boolean backlogged = encoder != null && encoder.ephemera$isGpuBacklogged();
			if (!updateDxgiBacklogHysteresis(backlogged, VulkanDxgiAsyncPresenter.isLowFpsMode())) {
				return false;
			}
			// Sustained GPU backlog or low-FPS while DXGI owns frames: engage Ephemera's
			// hardware-timestamped emulated Reflex pre-input wait.
		} else if (VulkanAsyncPresenter.isDualQueueActive() && mode == EphemeraConfig.VulkanLowLatencyMode.REFLEX) {
			VulkanEncoderBridge encoder = activeEncoder;
			if (encoder == null || !encoder.ephemera$isGpuBacklogged()) {
				return false;
			}
		}
		if (mode == null || mode == EphemeraConfig.VulkanLowLatencyMode.OFF) {
			if (lastMode != EphemeraConfig.VulkanLowLatencyMode.OFF) {
				CONTROLLER.reset();
				lastMode = EphemeraConfig.VulkanLowLatencyMode.OFF;
			}
			return false;
		}
		if (mode != lastMode) {
			CONTROLLER.reset();
			lastMode = mode;
		}
		VulkanEncoderBridge encoder = activeEncoder;
		if (encoder == null) {
			return false;
		}
		return encoder.ephemera$awaitPreFrameLowLatency(mode, nextFrameIsTick);
	}
}
