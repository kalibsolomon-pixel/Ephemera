package com.ephemera.core.render;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

final class SmallNameSetTest {
	@Test
	void addContainsRemoveClearAndGrowth() {
		SmallNameSet set = new SmallNameSet(8);
		assertTrue(set.isEmpty());
		assertTrue(set.add("Projection"));
		assertFalse(set.add(new String("Projection")));
		assertTrue(set.contains(new String("Projection")));
		assertEquals(1, set.size());

		for (int i = 0; i < 20; i++) {
			assertTrue(set.add("Uniform" + i));
		}
		assertEquals(21, set.size());
		assertTrue(set.remove("Uniform5"));
		assertFalse(set.contains("Uniform5"));
		assertEquals(20, set.size());

		Iterator<String> it = set.iterator();
		while (it.hasNext()) {
			if (it.next().startsWith("Uniform1")) {
				it.remove();
			}
		}
		assertFalse(set.contains("Uniform1"));
		assertFalse(set.contains("Uniform10"));
		assertTrue(set.contains("Projection"));

		set.clear();
		assertTrue(set.isEmpty());
		assertFalse(set.contains("Projection"));
	}

	@Test
	void mapForEachPopulatesWithoutDuplicates() {
		Map<String, Integer> map = new HashMap<>();
		map.put("DynamicTransforms", 1);
		map.put("Fog", 2);
		map.put("Globals", 3);

		SmallNameSet set = new SmallNameSet(8);
		set.add("Fog");
		map.forEach(set);
		assertEquals(3, set.size());
		assertTrue(set.contains("DynamicTransforms"));
		assertTrue(set.contains("Fog"));
		assertTrue(set.contains("Globals"));
	}

	@Test
	void supportsNullKeyAcrossAddAllMapForEachAndIteration() {
		SmallNameSet set = new SmallNameSet(8);
		assertTrue(set.add(null));
		assertFalse(set.add(null));
		assertTrue(set.contains(null));
		assertFalse(set.isEmpty());
		assertEquals(1, set.size());

		assertTrue(set.remove(null));
		assertFalse(set.contains(null));
		assertTrue(set.isEmpty());

		java.util.List<String> withNull = java.util.Arrays.asList("Globals", null, "Fog", null);
		assertTrue(set.addAll(withNull));
		assertEquals(3, set.size());
		assertTrue(set.contains(null));
		assertTrue(set.contains("Globals"));
		assertTrue(set.contains("Fog"));

		Iterator<String> it = set.iterator();
		boolean sawNull = false;
		while (it.hasNext()) {
			if (it.next() == null) {
				sawNull = true;
				it.remove();
			}
		}
		assertTrue(sawNull);
		assertFalse(set.contains(null));
		assertEquals(2, set.size());

		Map<String, Integer> mapWithNull = new HashMap<>();
		mapWithNull.put(null, 1);
		mapWithNull.put("Projection", 2);
		mapWithNull.forEach(set);
		assertTrue(set.contains(null));
		assertTrue(set.contains("Projection"));
		assertEquals(4, set.size());

		set.clear();
		assertFalse(set.contains(null));
		assertTrue(set.isEmpty());
	}
}
