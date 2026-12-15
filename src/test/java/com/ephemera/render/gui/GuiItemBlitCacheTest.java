package com.ephemera.render.gui;

import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.state.gui.BlitRenderState;
import org.joml.Matrix3x2f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class GuiItemBlitCacheTest {
	private final GuiItemBlitCache cache = new GuiItemBlitCache();
	private final Matrix3x2f pose = new Matrix3x2f();
	private final TextureSetup texture = TextureSetup.noTexture();

	private BlitRenderState item(int x, float u, Matrix3x2f transform, TextureSetup atlas, ScreenRectangle clip) {
		return cache.create(null, atlas, transform, x, 5, x + 16, 21, u, u + .25f, .5f, .75f, -1, clip, null);
	}

	@Test
	void stableInventoryReusesDrawsAndChangesNeverMutateSubmittedRecords() {
		var items = new BlitRenderState[90];
		cache.begin();
		for (int i = 0; i < items.length; i++) items[i] = item(i, 0, pose, texture, null);
		cache.end();
		cache.begin();
		for (int i = 0; i < items.length; i++) assertSame(items[i], item(i, 0, pose, texture, null));
		cache.end();

		cache.begin();
		assertEquals(.25f, item(0, .25f, pose, texture, null).u0());
		assertEquals(44, item(44, 0, pose, texture, null).x0());
		assertNotSame(items[2], item(2, 0, new Matrix3x2f(pose), texture, null));
		assertNull(item(3, 0, pose, null, null).textureSetup());
		var clip = new ScreenRectangle(4, 5, 8, 16);
		assertSame(clip, item(4, 0, pose, texture, clip).scissorArea());
		cache.end();
		assertEquals(0, items[0].u0());
		assertEquals(1, items[1].x0());
		assertSame(texture, items[3].textureSetup());
		assertNull(items[4].scissorArea());
	}

	@Test
	void shorterTraversalsReleaseUnusedRecordsAndOverflowIsSafe() {
		cache.begin();
		var first = item(0, 0, pose, texture, null);
		for (int i = 1; i < 512; i++) assertEquals(i, item(i, 0, pose, texture, null).x0());
		cache.end();
		cache.begin();
		cache.end();
		cache.begin();
		assertNotSame(first, item(0, 0, pose, texture, null));
		cache.end();
		assertNotSame(first, item(0, 0, pose, texture, null));
	}
}
