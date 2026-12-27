package com.ephemera.render.backend;

import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.pacing.VulkanReflexController;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class VulkanLowLatencyDxgiTest {
	@AfterEach
	void cleanup() {
		VulkanLowLatencyRuntime.onModeChangedForTest(EphemeraConfig.VulkanLowLatencyMode.OFF);
		VulkanLowLatencyRuntime.reset();
	}

	@Test
	void dxgiOwnershipTransitionResetsStaleControllerState() {
		VulkanReflexController ctrl = VulkanLowLatencyRuntime.controller();
		// Seed native-path GPU timing into the shared controller.
		ctrl.observeHardwareGpuSample(2_500_000L, 0L, false, 100_000_000L);
		assertTrue(ctrl.estimatedGpuBusyNs() > 0L);

		// Entering DXGI resets stale native GPU/CPU averages.
		assertFalse(VulkanLowLatencyRuntime.updateDxgiReflexStateForTest(true, false, false));
		assertEquals(0L, ctrl.estimatedGpuBusyNs());

		// Seed DXGI timing, then release back to native -> resets cleanly again.
		ctrl.observeHardwareGpuSample(1_200_000L, 0L, false, 200_000_000L);
		assertTrue(ctrl.estimatedGpuBusyNs() > 0L);
		assertFalse(VulkanLowLatencyRuntime.updateDxgiReflexStateForTest(false, false, false));
		assertEquals(0L, ctrl.estimatedGpuBusyNs());
	}

	@Test
	void dxgiReflexEngagesOnlyOnSustainedBacklogOrLowFpsAndReleasesWithHysteresis() {
		VulkanLowLatencyRuntime.updateDxgiReflexStateForTest(false, false, false);
		// Single or brief backlog blips stay inactive at high FPS.
		for (int i = 0; i < 3; i++) {
			assertFalse(VulkanLowLatencyRuntime.updateDxgiReflexStateForTest(true, true, false, false));
		}
		// 4th consecutive backlogged submit engages emulated Reflex under DXGI.
		assertTrue(VulkanLowLatencyRuntime.updateDxgiReflexStateForTest(true, true, false, false));

		// While Reflex actively waits and keeps queue depth shallow (backlogged=false, prevFrameWaited=true),
		// stay smoothly engaged above 500 FPS without 16+4 frame on/off cycling.
		for (int i = 0; i < 32; i++) {
			assertTrue(VulkanLowLatencyRuntime.updateDxgiReflexStateForTest(true, false, false, true));
		}

		// Once genuinely unbacklogged AND Reflex stops needing to wait, hold for 15 frames and release on 16th.
		for (int i = 0; i < 15; i++) {
			assertTrue(VulkanLowLatencyRuntime.updateDxgiReflexStateForTest(true, false, false, false));
		}
		assertFalse(VulkanLowLatencyRuntime.updateDxgiReflexStateForTest(true, false, false, false));

		// Low-FPS mode engages immediately.
		assertTrue(VulkanLowLatencyRuntime.updateDxgiReflexStateForTest(true, false, true, false));
	}

	@Test
	void modeChangeResetsControllerAndDxgiHysteresis() {
		VulkanLowLatencyRuntime.onModeChangedForTest(EphemeraConfig.VulkanLowLatencyMode.REFLEX);
		VulkanLowLatencyRuntime.controller().observeHardwareGpuSample(1_800_000L, 0L, false, 100_000_000L);
		assertTrue(VulkanLowLatencyRuntime.updateDxgiReflexStateForTest(true, false, true, false));
		assertTrue(VulkanLowLatencyRuntime.wantsHardwareGpuTimestamps(
			EphemeraConfig.VulkanLowLatencyMode.REFLEX, false, false, true, true, false, false, false));

		// Switching mode to ULTRA or OFF resets both controller timing and DXGI Reflex engagement.
		VulkanLowLatencyRuntime.onModeChangedForTest(EphemeraConfig.VulkanLowLatencyMode.ULTRA);
		assertEquals(0L, VulkanLowLatencyRuntime.controller().estimatedGpuBusyNs());
		assertFalse(VulkanLowLatencyRuntime.wantsHardwareGpuTimestamps(
			EphemeraConfig.VulkanLowLatencyMode.REFLEX, false, false, true, true, false, false, false));
	}

	@Test
	void hardwareGpuTimestampsDecisionMatrixPreservesCappedRadeonPacingAndSkipsUncappedOverhead() {
		var reflex = EphemeraConfig.VulkanLowLatencyMode.REFLEX;
		var ultra = EphemeraConfig.VulkanLowLatencyMode.ULTRA;
		var off = EphemeraConfig.VulkanLowLatencyMode.OFF;

		// Non-REFLEX modes never request Reflex timestamps.
		assertFalse(VulkanLowLatencyRuntime.wantsHardwareGpuTimestamps(off, false, false, false, false, false, false, false));
		assertFalse(VulkanLowLatencyRuntime.wantsHardwareGpuTimestamps(ultra, false, false, false, false, false, false, false));

		// Native NVIDIA Reflex paces both capped and uncapped frames in the driver.
		assertFalse(VulkanLowLatencyRuntime.wantsHardwareGpuTimestamps(reflex, true, false, false, false, false, false, true));
		assertFalse(VulkanLowLatencyRuntime.wantsHardwareGpuTimestamps(reflex, true, false, true, false, false, false, true));

		// Radeon Anti-Lag: CAPPED / VSync frames MUST collect GPU busy timestamps for Ephemera's frame pacer!
		assertTrue(VulkanLowLatencyRuntime.wantsHardwareGpuTimestamps(reflex, false, true, false, false, false, false, false));
		assertTrue(VulkanLowLatencyRuntime.wantsHardwareGpuTimestamps(reflex, false, true, false, true, false, false, false));
		// Radeon Anti-Lag: UNCAPPED throughput frames skip hardware timestamps.
		assertFalse(VulkanLowLatencyRuntime.wantsHardwareGpuTimestamps(reflex, false, true, true, false, false, false, true));
		assertFalse(VulkanLowLatencyRuntime.wantsHardwareGpuTimestamps(reflex, false, true, true, true, true, true, true));

		// Uncapped DXGI without driver Reflex/Anti-Lag: zero overhead when unbacklogged, enabled when low-FPS or backlogged.
		assertFalse(VulkanLowLatencyRuntime.wantsHardwareGpuTimestamps(reflex, false, false, true, true, false, false, false));
		assertTrue(VulkanLowLatencyRuntime.wantsHardwareGpuTimestamps(reflex, false, false, true, true, true, false, false));
		assertTrue(VulkanLowLatencyRuntime.wantsHardwareGpuTimestamps(reflex, false, false, true, true, false, false, true));

		// Uncapped dual-queue without DXGI: only when backlogged; single-queue native always records.
		assertFalse(VulkanLowLatencyRuntime.wantsHardwareGpuTimestamps(reflex, false, false, true, false, false, true, false));
		assertTrue(VulkanLowLatencyRuntime.wantsHardwareGpuTimestamps(reflex, false, false, true, false, false, true, true));
		assertTrue(VulkanLowLatencyRuntime.wantsHardwareGpuTimestamps(reflex, false, false, true, false, false, false, false));
	}
}
