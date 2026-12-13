package com.ephemera.ui;

import net.minecraft.client.gui.GuiGraphicsExtractor;

/** Nine-pixel symbols aligned to the GUI grid even at fractional window scales. */
final class RailIcons {
	private RailIcons() {}

	static void draw(GuiGraphicsExtractor g, SettingsTab tab, int x, int y, int color) {
		switch (tab) {
			case GENERAL -> {
				UiTheme.outline(g, x, y, 9, 7, color);
				g.fill(x + 4, y + 7, x + 5, y + 8, color);
				g.fill(x + 2, y + 8, x + 7, y + 9, color);
			}
			case QUALITY -> {
				g.fill(x, y, x + 4, y + 4, color);
				g.fill(x + 5, y + 5, x + 9, y + 9, color);
				UiTheme.outline(g, x + 5, y, 4, 4, color);
				UiTheme.outline(g, x, y + 5, 4, 4, color);
			}
			case PACING -> {
				g.fill(x, y + 4, x + 2, y + 5, color);
				g.fill(x + 2, y + 1, x + 3, y + 5, color);
				g.fill(x + 3, y + 1, x + 4, y + 2, color);
				g.fill(x + 4, y + 1, x + 5, y + 8, color);
				g.fill(x + 5, y + 7, x + 6, y + 8, color);
				g.fill(x + 6, y + 4, x + 7, y + 8, color);
				g.fill(x + 7, y + 4, x + 9, y + 5, color);
			}
			case RENDERING -> {
				UiTheme.outline(g, x, y + 3, 6, 6, color);
				g.fill(x + 3, y, x + 9, y + 1, color);
				g.fill(x + 3, y + 1, x + 4, y + 2, color);
				g.fill(x + 8, y + 1, x + 9, y + 6, color);
				g.fill(x + 7, y + 5, x + 8, y + 6, color);
			}
			case CULLING -> {
				for (int i = 0; i < 2; i++) {
					g.fill(x, y + i * 8, x + 3, y + i * 8 + 1, color);
					g.fill(x + 6, y + i * 8, x + 9, y + i * 8 + 1, color);
					g.fill(x + i * 8, y + 1, x + i * 8 + 1, y + 3, color);
					g.fill(x + i * 8, y + 6, x + i * 8 + 1, y + 8, color);
				}
				g.fill(x + 3, y + 3, x + 6, y + 6, color);
			}
			case VISUALS -> {
				g.fill(x + 3, y + 3, x + 6, y + 6, color);
				for (int i = 0; i < 2; i++) {
					g.fill(x + 4, y + 7 * i, x + 5, y + 7 * i + 2, color);
					g.fill(x + 7 * i, y + 4, x + 7 * i + 2, y + 5, color);
					g.fill(x + 1, y + 1 + 6 * i, x + 2, y + 2 + 6 * i, color);
					g.fill(x + 7, y + 1 + 6 * i, x + 8, y + 2 + 6 * i, color);
				}
			}
			case INTERFACE -> {
				UiTheme.outline(g, x, y + 1, 9, 7, color);
				g.fill(x + 1, y + 3, x + 8, y + 4, color);
				g.fill(x + 3, y + 4, x + 4, y + 7, color);
			}
			case ENGINE -> {
				UiTheme.outline(g, x + 1, y + 1, 7, 7, color);
				g.fill(x + 3, y + 3, x + 6, y + 6, color);
				for (int i = 2; i <= 6; i += 2) {
					g.fill(x + i, y, x + i + 1, y + 1, color);
					g.fill(x + i, y + 8, x + i + 1, y + 9, color);
				}
			}
			case DIAGNOSTICS -> {
				g.fill(x, y + 5, x + 2, y + 9, color);
				g.fill(x + 3, y + 2, x + 5, y + 9, color);
				g.fill(x + 6, y, x + 8, y + 9, color);
			}
		}
	}

	static void filter(GuiGraphicsExtractor g, int x, int y, int color) {
		g.fill(x, y + 1, x + 9, y + 2, color);
		g.fill(x + 2, y + 4, x + 7, y + 5, color);
		g.fill(x + 4, y + 7, x + 5, y + 8, color);
	}
}
