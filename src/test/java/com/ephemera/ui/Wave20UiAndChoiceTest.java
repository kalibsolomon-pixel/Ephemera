package com.ephemera.ui;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class Wave20UiAndChoiceTest {
	@Test
	void segmentedChoicePillGlidesWithinBounds() {
		int cx = 100;
		int cw = 120;
		int count = 3; // 40px per segment

		int x0 = SettingRow.Choice.segmentPillX(cx, cw, count, 0.0);
		int xMid = SettingRow.Choice.segmentPillX(cx, cw, count, 1.0);
		int xHalf = SettingRow.Choice.segmentPillX(cx, cw, count, 0.5);
		int xLast = SettingRow.Choice.segmentPillX(cx, cw, count, 2.0);

		assertEquals(101, x0);
		assertEquals(141, xMid);
		assertEquals(121, xHalf);
		assertEquals(181, xLast);

		// Clamped out-of-range indices never overflow the sunken control track.
		assertEquals(x0, SettingRow.Choice.segmentPillX(cx, cw, count, -5.0));
		assertEquals(xLast, SettingRow.Choice.segmentPillX(cx, cw, count, 9.0));
		int wLast = SettingRow.Choice.segmentPillW(cx, cw, count, xLast);
		assertTrue(xLast + wLast <= cx + cw - 1);
	}

	@Test
	void langFileCoversWave20Keys() throws Exception {
		JsonObject lang;
		try (InputStream in = Wave20UiAndChoiceTest.class.getResourceAsStream("/assets/ephemera/lang/en_us.json")) {
			assertNotNull(in);
			lang = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
		}
		for (String key : List.of(
			"ephemera.option.visualSmoothFov",
			"ephemera.tooltip.visualSmoothFov"
		)) {
			assertTrue(lang.has(key), "Missing Wave 20 translation key: " + key);
		}
	}
}
