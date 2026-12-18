package com.ephemera.ui;

import com.ephemera.core.config.EphemeraConfig;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.gui.Font;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Left and right button IDs differ between Minecraft's GLFW and SDL backends. */
class VideoInputTest implements SettingRow.Host {
	private final EphemeraConfig config = new EphemeraConfig();
	private int changes;

	@Override public Font font() { return null; }
	@Override public void reloadShaders() {}
	@Override public void changed(Binding<?> binding) { changes++; }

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
