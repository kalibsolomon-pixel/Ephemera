package com.ephemera.render.gui;

import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import org.joml.Matrix3x2f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

final class GuiFillCacheTest {
	@Test
	void onlyExactUnclippedSnapshotsAreReused() {
		var cache = new GuiFillCache();
		var pose = new Matrix3x2f();
		var texture = TextureSetup.noTexture();
		var original = GuiFillCache.create(cache, null, texture, pose, 1, 2, 7, 8, 9, 10, null);
		assertSame(original, GuiFillCache.create(cache, null, texture, pose, 1, 2, 7, 8, 9, 10, null));
		assertNotSame(original, GuiFillCache.create(null, null, texture, pose, 1, 2, 7, 8, 9, 10, null));
		var clip = new ScreenRectangle(2, 3, 3, 3);
		var clipped = GuiFillCache.create(cache, null, texture, pose, 1, 2, 7, 8, 9, 10, clip);
		assertEquals(clip, clipped.bounds());
		assertNotSame(clipped, GuiFillCache.create(cache, null, texture, pose, 1, 2, 7, 8, 9, 10, clip));
		assertNotSame(original, GuiFillCache.create(cache, null, null, pose, 1, 2, 7, 8, 9, 10, null));
		assertEquals(11, GuiFillCache.create(cache, null, texture, pose, 1, 2, 7, 8, 9, 11, null).col2());
		assertSame(original, GuiFillCache.create(cache, null, texture, pose, 1, 2, 7, 8, 9, 10, null));
		var shifted = new Matrix3x2f().translation(3, 4);
		assertEquals(new ScreenRectangle(4, 6, 6, 6),
			GuiFillCache.create(cache, null, texture, shifted, 1, 2, 7, 8, 9, 10, null).bounds());
		for (int i = 0; i < 2048; i++) {
			var state = GuiFillCache.create(cache, null, texture, pose, i, 2, i + 6, 8, i, 10, null);
			assertEquals(i, state.x0());
			assertEquals(i, state.col1());
		}
		assertEquals(1, original.x0());
		assertEquals(9, original.col1());
	}
}
