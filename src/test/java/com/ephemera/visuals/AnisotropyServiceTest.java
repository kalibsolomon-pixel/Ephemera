package com.ephemera.visuals;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AnisotropyServiceTest {
	@Test
	void crispFilteringIsAFloorOnBothAtlasAndTerrain() {
		assertEquals(16, AnisotropyService.effectiveLevel(16, 4, 16));
		assertEquals(4, AnisotropyService.effectiveLevel(4, 0, 16));
		assertEquals(8, AnisotropyService.effectiveLevel(1, 16, 8));
		assertEquals(1, AnisotropyService.effectiveLevel(1, 16, 1));
	}
}
