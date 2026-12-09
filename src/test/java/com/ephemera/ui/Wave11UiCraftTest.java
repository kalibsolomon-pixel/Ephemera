package com.ephemera.ui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Wave 11C UI craft: screen-safe flat mini-tooltips, the gliding rail selection indicator's easing
 * contract, fullscreen mode no longer reading as permanently modified, and the diagnostics HUD box
 * width carrying the accent spine.
 */
final class Wave11UiCraftTest {
	// --- mini-tooltip placement ---

	@Test
	void miniTooltipSitsBelowAndRightOfTheCursor() {
		long pos = UiTheme.miniTooltipPos(100, 100, 80, 20, 400, 300);
		assertEquals(108, (int) (pos >> 32), "8 px right of the cursor");
		assertEquals(112, (int) pos, "12 px below the cursor");
		// Near the top left of the screen the cursor offset is left untouched.
		long near = UiTheme.miniTooltipPos(60, 40, 60, 20, 400, 240);
		assertEquals(68, (int) (near >> 32));
		assertEquals(52, (int) near);
	}

	@Test
	void miniTooltipFlipsLeftOfTheCursorAtTheRightEdge() {
		// x + boxW would leave the screen and the left side has room: flip instead of clamping far away.
		assertEquals(112, (int) (UiTheme.miniTooltipPos(200, 100, 80, 20, 240, 300) >> 32),
			"flipped to cursor - boxW - 8");
		// A tooltip that still fits on the right of the cursor stays there.
		assertEquals(178, (int) (UiTheme.miniTooltipPos(170, 100, 50, 20, 240, 300) >> 32));
		// Flipping is skipped when the left side has no room either.
		assertEquals(16, (int) (UiTheme.miniTooltipPos(370, 50, 380, 20, 400, 240) >> 32),
			"no room on either side: clamped to the right margin");
	}

	@Test
	void miniTooltipFlipsAboveCursorAtBottomEdgeAndClampsMargins() {
		// Bottom edge: flips above the cursor (mouseY - boxH - 4) so it never covers the pointer or toolbar text.
		assertEquals(230 - 20 - 4, (int) UiTheme.miniTooltipPos(100, 230, 60, 20, 400, 240));
		// A box wider than the screen still floors at the left margin.
		assertEquals(4, (int) (UiTheme.miniTooltipPos(0, 50, 93, 20, 100, 240) >> 32));
		// A box taller than the screen pins to the top margin.
		assertEquals(4, (int) UiTheme.miniTooltipPos(100, 200, 60, 300, 400, 240));
	}

	// --- gliding rail selection indicator ---

	@Test
	void tabIndicatorGlidesAndConverges() {
		double y = 0;
		for (int i = 0; i < 400 && y != 40.0; i++) {
			y = UiTheme.approach(y, 40.0, 0.25);
		}
		assertEquals(40.0, y, "the indicator reaches its tab and snaps");
		double step = UiTheme.approach(0, 40.0, 1 / 60.0);
		assertTrue(step > 0 && step < 40.0, "mid-flight it glides, never jumps or overshoots");
		assertEquals(40.0, UiTheme.approach(40.0, 40.0, 0.25), "already at its tab: stays put");
	}

	// --- fullscreen modified semantics ---

	@Test
	void fullscreenModeReadsVanillaFlagsExactly() {
		assertEquals(FullscreenModeBinding.Mode.WINDOWED, FullscreenModeBinding.modeOf(false, false));
		assertEquals(FullscreenModeBinding.Mode.WINDOWED, FullscreenModeBinding.modeOf(false, true),
			"exclusiveFullscreen alone does not make a fullscreen mode");
		assertEquals(FullscreenModeBinding.Mode.BORDERLESS, FullscreenModeBinding.modeOf(true, false));
		assertEquals(FullscreenModeBinding.Mode.EXCLUSIVE, FullscreenModeBinding.modeOf(true, true));
	}

	@Test
	void fullscreenPillMatchesResetTargetAndOpeningMode() {
		FullscreenModeBinding.captureOpeningMode(FullscreenModeBinding.Mode.BORDERLESS);
		assertFalse(FullscreenModeBinding.isModified(FullscreenModeBinding.Mode.BORDERLESS),
			"a borderless player is not modified just by having the screen open");
		assertTrue(FullscreenModeBinding.isModified(FullscreenModeBinding.Mode.EXCLUSIVE),
			"switching to another non-default mode marks it modified");
		// Resetting to defaultValue() (WINDOWED) clears the modified pill so Reset Page doesn't stick.
		assertFalse(FullscreenModeBinding.isModified(FullscreenModeBinding.Mode.WINDOWED));
		FullscreenModeBinding.captureOpeningMode(FullscreenModeBinding.Mode.WINDOWED);
		assertFalse(FullscreenModeBinding.isModified(FullscreenModeBinding.Mode.WINDOWED));
		assertTrue(FullscreenModeBinding.isModified(FullscreenModeBinding.Mode.BORDERLESS));
	}

	// --- HUD accent spine ---

	@Test
	void hudBoxWidthCoversTextPaddingAndAccentSpine() {
		assertEquals(120, DiagnosticsHud.snappedBoxWidth(110, 0), "110 text + 2*3 padding + 2 spine = 118 -> 120");
		assertEquals(120, DiagnosticsHud.snappedBoxWidth(105, 0), "113 rounds up to the next bucket");
		assertEquals(8, DiagnosticsHud.snappedBoxWidth(0, 0), "an empty HUD keeps its minimal quantized box");
	}

	@Test
	void hudBoxWidthNeverClipsTextWithTheSpine() {
		int current = 88;
		for (int w = 0; w < 400; w += 3) {
			int next = DiagnosticsHud.snappedBoxWidth(w, current);
			assertTrue(next >= w + 8, "width " + w + " must fit text, padding, and the spine, got " + next);
			current = next;
		}
	}

	// --- narrower settings frame & point-line graph plotting ---

	@Test
	void settingsFrameWidthStaysCompactOnWideScreensAndFitsSmallWindows() {
		assertEquals(520, EphemeraSettingsScreen.frameWidth(800, 450), "1600x900 @ GUI scale 2 caps at 520 px");
		assertEquals(520, EphemeraSettingsScreen.frameWidth(960, 540), "1920x1080 @ GUI scale 2 stays centered at 520 px");
		assertEquals(520, EphemeraSettingsScreen.frameWidth(640, 360), "1280x720 @ GUI scale 2 fits 520 px comfortably");
		int small = EphemeraSettingsScreen.frameWidth(427, 240);
		assertTrue(small >= 280 && small < 427 - 32, "small window shrinks smoothly with margins: " + small);
		int tiny = EphemeraSettingsScreen.frameWidth(240, 180);
		assertTrue(tiny > 0 && tiny <= 224, "tiny window never overflows screen width: " + tiny);
	}

	@Test
	void frametimeGraphPlotYMapsAndClampsWithinPlotBounds() {
		assertEquals(40, SettingRow.FrametimeGraph.plotY(0f, 20f, 10, 40), "0 ms sits on the bottom baseline");
		assertEquals(10, SettingRow.FrametimeGraph.plotY(20f, 20f, 10, 40), "full scale sits on the top bound");
		assertEquals(25, SettingRow.FrametimeGraph.plotY(10f, 20f, 10, 40), "half scale sits midway");
		assertEquals(10, SettingRow.FrametimeGraph.plotY(99f, 20f, 10, 40), "spikes above scale clamp to yMin");
		assertEquals(40, SettingRow.FrametimeGraph.plotY(-5f, 20f, 10, 40), "negative inputs clamp to yMax");
	}
}
