package com.ephemera.render.terrain;

import org.jspecify.annotations.Nullable;

/** Implemented by built sections. */
public interface ArenaSectionMesh {
	SectionArena.@Nullable Slot ephemera$solid();

	SectionArena.@Nullable Slot ephemera$cutout();

	/** Whether any layer is stored by the game itself. */
	boolean ephemera$hasOwnBuffers();
}
