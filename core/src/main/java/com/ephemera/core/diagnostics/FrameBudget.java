package com.ephemera.core.diagnostics;

/**
 * Target-aware frame-time and low-FPS health band classification for the Diagnostics HUD and
 * Video Settings frame-time graph.
 *
 * <p>When the player is capped (explicit FPS limit or VSync on a known display refresh rate),
 * frames running within 10% of the target frame budget are healthy rather than flagged amber/red
 * against a fixed 120 FPS mark. When uncapped (or refresh is unknown), falls back to the classic
 * 120 / 60 FPS (8.33 ms / 16.67 ms) bands.
 */
public final class FrameBudget {
	public enum Band {
		GOOD,
		WARN,
		BAD
	}

	/** Legacy uncapped frame-time threshold for GOOD (120 FPS). */
	public static final float LEGACY_GOOD_MS = 1000.0f / 120.0f;
	/** Legacy uncapped frame-time threshold for WARN (60 FPS). */
	public static final float LEGACY_WARN_MS = 1000.0f / 60.0f;
	/** Legacy uncapped low-FPS threshold for GOOD. */
	public static final double LEGACY_LOW_GOOD_FPS = 60.0;
	/** Legacy uncapped low-FPS threshold for WARN. */
	public static final double LEGACY_LOW_WARN_FPS = 30.0;

	/** Multiplier over target budget still considered healthy (absorbs normal timer/VSync jitter). */
	public static final float GOOD_MULTIPLIER = 1.10f;
	/** Multiplier over target budget considered warning before turning bad. */
	public static final float WARN_MULTIPLIER = 1.50f;

	private FrameBudget() {}

	/**
	 * Effective target FPS for health coloring and graph reference lines, or {@code 0} when uncapped
	 * (or VSync is enabled with an unknown refresh rate).
	 */
	public static int targetFps(int capFps, boolean vsync, int refreshHz) {
		int cap = capFps > 0 ? capFps : 0;
		int vsyncTarget = vsync && refreshHz > 0 ? refreshHz : 0;
		if (cap > 0 && vsyncTarget > 0) {
			return Math.min(cap, vsyncTarget);
		}
		return cap > 0 ? cap : vsyncTarget;
	}

	/**
	 * Effective frame-time budget in milliseconds, or {@code 0f} when uncapped.
	 */
	public static float budgetMs(int capFps, boolean vsync, int refreshHz) {
		int target = targetFps(capFps, vsync, refreshHz);
		return target > 0 ? 1000.0f / target : 0.0f;
	}

	/**
	 * Classifies a single frame time or p99 frame time against {@code budgetMs} ({@code <= 0} means
	 * uncapped and uses the legacy 120 / 60 FPS thresholds).
	 */
	public static Band frameTimeBand(float ms, float budgetMs) {
		if (!Float.isFinite(ms)) {
			return Band.BAD;
		}
		if (budgetMs > 0.0f && Float.isFinite(budgetMs)) {
			if (ms <= budgetMs * GOOD_MULTIPLIER) {
				return Band.GOOD;
			}
			return ms <= budgetMs * WARN_MULTIPLIER ? Band.WARN : Band.BAD;
		}
		return ms < LEGACY_GOOD_MS ? Band.GOOD : ms < LEGACY_WARN_MS ? Band.WARN : Band.BAD;
	}

	/**
	 * Classifies a 1% or 0.1% low FPS value against {@code targetFps} ({@code <= 0} means uncapped
	 * and uses the legacy 60 / 30 FPS thresholds).
	 */
	public static Band lowFpsBand(double lowFps, int targetFps) {
		if (!Double.isFinite(lowFps) || lowFps <= 0.0) {
			return Band.BAD;
		}
		if (targetFps > 0) {
			double budgetMs = 1000.0 / targetFps;
			double lowMs = 1000.0 / lowFps;
			if (lowMs <= budgetMs * GOOD_MULTIPLIER) {
				return Band.GOOD;
			}
			return lowMs <= budgetMs * WARN_MULTIPLIER ? Band.WARN : Band.BAD;
		}
		return lowFps >= LEGACY_LOW_GOOD_FPS ? Band.GOOD : lowFps >= LEGACY_LOW_WARN_FPS ? Band.WARN : Band.BAD;
	}

	/** Time constant (seconds) for frame-time graph peak decay: rises instantly, eases down smoothly. */
	public static final double PEAK_DECAY_TAU_SECONDS = 0.65;

	/**
	 * Peak-hold vertical scale for live frame-time graphs: scales up immediately so spikes never
	 * clip, clamps huge loading/pause hitches at {@code ceilingMs}, and decays smoothly toward
	 * {@code max(floorMs, framePeak)} so the whole trace doesn't jump when a single spike scrolls off.
	 */
	public static float heldPeakMs(float prevPeak, float framePeak, double dtSeconds, float floorMs, float ceilingMs) {
		float floor = Float.isFinite(floorMs) && floorMs > 0.0f ? floorMs : LEGACY_WARN_MS;
		float ceil = Float.isFinite(ceilingMs) && ceilingMs >= floor ? ceilingMs : Math.max(floor, 100.0f);
		float target = Float.isFinite(framePeak) ? Math.max(floor, Math.min(ceil, framePeak)) : floor;
		if (!Float.isFinite(prevPeak) || prevPeak <= 0.0f || target >= prevPeak) {
			return target;
		}
		float clampedPrev = Math.min(ceil, prevPeak);
		if (!Double.isFinite(dtSeconds) || dtSeconds <= 0.0) {
			return clampedPrev;
		}
		double alpha = 1.0 - Math.exp(-Math.min(1.0, dtSeconds) / PEAK_DECAY_TAU_SECONDS);
		float next = (float) (clampedPrev + (target - clampedPrev) * alpha);
		return Math.abs(next - target) < 0.05f ? target : next;
	}
}
