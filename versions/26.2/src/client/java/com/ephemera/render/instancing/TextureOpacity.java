package com.ephemera.render.instancing;

import com.mojang.blaze3d.platform.NativeImage;

/** Implemented by textures that know whether their pixels are only fully opaque or fully clear. */
public interface TextureOpacity {
	int UNKNOWN = 0, OPAQUE_OR_CLEAR = 1, TRANSLUCENT = 2;
	/** Larger images are not worth scanning; their layers keep the CPU path. */
	int MAX_PIXELS = 1 << 20;

	/** False when any pixel has partial alpha, or when the contents are not known. */
	boolean ephemera$opaqueOrClear();

	static int scan(NativeImage image) {
		// Other formats have no alpha the scan can read.
		if (image == null || image.isClosed() || image.format() != NativeImage.Format.RGBA
				|| (long) image.getWidth() * image.getHeight() > MAX_PIXELS) {
			return TRANSLUCENT;
		}
		return image.computeTransparency().hasTranslucent() ? TRANSLUCENT : OPAQUE_OR_CLEAR;
	}
}
