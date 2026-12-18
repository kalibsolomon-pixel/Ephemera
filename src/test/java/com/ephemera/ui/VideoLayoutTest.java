package com.ephemera.ui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class VideoLayoutTest {
	@Test
	void roundedMasksMirrorAcrossPixelBoundariesAtEveryScale() {
		for (int scale = 1; scale <= 6; scale++) {
			for (int radius = scale; radius <= 10 * scale; radius += scale) {
				int partial = 0;
				for (int x = 0; x < radius; x++) {
					for (int y = 0; y < radius; y++) {
						int alpha = VideoSurface.coverage(x, y, radius);
						assertEquals(alpha, VideoSurface.coverage(-1 - x, y, radius));
						assertEquals(alpha, VideoSurface.coverage(x, -1 - y, radius));
						assertEquals(alpha, VideoSurface.coverage(y, x, radius));
						assertTrue(VideoSurface.coverage(x, y, radius - scale) <= alpha);
						if (alpha > 0 && alpha < 255) partial++;
					}
				}
				assertTrue(partial > 0);
			}
		}
	}

	@Test
	void segmentedButtonsShareRoundingAndKeepBothEndInsets() {
		for (int width = 120; width <= 125; width++) {
			for (int count = 2; count <= 3; count++) {
				int start = 17;
				for (int i = 0; i < count; i++) {
					int left = SettingRow.Choice.segmentPillX(17, width, count, i);
					int w = SettingRow.Choice.segmentPillW(17, width, count, left);
					assertEquals(start + 1, left);
					assertEquals((int) Math.round((i + 1) * (double) width / count), left + w + 1 - 17);
					start = left + w + 1;
				}
				assertEquals(17 + width, start);
			}
		}
	}

	@Test
	void widerSliderValuesLeaveTheTrackStartAligned() {
		int regular = VideoLayout.slider(330, 0, 65, 58, 0).width();
		for (int value : new int[]{79, 94, 96}) {
			int wide = VideoLayout.slider(330, 0, 65, value, 0).width();
			assertEquals(regular + 58, wide + value);
		}
	}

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
	void desktopPanelUsesOnlyTheRailAndOptionsColumn() {
		for (int w : new int[]{640, 800, 854, 960, 1280, 1920}) {
			var layout = VideoLayout.measure(w, 120);
			assertEquals(12, layout.inset());
			assertEquals(472, layout.panelWidth());
			assertEquals(318, layout.listWidth());
			assertEquals(layout.width(), layout.listWidth() + layout.railWidth() + VideoLayout.GAP);
		}
	}

	@Test
	void narrowWindowsKeepTheControlsWithinThePanel() {
		for (int w : new int[]{240, 320, 360, 427, 480, 500}) {
			var layout = VideoLayout.measure(w, 200);
			assertTrue(layout.listWidth() >= Math.min(115, w - 125));
			assertTrue(layout.panelWidth() <= w);
			assertEquals(layout.width(), layout.listWidth() + layout.railWidth() + VideoLayout.GAP);
		}
	}
}
