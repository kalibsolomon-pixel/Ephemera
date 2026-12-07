package com.ephemera.render.pacing;

/**
 * Duck bridge on {@code DeltaTracker.Timer} exposing the monotonic nanosecond timestamp of the
 * last sub-millisecond {@code advanceGameTime} call and effective MSPT for nanosecond-accurate
 * tick prediction (even under {@code /tick rate} or server tick warp).
 */
public interface SubMsDeltaTrackerBridge {
	/** Monotonic {@code System.nanoTime()} timestamp of the last game-time advance, or 0 if uninitialized. */
	long ephemera$lastGameNs();

	/** Effective milliseconds per tick from {@code targetMsptProvider.apply(msPerTick)}. */
	float ephemera$effectiveMspt();
}
