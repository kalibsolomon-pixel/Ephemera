package com.ephemera.core.gui;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class RedrawPacerTest {
	private static final long MS = 1_000_000L;

	/** Runs ten seconds and returns {fewest redraws of an icon, most redraws of an icon, most in one frame}. */
	private static int[] run(int icons, long frame, long period) {
		RedrawPacer pacer = new RedrawPacer();
		long[] drawn = new long[icons];
		int[] redraws = new int[icons];
		int most = 0;
		long time = MS;
		for (int f = 0; f < 10_000 * MS / frame; f++, time += frame) {
			pacer.frame(time, period);
			int here = 0;
			for (int i = 0; i < icons; i++) {
				if (!pacer.due(drawn[i])) continue;
				drawn[i] = pacer.time();
				redraws[i]++;
				here++;
			}
			if (f > 20) most = Math.max(most, here);
		}
		int min = Integer.MAX_VALUE, max = 0;
		for (int n : redraws) {
			min = Math.min(min, n);
			max = Math.max(max, n);
		}
		return new int[] {min, max, most};
	}

	@Test
	void sharesTheWorkBetweenFrames() {
		int[] slow = run(9, 15 * MS, 50 * MS);
		assertTrue(slow[0] >= 150 && slow[1] <= 225, "about 20 a second each: " + slow[0] + " to " + slow[1]);
		assertTrue(slow[2] <= 3, "in one frame: " + slow[2]);
		int[] fast = run(9, MS, 50 * MS);
		assertTrue(fast[0] >= 180 && fast[1] <= 210, fast[0] + " to " + fast[1]);
		assertEquals(1, fast[2]);
	}

	@Test
	void redrawsAllWhenFramesTakeLongerThanThat() {
		int[] all = run(9, 80 * MS, 50 * MS);
		assertEquals(9, all[2]);
		assertEquals(all[0], all[1]);
	}

	@Test
	void manyIconsAllGetTheirTurn() {
		int[] many = run(60, 7 * MS, 33 * MS);
		assertTrue(many[0] >= 200, "fewest: " + many[0]);
	}
}
