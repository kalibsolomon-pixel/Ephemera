package com.ephemera.core.platform;

/**
 * Interpolate recent reports of a continuous turn. At 1 kHz and 240 Hz a steady mouse
 * otherwise delivers alternating groups of four and five reports. Never predict future motion.
 * One producer (Windows reader or SDL dispatch). Only the render thread samples and reads the result.
 */
public final class RawMouseResampler {
	private static final long MAX_HOLD_NS = 1_000_000;
	private static final long MAX_PHASE_CORRECTION_NS = 750_000;
	// Small orthogonal 1-2 count steps during shallow diagonal tracking keep the turn continuous,
	// while deliberate large 90-degree flicks still flush immediately.
	private static final double MAX_ORTHOGONAL_QUANT_STEP = 2.0;
	// Decay deadband for recent turn direction: once a minor axis decays below 12.5% of the
	// dominant axis (or 0.05 counts), it expires so tiny +-1 sideways wobble no longer triggers
	// false reversals dozens of reports later.
	private static final double DIR_EXPIRE_ABS = 0.05;
	private static final double DIR_EXPIRE_RATIO = 0.125;
	// Gradually establish the interpolation hold after a turn starts or reverses so report 2 never
	// stalls to zero and short flicks do not retain a full period of opposite-direction carry.
	private static final int RAMP_REPORTS = 3;
	// A late tick can span multiple 8 kHz reports. Only the most recent millisecond matters.
	private static final int SLOTS = Win32RawMouseParser.BatchResult.TAIL_SIZE;
	private final long[] times = new long[SLOTS];
	private final long[] durations = new long[SLOTS];
	private final double[] xCounts = new double[SLOTS];
	private final double[] yCounts = new double[SLOTS];
	private double pendingX, pendingY;
	private int head, size;
	private long lastNs, lastDeadlineNs, sampleNs;
	private long periodNs, reportNs;
	private double lastX, lastY;
	private double dirX, dirY;
	private double carryX, carryY;
	private double dx, dy;
	private double correctionX, correctionY;
	private int steadyReports;
	private boolean started;

	/**
	 * Shared directional-continuity predicate for individual reports, batch internals, and batch
	 * boundaries. Rejects any genuine reversal against either the previous report or non-expired
	 * recent turn direction, preserves positive alignment, and permits small axis-quantization
	 * steps (1-2 counts) orthogonal to an axis-aligned sweep without smoothing large deliberate
	 * 90-degree flicks or reversals routed through a perpendicular report such as
	 * {@code (+1,0) -> (0,+1) -> (-1,0)}.
	 */
	static boolean continuesDirection(double prevX, double prevY, double refDirX, double refDirY,
									  double nextX, double nextY) {
		double eps = Math.max(DIR_EXPIRE_ABS, Math.max(Math.abs(refDirX), Math.abs(refDirY)) * DIR_EXPIRE_RATIO);
		double effDirX = Math.abs(refDirX) < eps ? 0.0 : refDirX;
		double effDirY = Math.abs(refDirY) < eps ? 0.0 : refDirY;
		double dotLast = nextX * prevX + nextY * prevY;
		double dotDir = nextX * effDirX + nextY * effDirY;
		if (dotLast < 0.0 || dotDir < 0.0) {
			return false;
		}
		if (dotLast > 0.0 || dotDir > 0.0) {
			return true;
		}
		return Math.abs(nextX) + Math.abs(nextY) <= MAX_ORTHOGONAL_QUANT_STEP;
	}

	static double decayAxis(double prev, double sample) {
		double next = prev * 0.75 + sample;
		return Math.abs(next) < DIR_EXPIRE_ABS ? 0.0 : next;
	}

	/** GetRawInputBuffer can deliver several reports at once with one arrival timestamp. */
	public synchronized void add(long x, long y, int reports, long nowNs) {
		add(x, y, reports, nowNs, null, 0);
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
				steadyReports = 0;
				dirX = 0;
				dirY = 0;
				started = false;
			}
			return;
		}
		int reports = batch.motionCount();
		add(batch.dx, batch.dy, Math.max(1, reports), nowNs, reports > 1 ? batch : null, 0);
	}

	/** SDL already accumulated the fractional delta. Adjust only turns with reliable report spacing. */
	public synchronized void addRelative(double x, double y, long eventNs, long spacingNs) {
		// Leave room for arrival jitter around 1 kHz. The hold itself is still capped at 1 ms.
		if (spacingNs < 100_000L || spacingNs > 1_100_000L) {
			interruptTurn();
			return;
		}
		// The rolling estimate can lag a rate switch or a burst. Pass the actual
		// reports through until the intervals are plausible at the estimated rate.
		if (started) {
			long gap = eventNs - lastNs;
			// A late high-rate wake and its compensating short gap can still
			// belong to the same turn. Require an established, phase-aligned tail.
			boolean pairedJitter = size > 0 && spacingNs <= 250_000 && gap > 0 && gap < spacingNs * 2
				&& Math.abs(eventNs - reportNs - spacingNs) < spacingNs;
			if ((!pairedJitter && (gap < spacingNs / 2 || gap > spacingNs * 3 / 2))
					|| Math.abs(spacingNs - periodNs) > periodNs / 4) {
				interruptTurn();
			}
		}
		add(x, y, 1, eventNs, null, spacingNs);
	}

	/** Release the remainder at the next sample. A new turn in this frame still uses the same deadline. */
	public synchronized void interruptTurn() {
		started = false;
		size = 0;
		periodNs = 0;
		steadyReports = 0;
		dirX = 0;
		dirY = 0;
	}

	private void add(double x, double y, int reports, long nowNs, Win32RawMouseParser.BatchResult batch,
					 long spacingNs) {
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
		boolean cadenceOk = started && (interval >= 60_000 || fastJitter) && (interval <= 1_250_000 || lateReport);
		boolean steady;
		if (!cadenceOk) {
			steady = false;
		} else if (batch == null) {
			steady = continuesDirection(lastX, lastY, dirX, dirY, x, y);
		} else {
			steady = batch.replayDirection(lastX, lastY, dirX, dirY);
		}
		lastX = batch == null ? x / reports : batch.xFromEnd(0);
		lastY = batch == null ? y / reports : batch.yFromEnd(0);
		lastNs = nowNs;
		started = true;
		if (!steady) {
			size = 0;
			steadyReports = 0;
			if (batch == null) {
				dirX = lastX;
				dirY = lastY;
			} else if (cadenceOk) {
				// Preserve exact seeded post-reversal direction for <= TAIL_SIZE batches so
				// subsequent samples match split-report replay identically.
				dirX = batch.replayedDirX();
				dirY = batch.replayedDirY();
			} else {
				dirX = batch.batchDirX();
				dirY = batch.batchDirY();
			}
			// Emit the first delta immediately. SDL can already know the report spacing
			// on the next event, even just after a click or reversal.
			periodNs = spacingNs;
			reportNs = nowNs;
			return;
		}
		if (batch == null) {
			if (reports == 1) {
				dirX = decayAxis(dirX, x);
				dirY = decayAxis(dirY, y);
			} else {
				double stepX = x / reports;
				double stepY = y / reports;
				int steps = Math.min(reports, SLOTS);
				for (int i = 0; i < steps; i++) {
					dirX = decayAxis(dirX, stepX);
					dirY = decayAxis(dirY, stepY);
				}
			}
		} else {
			dirX = batch.replayedDirX();
			dirY = batch.replayedDirY();
		}
		// A delayed report often arrives just before an early one. Estimate their spacing
		// separately from arrival jitter and only backdate motion that has already arrived.
		// Two half-period gaps in a row put us almost a full report ahead of the
		// old clock. A short gap compensating for a late wake lands near zero.
		boolean fasterRate = interval * 4 <= periodNs * 3 && phaseError <= -periodNs * 3 / 4;
		// For grouped reads check the final report against the clock. An average
		// interval can hide a rate change over a long batch.
		long timingError = reports > 1 ? phaseError : interval - periodNs;
		boolean rateChanged = spacingNs == 0 && (fasterRate || (!fastJitter && Math.abs(timingError) > periodNs / 2));
		if (periodNs == 0 || rateChanged) {
			periodNs = spacingNs > 0 ? spacingNs : interval;
			reportNs = nowNs;
		} else {
			// Track the report rate more slowly than its phase. A late/early pair
			// should change neither the apparent speed nor the next frame's step.
			periodNs = spacingNs > 0 ? spacingNs : periodNs + (interval - periodNs) / 16;
			long expected = reportNs + reports * periodNs;
			reportNs = nowNs - Math.clamp(nowNs - expected, -periodNs / 2, periodNs / 2) * 7 / 8;
		}
		// A frame target can fall inside a batch. Only reconstruct its recent tail.
		long latest = Math.min(nowNs, reportNs);
		// End the preceding SDL interval when the new one starts. A shorter
		// interval releases its remainder through the usual correction, once.
		if (spacingNs > 0 && size > 0) {
			long span = latest - times[head];
			if (span <= 0) size = 0;
			else durations[head] = Math.min(durations[head], span);
		}
		int count = Math.min(reports, SLOTS);
		while ((count - 1) * periodNs >= MAX_HOLD_NS) count--;
		int baseSteady = steadyReports;
		steadyReports = Math.min(RAMP_REPORTS, baseSteady + reports);
		for (int i = count - 1; i >= 0; i--) {
			head = (head + 1) & (SLOTS - 1);
			size = Math.min(size + 1, SLOTS);
			times[head] = latest - i * periodNs;
			durations[head] = Math.min(periodNs, MAX_HOLD_NS);
			int rampStep = Math.min(RAMP_REPORTS, baseSteady + reports - i);
			double weight = rampStep >= RAMP_REPORTS ? 1.0 : (double) rampStep / RAMP_REPORTS;
			xCounts[head] = (batch == null ? lastX : batch.xFromEnd(i)) * weight;
			yCounts[head] = (batch == null ? lastY : batch.yFromEnd(i)) * weight;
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
		// With no held motion the camera has caught up, including after idle lead changes.
		if (size == 0) sampleNs = nowNs;
		correctionX = carryX - nextX;
		correctionY = carryY - nextY;
		dx = pendingX + correctionX;
		dy = pendingY + correctionY;
		carryX = nextX;
		carryY = nextY;
		pendingX = pendingY = 0;
	}

	public double dx() { return dx; }
	public double dy() { return dy; }
	/** Adjustment only, for backends that already accumulated the original deltas. */
	public double correctionX() { return correctionX; }
	public double correctionY() { return correctionY; }
}
