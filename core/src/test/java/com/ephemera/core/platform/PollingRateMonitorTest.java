package com.ephemera.core.platform;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class PollingRateMonitorTest {
	private static long runMotion(PollingRateMonitor mon, long startNs, int hz, int durationMs, boolean buffered) {
		long t = startNs;
		long frameStepNs = 1_000_000L; // 1,000 FPS synthetic frames
		double packetsPerFrame = hz / 1000.0;
		double carry = 0.0;
		for (int ms = 0; ms < durationMs; ms++) {
			carry += packetsPerFrame;
			int n = (int) carry;
			carry -= n;
			if (buffered) {
				mon.recordBufferedPackets(n);
				mon.onFrameContext(true, true, true, true, t);
			} else {
				mon.onFrameContext(true, true, false, true, t);
				for (int i = 0; i < n; i++) {
					mon.recordVanillaRawMove(t);
				}
			}
			t += frameStepNs;
		}
		return t;
	}

	@Test
	void measures1000HzAnd8000HzAccuratelyAndNeverWarnsWithoutStalls() {
		var mon = new PollingRateMonitor();
		long t = 1_000_000_000L;
		// Enter gameplay -> 2 s cooldown
		mon.onFrameContext(true, true, true, true, t);
		t += 2_100_000_000L;

		// 8,000 Hz smooth motion without stalls -> accurate readout, NO warning
		t = runMotion(mon, t, 8_000, 350, true);
		assertEquals(8_000, mon.displayedHz(), "8 kHz should round cleanly to 8,000 Hz");
		assertFalse(mon.isWarningPending());
		assertEquals(0, mon.consumePendingWarningIfSafe(true, true));

		// 1,000 Hz smooth motion WITH heavy poll stalls -> NO warning (below 2,500 Hz)
		var mon1k = new PollingRateMonitor();
		long t1 = 1_000_000_000L;
		mon1k.onFrameContext(true, true, true, true, t1);
		t1 += 2_100_000_000L;
		t1 = runMotion(mon1k, t1, 1_000, 350, true);
		assertEquals(1_000, mon1k.displayedHz());
		for (int burst = 0; burst < 3; burst++) {
			for (int i = 0; i < 4; i++) {
				mon1k.onPollCompleted(10_000_000L, t1 + i * 400_000_000L, true);
			}
			t1 += 10_000_000_000L;
			t1 = runMotion(mon1k, t1, 1_000, 250, true);
		}
		assertFalse(mon1k.isWarningPending(), "1,000 Hz must never trigger high polling-rate warning");
	}

	@Test
	void warnsOnceOnlyAfterTwoSeparateVerifiedBurstsAndOnlyWhenSafe() {
		var mon = new PollingRateMonitor();
		long t = 1_000_000_000L;
		mon.onFrameContext(true, true, true, true, t);
		t += 2_100_000_000L;
		t = runMotion(mon, t, 8_000, 350, true);
		assertEquals(8_000, mon.displayedHz());

		// Single cluster within < 250 ms does NOT count as a valid burst (only 1 distinct interval).
		mon.onPollCompleted(5_000_000L, t + 10_000_000L, true);
		mon.onPollCompleted(5_000_000L, t + 20_000_000L, true);
		mon.onPollCompleted(5_000_000L, t + 30_000_000L, true);
		assertFalse(mon.isWarningPending());

		// Add another qualifying stall >= 250 ms later -> completes Burst #1 (still not enough for warning).
		t += 400_000_000L;
		mon.onPollCompleted(4_000_000L, t, true);
		assertFalse(mon.isWarningPending(), "One burst alone must not warn");

		// Stalls during the 5 s inter-burst guard do not double-count Burst #1.
		mon.onPollCompleted(6_000_000L, t + 1_000_000_000L, true);
		mon.onPollCompleted(6_000_000L, t + 1_400_000_000L, true);
		mon.onPollCompleted(6_000_000L, t + 1_800_000_000L, true);
		assertFalse(mon.isWarningPending());

		// Advance 6 s, refresh 8 kHz motion, trigger Burst #2 across >= 2 distinct 250 ms intervals.
		t += 6_000_000_000L;
		t = runMotion(mon, t, 8_000, 350, true);
		mon.onPollCompleted(3_500_000L, t + 10_000_000L, true);
		mon.onPollCompleted(4_200_000L, t + 300_000_000L, true);
		mon.onPollCompleted(5_000_000L, t + 700_000_000L, true);
		assertTrue(mon.isWarningPending(), "Second separate burst should arm one-time warning");

		// Never fires during active combat (safeToShowToast=false) or when config disables it.
		assertEquals(0, mon.consumePendingWarningIfSafe(false, true));
		assertEquals(0, mon.consumePendingWarningIfSafe(true, false));
		assertTrue(mon.isWarningPending());

		// Fires once when player opens menu / ungrabs.
		assertEquals(8_000, mon.consumePendingWarningIfSafe(true, true));
		assertTrue(mon.hasWarnedThisSession());
		assertFalse(mon.isWarningPending());
		assertEquals(0, mon.consumePendingWarningIfSafe(true, true), "Must fire at most once per session");
	}

	@Test
	void measuresVanillaRawInputAndRespectsCooldownAfterModeSwitch() {
		var mon = new PollingRateMonitor();
		long t = 1_000_000_000L;
		mon.onFrameContext(true, true, false, true, t);
		// During initial 2 s cooldown, moves are ignored.
		t = runMotion(mon, t + 100_000_000L, 4_000, 300, false);
		assertEquals(0, mon.displayedHz(), "Must ignore motion during 2 s grab/mode cooldown");

		// After cooldown expires, vanilla raw moves measure ~4,000 Hz cleanly.
		t += 2_000_000_000L;
		t = runMotion(mon, t, 4_000, 350, false);
		assertEquals(4_000, mon.displayedHz());

		// Switching source resets confirmation & starts a fresh 2 s cooldown.
		mon.onFrameContext(true, true, true, true, t);
		mon.onPollCompleted(10_000_000L, t + 100_000_000L, true);
		mon.onPollCompleted(10_000_000L, t + 400_000_000L, true);
		mon.onPollCompleted(10_000_000L, t + 800_000_000L, true);
		assertFalse(mon.isWarningPending());
	}
}
