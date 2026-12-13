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
	private static final int SLOTS = 16;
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
		if (reports <= 0 || (x == 0 && y == 0)) return;
		pendingX += x;
		pendingY += y;
		long interval = (nowNs - lastNs) / reports;
		// Direct response for starts, reversals, sparse input and bursts after a stall.
		boolean steady = started && interval >= 60_000 && interval <= 1_250_000
			&& x * lastX + y * lastY > 0;
		lastX = (double) x / reports;
		lastY = (double) y / reports;
		lastNs = nowNs;
		started = true;
		if (!steady) {
			size = 0;
			periodNs = 0;
			return;
		}
		// A delayed report often arrives just before an early one. Estimate their spacing
		// separately from arrival jitter and only backdate motion that has already arrived.
		if (periodNs == 0 || Math.abs(interval - periodNs) > periodNs / 2 || reports > 1) {
			periodNs = interval;
			reportNs = nowNs;
		} else {
			periodNs += (interval - periodNs) / 8;
			long expected = reportNs + periodNs;
			reportNs = nowNs - Math.clamp(nowNs - expected, -periodNs / 3, periodNs / 3) * 3 / 4;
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
			xCounts[head] = lastX;
			yCounts[head] = lastY;
		}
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
			sampleNs = nowNs - Math.min(late - late / 16, MAX_PHASE_CORRECTION_NS);
		} else {
			sampleNs = nowNs;
		}
		lastDeadlineNs = frameDeadlineNs;
		double nextX = 0, nextY = 0;
		for (int i = 0; i < size; i++) {
			int slot = (head - i) & (SLOTS - 1);
			long age = Math.max(0L, sampleNs - times[slot]);
			if (nowNs - times[slot] >= MAX_HOLD_NS || age >= durations[slot]) {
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
