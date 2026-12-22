package com.ephemera.mixin.common;

import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * An explorer map notes in the structure's chunk that it points there. Minecraft does not mark the
 * chunk, it relied on the save that follows every load.
 */
@Mixin(StructureManager.class)
abstract class StructureReferenceMixin {
	@Shadow @Final private LevelAccessor level;

	@Inject(method = "addReference", at = @At("TAIL"))
	private void ephemera$markReferenced(StructureStart start, CallbackInfo ci) {
		var pos = start.getChunkPos();
		ChunkAccess chunk = level.getChunk(SectionPos.blockToSectionCoord(pos.getMinBlockX()),
			SectionPos.blockToSectionCoord(pos.getMinBlockZ()), ChunkStatus.STRUCTURE_STARTS, false);
		if (chunk != null) chunk.markUnsaved();
	}
}
