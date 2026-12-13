package com.ephemera.core.diagnostics;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Wave 4A: ring-buffer sparkline copies and implausible-gap handling. */
class Wave4DiagFrameMetricsTest {
	private static final long MS = 1_000_000L;
	private static final float EPS = 1e-4f;

	@Test
	void narrowGraphPreservesSpikesAcrossTheWholeSnapshot() {
		float[] frames = {31, 2, 3, 4, 16, 1, 2, 3, 11, 99};
		float[] points = new float[3];
		assertEquals(3, FrameMetrics.copyPeaks(frames, 9, points, 3));
		assertArrayEquals(new float[]{31, 16, 11}, points, EPS);
		assertEquals(2, FrameMetrics.copyPeaks(frames, 9, points, 2));
		assertArrayEquals(new float[]{31, 16}, Arrays.copyOf(points, 2), EPS);
		assertEquals(2, FrameMetrics.copyPeaks(frames, 2, points, 180));
		assertArrayEquals(new float[]{31, 2}, Arrays.copyOf(points, 2), EPS);
		assertEquals(0, FrameMetrics.copyPeaks(frames, 0, points, 3));
		assertEquals(0, FrameMetrics.copyPeaks(frames, 9, points, 0));
	}

	@Test
	void copyRecentMsReturnsZeroOnEmptyRingAndBadArgs() {
		FrameMetrics m = new FrameMetrics(8);
		float[] dst = new float[8];
		assertEquals(0, m.copyRecentMs(dst, 8));
		assertEquals(0, m.copyRecentMs(null, 8));
		assertEquals(0, m.copyRecentMs(dst, 0));
		assertEquals(0, m.copyRecentMs(dst, -3));
	}

	@Test
	void copyRecentMsIsOldestToNewestInMilliseconds() {
		FrameMetrics m = new FrameMetrics(64);
		long t = 1_000_000_000L; // nonzero: 0 is the recordTimestamp origin sentinel
		m.recordTimestamp(t);
		t += 2 * MS;
		m.recordTimestamp(t);
		t += 4 * MS;
		m.recordTimestamp(t);
		t += 6 * MS;
		m.recordTimestamp(t);
		float[] dst = new float[16];
		int n = m.copyRecentMs(dst, dst.length);
		assertEquals(3, n);
		assertEquals(2.0f, dst[0], EPS);
		assertEquals(4.0f, dst[1], EPS);
		assertEquals(6.0f, dst[2], EPS);
	}

	@Test
	void copyRecentMsHandlesRingWrapAround() {
		FrameMetrics m = new FrameMetrics(4);
		long t = 1_000_000_000L; // nonzero: 0 is the recordTimestamp origin sentinel
		m.recordTimestamp(t);
		for (int i = 1; i <= 10; i++) {
			t += i * MS;
			m.recordTimestamp(t);
		}
		// Ten samples of 1..10 ms against capacity 4: the most recent four are 7..10 ms.
		float[] dst = new float[16];
		int n = m.copyRecentMs(dst, dst.length);
		assertEquals(4, n);
		assertArrayEquals(new float[]{7f, 8f, 9f, 10f}, Arrays.copyOf(dst, n), EPS);
	}

	@Test
	void copyRecentMsHonorsMaxCountAndDstLength() {
		FrameMetrics m = new FrameMetrics(64);
		long t = 1_000_000_000L; // nonzero: 0 is the recordTimestamp origin sentinel
		m.recordTimestamp(t);
		for (int i = 1; i <= 6; i++) {
			t += i * 5 * MS;
			m.recordTimestamp(t);
		}
		// Samples are 5, 10, 15, 20, 25, 30 ms.
		float[] dst = new float[16];
		assertEquals(2, m.copyRecentMs(dst, 2));
		assertEquals(25.0f, dst[0], EPS);
		assertEquals(30.0f, dst[1], EPS);

		float[] small = new float[3];
		assertEquals(3, m.copyRecentMs(small, 16));
		assertEquals(20.0f, small[0], EPS);
		assertEquals(25.0f, small[1], EPS);
		assertEquals(30.0f, small[2], EPS);

		assertEquals(6, m.copyRecentMs(dst, 64));
		assertEquals(5.0f, dst[0], EPS);
		assertEquals(30.0f, dst[5], EPS);

		assertEquals(1, m.copyRecentMs(small, 1));
		assertEquals(30.0f, small[0], EPS);
	}

	@Test
	void implausibleGapDoesNotPoisonWindow() {
		FrameMetrics m = new FrameMetrics(64);
		long t = 1_000_000_000L; // nonzero: 0 is the recordTimestamp origin sentinel
		m.recordTimestamp(t);
		t += 5 * MS;
		m.recordTimestamp(t);
		// Settings re-opened after minutes idle: the stale-origin dt must be dropped.
		t += FrameMetrics.MAX_PLAUSIBLE_DT_NS + MS;
		m.recordTimestamp(t);
		t += 6 * MS;
		m.recordTimestamp(t);

		FrameMetrics.Snapshot s = m.snapshot();
		assertEquals(2, s.samples());
		assertEquals(5.5, s.meanMs(), 0.001);

		float[] dst = new float[16];
		assertEquals(2, m.copyRecentMs(dst, 16));
		assertEquals(5.0f, dst[0], EPS);
		assertEquals(6.0f, dst[1], EPS);

		// Sampling continues cleanly after the gap.
		t += 7 * MS;
		m.recordTimestamp(t);
		assertEquals(3, m.snapshot().samples());
	}

	@Test
	void resetClearsRingAndGapTracking() {
		FrameMetrics m = new FrameMetrics(8);
		long t = 1_000_000_000L; // nonzero: 0 is the recordTimestamp origin sentinel
		m.recordTimestamp(t);
		t += 3 * MS;
		m.recordTimestamp(t);
		m.reset();
		float[] dst = new float[8];
		assertEquals(0, m.copyRecentMs(dst, 8));
		assertEquals(0, m.snapshot().samples());
		// After reset the next timestamp only re-arms the origin; it must not record a dt
		// measured against the pre-reset clock position.
		m.recordTimestamp(t + 60_000L * MS);
		assertEquals(0, m.snapshot().samples());
		assertEquals(0, m.copyRecentMs(dst, 8));
		t += 60_000L * MS + 4 * MS;
		m.recordTimestamp(t);
		assertEquals(1, m.snapshot().samples());
		assertEquals(4.0f, m.copyRecentMs(dst, 8) == 1 ? dst[0] : -1f, EPS);
	}

	@Test
	void exactGapLimitBoundaryIsStillRecorded() {
		FrameMetrics m = new FrameMetrics(8);
		long t = 1_000_000_000L; // nonzero: 0 is the recordTimestamp origin sentinel
		m.recordTimestamp(t);
		t += FrameMetrics.MAX_PLAUSIBLE_DT_NS;
		m.recordTimestamp(t);
		assertEquals(1, m.snapshot().samples());
		t += FrameMetrics.MAX_PLAUSIBLE_DT_NS + 1L;
		m.recordTimestamp(t);
		assertEquals(1, m.snapshot().samples());
	}
}
