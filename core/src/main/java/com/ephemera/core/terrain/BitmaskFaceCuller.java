package com.ephemera.core.terrain;

/**
 * Flat 18x18x18 occlusion bitmask covering one 16x16x16 section plus a one-block
 * border on every side. Each cell stores a 6-bit mask of which of its faces are
 * fully occluding. A section compiler can supply masks on demand in contiguous
 * X rows. A buried test only needs its own row and four adjacent rows.
 *
 * <p>Direction indices follow the common voxel convention used by the client
 * engine: 0=-Y, 1=+Y, 2=-Z, 3=+Z, 4=-X, 5=+X. The opposite of direction {@code d}
 * is {@code d ^ 1}.
 */
public final class BitmaskFaceCuller {
	public static final int SIZE = 18;
	public static final int AREA = SIZE * SIZE;
	public static final int VOLUME = AREA * SIZE;
	public static final int ALL_FACES = 0x3F;

	public static final int DOWN = 0;
	public static final int UP = 1;
	public static final int NORTH = 2;
	public static final int SOUTH = 3;
	public static final int WEST = 4;
	public static final int EAST = 5;

	/** Index delta for a step in each direction, matching {@link #index}. */
	private static final int[] STEP = {-AREA, AREA, -SIZE, SIZE, -1, 1};

	private final byte[] faceMasks = new byte[VOLUME];
	private int occludingCells;
	private final boolean[] loadedRows = new boolean[AREA];
	private int lastRow = -1;

	@FunctionalInterface
	public interface MaskSource {
		int faceMask(int x, int y, int z);
		default int uniformRowMask(int y, int z) { return -1; }
	}

	/** Resets every cell to "occludes nothing". */
	public void clear() {
		java.util.Arrays.fill(loadedRows, false);
		lastRow = -1;
		if (occludingCells == 0) {
			return;
		}
		java.util.Arrays.fill(faceMasks, (byte) 0);
		occludingCells = 0;
	}

	/** Whether any cell has been marked as occluding since the last {@link #clear()}. */
	public boolean isEmpty() {
		return occludingCells == 0;
	}

	/**
	 * Flat index of a section-local coordinate. Valid inputs are -1..16 on each axis
	 * (the section plus its one-block border).
	 */
	public static int index(int x, int y, int z) {
		return ((y + 1) * SIZE + (z + 1)) * SIZE + (x + 1);
	}

	/**
	 * Records which faces of the cell at section-local {@code (x, y, z)} fully occlude
	 * their neighbour. {@code faceMask} bit {@code d} means the face pointing in
	 * direction {@code d} is a full, opaque square.
	 */
	public void set(int x, int y, int z, int faceMask) {
		setIndex(index(x, y, z), faceMask);
	}

	public void setIndex(int idx, int faceMask) {
		int mask = faceMask & ALL_FACES;
		int previous = faceMasks[idx];
		if (previous == mask) {
			return;
		}
		faceMasks[idx] = (byte) mask;
		if (previous == 0) {
			occludingCells++;
		} else if (mask == 0) {
			occludingCells--;
		}
	}

	public int faceMask(int x, int y, int z) {
		return faceMasks[index(x, y, z)];
	}

	/**
	 * Returns the 6-bit mask of directions in which the neighbour of the section-local
	 * cell {@code (x, y, z)} presents a fully occluding face toward it. Valid inputs are
	 * 0..15 on each axis.
	 */
	public int occludedFaces(int x, int y, int z) {
		int idx = index(x, y, z);
		int result = 0;
		for (int d = 0; d < 6; d++) {
			int neighbourMask = faceMasks[idx + STEP[d]];
			// The neighbour must occlude with its face pointing back at us (opposite direction).
			result |= ((neighbourMask >>> (d ^ 1)) & 1) << d;
		}
		return result;
	}

	/**
	 * True when every face of the section-local cell {@code (x, y, z)} would be culled by
	 * its neighbours. Valid inputs are 0..15 on each axis.
	 */
	public boolean isBuried(int x, int y, int z) {
		int idx = index(x, y, z);
		// Each neighbour contributes a different bit. Test the six opposing faces
		// directly, including partial shapes, without a second full-cell bitset.
		return ((faceMasks[idx - AREA] & (1 << UP)) | (faceMasks[idx + AREA] & (1 << DOWN))
			| (faceMasks[idx - SIZE] & (1 << SOUTH)) | (faceMasks[idx + SIZE] & (1 << NORTH))
			| (faceMasks[idx - 1] & (1 << EAST)) | (faceMasks[idx + 1] & (1 << WEST))) == ALL_FACES;
	}

	/** Use one immutable source between clears. Coordinates are section-local. */
	public boolean isBuried(int x, int y, int z, MaskSource source) {
		int row = (y + 1) * SIZE + z + 1;
		if (row != lastRow) {
			loadRow(row, y, z, source);
			loadRow(row - SIZE, y - 1, z, source);
			loadRow(row + SIZE, y + 1, z, source);
			loadRow(row - 1, y, z - 1, source);
			loadRow(row + 1, y, z + 1, source);
			lastRow = row;
		}
		return isBuried(x, y, z);
	}

	private void loadRow(int row, int y, int z, MaskSource source) {
		if (loadedRows[row]) return;
		// Border rows only supply Y/Z neighbours. Their X endpoints are never queried.
		int edge = ((y | z) >>> 4) == 0 ? 1 : 0;
		int base = row * SIZE + 1;
		int uniform = source.uniformRowMask(y, z);
		if (uniform >= 0) {
			if (uniform != 0) {
				for (int x = 0; x < 16; x++) setIndex(base + x, uniform);
			}
			if (edge != 0) {
				setIndex(base - 1, source.faceMask(-1, y, z));
				setIndex(base + 16, source.faceMask(16, y, z));
			}
			loadedRows[row] = true;
			return;
		}
		for (int x = -edge; x < 16 + edge; x++) {
			int mask = source.faceMask(x, y, z);
			if (mask != 0) setIndex(base + x, mask);
		}
		loadedRows[row] = true;
	}
}
