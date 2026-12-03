package com.ephemera.core.pacing;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class VulkanReflexControllerTest {
	@Test
	void maintainsFullGpuThroughputWhileDrainingQueueWithHardwareTimestamps() {
		VulkanReflexController ctrl = new VulkanReflexController();
		long cpuNs = 440_000L;
		long gpuNs = 580_000L; // Slightly GPU-bound (140 us gap -> ~59 us delay, ~81 us headroom)
		long nowNs = 1_000_000_000L;
		long gpuFreeAtNs = nowNs;

		long totalFrameNs = 0L;
		int measuredFrames = 0;
		for (int frame = 0; frame < 60; frame++) {
			long frameStart = nowNs;
			boolean prevDone = nowNs >= gpuFreeAtNs;
			long waitNs = ctrl.computePreInputWaitNs(nowNs, prevDone);
			nowNs += waitNs;
			nowNs += cpuNs;

			ctrl.observeAtSubmit(nowNs, cpuNs, nowNs >= gpuFreeAtNs);
			ctrl.observeGpuDuration(gpuNs);

			long submitStart = Math.max(gpuFreeAtNs, nowNs);
			gpuFreeAtNs = submitStart + gpuNs;
			if (frame >= 20) {
				totalFrameNs += (nowNs - frameStart);
				measuredFrames++;
			}
		}
		long avgFrameNs = totalFrameNs / measuredFrames;
		// Frametime must stay right at GPU-limited speed (no CPU+GPU serialization!)
		assertTrue(avgFrameNs <= gpuNs + 15_000L, "Expected zero GPU-idle FPS loss, avgFrameNs=" + avgFrameNs);
		// Delay should converge smoothly around gpuNs - cpuNs - headroom (~59 us)
		assertTrue(ctrl.preInputDelayNs() >= 35_000L && ctrl.preInputDelayNs() <= 90_000L,
			"Expected converged delay near ~59 us, got " + ctrl.preInputDelayNs());
	}

	@Test
	void trimsHeavyGpuLatencyWithoutIdleBubble() {
		VulkanReflexController ctrl = new VulkanReflexController();
		long cpuNs = 500_000L;
		long gpuNs = 1_800_000L; // Heavily GPU-bound (1.3 ms gap -> ~1.08 ms delay, 220 us headroom)
		long nowNs = 1_000_000_000L;
		for (int i = 0; i < 40; i++) {
			ctrl.observeGpuDuration(gpuNs);
			nowNs += gpuNs;
			ctrl.observeAtSubmit(nowNs, cpuNs, false);
		}
		assertTrue(ctrl.preInputDelayNs() >= 950_000L && ctrl.preInputDelayNs() <= 1_150_000L,
			"Expected ~1.08 ms Reflex delay, got " + ctrl.preInputDelayNs());
	}

	@Test
	void staysZeroWhenCpuBoundOrCapped() {
		VulkanReflexController ctrl = new VulkanReflexController();
		long cpuNs = 600_000L;
		long gpuNs = 450_000L; // CPU-bound
		long nowNs = 1_000_000_000L;
		for (int i = 0; i < 30; i++) {
			ctrl.observeGpuDuration(gpuNs);
			nowNs += cpuNs;
			ctrl.observeAtSubmit(nowNs, cpuNs, true);
		}
		assertEquals(0L, ctrl.preInputDelayNs());
		assertEquals(0L, ctrl.computePreInputWaitNs(nowNs + 50_000L, false));
	}

	@Test
	void doesNotRatchetOnPeriodicTickSpikes() {
		VulkanReflexController ctrl = new VulkanReflexController();
		long nowNs = 1_000_000_000L;
		for (int i = 0; i < 100; i++) {
			long cpuNs = (i % 20 == 0) ? 1_500_000L : 450_000L;
			long gpuNs = (i % 20 == 0) ? 900_000L : 560_000L;
			ctrl.observeGpuDuration(gpuNs);
			nowNs += Math.max(cpuNs, gpuNs);
			ctrl.observeAtSubmit(nowNs, cpuNs, false);
		}
		// Must stay tightly bounded well below gpuNs (never ratcheting to 500+ us)
		assertTrue(ctrl.preInputDelayNs() <= 150_000L,
			"Expected no spike ratchet, got " + ctrl.preInputDelayNs());
	}
}
