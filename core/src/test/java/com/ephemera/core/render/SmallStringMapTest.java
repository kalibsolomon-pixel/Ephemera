package com.ephemera.core.render;

import org.junit.jupiter.api.Test;

import java.util.ConcurrentModificationException;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

final class SmallStringMapTest {
	@Test
	void behavesIdenticallyToHashMapAcrossAllOperations() {
		SmallStringMap<Integer> map = new SmallStringMap<>(8);
		assertTrue(map instanceof HashMap);
		assertTrue(map.isEmpty());
		assertEquals(0, map.size());

		assertNull(map.put("DynamicTransforms", 1));
		assertNull(map.put("Projection", 2));
		assertNull(map.put(null, 99));
		assertEquals(3, map.size());
		assertEquals(1, map.get("DynamicTransforms"));
		assertEquals(2, map.get(new String("Projection")));
		assertEquals(99, map.get(null));
		assertNull(map.get(12345));
		assertFalse(map.containsKey(12345));
		assertTrue(map.containsValue(99));
		assertEquals(7, map.getOrDefault("Missing", 7));

		assertEquals(1, map.put("DynamicTransforms", 10));
		assertEquals(10, map.putIfAbsent("DynamicTransforms", 20));
		assertNull(map.putIfAbsent("Fog", 3));
		assertTrue(map.replace("Fog", 3, 30));
		assertFalse(map.replace("Fog", 3, 40));
		assertEquals(30, map.replace("Fog", 31));
		assertEquals(42, map.computeIfAbsent("Globals", k -> 42));
		assertEquals(43, map.computeIfPresent("Globals", (k, v) -> v + 1));
		assertEquals(50, map.merge("Globals", 7, Integer::sum));
		assertEquals(51, map.compute("Globals", (k, v) -> v + 1));

		// Equals & hashCode parity with standard HashMap
		HashMap<String, Integer> ref = new HashMap<>();
		ref.put("DynamicTransforms", 10);
		ref.put("Projection", 2);
		ref.put(null, 99);
		ref.put("Fog", 31);
		ref.put("Globals", 51);
		assertEquals(ref, map);
		assertEquals(map, ref);
		assertEquals(ref.hashCode(), map.hashCode());

		// Clone independence
		@SuppressWarnings("unchecked")
		SmallStringMap<Integer> cloned = (SmallStringMap<Integer>) map.clone();
		assertEquals(map, cloned);
		cloned.put("OnlyClone", 1);
		assertFalse(map.containsKey("OnlyClone"));

		// Iterator remove + setValue
		Iterator<Map.Entry<String, Integer>> it = map.entrySet().iterator();
		while (it.hasNext()) {
			Map.Entry<String, Integer> e = it.next();
			if ("Fog".equals(e.getKey())) {
				assertEquals(31, e.setValue(32));
			} else if (e.getKey() == null) {
				it.remove();
			}
		}
		assertFalse(map.containsKey(null));
		assertEquals(32, map.get("Fog"));

		// Growth beyond initial capacity
		for (int i = 0; i < 40; i++) {
			map.put("U" + i, i);
		}
		assertTrue(map.capacity() >= 44);
		assertEquals(39, map.get("U39"));

		map.clear();
		assertTrue(map.isEmpty());
		assertEquals(0, map.size());
		assertNull(map.get("U0"));
	}

	@Test
	void handlesNullHostileEqualsAndFailFastConcurrentModification() {
		SmallStringMap<Integer> nullKeyMap = new SmallStringMap<>(8);
		nullKeyMap.put(null, 1);
		assertFalse(nullKeyMap.equals(Map.of("x", 1)));

		SmallStringMap<Integer> map = new SmallStringMap<>(8);
		map.put("A", 1);
		map.put("B", 2);
		Iterator<String> it = map.keySet().iterator();
		String first = it.next();
		assertTrue("A".equals(first) || "B".equals(first));
		map.clear();
		assertThrows(ConcurrentModificationException.class, it::remove);
		assertEquals(0, map.size());

		map.put("A", 1);
		assertThrows(ConcurrentModificationException.class,
			() -> map.computeIfAbsent("C", k -> {
				map.put("D", 4);
				return 3;
			}));
		assertThrows(ConcurrentModificationException.class,
			() -> map.compute("A", (k, v) -> {
				map.remove("D");
				return 9;
			}));

		SmallStringMap<Integer> replaceMap = new SmallStringMap<>(8);
		replaceMap.put("A", 1);
		assertThrows(ConcurrentModificationException.class,
			() -> replaceMap.replaceAll((k, v) -> {
				replaceMap.remove("A");
				replaceMap.put("B", 2);
				return 99;
			}));
		assertEquals(2, replaceMap.get("B"));
	}

	@Test
	void iteratorRemoveHandlesWrapAroundClustersWithoutDuplicateOrSkippedVisits() {
		// In a 16-slot table, "O" (79), "_" (95), "o" (111) all hash to slot 15 and wrap to 0, 1.
		SmallStringMap<Integer> map = new SmallStringMap<>(16);
		map.put("O", 1);
		map.put("_", 2);
		map.put("o", 3);
		java.util.List<String> visited = new java.util.ArrayList<>();
		Iterator<String> it = map.keySet().iterator();
		while (it.hasNext()) {
			String k = it.next();
			visited.add(k);
			if ("O".equals(k)) {
				it.remove();
			}
		}
		assertEquals(3, visited.size(), "Each key must be visited once: " + visited);
		assertEquals(java.util.Set.of("O", "_", "o"), new java.util.HashSet<>(visited));
		assertEquals(Map.of("_", 2, "o", 3), map);

		// Also verify removeIf across wrapping clusters with multiple removals + wrapped-key removal.
		SmallStringMap<Integer> map2 = new SmallStringMap<>(16);
		HashMap<String, Integer> ref = new HashMap<>();
		String[] colliding = {"O", "_", "o", "N", "^", "n", "P", "`"};
		for (int i = 0; i < colliding.length; i++) {
			map2.put(colliding[i], i);
			ref.put(colliding[i], i);
		}
		java.util.List<String> seen = new java.util.ArrayList<>();
		map2.keySet().removeIf(k -> {
			seen.add(k);
			return "O".equals(k) || "_".equals(k) || "o".equals(k) || "N".equals(k);
		});
		ref.keySet().removeIf(k -> "O".equals(k) || "_".equals(k) || "o".equals(k) || "N".equals(k));
		assertEquals(colliding.length, seen.size(), "Predicate called once per key: " + seen);
		assertEquals(new java.util.HashSet<>(java.util.Arrays.asList(colliding)), new java.util.HashSet<>(seen));
		assertEquals(ref, map2);

		// Randomized fuzz: verify iterator.remove() across many capacities, collisions, and null keys.
		java.util.Random rng = new java.util.Random(0x5EED15L);
		String[] pool = {"O", "_", "o", "N", "^", "n", "P", "`", "A", "Q", "a", "q", "0", "@", "p", null, "ModelViewMat", "Fog", "DynamicTransforms", "Projection"};
		for (int trial = 0; trial < 200; trial++) {
			SmallStringMap<Integer> m = new SmallStringMap<>(8);
			HashMap<String, Integer> expected = new HashMap<>();
			int ops = 5 + rng.nextInt(pool.length);
			for (int i = 0; i < ops; i++) {
				String k = pool[rng.nextInt(pool.length)];
				int v = rng.nextInt(100);
				m.put(k, v);
				expected.put(k, v);
			}
			java.util.List<String> visitedKeys = new java.util.ArrayList<>();
			Iterator<Map.Entry<String, Integer>> eit = m.entrySet().iterator();
			while (eit.hasNext()) {
				Map.Entry<String, Integer> e = eit.next();
				visitedKeys.add(e.getKey());
				assertEquals(expected.get(e.getKey()), e.getValue());
				if (rng.nextBoolean()) {
					eit.remove();
					expected.remove(e.getKey());
				}
			}
			assertEquals(new java.util.HashSet<>(visitedKeys).size(), visitedKeys.size(),
				"Duplicate visit on trial " + trial + ": " + visitedKeys);
			assertEquals(expected, m, "Mismatch after iterator.remove() on trial " + trial);
		}
	}
}
