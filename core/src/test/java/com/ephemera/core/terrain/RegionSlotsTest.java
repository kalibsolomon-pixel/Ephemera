package com.ephemera.core.terrain;

import java.util.HashMap;
import java.util.Random;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class RegionSlotsTest {
	@Test
	void nearbyRegionsOnAllThreeAxesUseDistinctSlots() {
		boolean[] used = new boolean[1024];
		for (int x = -8; x < 8; x++) {
			for (int y = -1; y < 3; y++) {
				for (int z = -8; z < 8; z++) {
					int index = RegionSlots.index(RegionKey.pack(x, y, z));
					assertFalse(used[index], "overlap at region " + x + ", " + y + ", " + z);
					used[index] = true;
				}
			}
		}
	}

	@Test
	void collidingRegionsKeepTheirOwnSlotIncludingZeroAndNegativeCoordinates() {
		RegionSlots slots = new RegionSlots();
		long[] keys = {0L, RegionKey.pack(-16, 0, 0), RegionKey.pack(0, -4, 0),
			RegionKey.pack(0, 0, 16), Long.MIN_VALUE, Long.MAX_VALUE, -1L};
		for (int i = 0; i < keys.length; i++) {
			assertEquals(-1, slots.get(keys[i]));
			slots.put(keys[i], i);
		}
		for (int i = 0; i < keys.length; i++) assertEquals(i, slots.get(keys[i]));
		slots.clear();
		for (long key : keys) assertEquals(-1, slots.get(key));
		slots.put(keys[2], 0);
		assertEquals(-1, slots.get(0L));
		assertEquals(0, slots.get(keys[2]));
		slots.reset();
		for (long key : keys) assertEquals(-1, slots.get(key));
	}

	@Test
	void repeatedCameraMovesAndTallWorldsMatchFullKeyLookup() {
		RegionSlots slots = new RegionSlots();
		Random random = new Random(262);
		for (int frame = 0; frame < 100; frame++) {
			var expected = new HashMap<Long, Integer>();
			slots.clear();
			for (int i = 0; i < 2000; i++) {
				long key = RegionKey.pack(frame / 4 + random.nextInt(9), random.nextInt(16) - 8,
					frame / 7 - random.nextInt(9));
				assertEquals(expected.getOrDefault(key, -1).intValue(), slots.get(key));
				if (random.nextBoolean()) {
					slots.put(key, i);
					expected.put(key, i);
				}
			}
			expected.forEach((key, slot) -> assertEquals(slot.intValue(), slots.get(key)));
		}
	}
}
