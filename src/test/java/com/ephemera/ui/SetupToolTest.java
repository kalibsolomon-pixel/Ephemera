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
}
