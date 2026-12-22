package com.ephemera.core.gui;

/**
 * Decides when the HUD must be laid out again. A frame that finishes inside the same display refresh
 * as the previous one can show the previous HUD: the screen has no chance to show a newer one.
 *
 * <p>Below about twice the refresh rate this never holds back a frame, so slow machines keep a fresh
 * HUD in every frame. Hits, health, chat and the attack indicator change in game ticks, so every tick
 * gets a new layout at once. The tick frame itself is already the longest one, so it hands that layout
 * to the next frame, unless that is more than a quarter of a refresh away. Render thread only.
 */
public final class HudPacePolicy {
	/** Unknown and low refresh rates still get this many layouts per second. */
	public static final int MIN_HZ = 120;
	private static final int MAX_HZ = 1000;

	private long intervalNs = 1_000_000_000L / MIN_HZ;
	private long builtNs;
	private long lastFrameNs;
	private long lastFrameLengthNs;
	private boolean built;
	private boolean tickPending;

	public void refreshRate(int hz) {
		intervalNs = 1_000_000_000L / Math.clamp(hz, MIN_HZ, MAX_HZ);
	}

	public long intervalNs() {
		return intervalNs;
	}

	/** True when this frame may show the previous layout. Call once per frame. */
	public boolean canReuse(long nowNs, boolean tickFrame) {
		long frameNs = Math.max(0L, nowNs - lastFrameNs);
		lastFrameNs = nowNs;
		long previousNs = lastFrameLengthNs;
		lastFrameLengthNs = frameNs;
		if (!built) {
			return false;
		}
		long age = nowNs - builtNs;
		if (tickFrame) {
			tickPending = true;
			// This frame already contains the tick, so the one before tells how long the next will be.
			return age >= 0L && age < intervalNs + intervalNs / 2 && previousNs < intervalNs / 4;
		}
		if (tickPending) {
			return false;
		}
		// Round to the nearest frame, so the average layout rate is the refresh rate.
		return age >= 0L && age + frameNs / 2 < intervalNs;
	}

	public void built(long nowNs) {
		built = true;
		tickPending = false;
		builtNs = nowNs;
	}

	public void invalidate() {
		built = false;
	}
}
