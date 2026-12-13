package com.ephemera.render.gui;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.state.gui.ColoredRectangleRenderState;
import org.joml.Matrix3x2fc;

/** Render-thread cache for recurring HUD fills. Eviction never changes a submitted state. */
public final class GuiFillCache {
	private static final int SET_BITS = 8;
	private final ColoredRectangleRenderState[] slots = new ColoredRectangleRenderState[2 << SET_BITS];

	// The pipeline type moved in 26.3. Keep the cast here so the shared mixin can use @Coerce.
	public static ColoredRectangleRenderState create(GuiFillCache cache, Object pipeline, TextureSetup texture,
			Matrix3x2fc pose, int x0, int y0, int x1, int y1, int top, int bottom, ScreenRectangle clip) {
		if (cache == null || clip != null || texture != TextureSetup.noTexture()) {
			return new ColoredRectangleRenderState((RenderPipeline) pipeline, texture, pose,
				x0, y0, x1, y1, top, bottom, clip);
		}
		// Pose is the immutable snapshot taken by innerFill, never the live matrix stack.
		// Antialiased crosshair spans often differ only in alpha or the sign of a coordinate.
		int hash = (((x0 * 31 + y0) * 31 + x1) * 31 + y1) * 31 + top;
		int slot = ((hash ^ (hash >>> 16)) * 0x9e3779b9) >>> (32 - SET_BITS) << 1;
		// Keep two entries per set so two colliding fills don't evict each other every frame.
		for (int i = slot; i <= slot + 1; i++) {
			var hit = cache.slots[i];
			if (hit != null && hit.pipeline() == pipeline && hit.pose() == pose
					&& hit.x0() == x0 && hit.y0() == y0 && hit.x1() == x1 && hit.y1() == y1
					&& hit.col1() == top && hit.col2() == bottom) {
				return hit;
			}
		}
		cache.slots[slot + 1] = cache.slots[slot];
		return cache.slots[slot] = new ColoredRectangleRenderState((RenderPipeline) pipeline,
			texture, pose, x0, y0, x1, y1, top, bottom, null);
	}
}
