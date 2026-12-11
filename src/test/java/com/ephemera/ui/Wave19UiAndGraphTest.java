package com.ephemera.ui;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class Wave19UiAndGraphTest {
	@Test
	void hoveredSampleIndexMapsCursorToNearestPlottedSample() {
		// 10 samples ending at x=200 with step=5 => x positions 155, 160, ..., 200.
		int rightPx = 200;
		int step = 5;
		int count = 10;
		int left = 100;
		int right = 204;

		assertEquals(9, SettingRow.FrametimeGraph.hoveredSampleIndex(200, rightPx, step, count, left, right));
		assertEquals(9, SettingRow.FrametimeGraph.hoveredSampleIndex(203, rightPx, step, count, left, right));
		assertEquals(8, SettingRow.FrametimeGraph.hoveredSampleIndex(195, rightPx, step, count, left, right));
		assertEquals(0, SettingRow.FrametimeGraph.hoveredSampleIndex(155, rightPx, step, count, left, right));
		// Cursor inside plot but left of earliest sample clamps to oldest sample (0).
		assertEquals(0, SettingRow.FrametimeGraph.hoveredSampleIndex(110, rightPx, step, count, left, right));
		// Outside plot bounds or empty count returns -1.
		assertEquals(-1, SettingRow.FrametimeGraph.hoveredSampleIndex(99, rightPx, step, count, left, right));
		assertEquals(-1, SettingRow.FrametimeGraph.hoveredSampleIndex(204, rightPx, step, count, left, right));
		assertEquals(-1, SettingRow.FrametimeGraph.hoveredSampleIndex(180, rightPx, step, 0, left, right));
	}

	@Test
	void formatHoveredSampleFormatsMillisecondsAndImpliedFps() {
		assertEquals("1.42 ms · 704 FPS", SettingRow.FrametimeGraph.formatHoveredSample(1.42f));
		assertEquals("16.67 ms · 60 FPS", SettingRow.FrametimeGraph.formatHoveredSample(16.67f));
		assertEquals("0.00 ms", SettingRow.FrametimeGraph.formatHoveredSample(0.0f));
		assertEquals("0.00 ms", SettingRow.FrametimeGraph.formatHoveredSample(Float.NaN));
	}

	@Test
	void langFileCoversWave19Keys() throws Exception {
		JsonObject lang;
		try (InputStream in = Wave19UiAndGraphTest.class.getResourceAsStream("/assets/ephemera/lang/en_us.json")) {
			assertNotNull(in);
			lang = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
		}
		for (String key : List.of(
			"ephemera.option.visualSmoothEyeHeight",
			"ephemera.tooltip.visualSmoothEyeHeight"
		)) {
			assertTrue(lang.has(key), "Missing Wave 19 translation key: " + key);
		}
	}
}
