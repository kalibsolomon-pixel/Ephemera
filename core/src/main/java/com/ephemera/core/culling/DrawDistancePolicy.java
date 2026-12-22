package com.ephemera.core.culling;

/** Decides whether something is too far away to draw. */
public final class DrawDistancePolicy {
	public static final int MIN = 8;
	public static final int MAX = 128;

	private DrawDistancePolicy() {}

	/** Distances grow with the size of the object, so a statue does not vanish like a dropped item. */
	public static boolean hides(double distanceSq, int limit, float size) {
		double reach = limit * Math.max(1.0, size);
		// NaN sizes and positions keep the object visible.
		return distanceSq > reach * reach;
	}

	public static int clamp(int blocks) {
		return Math.max(MIN, Math.min(MAX, blocks));
	}
}
