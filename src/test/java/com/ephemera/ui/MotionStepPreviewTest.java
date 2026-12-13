package com.ephemera.ui;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MotionStepPreviewTest {
	@Test
	void at240FpsTheTimerSpreadsOneHundredMillisecondsAcross24Steps() {
		var steps = MotionStepPreview.simulateTimer(240);
		double total = 0;
		for (int i = 0; i < 24; i++) {
			assertEquals(i % 6 == 5 ? 5 : 4, steps.direct()[i]);
			assertEquals(1000.0 / 240, steps.smooth()[i], 1e-6);
			total += steps.smooth()[i];
		}
		assertEquals(100, total, 1e-6);
		assertEquals(5, steps.peak());
	}

	@Test
	void steadyTurnExampleUsesTheActualDisplayInterval() {
		for (int fps : new int[]{60, 144, 240, 360, 500, 1000}) {
			var steps = MotionStepPreview.simulateMouse(fps);
			double expected = 1000.0 / fps;
			for (int i = 0; i < steps.direct().length; i++) {
				double direct = steps.direct()[i];
				assertTrue(direct == Math.floor(expected) || direct == Math.ceil(expected));
				assertEquals(expected, steps.smooth()[i], 0.000002);
				assertTrue(steps.peak() >= Math.max(direct, steps.smooth()[i]));
			}
		}
	}

	@Test
	void invalidRefreshRateCannotRunTheSimulation() {
		assertThrows(IllegalArgumentException.class, () -> MotionStepPreview.simulateMouse(0));
		assertThrows(IllegalArgumentException.class, () -> MotionStepPreview.simulateTimer(0));
	}
}
