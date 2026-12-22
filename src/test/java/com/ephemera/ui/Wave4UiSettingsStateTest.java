package com.ephemera.ui;

import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.render.backend.VulkanModernCapabilities;
import com.ephemera.render.backend.VulkanModernCapabilities.PresentMode;
import com.google.gson.JsonParser;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class Wave4UiSettingsStateTest {
	@Test
	void tearFreeToggleTracksSurfaceChangesWithoutLosingThePreference() {
		PresentMode original = VulkanModernCapabilities.presentMode();
		boolean mailbox = VulkanModernCapabilities.canSwitchMailbox();
		boolean fallback = VulkanModernCapabilities.canSwitchTearFree();
		try {
			var config = new EphemeraConfig();
			config.backendVulkanTearFreeUncapped = true;
			var row = SettingsTab.tearFreeFallback(config);
			VulkanModernCapabilities.setPresentMode(PresentMode.UNKNOWN);
			assertFalse(row.enabled());
			VulkanModernCapabilities.setPresentMode(PresentMode.MAILBOX, true, false);
			assertFalse(row.enabled());
			VulkanModernCapabilities.setPresentMode(PresentMode.FIFO_LATEST_READY, false, false);
			assertFalse(row.enabled(), "VSync on");
			VulkanModernCapabilities.setPresentMode(PresentMode.IMMEDIATE, false, true);
			assertTrue(row.enabled());
			VulkanModernCapabilities.setPresentMode(PresentMode.FIFO_LATEST_READY, false, true);
			assertTrue(row.enabled(), "can switch back to Immediate");
			assertTrue(config.backendVulkanTearFreeUncapped);
		} finally {
			VulkanModernCapabilities.setPresentMode(original, mailbox, fallback);
		}
	}

	@Test
	void presentModeLabelsCoverBothPreferencesAndTheImmediateStatus() throws Exception {
		try (var stream = getClass().getResourceAsStream("/assets/ephemera/lang/en_us.json")) {
			assertNotNull(stream);
			var lang = JsonParser.parseReader(new InputStreamReader(stream, StandardCharsets.UTF_8)).getAsJsonObject();
			assertTrue(lang.has("ephemera.option.backendVulkanMailboxUncapped"));
			assertTrue(lang.has("ephemera.option.backendVulkanTearFreeUncapped"));
			assertTrue(lang.has("ephemera.present.immediate"));
			assertFalse(lang.has("ephemera.present.latest"));
		}
	}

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

	/**
	 * {@link EphemeraSettingsScreen.RestartGate#required} is the single source of truth: a changed
	 * restart-gated field asks for a restart unless it is the HUD cache another mod blocks, and the
	 * stood-down HUD cache mixin still catches its opt-in flip.
	 */
	@Test
	void hudCacheRestartGateHasASingleSourceOfTruth() throws ReflectiveOperationException {
		EphemeraSettingsScreen.RestartGate.capture(new EphemeraConfig());
		var startupField = EphemeraSettingsScreen.RestartGate.class.getDeclaredField("startupConfig");
		startupField.setAccessible(true);
		EphemeraConfig originalStartup = (EphemeraConfig) startupField.get(null);
		EphemeraConfig cacheOnStartup = new EphemeraConfig();
		cacheOnStartup.guiHudFrameCache = true;
		startupField.set(null, cacheOnStartup);
		try {
			EphemeraConfig other = new EphemeraConfig();
			other.terrainEngineEnabled = !other.terrainEngineEnabled;
			// Any other restart-gated change asks for a restart regardless of the HUD cache state.
			assertTrue(EphemeraSettingsScreen.RestartGate.required(other, null, true));
			assertTrue(EphemeraSettingsScreen.RestartGate.required(other, null, false));

			EphemeraConfig hudOn = new EphemeraConfig();
			hudOn.guiHudFrameCache = true;
			// With startup pinned to cache-on, no field changed, isolating the stood-down term:
			// its mixin stood down at startup for config reasons, so opting in needs a restart...
			assertTrue(EphemeraSettingsScreen.RestartGate.required(hudOn, "config", false));
			// ...unless another mod blocks the cache, in which case flipping it changes nothing.
			assertFalse(EphemeraSettingsScreen.RestartGate.required(hudOn, "config", true));
			// With the mixin applied, the same unchanged config does not restart.
			assertFalse(EphemeraSettingsScreen.RestartGate.required(hudOn, null, false));

			// Back to the normal boot, where the cache starts off and stays off.
			startupField.set(null, new EphemeraConfig());
			assertFalse(EphemeraSettingsScreen.RestartGate.required(new EphemeraConfig(), "config", false));
			// Opting in now changes a restart-gated field: a restart is asked for unless blocked.
			assertTrue(EphemeraSettingsScreen.RestartGate.required(hudOn, "config", false));
			assertFalse(EphemeraSettingsScreen.RestartGate.required(hudOn, "config", true));
		} finally {
			startupField.set(null, originalStartup);
		}
	}
}
