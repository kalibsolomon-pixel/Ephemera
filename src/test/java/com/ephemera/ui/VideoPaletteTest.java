package com.ephemera.ui;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class VideoPaletteTest {
	@Test
	void standaloneUsesPaleControlsAndDarkTextOnTheAction() {
		VideoPalette palette = VideoPalette.DEFAULT;
		assertEquals(0xff202733, palette.panel);
		assertEquals(0xffffe9a6, palette.marker);
		assertEquals(palette.marker, palette.action);
		assertEquals(palette.marker, palette.ink);
		assertEquals(0xff20232b, palette.onAction);
		assertEquals(palette.onAction, palette.thumb);
	}

	@Test
	void windowOpacityAndInspectorColorsAreIndependentOfActionColors() {
		var palette = new VideoPalette(Map.of(
			"WINDOW_FILL", 0x80241638, "MATERIAL_PANEL", 0xff241638,
			"ACCENT_MARKER", 0xffbc88ff, "ACTION_STRONG", 0xff8023ee, "ON_ACTION", 0xffffffff,
			"inspectorInk", 0xffeddcff, "inspectorThumb", 0xff160a24, "inspectorSelection", 0x24bc88ff));
		assertEquals(0x80241638, palette.window);
		assertEquals(0xff241638, palette.panel);
		assertEquals(0xffbc88ff, palette.marker);
		assertEquals(0xff8023ee, palette.action);
		assertEquals(0xffffffff, palette.onAction);
		assertEquals(0xffeddcff, palette.ink);
		assertEquals(0xff160a24, palette.thumb);
		assertEquals(0x24bc88ff, palette.selection);
	}

	@Test
	void unnamedOptionGroupsKeepSearchMetadataWithoutAnExtraTitleRow() {
		String key = "ephemera.section.window";
		var group = SettingRow.Header.group(key);
		var heading = new SettingRow.Header(key);
		assertEquals(group.title, heading.title);
		assertEquals(SettingRow.Header.GAP, group.height());
		assertEquals(group.height() + SettingRow.HEIGHT, heading.height());
		assertFalse(group.focusable());
	}
}
