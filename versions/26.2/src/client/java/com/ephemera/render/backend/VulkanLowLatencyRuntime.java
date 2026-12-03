package com.ephemera.render.backend;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.pacing.VulkanReflexController;

/**
 * Render-thread coordinator for Ephemera's Reflex-style and Ultra 1-frame-in-flight Vulkan
 * low-latency queue control.
 */
public final class VulkanLowLatencyRuntime {
	private static final VulkanReflexController CONTROLLER = new VulkanReflexController();
	private static VulkanEncoderBridge activeEncoder;
	private static EphemeraConfig.VulkanLowLatencyMode lastMode = EphemeraConfig.VulkanLowLatencyMode.OFF;

	private VulkanLowLatencyRuntime() {}

	public static VulkanReflexController controller() {
		return CONTROLLER;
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

	/**
	 * Invoked inside {@code Minecraft.run()} immediately before {@code RenderSystem.pollEvents(...)}.
	 * Returns {@code true} if the render thread waited on Vulkan GPU/queue sync.
	 */
	public static boolean awaitPreFrame(boolean nextFrameIsTick) {
		EphemeraConfig.VulkanLowLatencyMode mode = EphemeraCommon.config().backendVulkanLowLatency;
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
