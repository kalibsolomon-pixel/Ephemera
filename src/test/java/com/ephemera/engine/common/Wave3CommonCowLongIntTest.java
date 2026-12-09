package com.ephemera.engine.common;

import com.ephemera.engine.common.CowLongIntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class Wave3CommonCowLongIntTest {
	private static CowLongIntOpenHashMap seeded() {
		CowLongIntOpenHashMap map = new CowLongIntOpenHashMap(new Long2IntOpenHashMap());
		map.put(1L, 100);
		map.put(2L, 200);
		map.put(3L, 300);
		return map;
	}

	@Test
	void cloneReturnsCachedSnapshotUntilMutated() {
		CowLongIntOpenHashMap map = seeded();
		CowLongIntOpenHashMap snap1 = map.clone();
		CowLongIntOpenHashMap snap2 = map.clone();
		assertSame(snap1, snap2, "repeat clones without writes must reuse the cached snapshot");

		// Redundant put (same value for an existing key) must not dirty the map.
		map.put(1L, 100);
		assertSame(snap1, map.clone(), "no-op put must keep the cached snapshot valid");

		// Real change invalidates and forces a fresh clone.
		map.put(1L, 111);
		CowLongIntOpenHashMap snap3 = map.clone();
		assertNotSame(snap1, snap3);
		assertEquals(111, snap3.get(1L));
		assertEquals(100, snap1.get(1L), "old snapshot must stay immutable");

		assertSame(snap3, map.clone(), "new snapshot is cached again");
	}

	@Test
	void noOpPutKeepsVanillaReturnSemantics() {
		CowLongIntOpenHashMap map = seeded();
		assertEquals(100, map.put(1L, 100), "no-op put returns the stored value");
		assertEquals(100, map.get(1L));
		assertEquals(0, map.put(50L, 0));
		assertEquals(0, map.put(50L, 0), "second identical put is a no-op");
		assertTrue(map.containsKey(50L));
		assertFalse(map.containsKey(60L));
		assertEquals(0, map.get(60L));

		// Default-return-value sentinel case: putting the default onto an ABSENT key must insert.
		CowLongIntOpenHashMap withDefault = new CowLongIntOpenHashMap(new Long2IntOpenHashMap());
		withDefault.defaultReturnValue(-7);
		assertEquals(-7, withDefault.put(9L, -7));
		assertTrue(withDefault.containsKey(9L), "put of the default value on an absent key must insert");
		assertNotSame(withDefault, withDefault.clone());
	}

	@Test
	void removeClearKeepSnapshotWhenNoStructuralChange() {
		CowLongIntOpenHashMap map = seeded();
		CowLongIntOpenHashMap snap = map.clone();

		assertEquals(0, map.remove(999L), "removing an absent key returns the default and keeps the snapshot");
		assertSame(snap, map.clone());

		assertSame(snap, map.clone());
		map.clear();
		assertEquals(0, map.size());
		CowLongIntOpenHashMap snap2 = map.clone();
		assertNotSame(snap, snap2);
		assertSame(snap2, map.clone());
	}

	@Test
	void fastutilMutatorsInvalidateSnapshot() {
		CowLongIntOpenHashMap map = seeded();
		CowLongIntOpenHashMap snap = map.clone();

		// addTo returns the OLD value (fastutil semantics) and dirties.
		assertEquals(100, map.addTo(1L, 5));
		assertEquals(105, map.get(1L));
		assertNotSame(snap, map.clone());
		assertEquals(100, snap.get(1L));

		// putIfAbsent: present -> no-op keeps snapshot; absent -> inserts, returns the default
		// (fastutil semantics), and dirties.
		CowLongIntOpenHashMap m = seeded();
		CowLongIntOpenHashMap s = m.clone();
		assertEquals(200, m.putIfAbsent(2L, 222));
		assertSame(s, m.clone(), "putIfAbsent on a present key is a no-op");
		assertEquals(0, m.putIfAbsent(77L, 222));
		assertEquals(222, m.get(77L));
		assertNotSame(s, m.clone());

		// replace(long,int): absent -> default, present matching -> no-op, real change dirties.
		CowLongIntOpenHashMap m2 = seeded();
		CowLongIntOpenHashMap s2 = m2.clone();
		assertEquals(0, m2.replace(99L, 5));
		assertSame(s2, m2.clone());
		assertEquals(300, m2.replace(3L, 300));
		assertSame(s2, m2.clone(), "replace with the stored value is a no-op");
		assertEquals(300, m2.replace(3L, 999), "real replace returns the old value");
		assertEquals(999, m2.replace(3L, 333), "second real replace returns the previous value");
		assertEquals(333, m2.get(3L));
		assertNotSame(s2, m2.clone());

		// replace(long,int,int): exact-match form, no-op (still true) when new equals old.
		CowLongIntOpenHashMap m3 = seeded();
		CowLongIntOpenHashMap s3 = m3.clone();
		assertFalse(m3.replace(1L, 555, 1));
		assertSame(s3, m3.clone());
		assertTrue(m3.replace(1L, 100, 100), "matching replace with identical value reports success");
		assertSame(s3, m3.clone(), "identical-value replace must not dirty the snapshot");
		assertTrue(m3.replace(1L, 100, 150));
		assertNotSame(s3, m3.clone());
		assertEquals(150, m3.get(1L));

		// merge and putAll invalidate.
		CowLongIntOpenHashMap m4 = seeded();
		CowLongIntOpenHashMap s4 = m4.clone();
		assertEquals(400, m4.merge(1L, 300, Integer::sum));
		assertNotSame(s4, m4.clone());
		Map<Long, Integer> src = new HashMap<>();
		src.put(40L, 400);
		m4.putAll(src);
		assertNotSame(s4, m4.clone());
		assertEquals(400, m4.get(40L));
		// Empty putAll must not dirty.
		CowLongIntOpenHashMap s4b = m4.clone();
		m4.putAll(Collections.emptyMap());
		assertSame(s4b, m4.clone(), "empty putAll must keep the snapshot valid");

		// computeIfAbsent: present key no-op; absent key inserts and dirties.
		CowLongIntOpenHashMap m5 = seeded();
		CowLongIntOpenHashMap s5 = m5.clone();
		assertEquals(200, m5.computeIfAbsent(2L, k -> 999));
		assertSame(s5, m5.clone());
		assertEquals(999, m5.computeIfAbsent(88L, k -> 999));
		assertNotSame(s5, m5.clone());
	}

	@Test
	void cloneIsDeepAndIndependent() {
		CowLongIntOpenHashMap map = seeded();
		CowLongIntOpenHashMap snap = map.clone();
		assertEquals(map.size(), snap.size());
		assertEquals(100, snap.get(1L));
		assertEquals(200, snap.get(2L));
		assertEquals(300, snap.get(3L));

		// The snapshot shares no mutable state: mutating the source cannot move its arrays.
		map.put(4L, 400);
		snap.put(1L, 700);
		assertEquals(700, snap.get(1L));
		assertEquals(100, map.get(1L));
		assertFalse(snap.containsKey(4L));
		assertTrue(map.containsKey(4L));
		assertEquals(0, snap.get(4L));
	}
}
