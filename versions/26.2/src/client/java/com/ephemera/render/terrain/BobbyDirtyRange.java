package com.ephemera.render.terrain;

public final class BobbyDirtyRange {
	private BobbyDirtyRange() {}

	/** Ascending 3x3x3 neighborhoods overlap on the lower two planes after the first call. */
	public static int firstY(int minSectionY, int y) {
		return y == minSectionY ? y - 1 : y + 1;
	}
}
