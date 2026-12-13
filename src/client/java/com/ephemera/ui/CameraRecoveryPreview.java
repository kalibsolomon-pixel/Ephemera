package com.ephemera.ui;

import com.ephemera.core.visuals.CameraZoomSmoothing;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;

/** Side view of a camera returning from one block to four after clearing a wall. */
final class CameraRecoveryPreview {
	static final int HEIGHT = 90;
	private static final int END_MS = 540;
	private static final int REST_MS = 60;
	private static final float[] PATH = path();
	private final String title = Component.translatable("ephemera.camera.afterWall").getString();
	private int lastMs = -1;
	private String elapsed;

	private static float[] path() {
		float[] result = new float[END_MS + 1];
		result[0] = 1f;
		for (int i = 1; i <= END_MS; i++) {
			result[i] = CameraZoomSmoothing.step(result[i - 1], 4f, .001f);
		}
		return result;
	}

	static float distance(int ms, boolean smooth) {
		return smooth ? PATH[Math.clamp(ms, 0, END_MS)] : 4f;
	}

	void draw(GuiGraphicsExtractor g, Font font, int x, int y, int w, int mouseX, int mouseY, boolean smooth) {
		int track = w - 20;
		boolean hover = mouseX >= x && mouseX < x + w && mouseY >= y && mouseY < y + HEIGHT;
		int ms = hover ? Math.clamp(Math.round((mouseX - x - 10) * (float) END_MS / track), 0, END_MS) : REST_MS;
		if (lastMs != ms) {
			lastMs = ms;
			elapsed = Component.translatable("ephemera.camera.elapsed", ms).getString();
		}
		int floor = y + 51;
		OptionHelp.horizon(g, x, y, w, floor - y);
		UiTheme.box(g, x, floor, w, HEIGHT - 51, UiTheme.SURFACE_SUNKEN);
		UiTheme.box(g, x, floor, w, 1, UiTheme.ACCENT);

		// The dotted line marks the line of sight. The left tick is the unobstructed position.
		int player = x + w - 20;
		int eye = floor - 27;
		int camera = player - Math.round((w - 36) * distance(ms, smooth) * .25f);
		for (int dot = x + 16; dot < player - 7; dot += 5) {
			UiTheme.box(g, dot, eye, 2, 1, dot < camera ? 0xAA192D46 : UiTheme.ON_ACCENT);
		}
		UiTheme.box(g, x + 15, eye - 4, 2, 9, UiTheme.SURFACE_SUNKEN);
		UiTheme.box(g, camera - 8, eye - 5, 14, 11, UiTheme.SURFACE_SUNKEN);
		UiTheme.box(g, camera - 6, eye - 3, 10, 7, UiTheme.ACCENT_LINE);
		UiTheme.box(g, camera + 6, eye - 2, 3, 5, UiTheme.SURFACE_SUNKEN);
		UiTheme.box(g, camera - 5, eye - 7, 5, 2, UiTheme.SURFACE_SUNKEN);
		UiTheme.box(g, camera - 1, floor - 4, 2, 4, UiTheme.ACCENT_LINE);

		// Side-on figure facing away from the camera.
		UiTheme.box(g, player - 4, floor - 12, 8, 12, 0xFF324668);
		UiTheme.box(g, player - 4, floor - 2, 10, 2, UiTheme.SURFACE_SUNKEN);
		UiTheme.box(g, player - 5, eye + 4, 10, 13, 0xFFC35243);
		UiTheme.box(g, player - 2, eye + 6, 5, 10, 0xFFFFA857);
		UiTheme.box(g, player - 6, eye - 6, 12, 11, UiTheme.SURFACE_SUNKEN);
		UiTheme.box(g, player - 2, eye - 3, 8, 7, 0xFFFFD3A3);
		UiTheme.box(g, player + 3, eye - 1, 2, 2, UiTheme.SURFACE_SUNKEN);

		int tw = font.width(elapsed);
		g.text(font, UiTheme.fit(font, title, track - tw - 5), x + 10, floor + 8, UiTheme.TEXT_DIM, false);
		g.text(font, elapsed, x + w - 10 - tw, floor + 8, UiTheme.ACCENT_TEXT, false);
		int pos = Math.round(track * (float) ms / END_MS);
		UiTheme.box(g, x + 10, floor + 24, track, 3, UiTheme.TRACK);
		if (pos > 0) UiTheme.box(g, x + 10, floor + 24, pos, 3, UiTheme.SLIDER_FILL);
		UiTheme.box(g, x + 8 + pos, floor + 22, 4, 7, hover ? UiTheme.ON_ACCENT : UiTheme.ACCENT_LINE);
	}
}
