package com.ephemera.visuals;

import java.util.OptionalDouble;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AnisotropyServiceTest {
	@Test
	void crispFilteringIsAFloorOnBothAtlasAndTerrain() {
		assertEquals(16, AnisotropyService.effectiveLevel(16, 4, 16));
		assertEquals(4, AnisotropyService.effectiveLevel(4, 0, 16));
		assertEquals(8, AnisotropyService.effectiveLevel(1, 16, 8));
		assertEquals(1, AnisotropyService.effectiveLevel(1, 16, 1));
	}

	@Test
	void anisotropicSamplerUnclampsVanillaZeroMaxLodForMipmaps() {
		assertTrue(AnisotropyService.effectiveMaxLod(OptionalDouble.of(0.0)).isEmpty());
		assertTrue(AnisotropyService.effectiveMaxLod(OptionalDouble.of(0.25)).isEmpty());
		assertTrue(AnisotropyService.effectiveMaxLod(OptionalDouble.empty()).isEmpty());
		assertEquals(OptionalDouble.of(2.0), AnisotropyService.effectiveMaxLod(OptionalDouble.of(2.0)));
	}
}
