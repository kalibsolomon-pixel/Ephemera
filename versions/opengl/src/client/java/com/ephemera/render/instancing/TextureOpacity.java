package com.ephemera.render.instancing;

import com.mojang.blaze3d.platform.NativeImage;
import org.lwjgl.system.MemoryUtil;

/** Implemented by textures that know whether their pixels are only fully opaque or fully clear. */
public interface TextureOpacity {
	int UNKNOWN = 0, OPAQUE_OR_CLEAR = 1, TRANSLUCENT = 2;
	/** Larger images are not worth scanning; their layers keep the CPU path. */
	int MAX_PIXELS = 1 << 20;

	/** False when any pixel has partial alpha, or when the contents are not known. */
	boolean ephemera$opaqueOrClear();

	static int scan(NativeImage image) {
		// Other formats have no alpha the scan can read.
		if (image == null || image.format() != NativeImage.Format.RGBA) return TRANSLUCENT;
		long pixels = (long) image.getWidth() * image.getHeight();
		long at = image.getPointer();
		if (at == 0L || pixels > MAX_PIXELS) return TRANSLUCENT;
		for (long end = at + pixels * 4L; at < end; at += 4L) {
			int alpha = MemoryUtil.memGetByte(at + 3L) & 0xFF;
			if (alpha != 0 && alpha != 255) return TRANSLUCENT;
		}
		return OPAQUE_OR_CLEAR;
	}
}
