package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.GuiRetainedFrameInvalidator;
import com.ephemera.render.gui.WorldPreparedTextCache;
import net.minecraft.client.gui.font.FontSet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * {@code FontSet.resetTextures()} closes every glyph page (both {@code reload} overloads funnel
 * through it, e.g. toggling Force Unicode Font or Japanese Glyph Variants), so cached prepared
 * text and retained GUI frames must drop their references to the closed font textures.
 */
@Mixin(FontSet.class)
abstract class FontSetReloadInvalidationMixin {
	@Inject(method = "resetTextures", at = @At("TAIL"))
	private void ephemera$invalidateTextCaches(CallbackInfo ci) {
		WorldPreparedTextCache.invalidate();
		GuiRetainedFrameInvalidator.bump();
	}
}
