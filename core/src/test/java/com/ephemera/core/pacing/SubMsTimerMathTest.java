package com.ephemera.core.pacing;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class SubMsTimerMathTest {
	@Test
	void eliminatesZeroDeltaStaircaseAt2000Fps() {
		long startNs = 10_000_000_000L;
		long lastNs = startNs;
		long lastMs = startNs / 1_000_000L;
		double preciseResidual = 0.0;
		float vanillaResidual = 0.0f;
		int totalTicks = 0;

		// 2,000 FPS = 0.5 ms per frame for 2 seconds (4,000 frames -> exactly 40 ticks at 20 Hz)
		long stepNs = 500_000L;
		for (int i = 1; i <= 4_000; i++) {
			long nowNs = startNs + i * stepNs;
			long nowMs = nowNs / 1_000_000L;
			double elapsedMs = SubMsTimerMath.resolveElapsedMs(nowMs, lastMs, nowNs, lastNs, true);
			assertEquals(0.5, elapsedMs, 1e-6, "Every 2000 FPS frame must advance smoothly by 0.5 ms");
			lastNs = nowNs;
			lastMs = nowMs;

			double dt = elapsedMs / 50.0;
			preciseResidual = SubMsTimerMath.syncResidual(preciseResidual, vanillaResidual) + dt;
			int ticks = (int) preciseResidual;
			preciseResidual -= ticks;
			vanillaResidual = (float) preciseResidual;
			totalTicks += ticks;
		}
		assertEquals(40, totalTicks);
		assertEquals(0.0, preciseResidual, 1e-4);
	}

	@Test
	void fallsBackToCallerMillisecondsForSyntheticClocks() {
		// Synthetic replay/tick-warp step: caller jumps +50 ms while wall clock only moved +0.5 ms
		double elapsedMs = SubMsTimerMath.resolveElapsedMs(1_050L, 1_000L, 500_000L, 0L, true);
		assertEquals(50.0, elapsedMs, 1e-6);

		// Uninitialized first frame uses caller ms delta
		double firstMs = SubMsTimerMath.resolveElapsedMs(1_016L, 1_000L, 10_000_000L, 0L, false);
		assertEquals(16.0, firstMs, 1e-6);
	}

	@Test
	void resyncsResidualAfterPauseOrExternalMutation() {
		double synced = SubMsTimerMath.syncResidual(0.75, 0.25f);
		assertEquals(0.25, synced, 1e-6);
		// Within float precision retains double precision
		double kept = SubMsTimerMath.syncResidual(0.3333333333, 0.33333334f);
		assertTrue(Math.abs(kept - 0.3333333333) < 1e-9);
	}
}
