package com.ephemera.mixin.common;

import com.ephemera.engine.chunk.ChunkResave;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Tracks {@link ChunkAccess#incrementInhabitedTime} updates (which mutate {@code inhabitedTime}
 * without setting the chunk's unsaved flag) so chunks whose initial read-time resave was skipped
 * still persist local-difficulty progression on unload.
 */
@Mixin(ChunkAccess.class)
abstract class ChunkInhabitedTimeMixin implements ChunkResave.Inhabited {
	@Unique
	private boolean ephemera$inhabitedChanged;

	@Inject(method = "incrementInhabitedTime", at = @At("RETURN"))
	private void ephemera$markInhabitedChanged(CallbackInfo ci) {
		this.ephemera$inhabitedChanged = true;
	}

	@Override
	public boolean ephemera$takeInhabitedChanged() {
		if (!this.ephemera$inhabitedChanged) {
			return false;
		}
		this.ephemera$inhabitedChanged = false;
		return true;
	}

	@Override
	public void ephemera$clearInhabitedChanged() {
		this.ephemera$inhabitedChanged = false;
	}
}
