package com.ephemera.core.worldgen;

import java.util.BitSet;

/**
 * Bounded, re-entrancy-safe per-thread scratch storage for {@code OreFeature.doPlace}.
 *
 * <p>Eliminates per-vein {@code double[size * 4]} and {@code BitSet} allocations on worldgen
 * worker threads while falling back to fresh allocations for nested/re-entrant calls or oversized
 * modded veins.
 */
public final class OreFeatureScratch {
	public static final int MAX_POOLED_SIZE = 256;
	public static final int MAX_POOLED_BITS = 65_536;

	private static final ThreadLocal<OreFeatureScratch> LOCAL = ThreadLocal.withInitial(OreFeatureScratch::new);

	private boolean inUse;
	private double[] coords;
	private BitSet visited;

	OreFeatureScratch() {}

	/**
	 * Attempts to lease this thread's scratch instance. Returns {@code null} if a nested
	 * re-entrant call already holds the lease (caller must allocate locally).
	 */
	public static OreFeatureScratch tryLease() {
		OreFeatureScratch s = LOCAL.get();
		if (s.inUse) {
			return null;
		}
		s.inUse = true;
		return s;
	}

	/** Returns a reusable {@code double[]} of length {@code >= size * 4} when within bounds. */
	public double[] acquireCoords(int size) {
		int needed = size * 4;
		if (size < 0 || size > MAX_POOLED_SIZE) {
			return new double[needed];
		}
		double[] buf = this.coords;
		if (buf == null || buf.length < needed) {
			buf = new double[Math.max(needed, 64)];
			this.coords = buf;
		}
		return buf;
	}

	/**
	 * Checks whether {@code sizeXZ * sizeY * sizeXZ} is non-negative and within
	 * {@link #MAX_POOLED_BITS} without any intermediate {@code int} or {@code long} overflow.
	 */
	public static boolean fitsPooledBitSet(int sizeXZ, int sizeY) {
		if (sizeXZ < 0 || sizeY < 0 || sizeXZ > MAX_POOLED_BITS || sizeY > MAX_POOLED_BITS) {
			return false;
		}
		long xz2 = (long) sizeXZ * (long) sizeXZ;
		return xz2 <= MAX_POOLED_BITS && xz2 * (long) sizeY <= MAX_POOLED_BITS;
	}

	/**
	 * Returns a cleared reusable {@link BitSet} when {@code sizeXZ * sizeY * sizeXZ} fits within
	 * {@link #MAX_POOLED_BITS} without overflow; otherwise allocates {@code new BitSet(sizeXZ * sizeY * sizeXZ)}
	 * identically to vanilla (preserving vanilla's negative-size exception behavior).
	 */
	public BitSet acquireBitSet(int sizeXZ, int sizeY) {
		if (!fitsPooledBitSet(sizeXZ, sizeY)) {
			return new BitSet(sizeXZ * sizeY * sizeXZ);
		}
		int totalBits = sizeXZ * sizeY * sizeXZ;
		BitSet bs = this.visited;
		if (bs == null) {
			bs = new BitSet(Math.max(totalBits, 256));
			this.visited = bs;
		} else {
			bs.clear();
		}
		return bs;
	}

	/** Releases the lease and clears/bounds retained bitset storage. */
	public void release() {
		BitSet bs = this.visited;
		if (bs != null) {
			int capBits = bs.size();
			if (capBits < 0 || capBits > MAX_POOLED_BITS || bs.length() > MAX_POOLED_BITS) {
				// Out-of-range modded coordinates grew the BitSet past our cap (or wrapped size()); discard it.
				this.visited = null;
			} else {
				bs.clear();
			}
		}
		this.inUse = false;
	}

	/** Visible for testing: returns whether this thread's scratch is currently leased. */
	boolean isInUse() {
		return this.inUse;
	}

	/** Visible for testing: returns the retained BitSet capacity in bits (0 if none). */
	int retainedBitSetSize() {
		return this.visited == null ? 0 : this.visited.size();
	}
}
