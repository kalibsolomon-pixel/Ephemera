package com.ephemera.core.render;

import java.util.Locale;
import java.util.regex.Pattern;

public final class GlVendor {
	private static final Pattern AMD = Pattern.compile("\\b(?:AMD|ATI|Advanced Micro Devices)\\b", Pattern.CASE_INSENSITIVE);

	/** Intel sells separate cards as "Arc A770" or "Arc B580". Everything else with its name is in the processor. */
	private static final Pattern INTEL_CARD = Pattern.compile("\\bArc\\b.*\\b[AB]\\d{2,3}M?\\b", Pattern.CASE_INSENSITIVE);
	/**
	 * "Radeon(TM) Graphics", "Radeon(TM) Vega 8 Graphics", "Radeon(TM) R5 Graphics", "Radeon 780M Graphics",
	 * "Radeon HD 7660G". Cards say RX or have no "Graphics" after the model.
	 */
	private static final Pattern AMD_INTEGRATED = Pattern.compile(
		"\\bRadeon\\s*(?:\\(TM\\))?\\s*(?:(?:(?:RX\\s+)?Vega\\s*\\d{1,2}|R[2-7]|\\d{3}M)?\\s*Graphics\\b|(?:6[168]0|7[468]0|8[4689]0)M\\b|HD\\s*\\d{4}[DG]\\b)",
		Pattern.CASE_INSENSITIVE);

	private GlVendor() {}

	/** Graphics that share the processor's memory, by the names of Intel and AMD. False when in doubt. */
	public static boolean isIntegrated(String renderer, String vendor) {
		if (renderer == null || vendor == null) return false;
		if (isIntelIntegrated(renderer, vendor)) return true;
		return isAmdOrAtiVendor(vendor) && AMD_INTEGRATED.matcher(renderer).find();
	}

	public static boolean isIntelIntegrated(String renderer, String vendor) {
		return renderer != null && vendor != null && vendor.toLowerCase(Locale.ROOT).contains("intel") && !INTEL_CARD.matcher(renderer).find();
	}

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
