package com.ephemera.core.terrain;

/** Immutable after publication. Unknown cells always go through the game's collision rules. */
public final class SectionHints {
	private long generation;
	public static final int MAY_WORK = 1, EMPTY = 2, FULL = 4;
	private final long[] work = new long[64], empty = new long[64], full = new long[64];

	public void fill(int flags) {
		java.util.Arrays.fill(work, (flags & MAY_WORK) == 0 ? 0L : -1L);
		java.util.Arrays.fill(empty, (flags & EMPTY) == 0 ? 0L : -1L);
		java.util.Arrays.fill(full, (flags & FULL) == 0 ? 0L : -1L);
	}

	public void mark(int index, int flags) {
		long bit = 1L << index;
		int word = index >>> 6;
		if ((flags & MAY_WORK) != 0) work[word] |= bit;
		if ((flags & EMPTY) != 0) empty[word] |= bit;
		if ((flags & FULL) != 0) full[word] |= bit;
	}

	public boolean needsTick(int x, int y, int z) {
		int i = (x & 15) | ((z & 15) << 4) | ((y & 15) << 8);
		return (work[i >>> 6] & (1L << i)) != 0;
	}

	public int collision(int x, int y, int z) {
		int i = x | (z << 4) | (y << 8);
		long bit = 1L << i;
		return (empty[i >>> 6] & bit) != 0 ? EMPTY : (full[i >>> 6] & bit) != 0 ? FULL : 0;
	}

	/** A section owns this token. A worker only holds the token and its captured revision. */
	public static final class Slot {
		private volatile long revision;
		private volatile SectionHints value;

		public long revision() { return revision; }
		public SectionHints get(long currentGeneration) {
			SectionHints result = value;
			return result != null && result.generation == currentGeneration ? result : null;
		}
		public synchronized void invalidate() {
			revision++;
			value = null;
		}
		public synchronized boolean publish(long expected, long generation, SectionHints hints) {
			if (expected != revision || (value != null && value.generation > generation)) return false;
			hints.generation = generation;
			value = hints;
			return true;
		}
	}
}
