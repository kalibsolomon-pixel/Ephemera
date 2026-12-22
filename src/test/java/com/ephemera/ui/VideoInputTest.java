package com.ephemera.ui;

import com.ephemera.core.config.EphemeraConfig;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.gui.Font;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Left and right button IDs differ between Minecraft's GLFW and SDL backends. */
class VideoInputTest implements SettingRow.Host {
	private final EphemeraConfig config = new EphemeraConfig();
	private int changes;

	@Override public Font font() { return null; }
	@Override public void reloadShaders() {}
	@Override public void changed(Binding<?> binding) { changes++; }

	@Test
	void sidebarCountsDistinctChangesSinceOpeningAndStartsFreshOnReentry() {
		var threads = new Binding.Config<Integer>(config, "chunkBuilderThreads", Object::toString);
		var pacer = new Binding.Config<Boolean>(config, "framePacerEnabled", Object::toString);
		threads.set(2);
		List<SettingRow> rows = List.of(new SettingRow.Choice<>(threads, List.of(0, 1, 2, 3)),
			new SettingRow.Toggle(pacer));
		var visit = new SettingsTab.Changes(rows, opening());
		visit.refresh();
		assertNull(visit.badge());
		assertTrue(threads.modified(), "Saved preferences can still be reset to defaults");

		threads.set(3);
		visit.refresh();
		assertEquals(1, visit.badge());
		threads.set(threads.defaultValue());
		visit.refresh();
		assertEquals(1, visit.badge(), "Resetting to defaults is still one change");
		pacer.set(!pacer.get());
		visit.refresh();
		assertEquals(2, visit.badge());
		threads.set(2);
		visit.refresh();
		assertEquals(1, visit.badge());

		var reopened = new SettingsTab.Changes(rows, opening());
		reopened.refresh();
		assertNull(reopened.badge());
		pacer.set(!pacer.get());
		visit.refresh();
		assertNull(visit.badge(), "Restoring all opening values hides the badge");
	}

	@Test
	void sidebarCountsChangesMadeBeforeThePageWasFirstBuilt() {
		config.chunkBuilderThreads = 2;
		var opening = opening();
		// A preset, undo or search result edits a page the player has not visited yet.
		config.chunkBuilderThreads = 3;
		var threads = new Binding.Config<Integer>(config, "chunkBuilderThreads", Object::toString);
		var page = new SettingsTab.Changes(List.of(new SettingRow.Choice<>(threads, List.of(0, 1, 2, 3))), opening);
		page.refresh();
		assertEquals(1, page.badge());
		threads.set(2);
		page.refresh();
		assertNull(page.badge(), "Back at the opening value");
	}

	@Test
	void anyChangeSinceOpeningBuildsThePagesNotVisitedYet() throws Exception {
		String screen = Files.readString(Path.of("src/client/java/com/ephemera/ui/EphemeraSettingsScreen.java"));
		String refresh = screen.substring(screen.indexOf("private void refreshChangeBadges() {"));
		int build = refresh.indexOf("for (SettingsTab t : TABS) tabRowsFor(t);");
		assertTrue(refresh.indexOf("!sameState(openingState, cfg, vanilla)") < build);
		assertTrue(build >= 0 && build < refresh.indexOf("changes.refresh();"));
	}

	private EphemeraSettingsScreen.UndoState opening() {
		var values = new EphemeraConfig();
		values.chunkBuilderThreads = config.chunkBuilderThreads;
		values.framePacerEnabled = config.framePacerEnabled;
		return new EphemeraSettingsScreen.UndoState(values, Map.of());
	}

	@Test
	void primaryClickTogglesAndActivatesActions() {
		var toggle = new SettingRow.Toggle(new Binding.Config<>(config, "framePacerEnabled", Object::toString));
		boolean initial = config.framePacerEnabled;
		assertFalse(toggle.mouseClicked(this, 0, 0, 320, 300, 12, InputConstants.MOUSE_BUTTON_RIGHT));
		assertTrue(toggle.mouseClicked(this, 0, 0, 320, 300, 12, InputConstants.MOUSE_BUTTON_LEFT));
		assertEquals(!initial, config.framePacerEnabled);
		var action = new SettingRow.Action("reloadShaders", host -> changes++);
		assertTrue(action.mouseClicked(this, 0, 0, 320, 160, 12, InputConstants.MOUSE_BUTTON_LEFT));
		assertEquals(2, changes);
	}

	@Test
	void sliderDragsUntilReleaseAndCommitsOnce() {
		var slider = new SettingRow.Slider<>(new Binding.Config<Number>(config, "chunkBuilderThreads", Object::toString),
			SettingRow.SliderModel.range(0, 32, 1, true), true);
		slider.control = new VideoLayout.Control(128, 0);
		assertTrue(slider.mouseClicked(this, 0, 0, 320, 220, 12, InputConstants.MOUSE_BUTTON_LEFT));
		assertTrue(slider.mouseDragged(this, 0, 320, 350));
		assertEquals(0, changes);
		slider.mouseReleased(this);
		assertEquals(32, config.chunkBuilderThreads);
		assertEquals(1, changes);
		assertFalse(slider.mouseDragged(this, 0, 320, 200));
	}

	@Test
	void leavingThePageMidDragDropsTheUnsavedValue() {
		var slider = new SettingRow.Slider<>(new Binding.Config<Number>(config, "chunkBuilderThreads", Object::toString),
			SettingRow.SliderModel.range(0, 32, 1, true), true);
		slider.control = new VideoLayout.Control(128, 0);
		int before = config.chunkBuilderThreads;
		assertTrue(slider.mouseClicked(this, 0, 0, 320, 220, 12, InputConstants.MOUSE_BUTTON_LEFT));
		assertTrue(slider.mouseDragged(this, 0, 320, 350));
		assertEquals(32, slider.shown().intValue());

		slider.dragCancelled();
		assertEquals(before, slider.shown().intValue(), "The cached row shows the real value on the next visit");
		assertFalse(slider.mouseDragged(this, 0, 320, 200));
		slider.mouseReleased(this);
		assertEquals(before, config.chunkBuilderThreads);
		assertEquals(0, changes);
	}

	@Test
	void changingPagesCancelsTheDragBeforeForgettingIt() throws Exception {
		String screen = Files.readString(Path.of("src/client/java/com/ephemera/ui/EphemeraSettingsScreen.java"));
		String rebuild = screen.substring(screen.indexOf("private void rebuildRows() {"));
		int cancel = rebuild.indexOf("dragged.dragCancelled();");
		assertTrue(cancel >= 0 && cancel < rebuild.indexOf("dragged = null;"));
	}

	@Test
	void secondaryClickCyclesChoicesBackwards() {
		var row = new SettingRow.Choice<>(new Binding.Config<Integer>(config, "chunkBuilderThreads", Object::toString),
			List.of(0, 1, 2, 3));
		row.control = new VideoLayout.Control(128, 0);
		assertTrue(row.mouseClicked(this, 0, 0, 320, 250, 12, InputConstants.MOUSE_BUTTON_RIGHT));
		assertEquals(3, config.chunkBuilderThreads);
		assertTrue(row.mouseClicked(this, 0, 0, 320, 250, 12, InputConstants.MOUSE_BUTTON_LEFT));
		assertEquals(0, config.chunkBuilderThreads);
	}
}
