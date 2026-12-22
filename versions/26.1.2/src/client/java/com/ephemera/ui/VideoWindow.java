package com.ephemera.ui;

import net.minecraft.client.OptionInstance;
import net.minecraft.client.Options;

import java.util.List;

final class VideoWindow {
	static boolean usesExclusiveMode(Options options) {
		return options.fullscreen().get() && options.exclusiveFullscreen().get();
	}

	static void addMode(VanillaVideoOptions vanilla, List<SettingRow> rows) {
		vanilla.add(rows, vanilla.options.fullscreen());
		vanilla.add(rows, vanilla.options.exclusiveFullscreen());
	}

	static void addSnapshot(Options options, List<OptionInstance<?>> all) {
		all.add(options.exclusiveFullscreen());
	}

	static boolean restartRequired(Options options) {
		return options.exclusiveFullscreen().get() != options.initialExclusiveFullscreen;
	}
}
