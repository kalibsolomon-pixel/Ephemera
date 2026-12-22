package com.ephemera.engine.chunk;

import net.minecraft.world.level.chunk.PalettedContainer;
import org.jspecify.annotations.Nullable;

/** Minimal bridge required by shared {@code PalettedContainerFastMixin} on OpenGL-only versions. */
public interface LocalChunkTransferAccess {
	interface Palette {
		void ephemera$importStates(PalettedContainer<?> source);

		@Nullable Object ephemera$singleValue();

		PalettedContainer<?> ephemera$createSingle(Object value);
	}
}
