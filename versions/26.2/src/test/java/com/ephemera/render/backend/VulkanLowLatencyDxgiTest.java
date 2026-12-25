package com.ephemera.render.backend;

import com.ephemera.core.pacing.VulkanReflexController;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class VulkanLowLatencyDxgiTest {
	@AfterEach
	void cleanup() {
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
			assertFalse(VulkanLowLatencyRuntime.updateDxgiReflexStateForTest(true, true, false));
		}
		// 4th consecutive backlogged submit engages emulated Reflex under DXGI.
		assertTrue(VulkanLowLatencyRuntime.updateDxgiReflexStateForTest(true, true, false));

		// Stays engaged across brief unbacklogged frames until 16 consecutive idle frames.
		for (int i = 0; i < 15; i++) {
			assertTrue(VulkanLowLatencyRuntime.updateDxgiReflexStateForTest(true, false, false));
		}
		assertFalse(VulkanLowLatencyRuntime.updateDxgiReflexStateForTest(true, false, false));

		// Low-FPS mode engages immediately.
		assertTrue(VulkanLowLatencyRuntime.updateDxgiReflexStateForTest(true, false, true));
	}
}
