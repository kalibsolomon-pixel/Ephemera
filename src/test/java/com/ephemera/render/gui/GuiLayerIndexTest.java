package com.ephemera.render.gui;

import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.renderer.state.gui.ScreenArea;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class GuiLayerIndexTest {
	private static final ScreenArea ICON = () -> new ScreenRectangle(0, 0, 16, 16);

	@Test
	void resettingAnotherGuiKeepsLiveLayersAndGlyphsIntact() {
		var hud = new GuiLayerIndex();
		var menu = new GuiLayerIndex();
		var icons = hud.borrowList();
		var glyphs = hud.borrowGlyphList();
		icons.add(ICON);
		glyphs.add(ICON);

		menu.borrowList().add(ICON);
		menu.borrowGlyphList().add(ICON);
		menu.clear();
		assertNotSame(icons, menu.borrowList());
		assertNotSame(glyphs, menu.borrowGlyphList());
		assertTrue(icons.intersectsAny(3, 3, 4, 4));
		assertSame(ICON, icons.getFirst());
		assertSame(ICON, glyphs.getFirst());

		hud.clear();
		assertSame(icons, hud.borrowList());
		assertSame(glyphs, hud.borrowGlyphList());
		assertTrue(icons.isEmpty());
		assertTrue(glyphs.isEmpty());
		assertFalse(icons.intersectsAny(3, 3, 4, 4));
	}

	@Test
	void hugeOrOverflowLayersNeverDisplaceSmallReusableSlots() {
		var index = new GuiLayerIndex();
		var huge = index.borrowList();
		var hugeGlyphs = index.borrowGlyphList();
		var small = index.borrowList();
		var smallGlyphs = index.borrowGlyphList();
		for (int i = 0; i < 600; i++) {
			huge.addNoBounds(ICON);
			hugeGlyphs.add(ICON);
			index.borrowList().add(ICON);
			index.borrowGlyphList().add(ICON);
		}
		index.clear();
		assertNotSame(huge, index.borrowList());
		assertNotSame(hugeGlyphs, index.borrowGlyphList());
		assertSame(small, index.borrowList());
		assertSame(smallGlyphs, index.borrowGlyphList());
	}
}
