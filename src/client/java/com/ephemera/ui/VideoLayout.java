package com.ephemera.ui;

/** Measurements in scaled GUI pixels. Reserve room for controls before docking option help. */
record VideoLayout(int width, int railWidth, int listWidth, int helpWidth) {
	static final int GAP = 5;
	static final int LABEL_X = 11;
	static final int PAD = 8;
	static final int ARROWS = 26;
	private static final int SECOND_LINE = 15;

	/** Measured when a page opens or resizes. A changing value must never move a drag target. */
	record Control(int width, int drop) {}

	static Control slider(int row, int indent, int label, int value, int buttons) {
		int inner = row - LABEL_X - indent - PAD - buttons;
		// Keep the distance tracks aligned on narrow windows even when one has a short caption.
		if (row < 256) return new Control(inner, SECOND_LINE);
		int room = inner - label - value - 2 * PAD;
		int preferred = SettingRow.controlWidth(row);
		if (room >= preferred) return new Control(preferred, 0);
		if (room >= 96) return new Control(96, 0);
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

	static VideoLayout measure(int screenWidth, int screenHeight, int preferredRail) {
		int available = Math.min(screenWidth - 16, screenHeight * 16 / 9);
		int base = EphemeraSettingsScreen.frameWidth(screenWidth, screenHeight);
		int rail = Math.clamp(preferredRail, Math.min(112, base * 2 / 5), Math.min(160, base * 2 / 5));
		int help = Math.clamp(available / 4, 150, 200);
		int width = Math.min(available - 12, base + GAP + help);
		int list = width - rail - 2 * GAP - help;
		if (screenHeight < 300 || list < 280) {
			return new VideoLayout(base, rail, base - rail - GAP, 0);
		}
		return new VideoLayout(width, rail, list, help);
	}
}
