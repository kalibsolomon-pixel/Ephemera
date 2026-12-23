package com.ephemera.platform;

import com.ephemera.EphemeraCommon;
import com.mojang.blaze3d.platform.MacosUtil;
import net.minecraft.client.OptionInstance;

/** Later versions have an Exclusive Fullscreen option. Here Ephemera keeps it, on unless the player wants borderless. */
public final class FullscreenOption {
	private static OptionInstance<Boolean> exclusive;

	private FullscreenOption() {}

	public static OptionInstance<Boolean> exclusive() {
		if (exclusive == null) {
			exclusive = OptionInstance.createBoolean("ephemera.fullscreen.exclusive", true,
				on -> EphemeraCommon.config().borderlessFullscreen = !on);
			if (EphemeraCommon.config().borderlessFullscreen) exclusive.set(false);
		}
		return exclusive;
	}

	public static boolean wantsBorderless() {
		return !MacosUtil.IS_MACOS && EphemeraCommon.config().borderlessFullscreen;
	}
}
