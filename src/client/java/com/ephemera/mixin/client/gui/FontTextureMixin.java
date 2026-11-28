package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.GuiFeatures;
import com.ephemera.render.gui.GuiRetainedFrameInvalidator;
import net.minecraft.client.gui.font.FontTexture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Vanilla hard-codes every glyph page to 256x256: constructor allocation, packing root and UV divisor. */
@Mixin(FontTexture.class)
abstract class FontTextureMixin {
	/** Physical page size this instance was constructed with; {@code 0} before the constructor ran. */
	@Unique
	private int ephemera$instancePageSize;

	@ModifyConstant(method = "<init>", constant = @Constant(intValue = 256))
	private int ephemera$pageSize(int vanilla) {
		GuiFeatures features = GuiFeatures.get();
		int size = features.fontAtlasResizing ? features.fontAtlasSize : vanilla;
		this.ephemera$instancePageSize = size;
		return size;
	}

	@ModifyConstant(method = "add", constant = @Constant(floatValue = 256.0F))
	private float ephemera$pageSizeUv(float vanilla) {
		// The UV divisor must match the physical texture this instance allocated in its constructor,
		// never the live config: config changes between page creation and glyph upload would
		// otherwise compute out-of-range UVs for newly rasterized glyphs (blank text) while glyphs
		// whose UVs were stored earlier keep rendering.
		int size = this.ephemera$instancePageSize;
		return size > 0 ? (float) size : vanilla;
	}

	@Inject(method = "add", at = @At("RETURN"))
	private void ephemera$invalidateGuiRetainedOnGlyphUpload(CallbackInfoReturnable<?> cir) {
		if (cir.getReturnValue() != null) {
			GuiRetainedFrameInvalidator.bump();
		}
	}
}
