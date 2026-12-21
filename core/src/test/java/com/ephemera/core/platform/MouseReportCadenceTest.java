package com.ephemera.core.platform;

import java.util.Random;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MouseReportCadenceTest {
	@Test
	void estimatesStandardPollingRates() {
		for (long period : new long[]{1_000_000L, 500_000L, 250_000L, 125_000L}) {
			var cadence = new MouseReportCadence();
			long t = 1_000_000_000L;
			for (int i = 0; i < 64; i++) {
				long est = cadence.observe(t);
				if (i < 8) {
					assertEquals(0L, est, "warmup event " + i + " for period " + period);
				} else {
					assertEquals(period, est, "steady event " + i + " for period " + period);
				}
				t += period;
			}
		}
	}

	@Test
	void estimatesUnknownSteadyRatesWithoutBucketSnapping() {
		int[] ratesHz = {125, 250, 333, 500, 600, 1500, 3000, 6000, 10_000};
		for (int hz : ratesHz) {
			var cadence = new MouseReportCadence();
			long expected = Math.round(1e9 / hz);
			long base = 50_000_000L;
			for (int i = 0; i < 40; i++) {
				long t = base + Math.round(i * 1e9 / hz);
				long est = cadence.observe(t);
				if (i < 8) {
					assertEquals(0L, est, hz + " Hz warmup " + i);
				} else {
					assertTrue(Math.abs(est - expected) <= 2L,
						hz + " Hz: expected ~" + expected + " got " + est);
				}
			}
		}
	}

	@Test
	void tracksImperfectJitteredTimestampsAcrossRates() {
		for (int hz : new int[]{1000, 2000, 4000, 8000}) {
			var cadence = new MouseReportCadence();
			var random = new Random(1000L * hz + 17L);
			long period = 1_000_000_000L / hz;
			long maxJitter = period / 8L;
			long base = 10_000_000L;
			double errorSum = 0.0;
			int steadySamples = 0;
			for (int i = 0; i < 200; i++) {
				long t = base + i * period + random.nextLong(-maxJitter, maxJitter + 1);
				long est = cadence.observe(t);
				if (i >= 8) {
					assertTrue(est > 0L, hz + " Hz lost lock at sample " + i);
					assertTrue(Math.abs(est - period) <= period / 10L,
						hz + " Hz sample " + i + ": expected ~" + period + " got " + est);
					errorSum += Math.abs(est - period);
					steadySamples++;
				}
			}
			assertTrue(errorSum / steadySamples < period * 0.025,
				hz + " Hz mean absolute error too high: " + (errorSum / steadySamples));
		}

		// Positive-only arrival delay jitter (0..200 us at 1 kHz), matching OS wake lag.
		var cadence = new MouseReportCadence();
		var random = new Random(144);
		for (int i = 0; i < 120; i++) {
			long t = (i + 1L) * 1_000_000L + random.nextLong(200_000L);
			long est = cadence.observe(t);
			if (i >= 8) {
				assertTrue(Math.abs(est - 1_000_000L) <= 60_000L,
					"1 kHz wake jitter sample " + i + ": got " + est);
			}
		}
	}

	@Test
	void lateEarlyPairsDoNotTriggerRateSwitchOrLoseLock() {
		// Periodic 1 kHz late/early pair (+400 us / -400 us) and 8 kHz (+80 us / -80 us).
		long[][] cases = {
			{1_000_000L, 400_000L},
			{125_000L, 80_000L},
		};
		for (long[] tc : cases) {
			long period = tc[0];
			long delay = tc[1];
			var cadence = new MouseReportCadence();
			for (int i = 0; i < 120; i++) {
				long t = (i + 1L) * period + (i % 17 == 10 ? delay : 0L);
				long est = cadence.observe(t);
				if (i >= 8) {
					assertEquals(period, est, "period " + period + " at sample " + i);
				}
			}
		}

		// Single extreme late/early pair (+850 us / -850 us) and reverse early/late pair.
		var extreme = new MouseReportCadence();
		long t = 0L;
		for (int i = 0; i < 20; i++) {
			extreme.observe(t);
			t += 1_000_000L;
		}
		assertEquals(1_000_000L, extreme.observe(t + 850_000L));
		assertEquals(1_000_000L, extreme.observe(t + 1_000_000L));
		assertEquals(1_000_000L, extreme.observe(t + 2_000_000L));
		assertEquals(1_000_000L, extreme.observe(t + 2_600_000L));
		assertEquals(1_000_000L, extreme.observe(t + 4_000_000L));

		// Alternating late/early pair (1400 us / 600 us) around 1 kHz.
		var alternating = new MouseReportCadence();
		long altT = 1_000_000L;
		for (int i = 0; i < 64; i++) {
			long est = alternating.observe(altT);
			if (i >= 8) {
				assertEquals(1_000_000L, est, "alternating sample " + i);
			}
			altT += (i % 2 == 0) ? 1_400_000L : 600_000L;
		}
	}

	@Test
	void toleratesOccasionalBunchingAndSkippedZeroMotionReports() {
		// Brief 3-event clump at 1 kHz (2900 us, 50 us, 50 us = 3 ms total).
		var clump1k = new MouseReportCadence();
		long t = 1_000_000L;
		for (int i = 0; i < 20; i++) {
			clump1k.observe(t);
			t += 1_000_000L;
		}
		long last = t - 1_000_000L;
		assertEquals(1_000_000L, clump1k.observe(last + 2_900_000L));
		assertEquals(1_000_000L, clump1k.observe(last + 2_950_000L));
		assertEquals(1_000_000L, clump1k.observe(last + 3_000_000L));
		assertEquals(1_000_000L, clump1k.observe(last + 4_000_000L));

		// Brief 3-event clump at 8 kHz (340 us, 20 us, 15 us = 375 us total).
		var clump8k = new MouseReportCadence();
		long t8 = 125_000L;
		for (int i = 0; i < 20; i++) {
			clump8k.observe(t8);
			t8 += 125_000L;
		}
		long last8 = t8 - 125_000L;
		assertEquals(125_000L, clump8k.observe(last8 + 340_000L));
		assertEquals(125_000L, clump8k.observe(last8 + 360_000L));
		assertEquals(125_000L, clump8k.observe(last8 + 375_000L));
		assertEquals(125_000L, clump8k.observe(last8 + 500_000L));

		// Single skipped zero-motion report (permanent 1-period phase step, no rate change).
		for (long period : new long[]{1_000_000L, 125_000L}) {
			var skipped = new MouseReportCadence();
			long ts = period;
			for (int i = 0; i < 20; i++) {
				skipped.observe(ts);
				ts += period;
			}
			// Skip one report (gap = 2 * period), then continue at normal period.
			ts += period;
			for (int i = 0; i < 20; i++) {
				assertEquals(period, skipped.observe(ts), "period " + period + " after skip +" + i);
				ts += period;
			}
		}
	}

	@Test
	void adaptsToSustainedRateChangesUpAndDown() {
		long[][] transitions = {
			{1_000_000L, 500_000L},   // 1 kHz -> 2 kHz
			{1_000_000L, 250_000L},   // 1 kHz -> 4 kHz
			{1_000_000L, 125_000L},   // 1 kHz -> 8 kHz
			{125_000L, 250_000L},     // 8 kHz -> 4 kHz
			{125_000L, 1_000_000L},   // 8 kHz -> 1 kHz
			{250_000L, 1_000_000L},   // 4 kHz -> 1 kHz
			{1_000_000L, 2_000_000L}, // 1 kHz -> 500 Hz
			{2_000_000L, 500_000L},   // 500 Hz -> 2 kHz
			{1_000_000L, 666_667L},   // 1 kHz -> 1.5 kHz (unknown)
			{1_000_000L, 1_111_111L}, // 1 kHz -> 900 Hz (small drift)
		};
		for (long[] tr : transitions) {
			long from = tr[0];
			long to = tr[1];
			var cadence = new MouseReportCadence();
			long t = 1_000_000L;
			long est = 0L;
			for (int i = 0; i < 20; i++) {
				est = cadence.observe(t);
				t += from;
			}
			assertEquals(from, est, "initial lock " + from);

			t = (t - from) + to;
			for (int i = 0; i < 20; i++) {
				est = cadence.observe(t);
				if (i >= 15) {
					assertEquals(to, est, from + " -> " + to + " at new sample " + i);
				}
				t += to;
			}
		}

		// Rate switch under jitter: 1 kHz (+-10%) -> 4 kHz (+-10%).
		var jittered = new MouseReportCadence();
		var random = new Random(42);
		long t = 10_000_000L;
		for (int i = 0; i < 24; i++) {
			jittered.observe(t + i * 1_000_000L + random.nextLong(-100_000L, 100_001L));
		}
		long switchBase = t + 24 * 1_000_000L;
		long est = 0L;
		for (int i = 0; i < 24; i++) {
			est = jittered.observe(switchBase + i * 250_000L + random.nextLong(-25_000L, 25_001L));
		}
		assertTrue(Math.abs(est - 250_000L) <= 20_000L, "jittered 1 -> 4 kHz got " + est);
	}

	@Test
	void persistentGapsOutsideTheSmoothingWindowStayDirect() {
		for (long[] pattern : new long[][]{
				{300_000, 1_700_000}, {150_000, 850_000}, {650_000, 650_000, 1_700_000},
				{125_000, 125_000, 125_000, 250_000}}) {
			var cadence = new MouseReportCadence();
			long t = 0;
			for (int i = 0; i < 64; i++) {
				t += pattern[i % pattern.length];
				assertEquals(0, cadence.observe(t), "pattern " + pattern[0] + " event " + i);
			}
		}
	}

	@Test
	void failsOpenOnChronicFramePollBunchingAndTooFastBursts() {
		// 240 FPS pump-time bunching: 4 reports 10 us apart every 4.167 ms frame.
		var frameBunched = new MouseReportCadence();
		long frameStart = 4_166_667L;
		for (int frame = 0; frame < 20; frame++) {
			for (int k = 0; k < 4; k++) {
				assertEquals(0L, frameBunched.observe(frameStart + k * 10_000L));
			}
			frameStart += 4_166_667L;
		}

		// Chronic 3-event bunching (10 us, 10 us, 2980 us).
		var tripleBunched = new MouseReportCadence();
		long t3 = 1_000_000L;
		for (int i = 0; i < 20; i++) {
			assertEquals(0L, tripleBunched.observe(t3));
			assertEquals(0L, tripleBunched.observe(t3 + 10_000L));
			assertEquals(0L, tripleBunched.observe(t3 + 20_000L));
			t3 += 3_000_000L;
		}

		// Chronic 2-event severe bunching (10 us, 1990 us).
		var pairBunched = new MouseReportCadence();
		long t2 = 1_000_000L;
		for (int i = 0; i < 25; i++) {
			assertEquals(0L, pairBunched.observe(t2));
			assertEquals(0L, pairBunched.observe(t2 + 10_000L));
			t2 += 2_000_000L;
		}

		// Unrealistically fast synthetic bursts (5 us and 50 us).
		for (long period : new long[]{5_000L, 50_000L}) {
			var tooFast = new MouseReportCadence();
			long tf = 1_000_000L;
			for (int i = 0; i < 40; i++) {
				assertEquals(0L, tooFast.observe(tf));
				tf += period;
			}
		}
	}

	@Test
	void failsOpenOnSparseIrregularAndOscillatingEvents() {
		// Slow steady sparse events outside the supported polling band.
		for (long period : new long[]{15_000_000L, 20_000_000L, 50_000_000L}) {
			var sparse = new MouseReportCadence();
			long t = 1_000_000L;
			for (int i = 0; i < 32; i++) {
				assertEquals(0L, sparse.observe(t), "sparse period " + period + " at " + i);
				t += period;
			}
		}

		// Irregular gaps inside the nominal range.
		long[] irregularGaps = {
			600_000L, 4_200_000L, 1_100_000L, 7_500_000L,
			900_000L, 3_300_000L, 1_800_000L, 6_100_000L,
		};
		var irregular = new MouseReportCadence();
		long ti = 1_000_000L;
		for (int i = 0; i < 48; i++) {
			assertEquals(0L, irregular.observe(ti), "irregular sample " + i);
			ti += irregularGaps[i % irregularGaps.length];
		}

		// Unstable oscillating blocks (4x 1000 us, 4x 500 us repeating).
		var oscillating = new MouseReportCadence();
		long to = 1_000_000L;
		for (int i = 0; i < 48; i++) {
			assertEquals(0L, oscillating.observe(to), "oscillating sample " + i);
			to += ((i / 4) % 2 == 0) ? 1_000_000L : 500_000L;
		}
	}

	@Test
	void failsOpenOnDuplicateOutOfOrderAndStaleEventsThenRecovers() {
		// Duplicates: immediate fail-open and clean recovery.
		var dup = new MouseReportCadence();
		long t = 1_000_000L;
		for (int i = 0; i < 16; i++) {
			dup.observe(t);
			t += 1_000_000L;
		}
		assertEquals(1_000_000L, dup.observe(t));
		assertEquals(0L, dup.observe(t));
		assertEquals(0L, dup.observe(t));
		long recovered = 0L;
		for (int i = 1; i <= 8; i++) {
			recovered = dup.observe(t + i * 1_000_000L);
		}
		assertEquals(1_000_000L, recovered);

		// 1 ms quantized 2 kHz stream (repeated duplicate pairs): always fails open.
		var quantized = new MouseReportCadence();
		for (int i = 1; i <= 40; i++) {
			assertEquals(0L, quantized.observe(i * 1_000_000L));
			assertEquals(0L, quantized.observe(i * 1_000_000L));
		}

		// Out-of-order: immediate fail-open and clean recovery.
		var ooo = new MouseReportCadence();
		t = 10_000_000L;
		for (int i = 0; i < 16; i++) {
			ooo.observe(t);
			t += 1_000_000L;
		}
		assertEquals(1_000_000L, ooo.observe(t));
		assertEquals(0L, ooo.observe(t - 500_000L));
		assertEquals(0L, ooo.observe(t + 1_000_000L)); // fresh anchor
		for (int i = 2; i <= 9; i++) {
			recovered = ooo.observe(t + i * 1_000_000L);
		}
		assertEquals(1_000_000L, recovered);

		// Descending timestamps never lock.
		var desc = new MouseReportCadence();
		for (int i = 30; i >= 0; i--) {
			assertEquals(0L, desc.observe(i * 1_000_000L));
		}

		// Stale pauses relative to locked rate fail open immediately and recover cleanly.
		long[][] staleCases = {
			{1_000_000L, 5_000_000L},   // 5 ms pause at 1 kHz
			{125_000L, 1_000_000L},     // 1 ms pause at 8 kHz
			{8_000_000L, 25_000_000L},  // 25 ms pause at 125 Hz
		};
		for (long[] sc : staleCases) {
			long period = sc[0];
			long pause = sc[1];
			var stale = new MouseReportCadence();
			long ts = period;
			for (int i = 0; i < 16; i++) {
				stale.observe(ts);
				ts += period;
			}
			assertEquals(period, stale.observe(ts));
			ts += pause;
			assertEquals(0L, stale.observe(ts), "pause " + pause + " at period " + period);
			for (int i = 1; i <= 8; i++) {
				recovered = stale.observe(ts + i * period);
			}
			assertEquals(period, recovered);
		}

		// Stale gap arriving on the 8th warmup interval must not lock onto the pre-gap cadence.
		var staleWarmup = new MouseReportCadence();
		long tw = 1_000_000L;
		for (int i = 0; i < 8; i++) {
			assertEquals(0L, staleWarmup.observe(tw));
			tw += 1_000_000L;
		}
		long afterGap = (tw - 1_000_000L) + 5_000_000L;
		assertEquals(0L, staleWarmup.observe(afterGap));
		for (int i = 1; i < 8; i++) {
			assertEquals(0L, staleWarmup.observe(afterGap + i * 1_000_000L));
		}
		assertEquals(1_000_000L, staleWarmup.observe(afterGap + 8 * 1_000_000L));
	}

	@Test
	void resetClearsStateAndHandlesBoundaryTimestamps() {
		var cadence = new MouseReportCadence();
		long[] origins = {0L, -10_000_000L, 1_000_000_000_000_000L, Long.MAX_VALUE - 50_000_000L};
		for (long origin : origins) {
			cadence.reset();
			for (int i = 0; i < 12; i++) {
				long est = cadence.observe(origin + i * 500_000L);
				if (i < 8) {
					assertEquals(0L, est);
				} else {
					assertEquals(500_000L, est);
				}
			}
		}

		// Signed subtraction overflow fails open without throwing or returning a negative period.
		cadence.reset();
		assertEquals(0L, cadence.observe(Long.MIN_VALUE));
		assertEquals(0L, cadence.observe(Long.MAX_VALUE));
		assertEquals(0L, cadence.observe(Long.MIN_VALUE));
	}
}
