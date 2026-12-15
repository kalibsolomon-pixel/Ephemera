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

	@Test
	void roundRobinFairnessPreventsSlotStarvationAt60And120Fps() {
		// 60 FPS case: 20 distinct enchanted slots become stale on every single frame.
		GuiItemBakingManager.resetForTest();
		int[] updates60 = new int[20];
		for (int frame = 0; frame < 10; frame++) {
			GuiItemBakingManager.beginFrame();
			int rebakesThisFrame = 0;
			for (int slot = 0; slot < 20; slot++) {
				if (GuiItemBakingManager.tryConsumeRebakeSlot(true)) {
					updates60[slot]++;
					rebakesThisFrame++;
				}
			}
			assertEquals(8, rebakesThisFrame, "Must sustain full 8-slot budget on frame " + frame);
		}
		for (int slot = 0; slot < 20; slot++) {
			assertEquals(4, updates60[slot], "Every slot must update equally at 60 FPS (slot " + slot + ")");
		}

		// 120 FPS case: 20 slots, glint version advances every 2 frames.
		GuiItemBakingManager.resetForTest();
		long[] slotVersions = new long[20];
		int[] updates120 = new int[20];
		for (int frame = 0; frame < 10; frame++) {
			long targetVersion = 1 + (frame / 2);
			GuiItemBakingManager.beginFrame();
			int rebakesThisFrame = 0;
			for (int slot = 0; slot < 20; slot++) {
				boolean stale = slotVersions[slot] != targetVersion;
				if (GuiItemBakingManager.tryConsumeRebakeSlot(stale)) {
					slotVersions[slot] = targetVersion;
					updates120[slot]++;
					rebakesThisFrame++;
				}
			}
			assertEquals(8, rebakesThisFrame, "Must sustain full 8-slot budget at 120 FPS frame " + frame);
		}
		for (int slot = 0; slot < 20; slot++) {
			assertEquals(4, updates120[slot], "Every slot must update equally at 120 FPS (slot " + slot + ")");
		}

		// Shrink case (e.g. closing chest from 20 enchanted slots down to 5): all 5 must continue updating.
		int[] afterShrink = new int[5];
		for (int frame = 0; frame < 4; frame++) {
			GuiItemBakingManager.beginFrame();
			for (int slot = 0; slot < 5; slot++) {
				if (GuiItemBakingManager.tryConsumeRebakeSlot(true)) {
					afterShrink[slot]++;
				}
			}
		}
		for (int slot = 0; slot < 5; slot++) {
			assertTrue(afterShrink[slot] >= 3, "Slot " + slot + " must not stall after inventory shrinks");
		}
		GuiItemBakingManager.resetForTest();
	}
}
