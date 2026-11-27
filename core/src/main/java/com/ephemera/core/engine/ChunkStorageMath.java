package com.ephemera.core.engine;

/**
 * Division-free cyclic ring-buffer coordinate math for {@code ClientChunkCache$Storage},
 * where {@code viewRange == 2 * chunkRadius + 1} and {@code |coord - center| <= chunkRadius}.
 */
public final class ChunkStorageMath {
	private ChunkStorageMath() {}

	/** Packs {@code (center, floorMod(center, range))} into one tear-free 64-bit value. */
	public static long packCenterMod(int center, int range) {
		int mod = Math.floorMod(center, range);
		return ((long) center << 32) | (mod & 0xFFFFFFFFL);
	}

	/**
	 * Computes {@code Math.floorMod(center + delta, range)} without division when
	 * {@code centerMod == Math.floorMod(center, range)} and {@code -range < delta < range}.
	 */
	public static int wrapDelta(int centerMod, int delta, int range) {
		int m = centerMod + delta;
		if (m < 0) {
			m += range;
		} else if (m >= range) {
			m -= range;
		}
		return m;
	}
}
