package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.GuiBoundsCache;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.renderer.state.gui.GuiItemRenderState;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix3x2f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Computes {@link GuiItemRenderState} bounds in a single primitive pass without creating or
 * hashing an intermediate {@code ScreenRectangle(x, y, 16, 16)} record on every inventory/HUD slot.
 */
@Mixin(GuiItemRenderState.class)
abstract class GuiItemRenderStateFastMixin {
	@Unique private static final ScreenRectangle EPHEMERA$SLOT_SENTINEL = new ScreenRectangle(0, 0, 0, 0);

	@Shadow @Final private Matrix3x2f pose;
	@Shadow @Final private int x;
	@Shadow @Final private int y;
	@Shadow @Final @Nullable private ScreenRectangle scissorArea;

	@Redirect(
		method = "<init>",
		at = @At(
			value = "NEW",
			target = "(IIII)Lnet/minecraft/client/gui/navigation/ScreenRectangle;"
		)
	)
	private ScreenRectangle ephemera$skipIntermediateSlotRect(int x, int y, int width, int height) {
		return EPHEMERA$SLOT_SENTINEL;
	}

	/**
	 * @author Ephemera
	 * @reason Single-pass primitive transform + scissor + cache lookup eliminates the intermediate
	 *         16x16 {@code ScreenRectangle} lookup and redundant {@code transformMaxBounds} call.
	 */
	@Overwrite
	private @Nullable ScreenRectangle calculateBounds(@Nullable ScreenRectangle baseBounds) {
		if (baseBounds == EPHEMERA$SLOT_SENTINEL || baseBounds == null) {
			return GuiBoundsCache.computeBounds(this.x, this.y, this.x + 16, this.y + 16, this.pose, this.scissorArea);
		}
		return GuiBoundsCache.computeBounds(
			baseBounds.left(), baseBounds.top(), baseBounds.right(), baseBounds.bottom(), this.pose, this.scissorArea);
	}
}
