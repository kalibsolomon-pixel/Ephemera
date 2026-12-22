package com.ephemera.core.gui;

/**
 * Decides how long the recorded output of one HUD layer may stand in for a fresh extraction.
 * Vanilla's sidebar, chat and tab list only change on client ticks and packets, so a recording
 * lasts until the next tick or {@link #REFRESH_NS}, whichever comes first.
 * <p>
 * Another mod may animate a layer every frame. Two refreshes in a row that differ from the
 * recording they replace, without a tick in between, pause replay for that layer. Each further
 * pause doubles, so an animated layer spends almost all its time on the untouched path.
 */
public final class HudReplayPolicy {
	public static final long REFRESH_NS = 10_000_000L;
	static final long FIRST_PAUSE_NS = 1_000_000_000L;
	static final long MAX_PAUSE_NS = 32_000_000_000L;
	static final int CHANGES_TO_PAUSE = 2;
	static final int STEADY_TO_FORGIVE = 100;

	private boolean held;
	private long recordedNs;
	private long recordedTick;
	private int changes;
	private int steady;
	private long seenNs;
	private boolean paused;
	private long pausedNs;
	private long pauseNs = FIRST_PAUSE_NS;

	/** True while the layer must be extracted without recording it. */
	public boolean paused(long now) {
		if (paused && now - pausedNs >= pauseNs) {
			paused = false;
			pauseNs = Math.min(pauseNs * 2, MAX_PAUSE_NS);
		}
		return paused;
	}

	/**
	 * Call once per frame. False when frames are so far apart that a recording made now would
	 * expire before the next one.
	 */
	public boolean worthRecording(long now) {
		long gap = now - seenNs;
		seenNs = now;
		return gap < REFRESH_NS;
	}

	public boolean mayReplay(long now, long tick) {
		return held && tick == recordedTick && now - recordedNs < REFRESH_NS;
	}

	/** @param unchanged whether this extraction equals the recording it replaces */
	public void recorded(long now, long tick, boolean unchanged) {
		if (held && tick == recordedTick) {
			if (unchanged) {
				changes = 0;
				if (++steady >= STEADY_TO_FORGIVE) pauseNs = FIRST_PAUSE_NS;
			} else {
				steady = 0;
				if (++changes >= CHANGES_TO_PAUSE) {
					pause(now);
					return;
				}
			}
		} else {
			changes = 0;
		}
		held = true;
		recordedNs = now;
		recordedTick = tick;
	}

	/** The layer holds content that cannot be replayed at all. */
	public void pause(long now) {
		discard();
		paused = true;
		pausedNs = now;
	}

	/** Forgets everything, for a different world, server or objective. */
	public void reset() {
		discard();
		paused = false;
		pauseNs = FIRST_PAUSE_NS;
	}

	/** Drops the recording. The next extraction starts over without being compared. */
	public void discard() {
		held = false;
		changes = 0;
		steady = 0;
	}
}
