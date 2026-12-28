package com.ephemera.core.pacing;

/** Detects a burst of two presents per refresh followed by a wait for the next refresh. */
public final class MailboxCadence {
	private long startNs;
	private long previousNs;
	private long previousInterval;
	private int refresh;
	private int frames;
	private int alternating;
	private boolean previousWindowLocked;

	public void reset() {
		refresh = 0;
		previousWindowLocked = false;
	}

	/** Render thread. A missing refresh rate or an ineligible frame breaks the sample. */
	public boolean observe(long nowNs, int hz) {
		long interval = nowNs - previousNs;
		previousNs = nowNs;
		if (hz < 30 || hz > 1000) {
			reset();
			return false;
		}
		if (hz != refresh || interval <= 0 || interval > 100_000_000L) {
			refresh = hz;
			previousWindowLocked = false;
			startNs = nowNs;
			frames = alternating = 0;
			previousInterval = 0;
			return false;
		}
		long period = 1_000_000_000L / hz;
		if (frames > 0 && Math.min(interval, previousInterval) < period / 3
				&& Math.max(interval, previousInterval) > 2 * period / 3) {
			alternating++;
		}
		frames++;
		previousInterval = interval;
		long elapsed = nowNs - startNs;
		if (elapsed < 1_000_000_000L) return false;

		// A busy world breaks some pairs, but the rate stays pinned. Require two
		// consecutive seconds within 2% of twice refresh and pronounced short/long
		// transitions in both. A smooth 240 FPS or an occasional tick spike is fine.
		boolean locked = Math.abs(frames * period - 2 * elapsed) <= 4 * elapsed / 100
			&& alternating * 100L >= (frames - 1) * 55L;
		boolean detected = locked && previousWindowLocked;
		previousWindowLocked = locked && !detected;
		startNs = nowNs;
		frames = alternating = 0;
		return detected;
	}
}
