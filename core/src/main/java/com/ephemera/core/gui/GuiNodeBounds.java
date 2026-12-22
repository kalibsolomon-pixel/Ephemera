package com.ephemera.core.gui;

import java.util.List;

/** Conservative union of the four searchable layer lists. Glyphs never contribute. */
public final class GuiNodeBounds {
	private int minX, minY, maxX, maxY;
	private boolean hasBounds;
	private boolean valid = true;

	public void reset() {
		valid = true;
		hasBounds = false;
	}

	void invalidate() {
		valid = false;
	}

	void include(int left, int top, int right, int bottom) {
		if (!hasBounds) {
			minX = left;
			minY = top;
			maxX = right;
			maxY = bottom;
			hasBounds = true;
		} else {
			minX = Math.min(minX, left);
			minY = Math.min(minY, top);
			maxX = Math.max(maxX, right);
			maxY = Math.max(maxY, bottom);
		}
	}

	public boolean excludes(int left, int top, int right, int bottom,
			List<?> elements, List<?> items, List<?> text, List<?> pictures) {
		return valid && (!hasBounds || minX >= right || maxX <= left || minY >= bottom || maxY <= top)
			&& tracked(elements) && tracked(items) && tracked(text) && tracked(pictures);
	}

	private boolean tracked(List<?> list) {
		return list == null || list instanceof IndexedRectList<?> indexed && indexed.trackedBy(this);
	}
}
