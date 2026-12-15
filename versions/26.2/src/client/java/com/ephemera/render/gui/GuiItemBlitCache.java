package com.ephemera.render.gui;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import java.util.Arrays;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.state.gui.BlitRenderState;
import org.joml.Matrix3x2fc;

/**
 * One renderer's previous atlas traversal. Inventory slots usually arrive in the same order,
 * so each draw needs only one candidate. A miss replaces the reference without mutating a
 * record that may still be in a submitted layer. No item stacks or world references are kept.
 */
public final class GuiItemBlitCache {
	private final BlitRenderState[] previous = new BlitRenderState[128];
	private int size;
	private int cursor = -1;

	public void begin() {
		cursor = 0;
	}

	public void end() {
		int used = Math.max(0, cursor);
		if (used < size) Arrays.fill(previous, used, size, null);
		size = used;
		cursor = -1;
	}

	public void clear() {
		if (size > 0) {
			Arrays.fill(previous, 0, size, null);
			size = 0;
		}
		cursor = -1;
	}

	public BlitRenderState create(Object pipeline, TextureSetup texture, Matrix3x2fc pose,
			int x0, int y0, int x1, int y1, float u0, float u1, float v0, float v1,
			int color, ScreenRectangle clip, ScreenRectangle bounds) {
		int index = cursor;
		boolean cache = index >= 0 && index < previous.length;
		if (cache) {
			cursor++;
			var hit = previous[index];
			if (hit != null && hit.pipeline() == pipeline && hit.textureSetup() == texture
					&& hit.pose() == pose && hit.scissorArea() == clip && hit.bounds() == bounds
					&& hit.x0() == x0 && hit.y0() == y0 && hit.x1() == x1 && hit.y1() == y1
					&& hit.u0() == u0 && hit.u1() == u1 && hit.v0() == v0 && hit.v1() == v1
					&& hit.color() == color) {
				return hit;
			}
		}
		var state = new BlitRenderState((RenderPipeline) pipeline, texture, pose, x0, y0, x1, y1,
			u0, u1, v0, v1, color, clip, bounds);
		if (cache) previous[index] = state;
		return state;
	}
}
