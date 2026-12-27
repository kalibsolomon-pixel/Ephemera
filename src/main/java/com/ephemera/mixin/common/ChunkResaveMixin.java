package com.ephemera.mixin.common;

import com.ephemera.engine.chunk.ChunkResave;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import it.unimi.dsi.fastutil.shorts.ShortList;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.levelgen.Heightmap;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;
import java.util.Map;

/** Leaves chunks that were only read alone, see {@link ChunkResave}. */
@Mixin(SerializableChunkData.class)
abstract class ChunkResaveMixin implements ChunkResave.Source {
	@Shadow @Final private ChunkPos chunkPos;
	@Shadow @Final private ChunkStatus chunkStatus;
	@Shadow @Final private UpgradeData upgradeData;
	@Shadow @Final private Map<Heightmap.Types, long[]> heightmaps;
	@Shadow @Final private ShortList[] postProcessingSections;
	@Shadow @Final private boolean lightCorrect;
	@Shadow @Final private List<CompoundTag> entities;

	@Unique private boolean ephemera$upgraded;

	@Override
	public void ephemera$setUpgraded(boolean upgraded) {
		ephemera$upgraded = upgraded;
	}

	@Inject(method = "parse", at = @At("RETURN"))
	private static void ephemera$rememberUpgrade(LevelHeightAccessor height, PalettedContainerFactory factory, CompoundTag tag,
			CallbackInfoReturnable<SerializableChunkData> cir) {
		if (tag.contains(ChunkResave.UPGRADED) && (Object) cir.getReturnValue() instanceof ChunkResave.Source data) {
			data.ephemera$setUpgraded(true);
		}
	}

	/** Only undoes the mark these calls set, so one set by the game or another mod for a real change stays. */
	@WrapOperation(method = "read", at = {
		@At(value = "INVOKE", target = "Lnet/minecraft/world/level/chunk/ChunkAccess;setAllStarts(Ljava/util/Map;)V"),
		@At(value = "INVOKE", target = "Lnet/minecraft/world/level/chunk/ChunkAccess;setAllReferences(Ljava/util/Map;)V")
	})
	private void ephemera$readingStructuresChangesNothing(ChunkAccess chunk, Map<?, ?> structures, Operation<Void> original,
			@Local(argsOnly = true) ChunkPos pos) {
		boolean unsaved = chunk.isUnsaved();
		original.call(chunk, structures);
		if (!unsaved) ephemera$unmark(chunk, pos);
	}

	@WrapOperation(method = "read",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/chunk/ChunkAccess;setLightCorrect(Z)V"))
	private void ephemera$readingLightChangesNothing(ChunkAccess chunk, boolean correct, Operation<Void> original,
			@Local(argsOnly = true) ChunkPos pos) {
		boolean unsaved = chunk.isUnsaved();
		original.call(chunk, correct);
		if (!unsaved) ephemera$unmark(chunk, pos);
	}

	@Unique
	private void ephemera$unmark(ChunkAccess chunk, ChunkPos pos) {
		// All-or-nothing guard: never clear the unsaved flag unless every silent-change tracker
		// (upgrades, ticks, light, structures, block entities) is confirmed applied.
		if (ChunkResave.companionsApplied()
				&& chunk instanceof LevelChunk && (Object) chunk instanceof ChunkResave.Chunk
				&& ChunkResave.upToDate(ephemera$upgraded, chunkPos.equals(pos), lightCorrect, upgradeData.isEmpty(),
					entities.isEmpty(), heightmaps.keySet().containsAll(chunkStatus.heightmapsAfter()), postProcessingSections)) {
			chunk.tryMarkSaved();
			((ChunkResave.Chunk) chunk).ephemera$skippedSave();
		}
	}
}
