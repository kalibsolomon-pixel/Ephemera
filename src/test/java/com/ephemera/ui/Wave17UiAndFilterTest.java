package com.ephemera.ui;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class Wave17UiAndFilterTest {
	@Test
	void emptyResultsCopyMatchesActiveFilter() {
		assertEquals("ephemera.ui.noModified", EphemeraSettingsScreen.emptyResultsKey(":modified"));
		assertEquals("ephemera.ui.noRestart", EphemeraSettingsScreen.emptyResultsKey(":restart"));
		assertEquals("ephemera.ui.noShaders", EphemeraSettingsScreen.emptyResultsKey(":shaders"));
		assertEquals("ephemera.ui.noResults", EphemeraSettingsScreen.emptyResultsKey("fog"));
		assertEquals("ephemera.ui.noResults", EphemeraSettingsScreen.emptyResultsKey(""));
	}

	@Test
	void emptyStateChipsExcludeActiveFilter() {
		assertEquals(List.of(":modified", ":restart", ":shaders"), EphemeraSettingsScreen.emptyStateChips("fog"));
		assertEquals(List.of(":restart", ":shaders"), EphemeraSettingsScreen.emptyStateChips(":modified"));
		assertEquals(List.of(":modified", ":shaders"), EphemeraSettingsScreen.emptyStateChips(":RESTART"));
		assertEquals(List.of(":modified", ":restart"), EphemeraSettingsScreen.emptyStateChips(":shaders"));
	}

	@Test
	void filterSuggestionCompletesPrefixOnly() {
		assertEquals("modified", EphemeraSettingsScreen.filterSuggestion(":"));
		assertEquals("odified", EphemeraSettingsScreen.filterSuggestion(":m"));
		assertEquals("estart", EphemeraSettingsScreen.filterSuggestion(":r"));
		assertEquals("haders", EphemeraSettingsScreen.filterSuggestion(":S"));
		assertNull(EphemeraSettingsScreen.filterSuggestion(":modified"));
		assertNull(EphemeraSettingsScreen.filterSuggestion(":restart"));
		assertNull(EphemeraSettingsScreen.filterSuggestion(":shaders"));
		assertNull(EphemeraSettingsScreen.filterSuggestion(":unknown"));
		assertNull(EphemeraSettingsScreen.filterSuggestion("fog"));
		assertNull(EphemeraSettingsScreen.filterSuggestion(""));
		assertNull(EphemeraSettingsScreen.filterSuggestion(null));
	}

	@Test
	void fitChipCountPreventsNarrowCardOverflow() {
		int[] widths = {58, 50, 52};
		// All three chips fit when room >= 168 (58 + 4 + 50 + 4 + 52)
		assertEquals(3, EphemeraSettingsScreen.fitChipCount(widths, 4, 200));
		assertEquals(3, EphemeraSettingsScreen.fitChipCount(widths, 4, 168));
		// Narrow 320px layout (~122px interior): fits first two chips cleanly, never spills out
		assertEquals(2, EphemeraSettingsScreen.fitChipCount(widths, 4, 122));
		// Ultra-narrow: fits one or zero
		assertEquals(1, EphemeraSettingsScreen.fitChipCount(widths, 4, 60));
		assertEquals(0, EphemeraSettingsScreen.fitChipCount(widths, 4, 40));
	}

	@Test
	void langFileCoversWave17Keys() throws Exception {
		JsonObject lang;
		try (InputStream in = Wave17UiAndFilterTest.class.getResourceAsStream("/assets/ephemera/lang/en_us.json")) {
			assertNotNull(in, "en_us.json must be on the test classpath");
			lang = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
		}
		for (String key : List.of(
			"ephemera.ui.noModified",
			"ephemera.ui.noRestart",
			"ephemera.ui.noShaders",
			"ephemera.option.visualSmoothLightmap",
			"ephemera.tooltip.visualSmoothLightmap"
		)) {
			assertTrue(lang.has(key), "Missing Wave 17 translation key: " + key);
		}
	}
}
