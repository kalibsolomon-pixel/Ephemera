package com.ephemera.ui;

/** Content bounds inside the full-height, left-aligned settings panel, in GUI units. */
record VideoLayout(int inset, int width, int railWidth) {
	static final int MAX_WIDTH = 448;
	static final int GAP = 10;
	static final int LABEL_X = 11;
	static final int PAD = 8;
	static final int VALUE_WIDTH = 58;
	static final int ARROWS = 26;
	private static final int SECOND_LINE = 20;

	/** Measured when a page opens or resizes. A changing value must never move a drag target. */
	record Control(int width, int drop) {}

	static Control slider(int row, int indent, int label, int value, int buttons) {
		int inner = row - LABEL_X - indent - PAD - buttons;
		// Keep the distance tracks aligned on narrow windows even when one has a short caption.
		if (row < 256) return new Control(inner, SECOND_LINE);
		int room = inner - label - value - 2 * PAD;
		// Longer values borrow from the right end of the track, preserving its left edge.
		int preferred = Math.max(88, SettingRow.controlWidth(row) - Math.max(0, value - VALUE_WIDTH));
		if (room >= Math.min(96, preferred)) return new Control(Math.min(preferred, room), 0);
		return new Control(inner, SECOND_LINE);
	}

	static Control choice(int row, int indent, int label, int widestValue) {
		int inner = row - LABEL_X - indent - PAD;
		int width = Math.max(SettingRow.controlWidth(row), widestValue + ARROWS);
		return label + PAD + width <= inner ? new Control(width, 0) : new Control(inner, SECOND_LINE);
	}

	/** Leave the focused control clear of the fades. Keep a section title if it fits too. */
	static int revealOffset(int scroll, int view, int rowTop, int rowHeight, int headerHeight, int fade) {
		int margin = Math.clamp((view - rowHeight) / 2, 0, fade);
		int top = rowTop - margin;
		if (headerHeight + rowHeight + 2 * margin <= view) top -= headerHeight;
		int bottom = rowTop + rowHeight + margin;
		return Math.max(0, Math.min(top, Math.max(scroll, bottom - view)));
	}

	int listWidth() {
		return width - railWidth - GAP;
	}

	int panelWidth() {
		return width + 2 * inset;
	}

	static VideoLayout measure(int screenWidth, int preferredRail) {
		int inset = screenWidth >= 500 ? 12 : 8;
		// Leave some scenery visible until the list needs the space for stacked controls.
		int available = Math.min(screenWidth - 2 * inset, Math.max(380, screenWidth * 4 / 5));
		int width = Math.min(MAX_WIDTH, available);
		int rail = Math.min(width * 2 / 5, Math.clamp(preferredRail, 116, 136));
		return new VideoLayout(inset, width, rail);
	}
}
