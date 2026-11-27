package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.GuiFeatures;
import com.ephemera.render.gui.GuiRetainedFrameInvalidator;
import net.minecraft.client.gui.font.FontTexture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Vanilla hard-codes every glyph page to 256x256: constructor allocation, packing root and UV divisor. */
@Mixin(FontTexture.class)
abstract class FontTextureMixin {
	@ModifyConstant(method = "<init>", constant = @Constant(intValue = 256))
	private int ephemera$pageSize(int vanilla) {
		GuiFeatures features = GuiFeatures.get();
		return features.fontAtlasResizing ? features.fontAtlasSize : vanilla;
	}

	@ModifyConstant(method = "add", constant = @Constant(floatValue = 256.0F))
	private float ephemera$pageSizeUv(float vanilla) {
		GuiFeatures features = GuiFeatures.get();
		return features.fontAtlasResizing ? features.fontAtlasSize : vanilla;
	}

	@Inject(method = "add", at = @At("RETURN"))
	private void ephemera$invalidateGuiRetainedOnGlyphUpload(CallbackInfoReturnable<?> cir) {
		if (cir.getReturnValue() != null) {
			GuiRetainedFrameInvalidator.bump();
		}
	}
}
