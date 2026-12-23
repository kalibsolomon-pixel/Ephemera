package com.ephemera.core.tuning;

import com.ephemera.core.render.GlVendor;
import java.util.Locale;

/** What the setups need to know about a PC. {@code heapMb} is the memory Java may use, {@code hz} 0 when unknown. */
public record PcProfile(String graphics, boolean integrated, int threads, long heapMb, int hz) {
	/** From slow to fast. {@link #MINIMAL} is only used after a measurement, never from the parts alone. */
	public enum Tier { MINIMAL, BASIC, STANDARD, STRONG }

	public static PcProfile of(String graphics, String vendor, int threads, long heapMb, int hz) {
		String name = graphics == null || graphics.isBlank() ? "" : graphics.trim();
		String lower = name.toLowerCase(Locale.ROOT);
		boolean software = lower.contains("llvmpipe") || lower.contains("gdi generic") || lower.contains("basic render");
		return new PcProfile(name, software || GlVendor.isIntegrated(name, vendor), threads, heapMb, hz);
	}

	/** Old separate cards cannot be told from new ones by name. The measured frame rate corrects that. */
	public Tier tier() {
		if (threads <= 4 || heapMb < 1800) return Tier.BASIC;
		if (integrated) return threads >= 12 ? Tier.STANDARD : Tier.BASIC;
		return threads >= 12 && heapMb >= 3500 ? Tier.STRONG : Tier.STANDARD;
	}
}
