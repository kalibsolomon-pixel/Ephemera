package com.ephemera.render.pacing;

/**
 * Duck bridge on {@code DeltaTracker.Timer} exposing the monotonic nanosecond timestamp of the
 * last sub-millisecond {@code advanceGameTime} call and phase-locked {@code partialTick}
 * advancement for pre-camera input re-polling.
 */
public interface SubMsDeltaTrackerBridge {
	/** Monotonic {@code System.nanoTime()} timestamp of the last game-time advance, or 0 if uninitialized. */
	long ephemera$lastGameNs();

	/**
	 * Advances {@code deltaTickResidual} ({@code partialTick}) to the current monotonic nanosecond
	 * (clamped strictly below 1.0) so camera rotation and entity interpolation stay phase-locked
	 * whenever OS mouse input is re-polled after a 20 Hz game tick.
	 */
	void ephemera$syncPartialTickNow();
}
