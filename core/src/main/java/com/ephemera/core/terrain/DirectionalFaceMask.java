package com.ephemera.core.terrain;

/**
 * Seven-bucket directional face culling. Opaque section geometry is grouped by facing, in
 * {@code Direction} ordinal order ({@code DOWN, UP, NORTH, SOUTH, WEST, EAST}), plus
 * {@code UNASSIGNED} for everything that is not a single-sided axis-aligned quad. A bucket
 * can only contain front-facing quads when the camera is on the outward side of at least
 * one plane that a quad in that bucket lies in; otherwise back-face culling would discard
 * every quad in it anyway and the bucket need not be drawn.
 */
public final class DirectionalFaceMask {
	/** -Y */
	public static final int DOWN = 0;
	/** +Y */
	public static final int UP = 1;
	/** -Z */
	public static final int NORTH = 2;
	/** +Z */
	public static final int SOUTH = 3;
	/** -X */
	public static final int WEST = 4;
	/** +X */
	public static final int EAST = 5;
	public static final int UNASSIGNED = 6;
	public static final int FACING_COUNT = 6;
	public static final int BUCKET_COUNT = 7;
	public static final int ALL = (1 << BUCKET_COUNT) - 1;

	private DirectionalFaceMask() {}

	/**
	 * Mask from measured plane extremes (see {@link QuadBuckets#planes()}): {@code planes[b]}
	 * is the lowest plane coordinate of a positive-facing bucket and the highest of a
	 * negative-facing one, in the same frame as the camera coordinates. Empty buckets hold
	 * an infinity that never tests visible.
	 */
	public static int visibleMask(double camX, double camY, double camZ, float[] planes, double margin) {
		int mask = 1 << UNASSIGNED;
		mask |= (camY < planes[DOWN] + margin ? 1 : 0) << DOWN;
		mask |= (camY > planes[UP] - margin ? 1 : 0) << UP;
		mask |= (camZ < planes[NORTH] + margin ? 1 : 0) << NORTH;
		mask |= (camZ > planes[SOUTH] - margin ? 1 : 0) << SOUTH;
		mask |= (camX < planes[WEST] + margin ? 1 : 0) << WEST;
		mask |= (camX > planes[EAST] - margin ? 1 : 0) << EAST;
		return mask;
	}

	/** True for the buckets whose outward normal points along +X, +Y or +Z. */
	public static boolean isPositive(int bucket) {
		return bucket < FACING_COUNT && (bucket & 1) == 1;
	}

	/** Axis of a facing bucket: 0 = X, 1 = Y, 2 = Z. */
	public static int axisOf(int bucket) {
		return switch (bucket) {
			case DOWN, UP -> 1;
			case NORTH, SOUTH -> 2;
			case WEST, EAST -> 0;
			default -> -1;
		};
	}

	public static boolean contains(int mask, int bucket) {
		return (mask & (1 << bucket)) != 0;
	}
}
