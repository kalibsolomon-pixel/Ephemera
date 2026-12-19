package com.ephemera.core.diagnostics;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class FrameMetricsTest {
	@Test
	void windowsExcludeMenusAndExpiredFramesEvenWhenWrapped() {
		FrameMetrics m = new FrameMetrics(4, 10_000_000L);
		long time = 10L;
		m.recordTimestamp(time);
		for (int ms : new int[]{1, 2, 3, 4, 1}) m.recordTimestamp(time += ms * 1_000_000L);
		assertEquals(4, m.snapshot().samples());
		assertEquals(2.5, m.snapshot().meanMs());
		m.suspend();
		m.recordTimestamp(time += 800_000_000L);
		assertEquals(4, m.snapshot().samples());
		m.recordTimestamp(time + 5_000_000L);
		assertEquals(3, m.snapshot().samples());
		assertEquals(4, m.snapshot().medianMs());
		assertEquals(3, m.snapshot(2).meanMs());
		assertEquals(5, m.snapshot(1).meanMs());
	}

	@Test
	void pointOneLowRequiresMoreThanOneTailSample() {
		FrameMetrics m = new FrameMetrics(1500);
		for (long i = 0; i <= 1000; i++) m.recordTimestamp(1 + i * 1_000_000L);
		assertFalse(m.snapshot().hasPointOnePercentLow());
		m.recordTimestamp(1_010_000_001L);
		assertTrue(m.snapshot().hasPointOnePercentLow());
		assertEquals(2_000 / 11.0, m.snapshot().pointOnePercentLowFps(), .0001);
	}

	@Test
	void computesAccuratePercentilesAndLowFps() {
		FrameMetrics m = new FrameMetrics(1000);
		long t = 1_000_000_000L;
		m.recordTimestamp(t);
		// 99 frames at 1.0 ms, 1 spike at 10.0 ms
		for (int i = 0; i < 99; i++) {
			t += 1_000_000L;
			m.recordTimestamp(t);
		}
		t += 10_000_000L;
		m.recordTimestamp(t);

		FrameMetrics.Snapshot s = m.snapshot();
		assertEquals(100, s.samples());
		assertEquals(1.0, s.medianMs(), 0.001);
		assertEquals(1.0, s.p95Ms(), 0.001);
		assertEquals(1.0, s.p99Ms(), 0.001);
		assertEquals(10.0, s.p999Ms(), 0.001);
		assertEquals(100.0, s.onePercentLowFps(), 0.5);
		assertEquals(1.09, s.meanMs(), 0.001);
	}
}
