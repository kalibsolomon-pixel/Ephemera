package com.ephemera.render.backend;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.pacing.VulkanReflexController;
import com.ephemera.render.pacing.EphemeraPacerRuntime;

/**
 * Render-thread coordinator for Vulkan low-latency queue control: driver-native NVIDIA Reflex
 * ({@link VulkanNativeLowLatency}) or Radeon Anti-Lag 2 ({@link VulkanAntiLag}) when the device exposes it, otherwise Ephemera's Reflex-style
 * emulation and Ultra 1-frame-in-flight mode.
 */
public final class VulkanLowLatencyRuntime {
	private static final VulkanReflexController CONTROLLER = new VulkanReflexController();
	private static VulkanEncoderBridge activeEncoder;
	private static EphemeraConfig.VulkanLowLatencyMode lastMode = EphemeraConfig.VulkanLowLatencyMode.OFF;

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
			CONTROLLER.reset();
		}
	}

	public static void unregisterEncoder(VulkanEncoderBridge encoder) {
		if (activeEncoder == encoder) {
			activeEncoder = null;
			CONTROLLER.reset();
		}
	}

	public static void reset() {
		CONTROLLER.reset();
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
		if (VulkanDxgiAsyncPresenter.ownsCurrentFrame() && mode == EphemeraConfig.VulkanLowLatencyMode.REFLEX) {
			VulkanEncoderBridge encoder = activeEncoder;
			boolean backlogged = encoder != null && encoder.ephemera$isGpuBacklogged();
			if (!backlogged && !VulkanDxgiAsyncPresenter.isLowFpsMode()) {
				return false;
			}
			// GPU-backlogged or sustained low-FPS while DXGI owns frames: engage Ephemera's
			// emulated Reflex pre-input wait instead of silently disabling REFLEX.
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
