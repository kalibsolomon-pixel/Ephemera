package com.ephemera.mixin.common;

import com.ephemera.engine.chunk.ChunkResave;
import net.minecraft.world.ticks.LevelChunkTicks;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Whether ticks were added or taken since the chunk was read. */
@Mixin(LevelChunkTicks.class)
abstract class ChunkTicksChangedMixin implements ChunkResave.Ticks {
	@Unique private boolean ephemera$changed;

	@Inject(method = {"schedule", "removeIf"}, at = @At("HEAD"))
	private void ephemera$added(CallbackInfo ci) {
		ephemera$changed = true;
	}

	@Inject(method = "poll", at = @At("HEAD"))
	private void ephemera$taken(CallbackInfoReturnable<?> cir) {
		ephemera$changed = true;
	}

	@Override
	public boolean ephemera$changed() {
		return ephemera$changed;
	}
}
