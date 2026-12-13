package com.ephemera.core.diagnostics;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class InputCadenceTest {
	@Test
	void distinguishesUnevenMouseSamplingFromSlowRendering() {
		InputCadence cadence = new InputCadence();
		// System.nanoTime() may start before zero.
		long end = -10_000_000_000L;
		for (int i = 0; i <= 100; i++) {
			end += i % 2 == 0 ? 4_000_000L : 6_000_000L;
			cadence.sampled(end - 1_000_000L);
			cadence.frame(end);
		}
		assertEquals(0, cadence.p99Ms());
		for (int i = 0; i <= 600; i++) {
			end += 4_000_000L;
			cadence.sampled(end - (i % 12 == 0 ? 1_800_000L : 1_000_000L));
			cadence.frame(end);
		}
		assertEquals(0.8, cadence.p99Ms(), 1e-6);
	}

	@Test
	void menuFramesFreezeTheReadingAndNeverBridgeTheGap() {
		InputCadence cadence = new InputCadence();
		for (int i = 1; i <= 100; i++) {
			cadence.sampled(i * 4_000_000L);
			cadence.frame(i * 4_000_000L + 500_000L);
		}
		assertTrue(Double.isNaN(cadence.p99Ms()));
		cadence.frame(500_000_000L);
		cadence.sampled(600_000_000L);
		cadence.frame(601_000_000L);
		assertTrue(Double.isNaN(cadence.p99Ms()));
		cadence.sampled(604_000_000L);
		cadence.frame(605_000_000L);
		cadence.frame(700_000_000L);
		assertEquals(0, cadence.p99Ms());
		cadence.reset();
		assertTrue(Double.isNaN(cadence.p99Ms()));
	}
}
