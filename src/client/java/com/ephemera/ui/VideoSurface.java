package com.ephemera.ui;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;

/** Nine-slice rounded surfaces. Only the corner coverage depends on radius, never on size or theme. */
final class VideoSurface {
	private static final int MAX_RADIUS = 10;
	private static final Identifier MASK = Identifier.fromNamespaceAndPath("ephemera", "settings/corners");
	private static int scale;

	private VideoSurface() {}

	// A strip per GUI radius, with solid and outline masks side by side. One texel per
	// framebuffer pixel keeps coverage identical on opposite corners, even at odd scales.
	private static int atlasWidth() {
		return 4 * MAX_RADIUS * scale;
	}

	private static int atlasHeight() {
		return MAX_RADIUS * (MAX_RADIUS + 1) * scale;
	}

	private static int row(int radius) {
		return radius * (radius - 1) * scale;
	}

	static int coverage(int x, int y, int radius) {
		if (radius <= 0) return 0;
		double distance = Math.hypot(x + .5, y + .5);
		return (int) Math.round(255 * Math.clamp(radius + .5 - distance, 0, 1));
	}

	private static void register(int guiScale) {
		scale = guiScale;
		var texture = new DynamicTexture("Ephemera settings corners", atlasWidth(), atlasHeight(), false);
		var pixels = texture.getPixels();
		for (int r = 1; r <= MAX_RADIUS; r++) {
			int radius = r * scale;
			for (int y = -radius; y < radius; y++) {
				for (int x = -radius; x < radius; x++) {
					int solid = coverage(x, y, radius);
					int rim = solid - coverage(x, y, radius - scale);
					pixels.setPixel(x + radius, row(r) + y + radius, solid << 24 | 0xffffff);
					pixels.setPixel(x + 3 * radius, row(r) + y + radius, rim << 24 | 0xffffff);
				}
			}
		}
		texture.upload();
		Minecraft.getInstance().getTextureManager().register(MASK, texture);
	}

	/** A centered one-unit stroke splits its two boundary pixels equally on odd GUI scales. */
	static void stroke(GuiGraphicsExtractor g, int x, int y, int halfLength, boolean vertical, int color) {
		int unit = Minecraft.getInstance().getWindow().getGuiScale();
		int half = unit / 2;
		int end = halfLength * unit;
		g.pose().pushMatrix();
		g.pose().translate(x, y);
		g.pose().scale(1f / unit, 1f / unit);
		if (half > 0) {
			if (vertical) g.fill(-half, -end, half, end, color);
			else g.fill(-end, -half, end, half, color);
		}
		if (unit % 2 != 0) {
			int fringe = UiTheme.withAlpha(color, .5);
			if (vertical) {
				g.fill(-half - 1, -end, -half, end, fringe);
				g.fill(half, -end, half + 1, end, fringe);
			} else {
				g.fill(-end, -half - 1, end, -half, fringe);
				g.fill(-end, half, end, half + 1, fringe);
			}
		}
		g.pose().popMatrix();
	}

	static void draw(GuiGraphicsExtractor g, int x, int y, int w, int h, int radius, int fill, int edge) {
		int r = Math.min(MAX_RADIUS, Math.min(radius, Math.min(w, h) / 2));
		if (r <= 0) return;
		int guiScale = Minecraft.getInstance().getWindow().getGuiScale();
		if (scale != guiScale) register(guiScale);
		if ((fill >>> 24) != 0) {
			corners(g, x, y, w, h, r, 0, fill);
			if (w > 2 * r) g.fill(x + r, y, x + w - r, y + h, fill);
			if (h > 2 * r) {
				g.fill(x, y + r, x + r, y + h - r, fill);
				g.fill(x + w - r, y + r, x + w, y + h - r, fill);
			}
		}
		if ((edge >>> 24) != 0) {
			corners(g, x, y, w, h, r, 2 * r * scale, edge);
			g.fill(x + r, y, x + w - r, y + 1, edge);
			g.fill(x + r, y + h - 1, x + w - r, y + h, edge);
			g.fill(x, y + r, x + 1, y + h - r, edge);
			g.fill(x + w - 1, y + r, x + w, y + h - r, edge);
		}
	}

	private static void corners(GuiGraphicsExtractor g, int x, int y, int w, int h, int r, int u, int color) {
		for (int i = 0; i < 4; i++) {
			int dx = i & 1, dy = i >> 1;
			g.blit(RenderPipelines.GUI_TEXTURED, MASK, x + dx * (w - r), y + dy * (h - r),
				u + dx * r * scale, row(r) + dy * r * scale, r, r, r * scale, r * scale, atlasWidth(), atlasHeight(), color);
		}
	}
}
