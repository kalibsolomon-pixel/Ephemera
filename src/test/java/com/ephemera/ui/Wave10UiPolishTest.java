package com.ephemera.ui;

import com.ephemera.core.config.EphemeraConfig;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Wave 10C polish: peak-preserving HUD sparkline aggregation, snapped HUD box width, the new
 * UiTheme easing and color helpers, per-row restart/shader gates, and the lang file staying in
 * sync with both gates.
 */
final class Wave10UiPolishTest {
	private static final int BARS = 120;
	private static final int INNER_H = 14;
	private static final float GOOD_MS = 8.33f;
	private static final float WARN_MS = 16.67f;

	// --- HUD sparkline aggregation ---

	private static float[] samples(float... values) {
		float[] s = new float[BARS];
		java.util.Arrays.fill(s, 10f);
		for (int i = 0; i < values.length; i += 2) {
			s[(int) values[i]] = values[i + 1];
		}
		return s;
	}

	@Test
	void sparklineKeepsEverySpikeWhenNarrowerThanSamples() {
		// Spikes at the edges and around the widest aggregation boundaries of a 60 px strip.
		float[] s = samples(0, 40f, 1, 40f, 59, 40f, 60, 40f, 118, 40f, 119, 40f);
		int[] colH = new int[60];
		int[] colColor = new int[60];
		float scale = INNER_H / 40f;
		int painted = DiagnosticsHud.aggregateSparkColumns(s, BARS, BARS, 60, INNER_H, scale, GOOD_MS, WARN_MS, colH, colColor);
		assertEquals(60, painted, "every column of a full sample window gets a bar");
		// floor(i * 60 / 120) = i / 2, so the spikes land on columns 0, 29, 30 and 59.
		for (int x : new int[] {0, 29, 30, 59}) {
			assertEquals(INNER_H, colH[x], "spike column " + x + " keeps the stutter height");
			assertEquals(UiTheme.BAD, colColor[x], "spike column " + x + " takes the spike color");
		}
		int calmH = Math.round(10f * scale);
		for (int x = 0; x < 60; x++) {
			if (x == 0 || x == 29 || x == 30 || x == 59) {
				continue;
			}
			assertEquals(calmH, colH[x], "calm column " + x);
			assertEquals(UiTheme.WARN, colColor[x], "calm column " + x + " sits in the 60..120 FPS band");
		}
	}

	@Test
	void sparklineAggregatesToThePeakAndItsColor() {
		// Column 25 receives samples 50..51; put a calm frame and a stutter next to each other.
		float[] s = samples(50, 5f, 51, 30f, 52, 12f);
		int[] colH = new int[60];
		int[] colColor = new int[60];
		DiagnosticsHud.aggregateSparkColumns(s, BARS, BARS, 60, INNER_H, INNER_H / 30f, GOOD_MS, WARN_MS, colH, colColor);
		assertEquals(Math.round(30f * INNER_H / 30f), colH[25], "the tallest sample wins the column");
		assertEquals(UiTheme.BAD, colColor[25], "the peak's own color wins");
		assertEquals(Math.round(12f * INNER_H / 30f), colH[26], "a later calm sample keeps its own column");
		assertEquals(UiTheme.WARN, colColor[26]);
	}

	@Test
	void sparklineNeverDropsTheRoundingOrphanSample() {
		// 100 columns over 120 samples: sample 60 maps to x0 = 50, x1 = 50 — the exact slice the
		// old per-sample loop skipped, silently hiding a stutter.
		float[] s = samples(60, 40f);
		int[] colH = new int[100];
		int[] colColor = new int[100];
		int painted = DiagnosticsHud.aggregateSparkColumns(s, BARS, BARS, 100, INNER_H, INNER_H / 40f, GOOD_MS, WARN_MS, colH, colColor);
		assertTrue(painted >= 51, "the orphan sample paints its column: " + painted);
		assertEquals(INNER_H, colH[50], "sample 60 lands on column floor(60 * 100 / 120)");
		assertEquals(UiTheme.BAD, colColor[50]);
	}

	@Test
	void sparklineStretchesAcrossWiderColumns() {
		// 200 columns over 120 samples: each sample paints its full run, no gaps anywhere.
		float[] s = samples(59, 40f);
		int[] colH = new int[200];
		int[] colColor = new int[200];
		int painted = DiagnosticsHud.aggregateSparkColumns(s, BARS, BARS, 200, INNER_H, INNER_H / 40f, GOOD_MS, WARN_MS, colH, colColor);
		assertEquals(200, painted);
		// floor(59 * 200 / 120) = 98 and the run ends at floor(60 * 200 / 120) = 100.
		for (int x = 98; x < 100; x++) {
			assertEquals(INNER_H, colH[x], "the spike's run covers column " + x);
			assertEquals(UiTheme.BAD, colColor[x]);
		}
		for (int x = 0; x < 200; x++) {
			if (x >= 98 && x < 100) {
				continue;
			}
			assertTrue(colH[x] > 0, "calm samples fill column " + x);
			assertEquals(UiTheme.WARN, colColor[x], "calm column " + x);
		}
	}

	@Test
	void sparklinePartialWindowOnlyPaintsItsPrefix() {
		float[] s = samples(29, 40f);
		int[] colH = new int[60];
		int[] colColor = new int[60];
		int painted = DiagnosticsHud.aggregateSparkColumns(s, 30, BARS, 60, INNER_H, INNER_H / 40f, GOOD_MS, WARN_MS, colH, colColor);
		assertEquals(15, painted, "30 samples span floor((29+1) * 60 / 120) columns");
		assertEquals(INNER_H, colH[14], "the newest spike sits at the window edge");
		assertEquals(0, colH[15], "nothing past the filled prefix");
	}

	@Test
	void sparklineClampsToTheStripAndDefendsBadScales() {
		float[] s = samples(0, 1000f);
		int[] colH = new int[4];
		int[] colColor = new int[4];
		// 30 of 120 samples over 4 columns cover exactly the first column.
		int painted = DiagnosticsHud.aggregateSparkColumns(s, 30, BARS, 4, INNER_H, 10f, GOOD_MS, WARN_MS, colH, colColor);
		assertEquals(1, painted);
		assertEquals(INNER_H, colH[0], "a huge spike clamps to the inner strip height");
		assertEquals(0, colH[1], "nothing past the filled prefix");
	}

	// --- snapped HUD box width ---

	@Test
	void hudBoxWidthGrowsAtOnceInEightPixelBuckets() {
		assertEquals(120, DiagnosticsHud.snappedBoxWidth(110, 0), "text 110 + padding + accent spine rounds up to a fresh 8 px bucket");
		assertEquals(120, DiagnosticsHud.snappedBoxWidth(105, 0));
		assertEquals(8, DiagnosticsHud.snappedBoxWidth(0, 0), "an empty HUD still gets a minimal quantized box");
		assertEquals(120, DiagnosticsHud.snappedBoxWidth(110, 100), "growth applies immediately: text is never clipped");
	}

	@Test
	void hudBoxWidthShrinksLazily() {
		// One bucket of text loss stays put...
		assertEquals(120, DiagnosticsHud.snappedBoxWidth(104, 120));
		// ...and only a two-bucket drop re-anchors the corner.
		assertEquals(104, DiagnosticsHud.snappedBoxWidth(96, 120));
		// Growth after a lazy shrink is still instant.
		assertEquals(120, DiagnosticsHud.snappedBoxWidth(110, 104));
	}

	@Test
	void hudBoxWidthNeverClipsText() {
		int current = 88;
		for (int w = 0; w < 400; w += 3) {
			int next = DiagnosticsHud.snappedBoxWidth(w, current);
			assertTrue(next >= w + 8, "width " + w + " must fit text, padding, and the accent spine, got " + next);
			current = next;
		}
	}

	// --- UiTheme helpers ---

	@Test
	void lerpColorBlendsEveryChannelAndClampsT() {
		assertEquals(0xFF284058, UiTheme.lerpColor(0xFF102030, 0xFF406080, 0.5));
		assertEquals(0x80808080, UiTheme.lerpColor(0x00000000, 0xFFFFFFFF, 0.5), "0.5 * 255 rounds to 128");
		assertEquals(0x40404040, UiTheme.lerpColor(0x00000000, 0xFFFFFFFF, 0.25));
		assertEquals(0xFF102030, UiTheme.lerpColor(0xFF102030, 0xFF406080, 0.0));
		assertEquals(0xFF406080, UiTheme.lerpColor(0xFF102030, 0xFF406080, 1.0));
		assertEquals(0xFF102030, UiTheme.lerpColor(0xFF102030, 0xFF406080, -2.0), "t clamps low");
		assertEquals(0xFF406080, UiTheme.lerpColor(0xFF102030, 0xFF406080, 2.0), "t clamps high");
	}

	@Test
	void withAlphaScalesOnlyTheAlphaChannel() {
		assertEquals(0xFF123456, UiTheme.withAlpha(0xFF123456, 1.0));
		assertEquals(0x00123456, UiTheme.withAlpha(0xFF123456, 0.0));
		assertEquals(0x40123456, UiTheme.withAlpha(0x80123456, 0.5));
		assertEquals(0x20FEDCBA, UiTheme.withAlpha(0x80FEDCBA, 0.25), "rgb passes through untouched");
		assertEquals(0xFF123456, UiTheme.withAlpha(0xFF123456, 3.0), "factor clamps high");
		assertEquals(0x00123456, UiTheme.withAlpha(0xFF123456, -1.0), "factor clamps low");
	}

	@Test
	void approachEpsilonOverloadSnapsTightBlends() {
		// Just past the epsilon: still animating.
		double moving = UiTheme.approach(0.98, 1.0, 1 / 60.0, 0.005);
		assertTrue(moving > 0.98 && moving < 1.0, "mid-blend value is returned un-snapped");
		// Within the epsilon: snapped crisply.
		assertEquals(1.0, UiTheme.approach(0.998, 1.0, 1 / 60.0, 0.005));
		assertEquals(0.0, UiTheme.approach(0.002, 0.0, 1 / 60.0, 0.005));
		double next = UiTheme.approach(0.0, 1.0, 1 / 60.0, 0.005);
		assertTrue(next > 0.0 && next < 1.0);
		assertEquals(0.5, UiTheme.approach(0.5, 0.5, 1 / 60.0, 0.005));
	}

	// --- per-row gates ---

	@Test
	void gateForClassifiesRestartShaderAndLiveFields() {
		for (String field : EphemeraSettingsScreen.RestartGate.RESTART_REQUIRED_FIELDS) {
			assertEquals(SettingRow.OptionRow.Gate.RESTART, SettingRow.OptionRow.gateFor(field), field);
		}
		for (String field : SettingRow.OptionRow.SHADER_FIELDS) {
			assertEquals(SettingRow.OptionRow.Gate.SHADER, SettingRow.OptionRow.gateFor(field), field);
			assertFalse(EphemeraSettingsScreen.RestartGate.requiresRestart(field), field + " must not need a restart too");
		}
		for (String field : new String[] {"framePacerEnabled", "visualDynamicLights", "diagnosticsHudOverlay",
			"chunkBuilderThreads", "leavesCullingMode", "", "some.vanilla.option.id"}) {
			assertEquals(SettingRow.OptionRow.Gate.NONE, SettingRow.OptionRow.gateFor(field), field);
		}
	}

	@Test
	void shaderFieldNeedsReloadTracksEachFieldIndependently() {
		var applied = new EphemeraSettingsScreen.ShaderSettings(true, true, 1.0f, true, false);
		var fogFlipped = new EphemeraSettingsScreen.ShaderSettings(false, true, 1.0f, true, false);
		assertTrue(EphemeraSettingsScreen.ShaderSettings.fieldNeedsReload(applied, fogFlipped, false, "visualSmoothFog"));
		assertFalse(EphemeraSettingsScreen.ShaderSettings.fieldNeedsReload(applied, fogFlipped, false, "visualGradientDithering"));
		assertFalse(EphemeraSettingsScreen.ShaderSettings.fieldNeedsReload(applied, fogFlipped, false, "visualAtmosphericHorizon"));
		// Enabling held world light needs a reload off mesh shaders, not on mesh shaders.
		var heldOn = new EphemeraSettingsScreen.ShaderSettings(true, true, 1.0f, true, true);
		assertTrue(EphemeraSettingsScreen.ShaderSettings.fieldNeedsReload(applied, heldOn, false, "visualHeldWorldLight"));
		assertFalse(EphemeraSettingsScreen.ShaderSettings.fieldNeedsReload(applied, heldOn, true, "visualHeldWorldLight"));
		// Disabling held world light is live (no reload needed).
		assertFalse(EphemeraSettingsScreen.ShaderSettings.fieldNeedsReload(heldOn, applied, false, "visualHeldWorldLight"));
	}

	// --- lang file invariants ---

	private static final Pattern KEY = Pattern.compile("\"(ephemera\\.[A-Za-z0-9_.]+)\"\\s*:");

	private static JsonObject lang() {
		try {
			String json = Files.readString(Path.of("src/client/resources/assets/ephemera/lang/en_us.json"), StandardCharsets.UTF_8);
			return JsonParser.parseString(json).getAsJsonObject();
		} catch (IOException e) {
			throw new IllegalStateException(e);
		}
	}

	@Test
	void langFileHasNoDuplicateOrDriftingKeys() {
		try {
			String json = Files.readString(Path.of("src/client/resources/assets/ephemera/lang/en_us.json"), StandardCharsets.UTF_8);
			Matcher m = KEY.matcher(json);
			Set<String> seen = new HashSet<>();
			while (m.find()) {
				String key = m.group(1);
				assertTrue(seen.add(key), "duplicate lang key: " + key);
			}
			JsonObject obj = lang();
			assertEquals(obj.size(), seen.size(), "every JSON member must parse as an ephemera.* key");
			// Any tooltip for a single-segment config-style name must point at a real config field,
			// except action rows (which have a matching ephemera.action.<name> entry).
			for (String key : obj.keySet()) {
				if (!key.startsWith("ephemera.tooltip.")) {
					continue;
				}
				String name = key.substring("ephemera.tooltip.".length());
				if (name.indexOf('.') >= 0 || obj.has("ephemera.action." + name)) {
					continue;
				}
				assertDoesNotThrow(() -> EphemeraConfig.class.getField(name), key + " points at a nonexistent config field");
			}
		} catch (IOException e) {
			throw new IllegalStateException(e);
		}
	}

	@Test
	void langFileCoversBothGatesAndHasNoUnusedReloadKey() {
		Map<String, String> lang = lang().entrySet().stream()
			.collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, e -> e.getValue().getAsString()));
		// Every restart-gated field is explained to the player, with "Restart required." wording.
		for (String field : EphemeraSettingsScreen.RestartGate.RESTART_REQUIRED_FIELDS) {
			String tooltip = lang.get("ephemera.tooltip." + field);
			assertNotNull(tooltip, "missing tooltip for " + field);
			assertTrue(tooltip.contains("Restart required"), field + " tooltip must state the restart cost");
			assertNotNull(lang.get("ephemera.option." + field), "missing label for " + field);
		}
		for (String field : SettingRow.OptionRow.SHADER_FIELDS) {
			assertNotNull(lang.get("ephemera.option." + field), "missing label for " + field);
			assertNotNull(lang.get("ephemera.tooltip." + field), "missing tooltip for " + field);
		}
		// The tooltip status tags exist...
		assertEquals("Restart required", lang.get("ephemera.ui.gate.restart"));
		assertEquals("Shader reload", lang.get("ephemera.ui.gate.shader"));
		// ...and the superseded key is gone: the shader-reload row uses ephemera.action.reloadShaders.
		assertFalse(lang.containsKey("ephemera.ui.reloadShaders"), "ephemera.ui.reloadShaders is unreferenced");
		assertNotNull(lang.get("ephemera.action.reloadShaders"));
		assertNotNull(lang.get("ephemera.tooltip.reloadShaders"));
		for (String key : List.of("javaHint.title", "javaHint.message", "javaHint.message.aurora", "javaHint.copy",
				"javaHint.later", "action.copyJavaSettings", "action.copyJavaSettings.copied", "tooltip.copyJavaSettings")) {
			assertNotNull(lang.get("ephemera." + key), "missing label for " + key);
		}
	}
}
