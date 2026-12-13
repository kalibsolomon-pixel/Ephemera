package com.ephemera.ui;

import com.ephemera.core.config.EphemeraConfig;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.network.chat.Component;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class Wave13UiAndVisualsTest {
	@Test
	void explainedReadingsAreSearchableAndKeyboardAccessibleWithoutBecomingButtons() {
		var row = new SettingRow.Stat("ephemera.stat.hitches", () -> "0", () -> 0);
		assertFalse(row.focusable());
		assertNull(row.title());
		row.hintWhen(() -> Component.literal("Frame timing"));
		assertTrue(row.focusable());
		assertFalse(row.interactive());
		assertNotNull(row.title());
		assertEquals("Frame timing", row.description().getString());
	}

	@Test
	void hudCornerOffsetsAvoidStatusEffectsAndOpenChat() {
		assertEquals(0, DiagnosticsHud.cornerOffsetY(EphemeraConfig.DiagnosticsHudCorner.TOP_RIGHT, false, false, false));
		assertEquals(26, DiagnosticsHud.cornerOffsetY(EphemeraConfig.DiagnosticsHudCorner.TOP_RIGHT, true, false, false));
		assertEquals(52, DiagnosticsHud.cornerOffsetY(EphemeraConfig.DiagnosticsHudCorner.TOP_RIGHT, true, true, false));
		assertEquals(52, DiagnosticsHud.cornerOffsetY(EphemeraConfig.DiagnosticsHudCorner.TOP_RIGHT, false, true, false));
		assertEquals(0, DiagnosticsHud.cornerOffsetY(EphemeraConfig.DiagnosticsHudCorner.TOP_LEFT, true, true, true));
		assertEquals(0, DiagnosticsHud.cornerOffsetY(EphemeraConfig.DiagnosticsHudCorner.BOTTOM_LEFT, false, false, false));
		assertEquals(20, DiagnosticsHud.cornerOffsetY(EphemeraConfig.DiagnosticsHudCorner.BOTTOM_LEFT, false, false, true));
		assertEquals(0, DiagnosticsHud.cornerOffsetY(EphemeraConfig.DiagnosticsHudCorner.BOTTOM_RIGHT, true, true, true));
	}

	@Test
	void sliderCoarseStepScalesProportionallyWithTotalStops() {
		assertEquals(5, SettingRow.Slider.coarseStepCount(0));
		assertEquals(5, SettingRow.Slider.coarseStepCount(10));
		assertEquals(5, SettingRow.Slider.coarseStepCount(40));
		assertEquals(6, SettingRow.Slider.coarseStepCount(59)); // Spin tail (100..3000 by 50)
		assertEquals(10, SettingRow.Slider.coarseStepCount(100));
	}

	@Test
	void disabledDependentOptionRowStaysFocusableForKeyboardInspection() {
		EphemeraConfig cfg = new EphemeraConfig();
		cfg.framePacerEnabled = false;
		SettingRow.Toggle row = new SettingRow.Toggle(
			new Binding.Config<>(cfg, "framePacerLowLatency", v -> v ? "On" : "Off"));
		row.dependsOn("framePacerEnabled", () -> cfg.framePacerEnabled);

		assertFalse(row.enabled());
		assertFalse(row.interactive());
		assertTrue(row.focusable(), "Disabled option row must stay focusable so keyboard users can read why it is off");

		cfg.framePacerEnabled = true;
		assertTrue(row.enabled());
		assertTrue(row.interactive());
		assertTrue(row.focusable());
	}

	@Test
	void langFileCoversWave13UiKeys() throws Exception {
		JsonObject lang;
		try (InputStream in = Wave13UiAndVisualsTest.class.getResourceAsStream("/assets/ephemera/lang/en_us.json")) {
			assertNotNull(in, "en_us.json must be on the test classpath");
			lang = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
		}
		for (String key : List.of("ephemera.ui.requires", "ephemera.ui.restartList", "ephemera.ui.shaderList", "ephemera.ui.resetHint")) {
			assertTrue(lang.has(key), "Missing Wave 13 translation key: " + key);
		}
	}
}
