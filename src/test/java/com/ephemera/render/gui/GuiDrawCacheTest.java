package com.ephemera.render.gui;

import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.GuiRenderer;
import net.minecraft.client.gui.render.TextureSetup;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class GuiDrawCacheTest {
	@Test
	void stableSequenceReusesDrawsAndMatchesEqualScissorRectangles() {
		var cache = new GuiDrawCache();
		var texture = TextureSetup.noTexture();

		cache.begin();
		GuiRenderer.Draw d0 = cache.create(null, null, texture, null);
		GuiRenderer.Draw d1 = cache.create(null, null, texture, new ScreenRectangle(4, 8, 120, 60));
		cache.end();

		cache.begin();
		assertSame(d0, cache.create(null, null, texture, null));
		// Value-equal freshly constructed ScreenRectangle must hit without allocating a new Draw.
		assertSame(d1, cache.create(null, null, texture, new ScreenRectangle(4, 8, 120, 60)));
		cache.end();

		cache.begin();
		assertNotSame(d0, cache.create(null, null, texture, new ScreenRectangle(0, 0, 10, 10)));
		assertNull(d0.scissorArea());
		cache.end();
	}

	@Test
	void shorterFramesReleaseTrailingDrawsAndClearDropsAll() {
		var cache = new GuiDrawCache();
		var texture = TextureSetup.noTexture();

		cache.begin();
		GuiRenderer.Draw first = cache.create(null, null, texture, null);
		GuiRenderer.Draw second = cache.create(null, null, texture, new ScreenRectangle(1, 2, 3, 4));
		for (int i = 2; i < 200; i++) {
			assertNotNull(cache.create(null, null, texture, null));
		}
		cache.end();

		// Shrink to 1 draw: slot 1 must be released immediately.
		cache.begin();
		assertSame(first, cache.create(null, null, texture, null));
		cache.end();

		cache.begin();
		assertSame(first, cache.create(null, null, texture, null));
		assertNotSame(second, cache.create(null, null, texture, new ScreenRectangle(1, 2, 3, 4)));
		cache.end();

		cache.clear();
		cache.begin();
		assertNotSame(first, cache.create(null, null, texture, null));
		cache.end();
	}
}
