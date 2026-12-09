package com.ephemera.core.render;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class Wave2TerrainPacingSmallNameSetTest {
	@Test
	void internedAndNonInternedNamesShareEntriesEvenWithHashCollisions() {
		SmallNameSet names = new SmallNameSet(8);
		String first = new String("Aa");
		assertEquals(first.hashCode(), "BB".hashCode());
		assertTrue(names.add(first));
		assertTrue(names.add("BB"));
		for (int i = 0; i < 24; i++) {
			assertTrue(names.add("Uniform" + i));
		}
		for (int i = 0; i < 4; i++) {
			assertTrue(names.contains("Aa"));
			assertTrue(names.contains(new String("BB")));
			assertFalse(names.add("Aa"));
			assertFalse(names.add(new String("BB")));
		}
		assertTrue(names.remove(new String("Aa")));
		assertFalse(names.contains(first));
		assertTrue(names.contains("BB"));
		assertTrue(names.add("Aa"));
		assertTrue(names.contains(first));
	}
}
