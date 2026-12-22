package com.ephemera.core.gui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class HudPacePolicyTest {
	/** Layouts in one second of evenly spaced frames. */
	private static int layouts(HudPacePolicy policy, int fps) {
		int layouts = 0;
		for (int i = 0; i < fps; i++) {
			long now = 1_000_000_000L * i / fps;
			if (!policy.canReuse(now, false)) {
				policy.built(now);
				layouts++;
			}
		}
		return layouts;
	}

	@Test
	void fastFramesLayOutOncePerRefresh() {
		HudPacePolicy policy = new HudPacePolicy();
		policy.refreshRate(240);
		assertEquals(240, layouts(policy, 2400), 12);
	}

	@Test
	void framesAtOrBelowTheRefreshRateAreNeverHeldBack() {
		for (int fps : new int[] {30, 60, 144, 240, 300}) {
			HudPacePolicy policy = new HudPacePolicy();
			policy.refreshRate(240);
			assertEquals(fps, layouts(policy, fps), "at " + fps);
		}
	}

	@Test
	void unknownRefreshRateFallsBackToTheMinimum() {
		HudPacePolicy policy = new HudPacePolicy();
		policy.refreshRate(0);
		assertEquals(1_000_000_000L / HudPacePolicy.MIN_HZ, policy.intervalNs());
		policy.refreshRate(59);
		assertEquals(1_000_000_000L / HudPacePolicy.MIN_HZ, policy.intervalNs());
	}

	@Test
	void everyTickGetsALayoutInTheFrameAfterIt() {
		HudPacePolicy policy = new HudPacePolicy();
		policy.refreshRate(250);
		policy.canReuse(0L, false);
		policy.built(0L);
		assertTrue(policy.canReuse(500_000L, false));
		assertTrue(policy.canReuse(2_500_000L, true), "the tick frame is the longest one already");
		assertFalse(policy.canReuse(3_000_000L, false), "a hit must show at once, not at the next refresh");
		policy.built(3_000_000L);
		assertTrue(policy.canReuse(3_500_000L, false));
	}

	@Test
	void slowTickFramesAreNotDeferred() {
		HudPacePolicy policy = new HudPacePolicy();
		policy.refreshRate(240);
		policy.canReuse(0L, false);
		policy.built(0L);
		long frame = 1_000_000_000L / 300;
		if (!policy.canReuse(frame, false)) policy.built(frame);
		assertFalse(policy.canReuse(2 * frame, true), "300 FPS on a 240 Hz display");
	}

	@Test
	void invalidationForcesALayout() {
		HudPacePolicy policy = new HudPacePolicy();
		policy.canReuse(0L, false);
		policy.built(0L);
		assertTrue(policy.canReuse(1_000L, false));
		policy.invalidate();
		assertFalse(policy.canReuse(2_000L, false));
	}
}
