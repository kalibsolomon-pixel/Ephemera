package com.ephemera.ui;

import net.minecraft.client.OptionInstance;
import net.minecraft.client.Options;

import java.util.List;

final class VideoWindow {
	static boolean usesExclusiveMode(Options options) {
		return options.fullscreen().get();
	}

	static void addMode(VanillaVideoOptions vanilla, List<SettingRow> rows) {
		vanilla.add(rows, vanilla.options.fullscreen());
	}

	static void addSnapshot(Options options, List<OptionInstance<?>> all) {
		// Fullscreen is already tracked. This release has no exclusive mode toggle.
	}

	static boolean restartRequired(Options options) {
		return false;
	}
}
