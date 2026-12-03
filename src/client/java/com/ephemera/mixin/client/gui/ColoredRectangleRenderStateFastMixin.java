package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.GuiBoundsCache;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.renderer.state.gui.ColoredRectangleRenderState;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix3x2fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

/**
 * Computes {@link ColoredRectangleRenderState} bounds directly in primitives and reuses cached
 * immutable {@link ScreenRectangle} instances.
 */
@Mixin(ColoredRectangleRenderState.class)
abstract class ColoredRectangleRenderStateFastMixin {
	/**
	 * @author Ephemera
	 * @reason Direct primitive transform+scissor + ScreenRectangle cache avoids per-fill rectangle allocations.
	 */
	@Overwrite
	private static @Nullable ScreenRectangle getBounds(
		int x0, int y0, int x1, int y1, Matrix3x2fc pose, @Nullable ScreenRectangle scissorArea
	) {
		return GuiBoundsCache.computeBounds(x0, y0, x1, y1, pose, scissorArea);
	}
}
