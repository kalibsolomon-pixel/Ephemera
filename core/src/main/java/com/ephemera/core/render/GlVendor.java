package com.ephemera.core.render;

import java.util.Locale;
import java.util.regex.Pattern;

public final class GlVendor {
	private static final Pattern AMD = Pattern.compile("\\b(?:AMD|ATI|Advanced Micro Devices)\\b", Pattern.CASE_INSENSITIVE);

	private GlVendor() {}

	public static boolean isAmdOrAtiVendor(String vendor) {
		return vendor != null && AMD.matcher(vendor).find();
	}

	/**
	 * Intel Gen7 (Ivy Bridge, Bay Trail) graphics, matched by the same names Minecraft 26.3 uses.
	 * Texture uploads from persistently mapped buffers come out empty on these drivers, which makes
	 * water, lava and other animated textures invisible or black (MC-308593).
	 */
	public static boolean couldBeIntelGen7(String renderer, String vendor) {
		if (renderer == null || vendor == null || !vendor.toLowerCase(Locale.ROOT).contains("intel")) {
			return false;
		}
		String name = renderer.toLowerCase(Locale.ROOT).trim();
		return name.contains("2500") || name.contains("4000")
			|| name.contains("hd graphics (byt)") || name.endsWith("hd graphics");
	}
}
