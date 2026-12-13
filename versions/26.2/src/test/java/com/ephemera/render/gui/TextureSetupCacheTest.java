package com.ephemera.render.gui;

import com.mojang.blaze3d.textures.GpuTextureView;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TextureSetupCacheTest {
	private static final class View extends GpuTextureView {
		View() { super(null, 0, 1); }
		@Override public void close() {}
		@Override public boolean isClosed() { return false; }
	}

	@AfterEach void clear() { TextureSetupCache.clear(); }

	@Test void alternatingHudImagesSurviveAnIndexCollisionUntilReload() {
		View[] slots = new View[16];
		for (int i = 0; i <= slots.length; i++) {
			var view = new View();
			int slot = System.identityHashCode(view) * 31 & 15;
			var other = slots[slot];
			if (other == null) {
				slots[slot] = view;
				continue;
			}
			var a = TextureSetupCache.getOrCreateSingle(view, null);
			var b = TextureSetupCache.getOrCreateSingle(other, null);
			assertNotSame(a, b);
			for (int frame = 0; frame < 1000; frame++) {
				assertSame(a, TextureSetupCache.getOrCreateSingle(view, null));
				assertSame(b, TextureSetupCache.getOrCreateSingle(other, null));
			}
			TextureSetupCache.clear();
			assertNotSame(a, TextureSetupCache.getOrCreateSingle(view, null));
			assertNotSame(b, TextureSetupCache.getOrCreateSingle(other, null));
			return;
		}
		fail("Expected a collision among 17 views in 16 sets");
	}

	@Test void alternatingLightmapsNeverShareTheWrongSetup() {
		var view = new View();
		var first = new View();
		var second = new View();
		var a = TextureSetupCache.getOrCreateWithLightmap(view, null, first, null);
		var b = TextureSetupCache.getOrCreateWithLightmap(view, null, second, null);
		assertSame(first, a.texure2());
		assertSame(second, b.texure2());
		assertSame(a, TextureSetupCache.getOrCreateWithLightmap(view, null, first, null));
		TextureSetupCache.clear();
		assertNotSame(a, TextureSetupCache.getOrCreateWithLightmap(view, null, first, null));
	}
}
