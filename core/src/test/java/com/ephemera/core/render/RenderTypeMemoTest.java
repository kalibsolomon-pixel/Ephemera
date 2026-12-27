package com.ephemera.core.render;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RenderTypeMemoTest {
	@Test void sameValueDifferentIdentityAndReload() {
		var cache = new RenderTypeMemo<String, Integer>();
		String first = new String("skin"), second = new String("skin");
		cache.put(first, 1);
		cache.put(second, 2);
		cache.put(first, 3);
		assertEquals(3, cache.get(first));
		assertEquals(2, cache.get(second));
		assertNull(cache.get(new String("skin")));
		cache.clear();
		assertNull(cache.get(first));
		assertNull(cache.get(second));
	}

	@Test void churnEvictsWithoutConfusingTypesOrGrowingTheWorkingSet() {
		var cache = new RenderTypeMemo<Object, Object>();
		Object[] types = new Object[100_000];
		for (int i = 0; i < types.length; i++) {
			Object type = types[i] = new Object();
			cache.put(type, type);
			assertSame(type, cache.get(type));
		}
		int live = 0;
		for (Object type : types) {
			Object value = cache.get(type);
			if (value != null) {
				assertSame(type, value);
				live++;
			}
		}
		assertTrue(live > 0 && live <= 4096);
	}
}
