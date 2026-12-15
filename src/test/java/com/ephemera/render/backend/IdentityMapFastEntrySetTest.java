package com.ephemera.render.backend;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IdentityMapFastEntrySetTest {

	@Test
	void snapshotsIdentityMapWithoutAllocatingAndFallsBackOnNesting() {
		IdentityMapFastEntrySet<String, Integer> view = new IdentityMapFastEntrySet<>();
		IdentityHashMap<String, Integer> map = new IdentityHashMap<>();
		assertTrue(view.snapshot(map).isEmpty());

		map.put("a", 1);
		map.put("b", 2);
		map.put("c", 3);

		Set<Map.Entry<String, Integer>> s1 = view.snapshot(map);
		assertSame(view, s1);
		Map<String, Integer> seen = new HashMap<>();
		Map.Entry<String, Integer> firstEntryRef = null;
		for (Map.Entry<String, Integer> e : s1) {
			if (firstEntryRef == null) {
				firstEntryRef = e;
			} else {
				assertSame(firstEntryRef, e, "Sequential iteration should reuse single Map.Entry");
			}
			seen.put(e.getKey(), e.getValue());
		}
		assertEquals(Map.of("a", 1, "b", 2, "c", 3), seen);

		// Nested snapshot while outer is in use must fall back cleanly to map.entrySet().
		Iterator<Map.Entry<String, Integer>> outer = view.snapshot(map).iterator();
		Map.Entry<String, Integer> first = outer.next();
		String firstKey = first.getKey();
		Set<Map.Entry<String, Integer>> nested = view.snapshot(map);
		assertNotSame(view, nested);
		assertEquals(3, nested.size());

		int remaining = 0;
		while (outer.hasNext()) {
			outer.next();
			remaining++;
		}
		assertEquals(2, remaining);
		assertTrue(map.containsKey(firstKey));

		// After outer completes, the fast view is available again.
		assertSame(view, view.snapshot(map));
	}
}
