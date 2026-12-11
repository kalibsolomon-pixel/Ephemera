package com.ephemera.core.visuals;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class SmoothLightmapMathTest {
	@Test
	void quantizePartialTickIsMonotonicAndPreservesExactOne() {
		assertEquals(0.0f, SmoothLightmapMath.quantizePartialTick(Float.NaN));
		assertEquals(0.0f, SmoothLightmapMath.quantizePartialTick(-0.5f));
		assertEquals(0.0f, SmoothLightmapMath.quantizePartialTick(0.0f));
		assertEquals(0.0f, SmoothLightmapMath.quantizePartialTick(0.249f));
		assertEquals(0.25f, SmoothLightmapMath.quantizePartialTick(0.25f));
		assertEquals(0.5f, SmoothLightmapMath.quantizePartialTick(0.60f));
		assertEquals(0.75f, SmoothLightmapMath.quantizePartialTick(0.999f));
		assertEquals(1.0f, SmoothLightmapMath.quantizePartialTick(1.0f));
		assertEquals(1.0f, SmoothLightmapMath.quantizePartialTick(1.5f));

		float prev = -1.0f;
		for (int i = 0; i <= 1000; i++) {
			float q = SmoothLightmapMath.quantizePartialTick(i / 1000.0f);
			assertTrue(q >= prev, "quantizePartialTick must be non-decreasing");
			prev = q;
		}
	}

	@Test
	void darknessPulsePhaseAdvancesContinuouslyForwardAcrossTicks() {
		// At vanilla pt = 1.0f, darknessPulseArg must match vanilla 1.0f identically.
		assertEquals(1.0f, SmoothLightmapMath.darknessPulseArg(1.0f), 1e-6f);

		// Across consecutive ticks and sub-steps, (tickCount - darknessPulseArg(pt)) must increase strictly.
		float prevPhase = Float.NEGATIVE_INFINITY;
		for (int tick = 10; tick <= 14; tick++) {
			for (int step = 0; step < SmoothLightmapMath.SUB_STEPS_PER_TICK; step++) {
				float pt = step / (float) SmoothLightmapMath.SUB_STEPS_PER_TICK;
				float phase = tick - SmoothLightmapMath.darknessPulseArg(pt);
				assertTrue(phase > prevPhase,
					"Darkness pulse phase must advance forward: prev=" + prevPhase + " curr=" + phase);
				if (prevPhase != Float.NEGATIVE_INFINITY) {
					assertEquals(0.25f, phase - prevPhase, 1e-5f,
						"Phase step should be uniform across tick boundaries");
				}
				prevPhase = phase;
			}
		}
	}
}
