package com.ephemera.core.platform;

/**
 * Interpolate recent reports of a continuous turn. At 1 kHz and 240 Hz a steady mouse
 * otherwise delivers alternating groups of four and five reports. Never predict future motion.
 * Only the input thread writes reports. Only the render thread samples and reads the result.
 */
public final class RawMouseResampler {
	private static final long MAX_HOLD_NS = 1_000_000;
	private static final long MAX_PHASE_CORRECTION_NS = 750_000;
	// A late tick can span multiple 8 kHz reports. Only the most recent millisecond matters.
	private static final int SLOTS = Win32RawMouseParser.BatchResult.TAIL_SIZE;
	private final long[] times = new long[SLOTS];
	private final long[] durations = new long[SLOTS];
	private final double[] xCounts = new double[SLOTS];
	private final double[] yCounts = new double[SLOTS];
	private long pendingX, pendingY;
	private int head, size;
	private long lastNs, lastDeadlineNs, sampleNs;
	private long periodNs, reportNs;
	private double lastX, lastY;
	private double carryX, carryY;
	private double dx, dy;
	private boolean started;

	/** GetRawInputBuffer can deliver several reports at once with one arrival timestamp. */
	public synchronized void add(long x, long y, int reports, long nowNs) {
		add(x, y, reports, nowNs, null);
	}

	/** The parser reuses the batch immediately after this call. */
	public synchronized void add(Win32RawMouseParser.BatchResult batch, long nowNs) {
		if (batch.sawAbsolute) return;
		if (batch.dx == 0 && batch.dy == 0) {
			// Opposite movements can cancel in the total. Release the old
			// direction immediately, but leave button-only packets alone.
			if (batch.hasMotion()) {
				size = 0;
				periodNs = 0;
				started = false;
			}
			return;
		}
		int reports = batch.motionCount();
		add(batch.dx, batch.dy, Math.max(1, reports), nowNs, reports > 1 ? batch : null);
	}

	private void add(long x, long y, int reports, long nowNs, Win32RawMouseParser.BatchResult batch) {
		if (reports <= 0 || (x == 0 && y == 0)) return;
		pendingX += x;
		pendingY += y;
		long interval = (nowNs - lastNs) / reports;
		// Direct response for starts, reversals, sparse input and bursts after a stall.
		// At 1 kHz a single delayed wake can cross the sparse-input cutoff. Allow
		// half a period of lateness only after establishing a fast report cadence.
		boolean lateReport = reports == 1 && periodNs <= 1_100_000 && interval <= periodNs * 3 / 2;
		// At 4–8 kHz a single delayed wake can leave less than 60 us until the next
		// packet. Keep the established clock only while both gaps and phase agree
		// within one report. A sustained rate change moves outside that window.
		// A grouped read timestamps the final packet. Compare its arrival
		// to that packet's expected time instead of the first one's.
		long phaseError = nowNs - reportNs - reports * periodNs;
		boolean fastJitter = reports <= SLOTS && periodNs >= 100_000 && periodNs <= 250_000
			&& interval > 0 && interval < periodNs * 2
			&& Math.abs(phaseError) < periodNs;
		boolean steady = started && (interval >= 60_000 || fastJitter) && (interval <= 1_250_000 || lateReport)
			&& (batch == null ? x * lastX + y * lastY > 0 : continuesTurn(batch));
		lastX = batch == null ? (double) x / reports : batch.xFromEnd(0);
		lastY = batch == null ? (double) y / reports : batch.yFromEnd(0);
		lastNs = nowNs;
		started = true;
		if (!steady) {
			size = 0;
			periodNs = 0;
			return;
		}
		// A delayed report often arrives just before an early one. Estimate their spacing
		// separately from arrival jitter and only backdate motion that has already arrived.
		// Two half-period gaps in a row put us almost a full report ahead of the
		// old clock. A short gap compensating for a late wake lands near zero.
		boolean fasterRate = interval * 4 <= periodNs * 3 && phaseError <= -periodNs * 3 / 4;
		// For grouped reads check the final report against the clock. An average
		// interval can hide a rate change over a long batch.
		long timingError = reports > 1 ? phaseError : interval - periodNs;
		if (periodNs == 0 || fasterRate || (!fastJitter && Math.abs(timingError) > periodNs / 2)) {
			periodNs = interval;
			reportNs = nowNs;
		} else {
			// Track the report rate more slowly than its phase. A late/early pair
			// should change neither the apparent speed nor the next frame's step.
			periodNs += (interval - periodNs) / 16;
			long expected = reportNs + reports * periodNs;
			reportNs = nowNs - Math.clamp(nowNs - expected, -periodNs / 2, periodNs / 2) * 7 / 8;
		}
		// A frame target can fall inside a batch. Only reconstruct its recent tail.
		long latest = Math.min(nowNs, reportNs);
		int count = Math.min(reports, SLOTS);
		while ((count - 1) * periodNs >= MAX_HOLD_NS) count--;
		for (int i = count - 1; i >= 0; i--) {
			head = (head + 1) & (SLOTS - 1);
			size = Math.min(size + 1, SLOTS);
			times[head] = latest - i * periodNs;
			durations[head] = Math.min(periodNs, MAX_HOLD_NS);
			xCounts[head] = batch == null ? lastX : batch.xFromEnd(i);
			yCounts[head] = batch == null ? lastY : batch.yFromEnd(i);
		}
	}

	// A positive total can hide a reversal in the middle of a burst.
	// Deliver the whole burst immediately if its direction changed.
	private boolean continuesTurn(Win32RawMouseParser.BatchResult batch) {
		double x = lastX, y = lastY;
		for (int i = Math.min(batch.motionCount(), SLOTS) - 1; i >= 0; i--) {
			int nextX = batch.xFromEnd(i), nextY = batch.yFromEnd(i);
			if (x * nextX + y * nextY <= 0) return false;
			x = nextX;
			y = nextY;
		}
		return true;
	}

	public void sample(long nowNs) {
		sample(nowNs, 0);
	}

	/** Follow the spacing of capped frames without waiting for a deadline or predicting input. */
	public synchronized void sample(long nowNs, long frameDeadlineNs) {
		long elapsed = frameDeadlineNs - lastDeadlineNs;
		long late = nowNs - sampleNs - elapsed;
		if (lastDeadlineNs != 0 && frameDeadlineNs != 0 && elapsed > 0 && late > 0) {
			// Follow a persistent change in render lead gradually. A single late tick leaves
			// the next frame on its original timeline. Early samples always use real time.
			// Reserve room for a report in the hold window. At 1 kHz a report
			// fills that window, so only absorb small shifts in render lead.
			// Larger corrections can expire all at once on the following frame.
			long limit = Math.clamp(MAX_HOLD_NS - periodNs, MAX_PHASE_CORRECTION_NS / 2, MAX_PHASE_CORRECTION_NS);
			sampleNs = nowNs - Math.min(late - late / 16, limit);
		} else {
			sampleNs = nowNs;
		}
		lastDeadlineNs = frameDeadlineNs;
		double nextX = 0, nextY = 0;
		for (int i = 0; i < size; i++) {
			int slot = (head - i) & (SLOTS - 1);
			long age = Math.max(0L, sampleNs - times[slot]);
			if (nowNs - times[slot] >= MAX_HOLD_NS || age >= durations[slot]) {
				// The hold limit can force a report out ahead of the sample clock.
				// Start the next step from the motion we actually delivered.
				if (age < durations[slot]) sampleNs = times[slot] + durations[slot];
				size = i;
				break;
			}
			double fraction = 1.0 - (double) age / durations[slot];
			nextX += xCounts[slot] * fraction;
			nextY += yCounts[slot] * fraction;
		}
		dx = pendingX + carryX - nextX;
		dy = pendingY + carryY - nextY;
		carryX = nextX;
		carryY = nextY;
		pendingX = pendingY = 0;
	}

	public double dx() { return dx; }
	public double dy() { return dy; }
}
