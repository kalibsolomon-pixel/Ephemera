package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.GuiBoundsCache;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.renderer.state.gui.BlitRenderState;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix3x2f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

/**
 * Computes {@link BlitRenderState} bounds directly in primitives and reuses cached immutable
 * {@link ScreenRectangle} instances to eliminate per-blit rectangle/position allocations.
 */
@Mixin(BlitRenderState.class)
abstract class BlitRenderStateFastMixin {
	/**
	 * @author Ephemera
	 * @reason Direct primitive transform+scissor + ScreenRectangle cache avoids 2-6 allocations per HUD blit.
	 */
	@Overwrite
	private static @Nullable ScreenRectangle getBounds(
		int x0, int y0, int x1, int y1, Matrix3x2f pose, @Nullable ScreenRectangle scissorArea
	) {
		return GuiBoundsCache.computeBounds(x0, y0, x1, y1, pose, scissorArea);
	}
}
