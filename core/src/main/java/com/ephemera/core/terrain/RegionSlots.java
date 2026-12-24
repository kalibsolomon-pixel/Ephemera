package com.ephemera.core.terrain;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.util.Arrays;

/**
 * Maps a baked region to its nonnegative uniform or instance slot for one draw plan.
 * The low bits of all three coordinates distinguish a 16 x 4 x 16 region window (1,024 slots),
 * including across zero. Full keys disambiguate taller worlds and distant sections.
 */
public final class RegionSlots {
	private static final int TABLE_SIZE = 1024;
	private final long[] keys = new long[TABLE_SIZE];
	private final int[] slots = new int[TABLE_SIZE];
	private final int[] epochs = new int[TABLE_SIZE];
	private int epoch = 1;
	private Long2IntOpenHashMap overflow;

	static int index(long key) {
		return (RegionKey.regionX(key) & 15) | ((RegionKey.regionZ(key) & 15) << 4)
			| ((RegionKey.regionY(key) & 3) << 8);
	}

	/** Returns -1 until a slot is assigned in this plan. */
	public int get(long key) {
		int i = index(key);
		if (epochs[i] == epoch && keys[i] == key) return slots[i];
		return overflow == null || overflow.isEmpty() ? -1 : overflow.get(key);
	}

	public void put(long key, int slot) {
		int i = index(key);
		if (epochs[i] != epoch || keys[i] == key) {
			epochs[i] = epoch;
			keys[i] = key;
			slots[i] = slot;
			return;
		}
		if (overflow == null) {
			overflow = new Long2IntOpenHashMap();
			overflow.defaultReturnValue(-1);
		}
		overflow.put(key, slot);
	}

	public void clear() {
		if (++epoch == 0) {
			Arrays.fill(epochs, 0);
			epoch = 1;
		}
		if (overflow != null && !overflow.isEmpty()) overflow.clear();
	}

	/** Release any overflow storage on world unload. */
	public void reset() {
		overflow = null;
		clear();
	}
}
