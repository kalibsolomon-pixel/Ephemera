package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.GuiBoundsCache;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.renderer.state.gui.GuiItemRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Reuses cached immutable {@link ScreenRectangle} instances for GUI item slot bounds.
 */
@Mixin(GuiItemRenderState.class)
abstract class GuiItemRenderStateFastMixin {
	@Redirect(
		method = "<init>",
		at = @At(
			value = "NEW",
			target = "(IIII)Lnet/minecraft/client/gui/navigation/ScreenRectangle;"
		)
	)
	private ScreenRectangle ephemera$cachedItemBounds(int x, int y, int width, int height) {
		return GuiBoundsCache.get(x, y, width, height);
	}
}
