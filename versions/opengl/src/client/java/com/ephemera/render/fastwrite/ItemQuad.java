package com.ephemera.render.fastwrite;

import net.minecraft.core.Direction;

/** A quad of an item model, with its corners in one array. */
public interface ItemQuad {
	/** x, y, z, u, v of each corner. */
	float[] ephemera$corners();

	Direction ephemera$direction();

	/** Which tint colors it, -1 for none. */
	int ephemera$tint();

	/** The packed light including the quad's own glow. */
	int ephemera$light(int light);
}
