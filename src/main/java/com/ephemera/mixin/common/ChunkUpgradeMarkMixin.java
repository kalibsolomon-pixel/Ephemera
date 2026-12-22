package com.ephemera.mixin.common;

import com.ephemera.engine.chunk.ChunkResave;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** The two cases in which a chunk that was only read is still written, see {@link ChunkResave}. */
@Mixin(ChunkMap.class)
abstract class ChunkUpgradeMarkMixin {
	/** From an older version of the game: once, in the new format. */
	@WrapMethod(method = "upgradeChunkTag(Lnet/minecraft/nbt/CompoundTag;)Lnet/minecraft/nbt/CompoundTag;")
	private CompoundTag ephemera$markUpgraded(CompoundTag tag, Operation<CompoundTag> original) {
		boolean old = NbtUtils.getDataVersion(tag, -1) != SharedConstants.getCurrentVersion().dataVersion().version();
		CompoundTag upgraded = original.call(tag);
		if (old) upgraded.putBoolean(ChunkResave.UPGRADED, true);
		return upgraded;
	}

	@Inject(method = "save(Lnet/minecraft/world/level/chunk/ChunkAccess;)Z", at = @At("HEAD"))
	private void ephemera$saveSilentChanges(ChunkAccess chunk, CallbackInfoReturnable<Boolean> cir) {
		// A chunk that is only read for its neighbors is never written, and may be fully loaded later.
		if (!(chunk instanceof ImposterProtoChunk) && chunk instanceof ChunkResave.Chunk target
				&& target.ephemera$takeSilentChanges()) {
			chunk.markUnsaved();
		}
	}
}
