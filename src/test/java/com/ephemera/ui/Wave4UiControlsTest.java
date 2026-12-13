package com.ephemera.ui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class Wave4UiControlsTest {
	@Test
	void sliderKnobTracksCursorWithoutEndDeadZones() {
		int tx = 100;
		int tw = 150;
		// The knob center sits on the cursor across the whole track, ends included.
		int half = SettingRow.Slider.KNOB_W / 2;
		for (int center = tx + half; center <= tx + tw - half; center++) {
			double frac = SettingRow.Slider.fractionAt(center, tx, tw);
			assertEquals(center, SettingRow.Slider.knobCenter(tx, tw, frac));
		}
		assertEquals(0.0, SettingRow.Slider.fractionAt(tx, tx, tw));
		assertEquals(0.0, SettingRow.Slider.fractionAt(tx + 3, tx, tw));
		assertEquals(1.0, SettingRow.Slider.fractionAt(tx + tw - 3, tx, tw));
		assertEquals(1.0, SettingRow.Slider.fractionAt(tx + tw + 40, tx, tw));
	}

	@Test
	void fineButtonsLeaveTheMiddleOfTheSliderAvailableForDragging() {
		int x = 100;
		for (int width : new int[]{96, 128, 170}) {
			assertEquals(0, SettingRow.Slider.stepDirection(x - 1, x, width));
			assertEquals(-1, SettingRow.Slider.stepDirection(x, x, width));
			assertEquals(-1, SettingRow.Slider.stepDirection(x + 13.9, x, width));
			assertEquals(0, SettingRow.Slider.stepDirection(x + 14, x, width));
			assertEquals(0, SettingRow.Slider.stepDirection(x + width - 15, x, width));
			assertEquals(1, SettingRow.Slider.stepDirection(x + width - 14, x, width));
			assertEquals(0, SettingRow.Slider.stepDirection(x + width, x, width));
		}
	}

	@Test
	void choiceLeftArrowStepsBackAndEmptyListsAreSafe() {
		int cx = 200;
		assertEquals(-1, SettingRow.Choice.clickDirection(cx + 2, cx));
		assertEquals(-1, SettingRow.Choice.clickDirection(cx + SettingRow.Choice.ARROW_HIT - 1, cx));
		assertEquals(1, SettingRow.Choice.clickDirection(cx + SettingRow.Choice.ARROW_HIT, cx));
		assertEquals(1, SettingRow.Choice.clickDirection(cx + 150, cx));

		assertEquals(-1, SettingRow.Choice.stepIndex(0, 1, 0));
		assertEquals(2, SettingRow.Choice.stepIndex(0, -1, 3));
		assertEquals(0, SettingRow.Choice.stepIndex(2, 1, 3));
		// An unknown current value starts from the first entry.
		assertEquals(1, SettingRow.Choice.stepIndex(-1, 1, 3));
	}

	@Test
	void statLabelNeverStarvesTheValue() {
		assertEquals(40, SettingRow.Stat.labelRoom(40, 50, 200));
		// Too long together: the label gives way, but keeps at least half the row.
		assertEquals(100, SettingRow.Stat.labelRoom(180, 150, 200));
		assertEquals(150, SettingRow.Stat.labelRoom(180, 50, 200));
		assertEquals(30, SettingRow.Stat.labelRoom(30, 400, 200));
	}

	@Test
	void frametimeGraphScaleAndColors() {
		assertEquals(20f, SettingRow.FrametimeGraph.scaleMs(2f));
		assertEquals(23f, SettingRow.FrametimeGraph.scaleMs(20f), 1e-4);
		assertEquals(66.7f, SettingRow.FrametimeGraph.scaleMs(500f));
		assertEquals(50, SettingRow.frametimeGraph().height());
		assertFalse(SettingRow.frametimeGraph().interactive());

		assertEquals(UiTheme.GOOD, UiTheme.frameTimeColor(6.9f));
		assertEquals(UiTheme.WARN, UiTheme.frameTimeColor(8.4f));
		assertEquals(UiTheme.WARN, UiTheme.frameTimeColor(16.6f));
		assertEquals(UiTheme.BAD, UiTheme.frameTimeColor(16.7f));
	}

	@Test
	void tooltipPicksTheRoomierSideAndStaysOnScreen() {
		assertEquals(118, UiTheme.popupY(100, 118, 50, 20, 200, 240));
		assertEquals(120, UiTheme.popupY(170, 188, 50, 20, 200, 240));
		// Fits neither side: the larger side wins.
		assertEquals(78, UiTheme.popupY(60, 78, 140, 20, 200, 240));
		// Taller than the screen: pinned to the top margin.
		assertEquals(4, UiTheme.popupY(0, 18, 300, 0, 240, 240));
		assertEquals(200, UiTheme.popupY(230, 248, 30, 0, 260, 240));
		// Clamped above the bottom margin.
		assertEquals(220 - 30 - 4, UiTheme.popupY(236, 254, 30, 0, 250, 220));
	}

	@Test
	void smoothScrollEasesAndSnaps() {
		double next = UiTheme.approach(0, 100, 1 / 60.0);
		assertTrue(next > 0 && next < 100);
		assertEquals(100.0, UiTheme.approach(99.7, 100, 1 / 60.0));
		assertEquals(100.0, UiTheme.approach(0, 100, 5.0));
		assertEquals(40.0, UiTheme.approach(40, 40, 1 / 60.0));
	}

	@Test
	void searchHighlightMatchingIgnoresCase() {
		assertEquals(4, UiTheme.indexOfIgnoreCase("Fog Occlusion", "occ", 0));
		assertEquals(-1, UiTheme.indexOfIgnoreCase("Fog Occlusion", "occ", 5));
		assertEquals(-1, UiTheme.indexOfIgnoreCase("Fog", "", 0));
		assertEquals(-1, UiTheme.indexOfIgnoreCase("Fo", "fog", 0));
	}
}
