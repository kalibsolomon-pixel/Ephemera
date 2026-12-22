package com.ephemera.mixin.common;

import com.ephemera.engine.chunk.PalettedContainerDataCowAccess;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * Adds a monotonic {@code volatile} copy-on-write flag to {@link PalettedContainer.Data}.
 */
@Mixin(PalettedContainer.Data.class)
abstract class PalettedContainerDataCowMixin implements PalettedContainerDataCowAccess {
	@Unique
	private volatile boolean ephemera$shared;

	@Override
	public boolean ephemera$isShared() {
		return this.ephemera$shared;
	}

	@Override
	public void ephemera$markShared() {
		// A section may already be shared by a packet, a render region and a save snapshot.
		if (!this.ephemera$shared) this.ephemera$shared = true;
	}
}
