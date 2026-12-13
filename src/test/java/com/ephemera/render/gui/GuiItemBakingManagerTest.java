package com.ephemera.render.gui;

import org.junit.jupiter.api.Test;

import static com.ephemera.render.gui.GuiItemBakingManager.foilVersion;
import static org.junit.jupiter.api.Assertions.*;

class GuiItemBakingManagerTest {
	private static final long PERIOD = 1_000_000_000L / 60;

	@Test
	void ordinaryEnchantedToolsOnlyRedrawAtGlintBoundaries() {
		long before = foilVersion(55_000_000, PERIOD, 1, 1, 44, false);
		assertEquals(before, foilVersion(56_000_000, PERIOD, 1, 1, 45, false));
		assertNotEquals(before, foilVersion(67_000_000, PERIOD, 1, 1, 45, false));
		assertNotEquals(before, foilVersion(55_000_000, PERIOD, 0.5, 1, 44, false));
		assertNotEquals(before, foilVersion(55_000_000, PERIOD, 1, 0.5, 44, false));
	}

	@Test
	void stoppingGlintDoesNotFreezeSpriteAnimations() {
		for (double strength : new double[]{0, 1}) {
			double speed = 1 - strength;
			assertEquals(foilVersion(1, PERIOD, strength, speed, 8, false),
				foilVersion(90_000_000, PERIOD, strength, speed, 9, false));
			assertNotEquals(foilVersion(1, PERIOD, strength, speed, 8, true),
				foilVersion(90_000_000, PERIOD, strength, speed, 9, true));
		}
	}
}
