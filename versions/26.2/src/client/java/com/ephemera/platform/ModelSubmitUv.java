package com.ephemera.platform;

import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;

/** UV mapping of a model submit for the instanced path (26.2: an optional atlas sprite). */
public final class ModelSubmitUv {
	private ModelSubmitUv() {}

	/**
	 * Writes {@code (u0, u1 - u0, v0, v1 - v0)} for {@code TextureAtlasSprite.getU/getV}, or the
	 * identity without a sprite. Returns {@code false} for sprite subclasses, which keep the CPU path.
	 */
	public static boolean resolve(ModelFeatureRenderer.Submit<?> submit, float[] out) {
		TextureAtlasSprite sprite = submit.sprite();
		if (sprite == null) {
			out[0] = 0f;
			out[1] = 1f;
			out[2] = 0f;
			out[3] = 1f;
			return true;
		}
		if (sprite.getClass() != TextureAtlasSprite.class) {
			return false;
		}
		out[0] = sprite.getU0();
		out[1] = sprite.getU1() - sprite.getU0();
		out[2] = sprite.getV0();
		out[3] = sprite.getV1() - sprite.getV0();
		return true;
	}
}
