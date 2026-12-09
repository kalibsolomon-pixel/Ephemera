package com.ephemera.ui;

import com.ephemera.core.config.EphemeraConfig;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class Wave4UiSettingsStateTest {
	@Test
	void everyRestartGatedFieldExistsAndIsDetectedBothWays() {
		EphemeraConfig startup = new EphemeraConfig();
		for (String field : EphemeraSettingsScreen.RestartGate.RESTART_REQUIRED_FIELDS) {
			EphemeraConfig current = new EphemeraConfig();
			assertDoesNotThrow(() -> EphemeraConfig.class.getField(field), field);
			try {
				var f = EphemeraConfig.class.getField(field);
				f.setBoolean(current, !f.getBoolean(startup));
			} catch (ReflectiveOperationException e) {
				fail(e);
			}
			assertEquals(List.of(field), EphemeraSettingsScreen.RestartGate.changed(startup, current), field);
		}
		// The startup snapshot keeps every gated value, so an unchanged config needs no restart.
		assertEquals(List.of(), EphemeraSettingsScreen.RestartGate.changed(EphemeraSettingsScreen.RestartGate.copyGated(startup), startup));
	}

	@Test
	void liveFieldsNeverAskForRestart() {
		EphemeraConfig startup = new EphemeraConfig();
		EphemeraConfig current = new EphemeraConfig();
		current.visualSmoothFog = !startup.visualSmoothFog;
		current.terrainFogOcclusion = !startup.terrainFogOcclusion;
		current.framePacerEnabled = !startup.framePacerEnabled;
		assertTrue(EphemeraSettingsScreen.RestartGate.changed(startup, current).isEmpty());
		assertTrue(EphemeraSettingsScreen.RestartGate.requiresRestart("terrainEngineEnabled"));
		assertTrue(EphemeraSettingsScreen.RestartGate.requiresRestart("terrainVulkanMeshShaders"));
		assertFalse(EphemeraSettingsScreen.RestartGate.requiresRestart("visualDynamicLights"));
	}

	@Test
	void shaderReloadOnlyForChangesThatNeedIt() {
		EphemeraConfig cfg = new EphemeraConfig();
		cfg.visualHeldWorldLight = true;
		var applied = EphemeraSettingsScreen.ShaderSettings.from(cfg);

		cfg.visualHeldWorldLight = false;
		assertFalse(EphemeraSettingsScreen.ShaderSettings.needsReload(applied, EphemeraSettingsScreen.ShaderSettings.from(cfg), false),
			"turning held light off is live");

		var appliedOff = EphemeraSettingsScreen.ShaderSettings.from(cfg);
		cfg.visualHeldWorldLight = true;
		var on = EphemeraSettingsScreen.ShaderSettings.from(cfg);
		assertTrue(EphemeraSettingsScreen.ShaderSettings.needsReload(appliedOff, on, false));
		assertFalse(EphemeraSettingsScreen.ShaderSettings.needsReload(appliedOff, on, true), "mesh shaders switch modules live");

		cfg.visualSmoothFog = !cfg.visualSmoothFog;
		assertTrue(EphemeraSettingsScreen.ShaderSettings.needsReload(on, EphemeraSettingsScreen.ShaderSettings.from(cfg), true));
		cfg.visualSmoothFog = !cfg.visualSmoothFog;
		cfg.visualDitherStrength += 0.25f;
		assertTrue(EphemeraSettingsScreen.ShaderSettings.needsReload(on, EphemeraSettingsScreen.ShaderSettings.from(cfg), false));
	}
}
