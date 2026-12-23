package com.ephemera.platform;

import com.mojang.blaze3d.platform.MacosUtil;
import net.minecraft.client.Minecraft;

/** Fullscreen is borderless while Exclusive Fullscreen is off. Read live, so switching needs no restart. */
public final class FullscreenOption {
	private FullscreenOption() {}

	public static boolean wantsBorderless() {
		Minecraft minecraft = Minecraft.getInstance();
		return !MacosUtil.IS_MACOS && minecraft != null && minecraft.options != null
			&& !minecraft.options.exclusiveFullscreen().get();
	}
}
