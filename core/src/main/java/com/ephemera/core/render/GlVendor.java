package com.ephemera.core.render;

import java.util.regex.Pattern;

public final class GlVendor {
	private static final Pattern AMD = Pattern.compile("\\b(?:AMD|ATI|Advanced Micro Devices)\\b", Pattern.CASE_INSENSITIVE);

	private GlVendor() {}

	public static boolean isAmdOrAtiVendor(String vendor) {
		return vendor != null && AMD.matcher(vendor).find();
	}
}
