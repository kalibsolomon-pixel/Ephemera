package com.ephemera.core.diagnostics;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StutterRecorderTest {
	private static final long MS = 1_000_000L;

	@Test
	void includesOnlyRealIntervalsWithTheirOwnTimingAndGc() {
		var r = new StutterRecorder();
		r.frame(1, 100, 0, 0, 0, 0, 0, 0);
		r.frame(15 * MS + 1, 100, 0, 0, 0, 0, 0, 0);
		r.frame(35 * MS + 1, 100, 1, 2 * MS, 3 * MS, 4 * MS, 5 * MS, 31 * MS + 1);
		r.suspend();
		r.frame(90_000 * MS, 100, 9, 0, 0, 0, 0, 0);
		var capture = r.capture();
		assertEquals(1, capture.count());
		assertEquals(.035f, capture.seconds());
		assertEquals(new StutterRecorder.Hitch(0, 20, true, 2, 3, 4, 5, 4), capture.worst().getFirst());
	}

	@Test
	void capturesFiveLargestAndKeepsPinnedCopyAfterExpiration() {
		var r = new StutterRecorder();
		long t = MS;
		r.frame(t, 60, -1, 0, 0, 0, 0, 0);
		for (int dt : new int[]{40, 30, 90, 50, 100, 80, 60}) {
			r.frame(t += dt * MS, 60, -1, 0, 0, 0, 0, 0);
		}
		var pinned = r.capture();
		for (int i = 0; i < 3000; i++) r.frame(t += 10 * MS, 60, 5, 0, 0, 0, 0, 0);
		assertEquals(0, r.capture().count());
		assertEquals(7, pinned.count());
		assertEquals(java.util.List.of(100f, 90f, 80f, 60f, 50f),
			pinned.worst().stream().map(StutterRecorder.Hitch::frameMs).toList());
		assertFalse(pinned.worst().getFirst().gc());
		assertEquals(-1, pinned.worst().getFirst().inputAgeMs());
	}

	@Test
	void saturatedHighRefreshRingSurvivesWraparound() {
		var r = new StutterRecorder();
		for (int i = 0; i < 50_000; i++) r.frame(i * 1_500_001L, 1000, 0, 0, 0, 0, 0, 0);
		assertEquals(20_000, r.capture().count());
	}
}
