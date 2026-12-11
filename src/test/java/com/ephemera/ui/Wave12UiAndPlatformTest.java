package com.ephemera.ui;

import com.ephemera.core.diagnostics.MixinHealth;
import com.ephemera.mixin.EphemeraMixinErrorHandler;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.spongepowered.asm.mixin.extensibility.IMixinErrorHandler;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class Wave12UiAndPlatformTest {
	@Test
	void budgetAwareSparkColumnsColorSixtyHzFramesGreen() {
		float[] samples = new float[120];
		java.util.Arrays.fill(samples, 16.8f); // on-target 60 Hz VSync frame
		samples[60] = 24.0f; // warning (between 1.1x and 1.5x of 16.67 ms)
		samples[90] = 40.0f; // bad (> 1.5x)
		int[] colH = new int[60];
		int[] colColor = new int[60];

		float budget60 = 1000.0f / 60.0f;
		int painted = DiagnosticsHud.aggregateSparkColumns(samples, 120, 120, 60, 14, 14f / 40f, budget60, colH, colColor);
		assertEquals(60, painted);
		assertEquals(UiTheme.GOOD, colColor[0], "16.8 ms at 60 Hz VSync must be green, not amber/red");
		assertEquals(UiTheme.WARN, colColor[30]);
		assertEquals(UiTheme.BAD, colColor[45]);
	}

	@Test
	void hudFormatStatRendersUnavailableAsDash() {
		assertEquals("–", DiagnosticsHud.formatStat(-1));
		assertEquals("0", DiagnosticsHud.formatStat(0));
		assertEquals("42", DiagnosticsHud.formatStat(42));
	}

	@Test
	void shouldReloadOnCloseRespectsPendingShaderChangesAndBlockers() {
		var base = new EphemeraSettingsScreen.ShaderSettings(true, true, 1.0f, true, false);
		var fogOff = new EphemeraSettingsScreen.ShaderSettings(false, true, 1.0f, true, false);
		var heldOn = new EphemeraSettingsScreen.ShaderSettings(true, true, 1.0f, true, true);

		assertFalse(EphemeraSettingsScreen.shouldReloadOnClose(base, base, false, false, false));
		assertTrue(EphemeraSettingsScreen.shouldReloadOnClose(base, fogOff, false, false, false));
		assertFalse(EphemeraSettingsScreen.shouldReloadOnClose(base, fogOff, false, true, false),
			"External shader pack active must not trigger a reload on close");
		assertTrue(EphemeraSettingsScreen.shouldReloadOnClose(base, heldOn, false, false, false));
		assertFalse(EphemeraSettingsScreen.shouldReloadOnClose(base, heldOn, false, false, true),
			"Blocked Held World Light must not trigger a reload on close");
		assertFalse(EphemeraSettingsScreen.shouldReloadOnClose(base, heldOn, true, false, false),
			"Mesh shaders switch held-light modules live");
		assertFalse(EphemeraSettingsScreen.shouldReloadOnClose(heldOn, base, false, false, false),
			"Disabling held world light applies immediately via uniform");
	}

	@Test
	void langFileCoversAllHudAndStatusKeys() throws Exception {
		JsonObject lang;
		try (InputStream in = Wave12UiAndPlatformTest.class.getResourceAsStream("/assets/ephemera/lang/en_us.json")) {
			assertNotNull(in, "en_us.json must be on the test classpath");
			lang = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
		}
		List<String> required = List.of(
			"ephemera.hud.fps",
			"ephemera.hud.onePercentLow",
			"ephemera.hud.pointOnePercentLow",
			"ephemera.hud.medianMs",
			"ephemera.hud.p99Ms",
			"ephemera.hud.culling",
			"ephemera.hud.graphSummary",
			"ephemera.stat.visibleSections.hint",
			"ephemera.status.unavailable",
			"ephemera.status.visuals.shaderPack",
			"ephemera.status.visuals.shaderHooks",
			"ephemera.status.visuals.mod"
		);
		for (String key : required) {
			assertTrue(lang.has(key), "Missing translation key in en_us.json: " + key);
		}
	}

	@Test
	void mixinErrorHandlerRecordsOnlyEphemeraMixinsAndPreservesAction() {
		EphemeraMixinErrorHandler handler = new EphemeraMixinErrorHandler();
		IMixinInfo foreign = fakeMixinInfo("com.example.other.SomeMixin");
		IMixinInfo ours = fakeMixinInfo("com.ephemera.mixin.client.Wave12SyntheticErrorMixin");

		assertEquals(IMixinErrorHandler.ErrorAction.WARN,
			handler.onApplyError("net.minecraft.Foo", new RuntimeException("boom"), foreign, IMixinErrorHandler.ErrorAction.WARN));
		assertFalse(MixinHealth.hasFailed("SomeMixin"));

		MixinHealth.recordEligible("Wave12SyntheticErrorMixin");
		assertEquals(IMixinErrorHandler.ErrorAction.WARN,
			handler.onApplyError("net.minecraft.Bar", new IllegalStateException("target missing"), ours, IMixinErrorHandler.ErrorAction.WARN));
		assertTrue(MixinHealth.hasFailed("Wave12SyntheticErrorMixin"));
		assertFalse(MixinHealth.isApplied("Wave12SyntheticErrorMixin"));
	}

	private static IMixinInfo fakeMixinInfo(String className) {
		return (IMixinInfo) Proxy.newProxyInstance(
			IMixinInfo.class.getClassLoader(),
			new Class<?>[] {IMixinInfo.class},
			(proxy, method, args) -> switch (method.getName()) {
				case "getClassName" -> className;
				case "getName" -> className.substring(className.lastIndexOf('.') + 1);
				default -> null;
			}
		);
	}
}
