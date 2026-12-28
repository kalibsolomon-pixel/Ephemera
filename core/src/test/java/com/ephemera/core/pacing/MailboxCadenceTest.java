package com.ephemera.core.pacing;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class MailboxCadenceTest {
	private final MailboxCadence cadence = new MailboxCadence();
	private long now;

	private boolean sample(int hz, int pairs, long shortNs, long longNs) {
		boolean detected = false;
		for (int i = 0; i < pairs; i++) {
			detected |= cadence.observe(now += shortNs, hz);
			detected |= cadence.observe(now += longNs, hz);
		}
		return detected;
	}

	@Test
	void detectsSustainedBurstsWithSmallClockMismatch() {
		for (int hz : new int[]{60, 120, 144, 240}) {
			cadence.reset();
			long period = 1_005_000_000L / hz;
			assertFalse(sample(hz, hz, period / 5, period - period / 5));
			assertTrue(sample(hz, hz, period / 5, period - period / 5));
		}
	}

	@Test
	void ignoresEvenDoublingOtherRatesAndOccasionalHitches() {
		assertFalse(sample(120, 500, 4_166_667, 4_166_667));
		assertFalse(sample(120, 500, 1_000_000, 1_000_000));
		assertFalse(sample(120, 500, 1_000_000, 8_000_000));
		for (int i = 0; i < 30; i++) {
			assertFalse(sample(120, 19, 4_166_667, 4_166_667));
			assertFalse(sample(120, 1, 1_000_000, 7_333_333));
		}
	}

	@Test
	void detectsBusyVistaEvenWhenWorkBreaksEveryFourthPair() {
		boolean detected = false;
		for (int i = 0; i < 100; i++) {
			detected |= sample(120, 3, 1_200_000, 7_170_000);
			detected |= sample(120, 1, 3_300_000, 5_070_000);
		}
		assertTrue(detected);
	}

	@Test
	void rejectsUnevenLoadThatOnlyAveragesTwiceRefresh() {
		for (int i = 0; i < 3; i++) {
			assertFalse(sample(120, 130, 1_000_000, 6_692_308));
			assertFalse(sample(120, 110, 1_000_000, 8_090_909));
		}
	}

	@Test
	void requiresFreshEvidenceAfterInterruptions() {
		for (int hz : new int[]{0, 144, 120}) {
			assertFalse(sample(120, 180, 1_000_000, 7_333_333));
			if (hz == 120) now += 200_000_000;
			assertFalse(cadence.observe(now += 1_000_000, hz));
			assertFalse(sample(120, 180, 1_000_000, 7_333_333));
			cadence.reset();
		}
	}
}
