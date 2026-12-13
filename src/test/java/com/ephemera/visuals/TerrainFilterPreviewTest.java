package com.ephemera.visuals;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TerrainFilterPreviewTest {
	@Test
	void comparesAgainstTheActualMinecraftSamplerAndRestoresTheOverride() {
		var preview = new TerrainFilterPreview();
		assertFalse(preview.available());
		assertEquals(16, preview.select(4, 16));
		assertTrue(preview.available());
		preview.compare(true);
		assertTrue(preview.needsReset());
		assertEquals(4, preview.select(4, 16));
		assertEquals(16, preview.enhancedLevel());
		assertEquals(4, preview.minecraftLevel());
		preview.compare(true);
		assertFalse(preview.needsReset());
		preview.compare(false);
		assertTrue(preview.needsReset());
		assertEquals(16, preview.select(4, 16));
		assertFalse(preview.needsReset());
	}

	@Test
	void equalLevelsAndQuickTapsAvoidRebuildingTheSampler() {
		var preview = new TerrainFilterPreview();
		assertEquals(8, preview.select(8, 8));
		preview.compare(true);
		assertFalse(preview.comparing());
		assertFalse(preview.needsReset());
		preview.select(1, 8);
		preview.compare(true);
		preview.compare(false);
		assertFalse(preview.needsReset());
	}

	@Test
	void reloadThatRemovesTheOverrideCancelsComparison() {
		var preview = new TerrainFilterPreview();
		preview.select(1, 16);
		preview.compare(true);
		assertEquals(1, preview.select(1, 16));
		assertEquals(1, preview.select(1, 1));
		assertFalse(preview.available());
		assertFalse(preview.comparing());
		assertEquals(16, preview.select(1, 16));
	}
}
