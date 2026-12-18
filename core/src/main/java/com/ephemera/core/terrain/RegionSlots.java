package com.ephemera.core.terrain;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.util.Arrays;

/**
 * Maps a baked region to its nonnegative uniform or instance slot for one draw plan.
 * The low bits of all three coordinates distinguish an 8 x 4 x 8 region window,
 * including across zero. Full keys disambiguate taller worlds and distant sections.
 */
public final class RegionSlots {
	private final long[] keys = new long[256];
	private final int[] slots = new int[256];
	private Long2IntOpenHashMap overflow;

	static int index(long key) {
		return (RegionKey.regionX(key) & 7) | ((RegionKey.regionZ(key) & 7) << 3)
			| ((RegionKey.regionY(key) & 3) << 6);
	}

	/** Returns -1 until a slot is assigned in this plan. */
	public int get(long key) {
		int i = index(key);
		if (keys[i] == key) return slots[i] - 1;
		return overflow == null ? -1 : overflow.get(key);
	}

	public void put(long key, int slot) {
		int i = index(key);
		if (slots[i] == 0 || keys[i] == key) {
			keys[i] = key;
			slots[i] = slot + 1;
			return;
		}
		if (overflow == null) {
			overflow = new Long2IntOpenHashMap();
			overflow.defaultReturnValue(-1);
		}
		overflow.put(key, slot);
	}

	public void clear() {
		Arrays.fill(slots, 0);
		if (overflow != null) overflow.clear();
	}

	/** Release any overflow storage on world unload. */
	public void reset() {
		overflow = null;
		clear();
	}
}
