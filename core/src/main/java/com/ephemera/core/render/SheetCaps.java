package com.ephemera.core.render;

import java.util.Arrays;

/**
 * Per-sheet particle caps. Every particle that passes culling counts against its sheet in queue
 * order, whether the CPU path or a GPU snapshot draws it, so mixing the two paths admits exactly
 * the particles the per-particle path would have.
 */
public final class SheetCaps {
	private final Object[] sheets = new Object[64];
	private final int[] counts = new int[sheets.length];
	private final Object[] full = new Object[sheets.length];
	private int used, fullCount, last, limit;

	public void beginFrame(int max) {
		clear();
		limit = max;
	}

	public void clear() {
		Arrays.fill(sheets, 0, used, null);
		Arrays.fill(full, 0, fullCount, null);
		used = fullCount = last = 0;
	}

	public boolean hasFullSheet() {
		return fullCount != 0;
	}

	/** A visibility test can be skipped only for an already exhausted sheet. Never claim a
	 * table slot here: invisible layers must not displace visible ones in the bounded table. */
	public boolean full(Object sheet) {
		for (int i = fullCount - 1; i >= 0; i--) {
			if (full[i] == sheet) return true;
		}
		return false;
	}

	/** Only skip queue-order admission when even the combined groups cannot exhaust one sheet. */
	public static boolean fits(int gpu, int cpu, int allQuads, int max) {
		return max <= 0 || (gpu <= max - cpu && allQuads <= max && gpu + cpu <= allQuads);
	}

	/** Called only after visibility tests. Unknown sheets beyond the table keep vanilla behavior. */
	public boolean admit(Object sheet) {
		if (limit <= 0 || sheet == null) return true;
		int index = sheets[last] == sheet ? last : find(sheet);
		if (index < 0) return true;
		if (counts[index] >= limit) return false;
		if (++counts[index] == limit) full[fullCount++] = sheet;
		return true;
	}

	private int find(Object sheet) {
		for (int i = 0; i < used; i++) {
			if (sheets[i] == sheet) return last = i;
		}
		if (used == sheets.length) return -1;
		sheets[used] = sheet;
		counts[used] = 0;
		return last = used++;
	}
}
