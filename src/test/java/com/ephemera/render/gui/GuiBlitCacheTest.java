package com.ephemera.render.gui;

import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.state.gui.BlitRenderState;
import net.minecraft.client.renderer.state.gui.TiledBlitRenderState;
import org.joml.Matrix3x2f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class GuiBlitCacheTest {
	@Test
	void reusesMatchingBlitAndTiledBlitWithoutMutatingSubmittedRecords() {
		var cache = new GuiBlitCache();
		var pose = new Matrix3x2f();
		var texture = TextureSetup.noTexture();
		var clip = new ScreenRectangle(0, 0, 100, 100);

		BlitRenderState b0 = GuiBlitCache.createBlit(cache, null, texture, pose, 1, 2, 17, 18, 0f, 1f, 0f, 1f, -1, clip);
		assertSame(b0, GuiBlitCache.createBlit(cache, null, texture, pose, 1, 2, 17, 18, 0f, 1f, 0f, 1f, -1, clip));
		// Value-equal freshly created scissor clip must also hit.
		assertSame(b0, GuiBlitCache.createBlit(
			cache, null, texture, pose, 1, 2, 17, 18, 0f, 1f, 0f, 1f, -1, new ScreenRectangle(0, 0, 100, 100)));
		assertNotSame(b0, GuiBlitCache.createBlit(null, null, texture, pose, 1, 2, 17, 18, 0f, 1f, 0f, 1f, -1, clip));
		assertNotSame(b0, GuiBlitCache.createBlit(cache, null, null, pose, 1, 2, 17, 18, 0f, 1f, 0f, 1f, -1, clip));
		// Different UV bit pattern or color must not alias.
		BlitRenderState b1 = GuiBlitCache.createBlit(cache, null, texture, pose, 1, 2, 17, 18, -0.0f, 1f, 0f, 1f, -1, clip);
		assertNotSame(b0, b1);
		assertSame(b0, GuiBlitCache.createBlit(cache, null, texture, pose, 1, 2, 17, 18, 0f, 1f, 0f, 1f, -1, clip));
		assertSame(b1, GuiBlitCache.createBlit(cache, null, texture, pose, 1, 2, 17, 18, -0.0f, 1f, 0f, 1f, -1, clip));
		assertEquals(1, b0.x0());
		assertEquals(-1, b0.color());

		TiledBlitRenderState t0 = GuiBlitCache.createTiledBlit(
			cache, null, texture, pose, 16, 16, 0, 0, 64, 64, 0f, 1f, 0f, 1f, -1, null);
		assertSame(t0, GuiBlitCache.createTiledBlit(
			cache, null, texture, pose, 16, 16, 0, 0, 64, 64, 0f, 1f, 0f, 1f, -1, null));
		TiledBlitRenderState t1 = GuiBlitCache.createTiledBlit(
			cache, null, texture, pose, 8, 16, 0, 0, 64, 64, 0f, 1f, 0f, 1f, -1, null);
		assertNotSame(t0, t1);
		assertEquals(16, t0.tileWidth());
		assertEquals(8, t1.tileWidth());
	}

	@Test
	void staleSlotsAreIncrementallySweptWhileActiveSlotsSurvive() {
		var cache = new GuiBlitCache();
		var pose = new Matrix3x2f();
		var texture = TextureSetup.noTexture();

		BlitRenderState stale = GuiBlitCache.createBlit(cache, null, texture, pose, 10, 10, 26, 26, 0f, 1f, 0f, 1f, -1, null);
		BlitRenderState active = GuiBlitCache.createBlit(cache, null, texture, pose, 30, 10, 46, 26, 0f, 1f, 0f, 1f, -1, null);
		TiledBlitRenderState staleTiled = GuiBlitCache.createTiledBlit(
			cache, null, texture, pose, 16, 16, 0, 0, 32, 32, 0f, 1f, 0f, 1f, -1, null);

		// 1024 / 64 = 16 sweep slices + 8 stale frames => 25 frames guarantees a full sweep pass.
		for (int f = 0; f < 25; f++) {
			cache.advanceFrame();
			assertSame(active, GuiBlitCache.createBlit(cache, null, texture, pose, 30, 10, 46, 26, 0f, 1f, 0f, 1f, -1, null));
		}
		assertNotSame(stale, GuiBlitCache.createBlit(cache, null, texture, pose, 10, 10, 26, 26, 0f, 1f, 0f, 1f, -1, null));
		assertNotSame(staleTiled, GuiBlitCache.createTiledBlit(
			cache, null, texture, pose, 16, 16, 0, 0, 32, 32, 0f, 1f, 0f, 1f, -1, null));

		cache.clear();
		assertNotSame(active, GuiBlitCache.createBlit(cache, null, texture, pose, 30, 10, 46, 26, 0f, 1f, 0f, 1f, -1, null));
	}
}
