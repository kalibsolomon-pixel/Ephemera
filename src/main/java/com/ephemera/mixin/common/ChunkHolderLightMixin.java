package com.ephemera.mixin.common;

import com.ephemera.engine.chunk.LightNotifications;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/** Does everything {@code sectionLightChanged} does, except mark a finished chunk as changed. */
@Mixin(ChunkHolder.class)
abstract class ChunkHolderLightMixin implements LightNotifications.Holder {
	@Unique private boolean ephemera$setUp;

	@Shadow public abstract boolean sectionLightChanged(LightLayer layer, int chunkY);

	@Override
	public boolean ephemera$sectionLightSetUp(LightLayer layer, int sectionY) {
		ephemera$setUp = true;
		try {
			return sectionLightChanged(layer, sectionY);
		} finally {
			ephemera$setUp = false;
		}
	}

	@WrapOperation(method = "sectionLightChanged",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/chunk/ChunkAccess;markUnsaved()V"))
	private void ephemera$keepUnchangedChunk(ChunkAccess chunk, Operation<Void> original) {
		if (!ephemera$setUp || !(chunk instanceof LevelChunk || chunk instanceof ImposterProtoChunk)) original.call(chunk);
	}
}
