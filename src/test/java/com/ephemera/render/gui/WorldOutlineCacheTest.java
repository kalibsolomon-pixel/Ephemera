package com.ephemera.render.gui;

import com.ephemera.core.config.EphemeraConfig;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.util.FormattedCharSequence;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class WorldOutlineCacheTest {
	private record Prepared(boolean cacheable) implements Font.PreparedText, PreparedTextCacheable {
		@Override public boolean ephemera$isCacheable() { return cacheable; }
		@Override public void visit(Font.GlyphVisitor visitor) {}
		@Override public ScreenRectangle bounds() { return null; }
	}

	@Test
	void repeatedOutlineReusesGlyphsButNeverAliasesTheFill() throws Exception {
		var field = RenderSystem.class.getDeclaredField("renderThread");
		field.setAccessible(true);
		Object previous = field.get(null);
		try {
			field.set(null, Thread.currentThread());
			GuiFeatures.init(new EphemeraConfig());
			WorldPreparedTextCache.beginFrame();
			var font = new Font(null);
			FormattedCharSequence text = sink -> true;
			var fill = new Prepared(true);
			var outline = new Prepared(true);
			WorldPreparedTextCache.store(font, text, 1, 2, -1, false, false, 0, fill);
			assertNull(WorldPreparedTextCache.lookupOutline(font, text, 1, 2, -1));
			WorldPreparedTextCache.storeOutline(font, text, 1, 2, -1, outline);
			WorldPreparedTextCache.beginFrame();
			assertSame(outline, WorldPreparedTextCache.lookupOutline(font, text, 1, 2, -1));
			assertSame(fill, WorldPreparedTextCache.lookup(font, text, 1, 2, -1, false, false, 0));
			assertNull(WorldPreparedTextCache.lookupOutline(font, text, 1, 3, -1));
			// Font identity is deliberately absent from the fingerprint. Force a three-way
			// collision and promote the first entry before inserting the third.
			var secondFont = new Font(null);
			var thirdFont = new Font(null);
			assertNull(WorldPreparedTextCache.lookupOutline(secondFont, text, 1, 2, -1));
			WorldPreparedTextCache.storeOutline(secondFont, text, 1, 2, -1, fill);
			assertSame(outline, WorldPreparedTextCache.lookupOutline(font, text, 1, 2, -1));
			WorldPreparedTextCache.storeOutline(thirdFont, text, 1, 2, -1, fill);
			assertNull(WorldPreparedTextCache.lookupOutline(secondFont, text, 1, 2, -1));
			assertSame(outline, WorldPreparedTextCache.lookupOutline(font, text, 1, 2, -1));
			assertSame(fill, WorldPreparedTextCache.lookupOutline(thirdFont, text, 1, 2, -1));
			WorldPreparedTextCache.storeOutline(font, text, 1, 2, 3, new Prepared(false));
			assertNull(WorldPreparedTextCache.lookupOutline(font, text, 1, 2, 3));
			WorldPreparedTextCache.invalidate();
			assertNull(WorldPreparedTextCache.lookupOutline(font, text, 1, 2, -1));
		} finally {
			WorldPreparedTextCache.invalidate();
			field.set(null, previous);
		}
	}
}
