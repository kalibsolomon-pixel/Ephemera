package com.ephemera.render.pacing;

/**
 * Duck bridge on {@code DeltaTracker.Timer} exposing the monotonic nanosecond timestamp of the
 * last sub-millisecond {@code advanceGameTime} call for nanosecond-accurate tick prediction.
 */
public interface SubMsDeltaTrackerBridge {
	/** Monotonic {@code System.nanoTime()} timestamp of the last game-time advance, or 0 if uninitialized. */
	long ephemera$lastGameNs();
}
