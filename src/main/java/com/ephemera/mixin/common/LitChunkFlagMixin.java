package com.ephemera.mixin.common;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** A chunk that was read with its light is not lit again, so its light is never incorrect. */
@Mixin(ThreadedLevelLightEngine.class)
abstract class LitChunkFlagMixin {
	@WrapOperation(method = "lightChunk",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/chunk/ChunkAccess;setLightCorrect(Z)V"))
	private void ephemera$staysCorrect(ChunkAccess chunk, boolean correct, Operation<Void> original,
			@Local(argsOnly = true) boolean lighted) {
		if (!lighted) original.call(chunk, correct);
	}
}
