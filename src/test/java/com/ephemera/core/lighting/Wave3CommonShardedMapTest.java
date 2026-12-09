package com.ephemera.core.lighting;

import com.ephemera.core.lighting.ShardedCowLongObjectMap;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class Wave3CommonShardedMapTest {
	/** SectionPos-style key with chunk column {@code col} in bits 20..63 (all map to one shard). */
	private static long key(long col, int y) {
		return (col << 20) | (y & 0xFFFFFL);
	}

	private static long[] shardKeysArray(ShardedCowLongObjectMap<?> map, long sampleKey) throws Exception {
		Field shardsField = ShardedCowLongObjectMap.class.getDeclaredField("shards");
		shardsField.setAccessible(true);
		Object[] shards = (Object[]) shardsField.get(map);
		Object shard = null;
		for (Object s : shards) {
			if (s != null) {
				shard = s;
			}
		}
		if (shard == null) {
			return null;
		}
		// Confirm the sampled key really lives in the non-null shard we found.
		Field keysField = shard.getClass().getDeclaredField("keys");
		keysField.setAccessible(true);
		long[] keys = (long[]) keysField.get(shard);
		boolean present = false;
		for (long k : keys) {
			if (k == sampleKey) {
				present = true;
				break;
			}
		}
		assertTrue(present, "sampled key missing from the only non-null shard");
		return keys;
	}

	@Test
	void putGetRemoveAcrossColumns() {
		ShardedCowLongObjectMap<String> map = new ShardedCowLongObjectMap<>();
		assertTrue(map.isEmpty());
		assertEquals(0, map.size());

		map.put(key(3, 1), "a");
		map.put(key(3, 2), "b");
		map.put(key(7, 1), "c");
		assertEquals(3, map.size());
		assertFalse(map.isEmpty());

		assertEquals("a", map.get(key(3, 1)));
		assertEquals("b", map.get(key(3, 2)));
		assertEquals("c", map.get(key(7, 1)));
		assertTrue(map.containsKey(key(7, 1)));
		assertNull(map.get(key(9, 1)));
		assertFalse(map.containsKey(key(9, 1)));

		assertEquals("b", map.put(key(3, 2), "b2"));
		assertEquals("b2", map.get(key(3, 2)));
		assertEquals("a", map.remove(key(3, 1)));
		assertNull(map.remove(key(3, 1)));
		assertNull(map.remove(key(99, 5)));
		assertEquals(2, map.size());
		assertEquals("b2", map.get(key(3, 2)));
		assertEquals("c", map.get(key(7, 1)));
	}

	@Test
	void zeroKeyRoundTrips() {
		ShardedCowLongObjectMap<String> map = new ShardedCowLongObjectMap<>();
		assertNull(map.get(0L));
		assertFalse(map.containsKey(0L));
		assertNull(map.put(0L, "zero"));
		assertEquals("zero", map.get(0L));
		assertTrue(map.containsKey(0L));
		assertEquals("zero", map.put(0L, "zero2"));
		assertEquals("zero2", map.get(0L));
		assertEquals("zero2", map.remove(0L));
		assertFalse(map.containsKey(0L));
		assertNull(map.remove(0L));
		assertEquals(0, map.size());
	}

	@Test
	void snapshotIsolationAndZeroAllocRepeat() {
		ShardedCowLongObjectMap<String> map = new ShardedCowLongObjectMap<>();
		map.put(key(1, 1), "x");
		ShardedCowLongObjectMap<String> snap1 = map.snapshot();
		ShardedCowLongObjectMap<String> snap1again = map.snapshot();
		assertSame(snap1, snap1again, "consecutive snapshots without writes reuse the frozen view");

		map.put(key(1, 2), "y");
		assertEquals("x", snap1.get(key(1, 1)));
		assertNull(snap1.get(key(1, 2)));
		assertEquals(1, snap1.size());
		assertEquals("y", map.get(key(1, 2)));

		assertEquals("x", map.remove(key(1, 1)));
		assertEquals("x", snap1.get(key(1, 1)), "snapshot keeps removed entries");
		assertNull(map.get(key(1, 1)));
		ShardedCowLongObjectMap<String> snap2 = map.snapshot();
		assertNotSame(snap1, snap2);
		assertNull(snap2.get(key(1, 1)));
		assertEquals("y", snap2.get(key(1, 2)));
		// Writes between snapshots invalidate the cached frozen view.
		ShardedCowLongObjectMap<String> snap2again = map.snapshot();
		assertSame(snap2, snap2again);
	}

	@Test
	void shardShrinksAfterMassRemovalAndKeepsEntries() throws Exception {
		ShardedCowLongObjectMap<String> map = new ShardedCowLongObjectMap<>();
		long col = 5;
		int n = 200;
		for (int i = 0; i < n; i++) {
			map.put(key(col, 100 + i), "v" + i);
		}
		assertEquals(n, map.size());

		// 200 same-column entries force the shard past its 256-slot 0.75 load threshold.
		long[] keys = shardKeysArray(map, key(col, 100));
		assertTrue(keys != null && keys.length >= 256, "shard should have grown, was " + (keys == null ? 0 : keys.length));

		// Long flight: unload all but 10 sections. The shrink triggers at each 1/8-fill
		// crossing with hysteresis between crossings: at size 64 the 512-slot shard rehashes
		// to 128 (smallest power-of-two whose 0.75 load holds 64), and at size 16 it rehashes
		// to 32, so a 10-entry working set ends on a 32-slot table instead of 512 dead slots.
		int keep = 10;
		for (int i = keep; i < n; i++) {
			assertEquals("v" + i, map.remove(key(col, 100 + i)));
		}
		assertEquals(keep, map.size());

		long[] shrunk = shardKeysArray(map, key(col, 100));
		assertEquals(32, shrunk.length, "oversized shard should shrink after mass removal");

		for (int i = 0; i < keep; i++) {
			assertEquals("v" + i, map.get(key(col, 100 + i)), "entry lost across shrink: " + i);
		}

		// Crossing the next threshold (size 4 <= 32 >>> 3) reaches the 16-slot floor, which
		// is never shrunk below.
		for (int i = 4; i < keep; i++) {
			map.remove(key(col, 100 + i));
		}
		assertEquals(4, map.size());
		long[] floored = shardKeysArray(map, key(col, 100));
		assertEquals(16, floored.length, "shard must stop shrinking at the 16-slot floor");
		for (int i = 0; i < 4; i++) {
			assertEquals("v" + i, map.get(key(col, 100 + i)), "entry lost across floor shrink: " + i);
		}

		// The shrunken shard still accepts inserts and grows again.
		map.put(key(col, 100 + keep), "new");
		assertEquals("new", map.get(key(col, 100 + keep)));
		assertEquals(5, map.size());
	}

	@Test
	void shrinkFloorOfSixteenSlotsAndSnapshotAfterShrink() throws Exception {
		ShardedCowLongObjectMap<String> map = new ShardedCowLongObjectMap<>();
		long col = 42;
		for (int i = 0; i < 32; i++) {
			map.put(key(col, i), "s" + i);
		}
		// 32 entries: shard capacity 64 (maxFill 48). Removing down to 8 (8 <= 64>>>3) shrinks
		// to 16 slots, never below.
		for (int i = 8; i < 32; i++) {
			map.remove(key(col, i));
		}
		assertEquals(8, map.size());
		long[] keys = shardKeysArray(map, key(col, 0));
		assertEquals(16, keys.length, "shard must not shrink below the 16-slot floor");
		for (int i = 0; i < 8; i++) {
			assertEquals("s" + i, map.get(key(col, i)));
		}

		// Snapshots taken after a shrink see exactly the compacted content.
		ShardedCowLongObjectMap<String> snap = map.snapshot();
		assertEquals(8, snap.size());
		assertEquals("s3", snap.get(key(col, 3)));
		assertNull(snap.get(key(col, 20)));
	}
}
