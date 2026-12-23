package com.ephemera.core.pacing;

/**
 * Tracks when the display starts each refresh and says how far a frame schedule is from the ideal
 * point before it. A software cap at the refresh rate otherwise drifts past the display's own clock.
 * Whenever the two cross, ordinary jitter decides which refresh shows a frame: one image stays up
 * twice and the next one is skipped.
 *
 * <p>Fed with raster positions, which any frame can sample. The clock is an alpha-beta filter whose
 * gains start as a least-squares fit and settle to a slow average. Render thread only.
 */
public final class RefreshLock {
	private static final int MIN_SAMPLES = 32;
	private static final int BAD_LIMIT = 4;
	private static final long MAX_GAP_NS = 1_000_000_000L;
	/** Reported rates are whole numbers: 59.94 Hz arrives as 59 or 60. */
	private static final double MAX_RATE_ERROR = 0.02;
	/** At most this part of a refresh per frame, so closing in never shows in a camera turn. */
	private static final double SLEW = 1.0 / 400.0;
	/** The last commands go out about this long before the present, so the GPU gets a head start. */
	private static final double GPU_HEAD_START_NS = 500_000.0;

	private int refreshHz;
	private long vblankNs;
	private double periodNs;
	private double jitterNs;
	private int samples;
	private int bad;
	private double pushedNs;
	private boolean failed;
	private double gpuNs;

	/** Call for a new surface or display. */
	public void reset() {
		restart();
		refreshHz = 0;
		gpuNs = 0.0;
		failed = false;
	}

	private void restart() {
		vblankNs = 0L;
		samples = bad = 0;
		jitterNs = pushedNs = 0.0;
		periodNs = refreshHz > 0 ? 1e9 / refreshHz : 0.0;
	}

	/** Once per frame: recent GPU time of a whole frame, or 0 when it isn't measured. */
	public void observeGpu(long frameGpuNs) {
		if (frameGpuNs <= 0L) return;
		// Slow on purpose: one busy frame must not move the schedule.
		gpuNs += gpuNs == 0.0 ? frameGpuNs : (frameGpuNs - gpuNs) / 32.0;
	}

	/**
	 * @param nowNs   when the raster position was read
	 * @param untilVblank part of a refresh left until the last visible line is out, 0 to 1
	 */
	public void observe(long nowNs, double untilVblank, int hz) {
		if (hz <= 0 || !(untilVblank >= 0.0 && untilVblank <= 1.0)) return;
		if (hz != refreshHz) {
			reset();
			refreshHz = hz;
			restart();
		}
		long seen = nowNs + Math.round(untilVblank * periodNs);
		long elapsed = seen - vblankNs;
		if (samples == 0 || elapsed > MAX_GAP_NS || elapsed < -periodNs) {
			restart();
			vblankNs = seen;
			samples = 1;
			return;
		}
		long n = Math.round(elapsed / periodNs);
		if (n <= 0L) return;
		double error = elapsed - n * periodNs;
		if (Math.abs(error) > periodNs * (samples < 8 ? 0.25 : 0.06)) {
			// One preempted read says nothing. Several in a row mean another cadence, such as VRR.
			if (++bad >= BAD_LIMIT) restart();
			return;
		}
		bad = 0;
		double k = samples;
		double alpha = Math.max(0.10, 2.0 * (2.0 * k + 1.0) / ((k + 1.0) * (k + 2.0)));
		double beta = Math.max(0.005, 6.0 / ((k + 1.0) * (k + 2.0)));
		vblankNs += Math.round(n * periodNs + Math.min(1.0, alpha) * error);
		double nominal = 1e9 / refreshHz;
		periodNs = Math.clamp(periodNs + Math.min(1.0, beta) * error / n,
			nominal * (1.0 - MAX_RATE_ERROR), nominal * (1.0 + MAX_RATE_ERROR));
		jitterNs += (Math.abs(error) - jitterNs) * 0.1;
		if (samples < 1_000_000) samples++;
	}

	public boolean ready() {
		return !failed && samples >= MIN_SAMPLES && jitterNs < periodNs * 0.03;
	}

	/** Measured refresh period in nanoseconds. */
	public double periodNs() {
		return periodNs;
	}

	/**
	 * Presents aim this long before the refresh. An image counts once the GPU finished it, so its
	 * remaining work comes on top of the room for handing it to Windows and for a late wake.
	 */
	public double leadNs() {
		return Math.clamp(periodNs * 0.30, 1_000_000.0, 2_500_000.0) + Math.max(0.0, gpuNs - GPU_HEAD_START_NS);
	}

	/** The schedule starts over, so what it was moved by before says nothing about the display. */
	public void beginApproach() {
		pushedNs = 0.0;
	}

	/** Shortest signed move that puts {@code presentNs} at the ideal point of a refresh. */
	public double errorNs(long presentNs) {
		double offset = (vblankNs - presentNs) - leadNs();
		return offset - Math.rint(offset / periodNs) * periodNs;
	}

	/**
	 * Correction for one frame of a schedule that advances by {@code framePeriodNs} but should show
	 * every {@code divisor}-th refresh.
	 */
	public double stepNs(long presentNs, double framePeriodNs, int divisor) {
		double error = errorNs(presentNs);
		double limit = periodNs * SLEW * divisor;
		double slew = Math.clamp(error * 0.1, -limit, limit);
		if (Math.abs(error) < periodNs * 0.1) {
			pushedNs = 0.0;
		} else {
			// A variable refresh display follows the frames, so chasing it never arrives.
			pushedNs += Math.abs(slew);
			if (pushedNs > periodNs * 1.5) failed = true;
		}
		return periodNs * divisor - framePeriodNs + slew;
	}
}
