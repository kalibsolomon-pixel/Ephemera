package com.ephemera.core.pacing;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class UncappedMotionTest {
	@Test
	void recoveryStaysWithinEachTickAtDifferentRefreshRatesAndNeverReverses() {
		for (int hz : new int[]{60, 144, 240, 360, 500}) {
			var motion = new UncappedMotion();
			long t = 1_000_000_000L, previous = t - 1;
			boolean recovered = false;
			for (int i = 1; i < 2000; i++) {
				long phase = t % 50_000_000;
				long offset = motion.sample(t, t + 20_000, phase / 50_000_000f, 0, hz);
				assertTrue(phase + offset >= -2 && phase + offset < 50_000_000);
				assertTrue(t + offset > previous);
				assertTrue(offset >= -1_000_000_000L / hz);
				if (offset < 0) recovered = true;
				previous = t + offset;
				long dt = i % 97 == 0 ? 30_000_000 : 760_000;
				motion.beforePresent(t + dt - 30_000);
				t += dt;
			}
			assertTrue(recovered);
			motion.reset();
			assertEquals(0, motion.sample(t, t + 20_000, .5f, 0, hz));
		}
	}

	@Test
	void recoveryGrowsContinuouslyAcrossTheOldOneAndAHalfRefreshCutoff() {
		for (int hz : new int[]{144, 240, 360}) {
			long period = 1_000_000_000L / hz;
			long previousLag = 0;
			for (long tail = period / 2; tail < 2 * period; tail += 10_000) {
				var motion = new UncappedMotion();
				long t = 1_000_000_000L;
				motion.sample(t, t, .1f, 0, hz);
				motion.beforePresent(t + 440_000);
				t += 500_000;
				motion.sample(t, t, .2f, 0, hz);
				motion.beforePresent(t + tail);
				t += tail + 50_000;
				long lag = -motion.sample(t, t, .5f, 0, hz);
				assertTrue(lag >= previousLag && lag - previousLag <= 10_000);
				assertTrue(lag <= (tail + 50_000) / 2 && lag <= period);
				if (tail >= period) assertTrue(lag >= period / 3);
				previousLag = lag;
			}
		}
	}

	@Test
	void aSmallerSecondStallDoesNotReleaseAllOutstandingLag() {
		var motion = new UncappedMotion();
		long t = 1_000_000_000L;
		motion.sample(t, t, .1f, 0, 240);
		motion.beforePresent(t + 400_000);
		t += 500_000;
		motion.sample(t, t, .11f, 0, 240);
		assertTrue(motion.beforePresent(t + 9_000_000));
		t += 9_100_000;
		long previous = motion.sample(t, t, .292f, 0, 240);
		assertTrue(motion.beforePresent(t + 4_600_000));
		t += 4_800_000;
		long next = motion.sample(t, t, .388f, 0, 240);
		assertEquals(1_600_000, next - previous);
	}

	@Test
	void lateRenderDoesNotPutTheEntireMissingStepOnTheNextShortFrame() {
		var motion = new UncappedMotion();
		long t = 1_000_000_000L;
		for (int i = 0; i < 8; i++, t += 760_000) {
			assertEquals(0, motion.sample(t, t + 20_000, .1f, 0, 240));
			assertFalse(motion.beforePresent(t + 720_000));
		}
		// A normal 0.76 ms motion sample followed by a 9.85 ms frame.
		assertEquals(0, motion.sample(t, t + 20_000, .2f, 0, 240));
		assertTrue(motion.beforePresent(t + 9_810_000));
		t += 9_850_000;
		long offset = motion.sample(t, t + 20_000, .397f, 0, 240);
		assertTrue(offset < -3_000_000 && offset >= -4_166_667);
		for (int i = 1; i <= 20; i++) {
			assertFalse(motion.beforePresent(t + 720_000));
			t += 760_000;
			long next = motion.sample(t, t + 20_000, .397f + i * .0152f, 0, 240);
			assertTrue(next >= offset && next - offset <= 380_000);
			offset = next;
		}
		assertEquals(0, offset);
	}

	@Test
	void earlyTickWorkAlreadyAccountedForIsNeverSmoothedTwice() {
		var motion = new UncappedMotion();
		long t = 1_000_000_000L;
		for (int i = 0; i < 16; i++, t += 1_000_000) {
			assertEquals(0, motion.sample(t, t + 20_000, .4f, 0, 240));
			assertFalse(motion.beforePresent(t + 950_000));
		}
		assertEquals(9_000_000, motion.sample(t, t + 9_020_000, .01f, 9_000_000, 240));
		assertFalse(motion.beforePresent(t + 9_900_000));
		assertEquals(0, motion.sample(t + 10_000_000, t + 10_010_000, .21f, 0, 240));
	}
}
