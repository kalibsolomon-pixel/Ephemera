package com.ephemera.ui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class VideoLayoutTest {
	@Test
	void controlsFitAtScaleFourAndStackAtScaleSix() {
		// Minecraft's English font at 1440p, including the experimental Vulkan caption.
		var api = VideoLayout.choice(322, 0, 64, 146);
		assertEquals(0, api.drop());
		assertTrue(api.width() >= 146 + 26);
		assertTrue(api.width() + 64 + 27 <= 322);
		assertTrue(VideoLayout.choice(237, 0, 64, 146).drop() > 0);
		for (int[] text : new int[][]{{112, 48}, {114, 50}, {147, 28}, {124, 56}, {143, 20}}) {
			var wide = VideoLayout.slider(322, 0, text[0], text[1], 0);
			assertEquals(0, wide.drop());
			assertTrue(wide.width() + 35 + text[0] + text[1] <= 322);
			var compact = VideoLayout.slider(237, 0, text[0], text[1], 0);
			assertTrue(compact.drop() > 0);
			assertEquals(237 - 19, compact.width());
		}
	}

	@Test
	void stackedTrackClearsParentGuideAndRefreshButton() {
		assertEquals(VideoLayout.slider(237, 0, 82, 51, 0), VideoLayout.slider(237, 0, 80, 22, 0));
		var track = VideoLayout.slider(280, 8, 134, 54, 20);
		assertTrue(track.drop() > 0);
		assertEquals(280 - 19 - 8 - 20, track.width());
		assertEquals(128, VideoLayout.slider(322, 0, 74, 39, 20).width());
		assertEquals(0, VideoLayout.slider(322, 0, 74, 39, 20).drop());
	}

	@Test
	void refreshButtonHasItsOwnHitAreaBeforeTheMinusButton() {
		int left = 150;
		assertFalse(SettingRow.Slider.overMatch(left - 20.1, left));
		assertTrue(SettingRow.Slider.overMatch(left - 20, left));
		assertTrue(SettingRow.Slider.overMatch(left - 2.1, left));
		assertFalse(SettingRow.Slider.overMatch(left - 2, left));
		assertFalse(SettingRow.Slider.overMatch(left, left));
	}

	@Test
	void intervalPreviewComparesFramePeriodsOnTheSameScale() {
		assertEquals(120, FrameIntervalPreview.barWidth(120, 240, 120));
		assertEquals(60, FrameIntervalPreview.barWidth(240, 120, 120));
		assertEquals(120, FrameIntervalPreview.barWidth(144, 144, 120));
		assertEquals(0, FrameIntervalPreview.barWidth(0, 240, 120));
		assertEquals(120, FrameIntervalPreview.barWidth(240, 0, 120));
		assertEquals(1, FrameIntervalPreview.barWidth(1000, 10, 100));
	}

	@Test
	void monitorMatchRequiresARealSupportedRate() {
		for (int hz : new int[]{60, 144, 165, 237, 240, 360, 1000}) {
			assertTrue(FrameRateLimitBinding.canMatch(hz));
		}
		for (int hz : new int[]{-1, 0, 9, 1001}) {
			assertFalse(FrameRateLimitBinding.canMatch(hz));
		}
	}

	@Test
	void timelineHoverMatchesEveryRenderedColumnAtAllPanelWidths() {
		int bins = com.ephemera.core.diagnostics.FrameHitches.Timeline.BINS;
		for (int width = 132; width <= 182; width++) {
			assertEquals(-1, HitchChart.binAt(-1, width));
			assertEquals(-1, HitchChart.binAt(width, width));
			for (int bin = 0; bin < bins; bin++) {
				for (int px = bin * width / bins; px < (bin + 1) * width / bins; px++) {
					assertEquals(bin, HitchChart.binAt(px, width));
				}
			}
		}
	}

	@Test
	void focusAvoidsTheFadeWhileKeepingTheSectionTitleInView() {
		assertEquals(38, VideoLayout.revealOffset(0, 100, 110, 18, 0, 10));
		assertEquals(80, VideoLayout.revealOffset(108, 100, 110, 18, 20, 10));
		assertEquals(60, VideoLayout.revealOffset(60, 100, 110, 18, 20, 10));
		assertEquals(0, VideoLayout.revealOffset(50, 100, 20, 18, 20, 10));
		assertEquals(99, VideoLayout.revealOffset(80, 20, 100, 18, 20, 10));
	}

	@Test
	void descriptionsFitBesideControlsAtTypicalDesktopScales() {
		for (int w : new int[]{640, 800, 854, 960, 1280}) {
			int h = w * 9 / 16;
			var layout = VideoLayout.measure(w, h, 120);
			assertTrue(layout.helpWidth() >= 150);
			assertTrue(layout.listWidth() >= 280);
			assertTrue(layout.width() <= w - 16);
			assertEquals(layout.width(), layout.listWidth() + layout.railWidth() + layout.helpWidth() + 2 * VideoLayout.GAP);
		}
	}

	@Test
	void narrowWindowsKeepTheControlsAndUseFloatingHelp() {
		for (int w : new int[]{240, 320, 360, 427, 480}) {
			var layout = VideoLayout.measure(w, 240, 200);
			assertEquals(0, layout.helpWidth());
			assertTrue(layout.listWidth() >= Math.min(115, w - 125));
			assertTrue(layout.width() <= w - 16);
			assertEquals(layout.width(), layout.listWidth() + layout.railWidth() + VideoLayout.GAP);
		}
	}
}
