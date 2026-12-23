package com.ephemera.ui;

import com.ephemera.core.config.ConfigStore;
import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.ui.EphemeraSettingsScreen.RestartGate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class OpenGlVideoSettingsTest {
	@Test
	void engineTogglesFollowTheHooksPackagedForThisVersion() {
		var fields = new HashSet<String>();
		for (var row : SettingsTab.ENGINE.rows(new EphemeraConfig(), null)) {
			if (row instanceof SettingRow.OptionRow<?> option) assertTrue(fields.add(option.binding.id()));
		}
		boolean lightmap = getClass().getResource("/com/ephemera/mixin/client/engine/LightmapMixin.class") != null;
		assertEquals(lightmap, fields.contains("engineLightmapCaching"));
		assertEquals(lightmap, RestartGate.RESTART_REQUIRED_FIELDS.contains("engineLightmapCaching"));
		for (String field : List.of("engineDebugHudCache", "engineSoundListenerThrottle", "memoryDeduplicateModels")) {
			assertTrue(fields.contains(field), field);
			assertTrue(RestartGate.RESTART_REQUIRED_FIELDS.contains(field), field);
		}
	}

	@Test
	void cullingPageIncludesDistancesAndParticleLimits() {
		var fields = new HashSet<String>();
		for (var row : SettingsTab.CULLING.rows(new EphemeraConfig(), null)) {
			if (row instanceof SettingRow.OptionRow<?> option) assertTrue(fields.add(option.binding.id()));
		}
		for (String field : List.of("entityOcclusionCulling", "blockEntityOcclusionCulling", "drawDistanceLimits",
				"drawDistancePlayers", "drawDistanceSignText", "drawDistanceParticles", "particleOcclusionCulling",
				"maxParticlesPerSheet")) assertTrue(fields.contains(field), field);
	}

	@Test
	void savingAndReopeningKeepsChangesPendingUntilRestart(@TempDir Path dir) {
		var store = new ConfigStore(dir.resolve("ephemera.json"));
		var running = store.load();
		var pending = store.load();
		var lighting = new Binding.Config<Boolean>(pending, "engineFastLighting", Object::toString);
		lighting.set(!running.engineFastLighting);
		store.save(pending);

		var reopened = store.load();
		assertNotEquals(running.engineFastLighting, reopened.engineFastLighting);
		assertEquals(List.of("engineFastLighting"), RestartGate.changed(running, reopened));
		assertTrue(RestartGate.changed(reopened, store.load()).isEmpty());
	}

	@Test
	void loaderOnlyScreenHasReadableLabelsAndRestartHints() {
		for (SettingsTab page : SettingsTab.values()) {
			assertTrue(VideoResources.has(page.titleKey()), page.titleKey());
			assertTrue(VideoResources.has(page.subtitleKey()), page.subtitleKey());
		}
		for (String field : RestartGate.RESTART_REQUIRED_FIELDS) {
			var binding = new Binding.Config<Boolean>(new EphemeraConfig(), field, Object::toString);
			assertNotEquals("ephemera.option." + field, binding.label().getString());
			assertNotNull(binding.description(), field);
			assertEquals(SettingRow.OptionRow.Gate.RESTART, new SettingRow.Toggle(binding).gate());
		}
	}
}
