package com.ephemera.core.gui;

import java.util.Arrays;

/**
 * Append-only set of integer rectangles stored as a flat {@code int[]}
 * ({@code left, top, right, bottom} per entry) with a running union box.
 * <p>
 * {@link #intersectsAny} answers "does any stored rectangle strictly overlap the query" with the
 * exact predicate of vanilla {@code ScreenRectangle.intersects}
 * ({@code left < otherRight && right > otherLeft && top < otherBottom && bottom > otherTop}),
 * where {@code right}/{@code bottom} are {@code x + width}/{@code y + height} computed in int math.
 * A query that misses the union box cannot hit any member, so most layered-GUI queries are O(1)
 * and the rest are a tight primitive loop. No allocation happens per query. With a single member the
 * union box <em>is</em> that member, so a query that passes the box test is already an exact hit.
 * {@link #clear()} keeps the backing array, so an index can be reused across frames.
 */
public final class GuiBoundsIndex {
	private static final int STRIDE = 4;
	private static final int BLOCK_SHIFT = 3;
	private static final int BLOCK_SIZE = 1 << BLOCK_SHIFT;
	private static final int BLOCK_MASK = BLOCK_SIZE - 1;
	private static final int TILE_SHIFT = 4; // 16x16 GUI-pixel tiles -> 256x256 px direct coverage
	private static final int[] EMPTY = new int[0];
	/**
	 * Broadcast multipliers mapping a 4-bit row nibble to 16-bit lane selectors inside a 64-bit
	 * occupancy word; multiplying by a 16-bit {@code colMask} replicates {@code colMask} into all
	 * active rows in one instruction without loops or switches.
	 */
	private static final long[] NIBBLE_BROADCAST = {
		0x0000_0000_0000_0000L, 0x0000_0000_0000_0001L, 0x0000_0000_0001_0000L, 0x0000_0000_0001_0001L,
		0x0000_0001_0000_0000L, 0x0000_0001_0000_0001L, 0x0000_0001_0001_0000L, 0x0000_0001_0001_0001L,
		0x0001_0000_0000_0000L, 0x0001_0000_0000_0001L, 0x0001_0000_0001_0000L, 0x0001_0000_0001_0001L,
		0x0001_0001_0000_0000L, 0x0001_0001_0000_0001L, 0x0001_0001_0001_0000L, 0x0001_0001_0001_0001L
	};

	private int[] rects = EMPTY;
	/** Per-block-of-8 union bounds {@code [minL, minT, maxR, maxB]}; lazily allocated only when {@code size > 8}. */
	private int[] blockBounds = EMPTY;
	private final int initialCapacity;
	private int size;
	private int unionLeft;
	private int unionTop;
	private int unionRight;
	private int unionBottom;
	// Lazy 16x16 toroidal tile occupancy mask (256 bits in 4 inline longs, zero allocation), populated
	// when size > BLOCK_SIZE. Coordinates wrap modulo 16 tiles (256 GUI px) instead of clamping, so
	// elements anywhere on a 1440p/4K screen (e.g. centered chest/inventory grids alongside top-left
	// HUD elements) never pile up in edge bins and disjoint 16x16 slots reject in O(1).
	private long occ0;
	private long occ1;
	private long occ2;
	private long occ3;
	// MRU last-hit rectangle (cleared on clear()): turns repeated queries overlapping a large
	// background panel (stored at index 0 while scanning backwards from lastBlock) into 4 int compares.
	private boolean hasLastHit;
	private int hitLeft;
	private int hitTop;
	private int hitRight;
	private int hitBottom;

	public GuiBoundsIndex() {
		this(16);
	}

	public GuiBoundsIndex(int initialCapacity) {
		this.initialCapacity = Math.max(4, initialCapacity);
	}

	public int size() {
		return size;
	}

	public void clear() {
		size = 0;
		hasLastHit = false;
	}

	/** Capacity of the internal rectangle backing array, in number of rectangles. */
	public int backingRectCapacity() {
		return rects.length / STRIDE;
	}

	public void add(int left, int top, int right, int bottom) {
		int index = this.size;
		if (index == 0) {
			// Single-rect lists never read rects[] (union box IS that single rect), avoiding array allocation completely.
			unionLeft = left;
			unionTop = top;
			unionRight = right;
			unionBottom = bottom;
			size = 1;
			return;
		}
		if (index == 1) {
			if (rects.length < 2 * STRIDE) {
				rects = new int[initialCapacity * STRIDE];
			}
			rects[0] = unionLeft;
			rects[1] = unionTop;
			rects[2] = unionRight;
			rects[3] = unionBottom;
		}
		int offset = index * STRIDE;
		if (offset == rects.length) {
			rects = Arrays.copyOf(rects, rects.length * 2);
		}
		rects[offset] = left;
		rects[offset + 1] = top;
		rects[offset + 2] = right;
		rects[offset + 3] = bottom;
		if (index >= BLOCK_SIZE) {
			updateBlockBounds(index, left, top, right, bottom);
		}
		if (left < unionLeft) unionLeft = left;
		if (top < unionTop) unionTop = top;
		if (right > unionRight) unionRight = right;
		if (bottom > unionBottom) unionBottom = bottom;
		size = index + 1;
	}

	private void updateBlockBounds(int index, int left, int top, int right, int bottom) {
		if (index == BLOCK_SIZE) {
			// First entry past block 0: lazily populate block 0 from rects[0..31], seed block 1,
			// and initialize the 16x16 tile occupancy bitmask anchored at block 0's minimum corner.
			if (blockBounds.length < 2 * STRIDE) {
				blockBounds = new int[4 * STRIDE];
			}
			int[] rects = this.rects;
			int b0l = rects[0];
			int b0t = rects[1];
			int b0r = rects[2];
			int b0b = rects[3];
			for (int i = STRIDE; i < BLOCK_SIZE * STRIDE; i += STRIDE) {
				if (rects[i] < b0l) b0l = rects[i];
				if (rects[i + 1] < b0t) b0t = rects[i + 1];
				if (rects[i + 2] > b0r) b0r = rects[i + 2];
				if (rects[i + 3] > b0b) b0b = rects[i + 3];
			}
			blockBounds[0] = b0l;
			blockBounds[1] = b0t;
			blockBounds[2] = b0r;
			blockBounds[3] = b0b;
			blockBounds[STRIDE] = left;
			blockBounds[STRIDE + 1] = top;
			blockBounds[STRIDE + 2] = right;
			blockBounds[STRIDE + 3] = bottom;
			occ0 = 0L;
			occ1 = 0L;
			occ2 = 0L;
			occ3 = 0L;
			for (int i = 0; i < BLOCK_SIZE * STRIDE; i += STRIDE) {
				markOccupancy(rects[i], rects[i + 1], rects[i + 2], rects[i + 3]);
			}
			markOccupancy(left, top, right, bottom);
			return;
		}
		markOccupancy(left, top, right, bottom);
		int blockOffset = (index >>> BLOCK_SHIFT) * STRIDE;
		if ((index & BLOCK_MASK) == 0) {
			if (blockOffset >= blockBounds.length) {
				blockBounds = Arrays.copyOf(blockBounds, Math.max(blockOffset + STRIDE, blockBounds.length * 2));
			}
			blockBounds[blockOffset] = left;
			blockBounds[blockOffset + 1] = top;
			blockBounds[blockOffset + 2] = right;
			blockBounds[blockOffset + 3] = bottom;
		} else {
			if (left < blockBounds[blockOffset]) blockBounds[blockOffset] = left;
			if (top < blockBounds[blockOffset + 1]) blockBounds[blockOffset + 1] = top;
			if (right > blockBounds[blockOffset + 2]) blockBounds[blockOffset + 2] = right;
			if (bottom > blockBounds[blockOffset + 3]) blockBounds[blockOffset + 3] = bottom;
		}
	}

	private static int toroidalMask16(int start, int endExclusive) {
		int t0 = start >> TILE_SHIFT;
		int t1 = (endExclusive - 1) >> TILE_SHIFT;
		long span = (long) t1 - (long) t0;
		if (span >= 15L) {
			return 0xFFFF;
		}
		int c0 = t0 & 15;
		int bits = ((1 << ((int) span + 1)) - 1) << c0;
		return (bits | (bits >>> 16)) & 0xFFFF;
	}

	private void markOccupancy(int left, int top, int right, int bottom) {
		if (left >= right || top >= bottom) {
			// Degenerate/inverted rect: conservatively mark all bins occupied so exact scan always runs.
			occ0 = -1L;
			occ1 = -1L;
			occ2 = -1L;
			occ3 = -1L;
			return;
		}
		long colMask = toroidalMask16(left, right);
		int rowMask = toroidalMask16(top, bottom);
		long[] broadcast = NIBBLE_BROADCAST;
		occ0 |= broadcast[rowMask & 15] * colMask;
		occ1 |= broadcast[(rowMask >>> 4) & 15] * colMask;
		occ2 |= broadcast[(rowMask >>> 8) & 15] * colMask;
		occ3 |= broadcast[rowMask >>> 12] * colMask;
	}

	private boolean occupancyMayIntersect(int left, int top, int right, int bottom) {
		if (left >= right || top >= bottom) {
			return true;
		}
		long colMask = toroidalMask16(left, right);
		int rowMask = toroidalMask16(top, bottom);
		long[] broadcast = NIBBLE_BROADCAST;
		return ((occ0 & (broadcast[rowMask & 15] * colMask))
			| (occ1 & (broadcast[(rowMask >>> 4) & 15] * colMask))
			| (occ2 & (broadcast[(rowMask >>> 8) & 15] * colMask))
			| (occ3 & (broadcast[rowMask >>> 12] * colMask))) != 0L;
	}

	public boolean intersectsAny(int left, int top, int right, int bottom) {
		int size = this.size;
		if (size == 0
			|| unionLeft >= right || unionRight <= left
			|| unionTop >= bottom || unionBottom <= top) {
			return false;
		}
		if (size == 1) {
			return true;
		}
		if (hasLastHit && hitLeft < right && hitRight > left && hitTop < bottom && hitBottom > top) {
			return true;
		}
		int[] rects = this.rects;
		if (size <= BLOCK_SIZE) {
			for (int i = (size - 1) * STRIDE; i >= 0; i -= STRIDE) {
				int rl = rects[i], rt = rects[i + 1], rr = rects[i + 2], rb = rects[i + 3];
				if (rl < right && rr > left && rt < bottom && rb > top) {
					hasLastHit = true;
					hitLeft = rl;
					hitTop = rt;
					hitRight = rr;
					hitBottom = rb;
					return true;
				}
			}
			return false;
		}
		if (!occupancyMayIntersect(left, top, right, bottom)) {
			return false;
		}
		int[] blocks = this.blockBounds;
		int lastBlock = (size - 1) >>> BLOCK_SHIFT;
		int endRect = size * STRIDE;
		for (int b = lastBlock; b >= 0; b--) {
			int bo = b * STRIDE;
			int startRect = (b << BLOCK_SHIFT) * STRIDE;
			if (blocks[bo] < right && blocks[bo + 2] > left && blocks[bo + 1] < bottom && blocks[bo + 3] > top) {
				for (int i = endRect - STRIDE; i >= startRect; i -= STRIDE) {
					int rl = rects[i], rt = rects[i + 1], rr = rects[i + 2], rb = rects[i + 3];
					if (rl < right && rr > left && rt < bottom && rb > top) {
						hasLastHit = true;
						hitLeft = rl;
						hitTop = rt;
						hitRight = rr;
						hitBottom = rb;
						return true;
					}
				}
			}
			endRect = startRect;
		}
		return false;
	}
}
