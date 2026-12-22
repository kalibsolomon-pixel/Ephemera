package com.ephemera.mixin.client.fastwrite;

import com.ephemera.render.fastwrite.VertexRuns;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.gui.font.glyphs.BakedSheetGlyph;
import org.joml.Matrix4fc;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(BakedSheetGlyph.class)
abstract class VertexRunGlyphMixin {
	@Shadow @Final private float u0;
	@Shadow @Final private float u1;
	@Shadow @Final private float v0;
	@Shadow @Final private float v1;
	@Shadow @Final private float left;
	@Shadow @Final private float right;
	@Shadow @Final private float up;
	@Shadow @Final private float down;

	@Inject(method = "render", at = @At("HEAD"), cancellable = true)
	private void ephemera$writeGlyph(boolean italic, float x, float y, float z, @Coerce Matrix4fc pose, VertexConsumer out,
			int color, boolean bold, int light, CallbackInfo ci) {
		float x0 = x + this.left, x1 = x + this.right, top = y + this.up, bottom = y + this.down;
		float shearTop = italic ? 1f - .25f * this.up : 0f, shearBottom = italic ? 1f - .25f * this.down : 0f;
		float extra = bold ? .1f : 0f;
		if (VertexRuns.glyph(out, pose, x0 + shearTop - extra, x0 + shearBottom - extra, x1 + shearBottom + extra, x1 + shearTop + extra,
				top - extra, bottom + extra, z, this.u0, this.u1, this.v0, this.v1, color, light)) {
			ci.cancel();
		}
	}
}
