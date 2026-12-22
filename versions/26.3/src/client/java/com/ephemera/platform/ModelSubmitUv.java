package com.ephemera.platform;

import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.UvMapping;

/** UV mapping of a model submit for the instanced path (26.3+: an optional {@link UvMapping}). */
public final class ModelSubmitUv {
	private ModelSubmitUv() {}

	/**
	 * Writes {@code (u0, u1 - u0, v0, v1 - v0)} for {@code TextureAtlasSprite.getU/getV}, or the
	 * identity without a mapping. Returns {@code false} for any other {@code UvMapping}, whose
	 * remap is unknown, so that submit keeps the CPU path.
	 */
	public static boolean resolve(ModelFeatureRenderer.Submit<?> submit, float[] out) {
		UvMapping mapping = submit.uvMapping();
		if (mapping == null) {
			out[0] = 0f;
			out[1] = 1f;
			out[2] = 0f;
			out[3] = 1f;
			return true;
		}
		if (mapping.getClass() != TextureAtlasSprite.class) {
			return false;
		}
		TextureAtlasSprite sprite = (TextureAtlasSprite) mapping;
		out[0] = sprite.getU0();
		out[1] = sprite.getU1() - sprite.getU0();
		out[2] = sprite.getV0();
		out[3] = sprite.getV1() - sprite.getV0();
		return true;
	}
}
