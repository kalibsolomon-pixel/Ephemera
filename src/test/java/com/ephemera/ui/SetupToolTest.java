package com.ephemera.ui;

import static org.junit.jupiter.api.Assertions.*;

import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.tuning.PcProfile;
import com.ephemera.core.tuning.SetupRules.Goal;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.Component;
import org.junit.jupiter.api.Test;

class SetupToolTest {
	private static final PcProfile PC = PcProfile.of("Intel(R) HD Graphics 4000", "Intel", 4, 4096, 60);

	private static final class Host implements SettingRow.Host {
		final List<String> changed = new ArrayList<>();
		int edits;
		List<SettingRow> details = List.of();

		@Override public void details(List<SettingRow> rows) { details = rows; }

		@Override public Font font() { return null; }
		@Override public void reloadShaders() {}
		@Override public void changed(Binding<?> binding) { changed.add(binding.id()); }
		@Override public void bulkEdit(Runnable edit) { edits++; edit.run(); }
	}

	private static SettingRow.Toggle toggle(EphemeraConfig config, String field) {
		return new SettingRow.Toggle(new Binding.Config<>(config, field, String::valueOf));
	}

	@Test
	void aSetupIsOneEditOfTheSettingsThatDoNotFit() {
		EphemeraConfig config = new EphemeraConfig();
		config.engineFastLighting = false;
		config.engineFastChunkLookup = false;
		config.entityGpuInstancing = false;
		SettingRow.Toggle taken = toggle(config, "engineFastChunkLookup");
		taken.disable(Component.literal("Another mod does this"));
		SettingRow dependent = toggle(config, "entityGpuInstancing").dependsOn("terrainEngineEnabled", () -> false);
		SetupTool tool = new SetupTool(config, () -> List.of(new SettingRow.Header("a"), toggle(config, "engineFastLighting"), taken, dependent), PC, 0, 60);
		Host host = new Host();
		assertTrue(tool.apply(Goal.BALANCED, host));
		assertTrue(config.engineFastLighting);
		assertTrue(config.entityGpuInstancing, "counts once its parent is on");
		assertFalse(config.engineFastChunkLookup, "another mod is in charge");
		assertEquals(List.of("engineFastLighting", "entityGpuInstancing"), host.changed);
		assertEquals(1, host.edits);
		assertEquals("BALANCED", config.setupGoal);
		assertFalse(tool.apply(Goal.BALANCED, host));
		assertFalse(tool.apply(Goal.REPAIR, host));
		assertEquals("BALANCED", config.setupGoal, "repairing keeps the setup");
	}

	@Test
	void lowEndReviewAppliesDependentDistancesTogetherAndRespectsOtherMods() {
		var config = new EphemeraConfig();
		var distance = new SettingRow.Choice<>(new Binding.Config<Integer>(config, "drawDistanceParticles", String::valueOf),
			List.of(12, 20, 24)).dependsOn("drawDistanceLimits", () -> config.drawDistanceLimits);
		var lights = toggle(config, "visualDynamicLights");
		lights.disable(Component.literal("Managed by another mod"));
		var tool = new SetupTool(config, () -> List.of(toggle(config, "drawDistanceLimits"), distance, lights), PC, 15, 60);
		var rows = new ArrayList<SettingRow>();
		tool.addRows(rows);
		var host = new Host();
		var actions = rows.stream().filter(SettingRow.Action.class::isInstance).map(SettingRow.Action.class::cast).toList();
		assertTrue(actions.get(Goal.LOW_END.ordinal()).review(host));
		assertEquals(0, host.edits);
		assertFalse(config.drawDistanceLimits);
		host.details.getLast().activate(host);
		assertEquals(1, host.edits);
		assertTrue(config.drawDistanceLimits);
		assertEquals(20, config.drawDistanceParticles);
		assertTrue(config.visualDynamicLights);
		assertEquals("LOW_END", config.setupGoal);
		assertTrue(tool.plan(Goal.LOW_END).changes().isEmpty());
	}

	@Test
	void goesLighterOncePerMeasurement() {
		EphemeraConfig config = new EphemeraConfig();
		config.visualAnisotropicLevel = 4;
		config.maxParticlesPerSheet = 65536;
		SettingRow particles = new SettingRow.Choice<>(new Binding.Config<Integer>(config, "maxParticlesPerSheet", String::valueOf), List.of(4096, 65536));
		SettingRow lights = toggle(config, "visualDynamicLights");
		SetupTool tool = new SetupTool(config, () -> List.of(particles, lights), PC, 20, 60);
		Host host = new Host();
		assertTrue(tool.apply(Goal.BALANCED, host));
		assertEquals(16384, config.maxParticlesPerSheet);
		assertEquals(0, config.setupLighter);
		assertFalse(tool.apply(Goal.BALANCED, host), "the old frame rate says nothing about the new settings");
		assertTrue(config.visualDynamicLights);
		SetupTool later = new SetupTool(config, () -> List.of(particles, lights), PC, 20, 60);
		assertTrue(later.apply(Goal.BALANCED, host));
		assertFalse(config.visualDynamicLights);
		assertEquals(1, config.setupLighter);
	}

	@Test
	void onlyAnnouncesAStepThatItTakes() {
		EphemeraConfig config = new EphemeraConfig();
		config.maxParticlesPerSheet = 65536;
		List<SettingRow> settings = List.of(new SettingRow.Choice<>(new Binding.Config<Integer>(config, "maxParticlesPerSheet", String::valueOf), List.of(4096, 65536)),
			toggle(config, "visualDynamicLights"));
		assertFalse(balancedText(config, settings).contains("setup.slow"), "the setup itself comes first");
		new SetupTool(config, () -> settings, PC, 20, 60).apply(Goal.BALANCED, new Host());
		assertTrue(balancedText(config, settings).contains("setup.slow"));
		new SetupTool(config, () -> settings, PC, 20, 60).apply(Goal.BALANCED, new Host());
		String last = balancedText(config, settings);
		assertTrue(last.contains("setup.lightest") && !last.contains("setup.slow"), last);
	}

	/** The tooltip of Balanced on a PC that is too slow. Texts show as their keys here. */
	private static String balancedText(EphemeraConfig config, List<SettingRow> settings) {
		List<SettingRow> rows = new ArrayList<>();
		new SetupTool(config, () -> settings, PC, 20, 60).addRows(rows);
		return rows.stream().filter(SettingRow.Action.class::isInstance).toList().get(Goal.BALANCED.ordinal()).description().toString();
	}

	@Test
	void searchDoesNotFindTheListedChanges() {
		var action = new SettingRow.Action("setup.balanced", (row, host) -> {}).describedBy(() -> Component.literal("Render Distance"));
		assertEquals("Render Distance", action.description().getString());
		assertTrue(action.searchText() == null || !action.searchText().getString().contains("Render Distance"));
	}

	@Test
	void preservesDriverWorkaroundsUntilExplicitRestoreAndReviewsEverything() {
		EphemeraConfig config = new EphemeraConfig();
		List<SettingRow> settings = new ArrayList<>();
		for (String field : List.of("terrainEngineEnabled", "terrainMultiDraw", "engineFastLighting",
				"engineFastChunkLookup", "engineFastCollisions", "engineFastEntityLookup", "memoryCompactBlockStates",
				"memoryDeduplicateModels", "memoryDeduplicateShapes", "engineFastBiomeLookup")) {
			var option = toggle(config, field);
			option.binding.set(false);
			settings.add(option);
		}
		SetupTool tool = new SetupTool(config, () -> settings, PC, 0, 60);
		Host host = new Host();
		var actions = new ArrayList<SettingRow>();
		tool.addRows(actions);
		var repair = actions.stream().filter(SettingRow.Action.class::isInstance).toList().get(Goal.REPAIR.ordinal());
		int count = tool.plan(Goal.REPAIR).changes().size();
		assertTrue(count > 6);
		repair.activate(host);
		assertEquals(0, host.edits);
		assertEquals(count + 1, host.details.stream().filter(SettingRow.Note.class::isInstance).count());
		assertTrue(tool.apply(Goal.BALANCED, host));
		assertTrue(config.engineFastLighting);
		assertFalse(config.terrainEngineEnabled);
		assertFalse(config.terrainMultiDraw);
		assertEquals(1, host.edits);
		repair.activate(host);
		host.details.getLast().activate(host);
		assertTrue(config.terrainEngineEnabled);
		assertEquals(2, host.edits);
		assertEquals("BALANCED", config.setupGoal);
	}

	@Test
	void noLighterStepForANewGoal() {
		EphemeraConfig config = new EphemeraConfig();
		config.maxParticlesPerSheet = 4096;
		config.visualDynamicLights = true;
		var tool = new SetupTool(config, () -> List.of(toggle(config, "visualDynamicLights")), PC, 15, 60);
		assertEquals(0, tool.plan(Goal.BALANCED).lighter());
	}

	@Test
	void choicesAndDisabledEditsRemainDiscoverable() {
		EphemeraConfig config = new EphemeraConfig();
		config.maxParticlesPerSheet = 512;
		var choice = new SettingRow.Choice<>(new Binding.Config<Integer>(config, "maxParticlesPerSheet", String::valueOf),
			List.of(512, 4096));
		choice.disable(Component.literal("Unavailable"));
		var counts = new java.util.EnumMap<SettingsTab, Integer>(SettingsTab.class);
		java.util.function.Function<SettingsTab, List<SettingRow>> rows = tab -> tab == SettingsTab.CULLING
			? List.of(SettingRow.Header.advanced("test"), choice) : List.of();
		assertTrue(SettingsTab.search("4096", rows, counts).contains(choice));
		assertTrue(SettingsTab.searchFiltered(SettingsTab.FilterKind.MODIFIED, rows, counts, s -> false, s -> false).contains(choice));
		assertEquals(1, counts.get(SettingsTab.CULLING));
	}

	@Test
	void blockedLightingCanBeSwitchedOffOnce() {
		var config = new EphemeraConfig();
		config.visualHeldWorldLight = true;
		var option = toggle(config, "visualHeldWorldLight");
		var reason = Component.literal("Another mod handles lighting");
		option.allowSwitchOff(reason);
		assertTrue(option.enabled());
		assertEquals(reason, option.description());
		option.activate(new Host());
		assertFalse(config.visualHeldWorldLight);
		assertFalse(option.enabled());
		assertFalse(option.settable());
	}

	@Test
	void shortcutResetReclaimsItsDefaultKey() {
		var config = new EphemeraConfig();
		config.performanceLogKey = 7;
		SettingsTab.resolveShortcutReset(config, "pinStutterKey");
		assertEquals(0, config.performanceLogKey);
		assertEquals(7, config.pinStutterKey);
		config.pinStutterKey = config.performanceLogKey = 8;
		SettingsTab.resolveShortcutReset(config, "performanceLogKey");
		assertEquals(8, config.performanceLogKey);
		assertEquals(0, config.pinStutterKey);
	}

	@Test
	void logAndPinBindingsStaySeparate() {
		EphemeraConfig config = new EphemeraConfig();
		assertEquals(8, config.performanceLogKey);
		assertEquals(7, config.pinStutterKey);
		config.pinStutterKey = 8;
		com.ephemera.core.config.ConfigStore.sanitize(config);
		assertEquals(0, config.pinStutterKey);
		config.performanceLogKey = -1;
		config.pinStutterKey = 50;
		com.ephemera.core.config.ConfigStore.sanitize(config);
		assertEquals(8, config.performanceLogKey);
		assertEquals(7, config.pinStutterKey);
	}
}
