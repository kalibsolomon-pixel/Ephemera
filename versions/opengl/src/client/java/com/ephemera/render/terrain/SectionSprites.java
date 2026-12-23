package com.ephemera.render.terrain;

import org.jspecify.annotations.Nullable;

/** The animated textures in the mesh of a chunk section. */
public interface SectionSprites {
	/** Null while it is not known. */
	int @Nullable [] ephemera$sprites();

	/** The atlas they were looked up in. */
	@Nullable Object ephemera$spriteAtlas();
}
