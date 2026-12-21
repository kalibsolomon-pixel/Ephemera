package com.ephemera.core.platform;

/**
 * Zero-allocation rolling report-period estimator for steady accepted motion timestamps.
 *
 * <p>Estimates arbitrary steady polling periods from 100 Hz to 10 kHz (including 1/2/4/8 kHz)
 * without snapping to fixed buckets, while resisting isolated late/early pairs, skipped
 * zero-motion polls and brief bunching. Fails open ({@code 0}) for sparse, duplicate,
 * out-of-order, chronically bunched or stale event streams. Not thread-safe; intended for
 * single-threaded event observation.
 */
public final class MouseReportCadence {
	private static final int MIN_INTERVALS = 8;
	private static final int MAX_INTERVALS = 16;
	private static final int MAX_TIMESTAMPS = MAX_INTERVALS + 1;
	private static final long MIN_PERIOD_NS = 100_000L;    // 10 kHz
	private static final long MAX_PERIOD_NS = 10_000_000L; // 100 Hz (covers 125 Hz with margin)
	private static final long MAX_GAP_NS = 20_000_000L;    // 20 ms absolute stale cutoff

	private final long[] timestamps = new long[MAX_TIMESTAMPS];
	private final long[] scratch = new long[MAX_TIMESTAMPS];
	private int head;
	private int samples;
	private long estimatedPeriodNs;

	/** Resets all rolling history so the next observation starts a fresh window. */
	public void reset() {
		head = 0;
		samples = 0;
		estimatedPeriodNs = 0L;
	}

	/**
	 * Records an accepted motion event timestamp in nanoseconds.
	 *
	 * @return estimated report period in nanoseconds, or {@code 0} when the cadence is uncertain
	 */
	public long observe(long eventNs) {
		if (samples == 0) {
			anchor(eventNs);
			return 0L;
		}
		long lastNs = timestamps[head];
		if (eventNs < lastNs) {
			// Out-of-order timestamp: drop history and wait for a fresh monotonic anchor.
			reset();
			return 0L;
		}
		long dt = eventNs - lastNs;
		if (dt <= 0L) {
			// Duplicate timestamp (or signed subtraction overflow): fail open and re-anchor.
			anchor(eventNs);
			return 0L;
		}
		long staleLimit = estimatedPeriodNs > 0L ? staleLimitNs(estimatedPeriodNs) : MAX_GAP_NS;
		if (dt > staleLimit) {
			anchor(eventNs);
			return 0L;
		}
		head++;
		if (head == MAX_TIMESTAMPS) head = 0;
		timestamps[head] = eventNs;
		if (samples < MAX_TIMESTAMPS) samples++;

		int len = samples - 1;
		if (len < MIN_INTERVALS) {
			estimatedPeriodNs = 0L;
			return 0L;
		}
		long period = estimateWindow(len);
		if (period == 0L && len > MIN_INTERVALS) {
			// A sustained rate change invalidates the full window before filling it;
			// promote the recent suffix once it forms a clean steady cadence.
			period = estimateWindow(MIN_INTERVALS);
			if (period != 0L) {
				samples = MIN_INTERVALS + 1;
			}
		}
		estimatedPeriodNs = period;
		return period;
	}

	private void anchor(long eventNs) {
		timestamps[0] = eventNs;
		head = 0;
		samples = 1;
		estimatedPeriodNs = 0L;
	}

	private static long staleLimitNs(long periodNs) {
		// 3.5x period tolerates 2 skipped polls or a 3-event clump with jitter, while
		// failing open immediately on pauses or 4x+ downward rate steps.
		return Math.min(MAX_GAP_NS, (periodNs * 7L) / 2L);
	}

	private long estimateWindow(int len) {
		int start = head - len;
		if (start < 0) start += MAX_TIMESTAMPS;
		long maxDt = 0L;
		int idx = start;
		long prev = timestamps[idx];
		for (int i = 0; i < len; i++) {
			idx++;
			if (idx == MAX_TIMESTAMPS) idx = 0;
			long cur = timestamps[idx];
			long dt = cur - prev;
			scratch[i] = dt;
			if (dt > maxDt) maxDt = dt;
			prev = cur;
		}

		// Fast path: direct interval consensus (handles steady cadence, jitter, late/early
		// pairs and isolated skipped zero-motion reports without phase-step bias).
		sort(scratch, len);
		long medianDt = medianSorted(scratch, len);
		int maxOutliers = len >= 12 ? 2 : 1;
		if (medianDt >= MIN_PERIOD_NS && medianDt <= MAX_PERIOD_NS
			&& maxDt <= staleLimitNs(medianDt)) {
			long tol = medianDt / 4L;
			long inlierSum = 0L;
			int inliers = 0;
			for (int i = 0; i < len; i++) {
				long dt = scratch[i];
				if (Math.abs(dt - medianDt) <= tol) {
					inlierSum += dt;
					inliers++;
				}
			}
			if (inliers >= len - maxOutliers) {
				long mean = (inlierSum + inliers / 2) / inliers;
				if (mean >= MIN_PERIOD_NS && mean <= MAX_PERIOD_NS) {
					return mean;
				}
			}
		}

		// Fallback: half-window even-stride chords cancel alternating late/early jitter and
		// brief 2-3 event bunching, while the trimmed phase span rejects chronic frame bunching,
		// irregular sparse input and mid-switch kinks.
		int stride = (len / 2) & ~1;
		int chords = len - stride + 1;
		int loIdx = start;
		int hiIdx = start + stride;
		if (hiIdx >= MAX_TIMESTAMPS) hiIdx -= MAX_TIMESTAMPS;
		for (int i = 0; i < chords; i++) {
			long span = timestamps[hiIdx] - timestamps[loIdx];
			scratch[i] = (span + stride / 2) / stride;
			loIdx++;
			if (loIdx == MAX_TIMESTAMPS) loIdx = 0;
			hiIdx++;
			if (hiIdx == MAX_TIMESTAMPS) hiIdx = 0;
		}
		sort(scratch, chords);
		long period = medianSorted(scratch, chords);
		if (period < MIN_PERIOD_NS || period > MAX_PERIOD_NS || maxDt > staleLimitNs(period)) {
			return 0L;
		}

		int points = len + 1;
		long origin = timestamps[start];
		idx = start;
		for (int i = 0; i < points; i++) {
			scratch[i] = (timestamps[idx] - origin) - i * period;
			idx++;
			if (idx == MAX_TIMESTAMPS) idx = 0;
		}
		sort(scratch, points);
		int covered = points - maxOutliers;
		long minSpan = Long.MAX_VALUE;
		for (int j = 0; j <= maxOutliers; j++) {
			long span = scratch[j + covered - 1] - scratch[j];
			if (span < minSpan) minSpan = span;
		}
		// The sampler treats gaps over 1.5 periods as a break. Reject persistent
		// bunching here so each short gap cannot immediately re-arm smoothing.
		return minSpan * 2L <= period ? period : 0L;
	}

	private static void sort(long[] a, int length) {
		for (int i = 1; i < length; i++) {
			long v = a[i];
			int j = i - 1;
			while (j >= 0 && a[j] > v) {
				a[j + 1] = a[j];
				j--;
			}
			a[j + 1] = v;
		}
	}

	private static long medianSorted(long[] a, int length) {
		int mid = length >>> 1;
		if ((length & 1) != 0) return a[mid];
		return (a[mid - 1] + a[mid] + 1L) >>> 1;
	}
}
