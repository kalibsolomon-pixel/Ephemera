package com.ephemera.core.render;

/**
 * Per-sheet particle caps. Every particle that passes culling counts against its sheet in queue
 * order, whether the CPU path or a GPU snapshot draws it, so mixing the two paths admits exactly
 * the particles the per-particle path would have.
 */
public final class SheetCaps {
	private SheetCaps() {}

	/** Only skip queue-order admission when even the combined groups cannot exhaust one sheet. */
	public static boolean fits(int gpu, int cpu, int allQuads, int max) {
		return max <= 0 || (gpu <= max - cpu && allQuads <= max && gpu + cpu <= allQuads);
	}

	/** Counts one particle on sheet {@code index}; {@code false} once the sheet is full. */
	public static boolean admit(int[] counts, int index, int max) {
		return max <= 0 || index < 0 || counts[index]++ < max;
	}
}
