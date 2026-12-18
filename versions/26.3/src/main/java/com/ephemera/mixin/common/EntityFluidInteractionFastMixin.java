package com.ephemera.mixin.common;

import com.ephemera.engine.common.LevelAccess;
import com.ephemera.engine.common.FastChunkLookup;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.EntityFluidInteraction;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Speeds up the reset and block scan in {@link EntityFluidInteraction#update} while
 * retaining vanilla's tracker, eye-height, and current-accumulation logic.
 */
@Mixin(EntityFluidInteraction.class)
abstract class EntityFluidInteractionFastMixin {
	@Shadow
	private static boolean hasFluidAndLoaded(Level level, int x0, int y0, int z0, int x1, int y1, int z1) {
		throw new AssertionError();
	}

	// The current-accumulator map already uses a cached values view and an indexed
	// forEach with a non-capturing reset method reference.
	@Redirect(
		method = "update(Lnet/minecraft/world/entity/Entity;Z)Z",
		at = @At(value = "INVOKE", target = "Ljava/util/List;removeIf(Ljava/util/function/Predicate;)Z")
	)
	private boolean ephemera$resetTrackers(List<Object> trackers, Predicate<Object> reset) {
		boolean removed = false;
		for (int i = trackers.size() - 1; i >= 0; i--) {
			if (reset.test(trackers.get(i))) {
				trackers.remove(i);
				removed = true;
			}
		}
		return removed;
	}

	@Redirect(
		method = "update(Lnet/minecraft/world/entity/Entity;Z)Z",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/world/entity/EntityFluidInteraction;hasFluidAndLoaded(Lnet/minecraft/world/level/Level;IIIIII)Z"
		)
	)
	private boolean ephemera$hasFluidInLoadedChunk(Level level, int x0, int y0, int z0, int x1, int y1, int z1) {
		int chunkX = x0 >> 4;
		int chunkZ = z0 >> 4;
		if (chunkX != (x1 >> 4) || chunkZ != (z1 >> 4)) {
			return hasFluidAndLoaded(level, x0, y0, z0, x1, y1, z1);
		}
		ChunkAccess chunk = level instanceof FastChunkLookup fast
			? fast.ephemera$getLoadedChunk(chunkX, chunkZ)
			: level.getChunk(chunkX, chunkZ, ChunkStatus.FULL, false);
		if (chunk == null) {
			return false;
		}
		LevelChunkSection[] sections = chunk.getSections();
		int first = Math.max(0, chunk.getSectionIndex(y0));
		int last = Math.min(sections.length - 1, chunk.getSectionIndex(y1));
		for (int i = first; i <= last; i++) {
			if (sections[i].hasFluid()) {
				return true;
			}
		}
		return false;
	}

	@Redirect(
		method = "update(Lnet/minecraft/world/entity/Entity;Z)Z",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/world/level/BlockGetter;getFluidState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/material/FluidState;"
		)
	)
	private FluidState ephemera$readSectionFluid(BlockGetter getter, BlockPos pos) {
		if (!(getter instanceof Level level) || LevelAccess.isDebug(level)) {
			return getter.getFluidState(pos);
		}
		int y = pos.getY();
		if (y < level.getMinY() || y > level.getMaxY() || !level.isInValidBounds(pos)) {
			return Fluids.EMPTY.defaultFluidState();
		}
		int x = pos.getX();
		int z = pos.getZ();
		LevelChunk chunk = level instanceof FastChunkLookup fast
			? fast.ephemera$getLoadedChunk(x >> 4, z >> 4)
			: level.getChunkAt(pos);
		if (chunk == null) {
			return getter.getFluidState(pos);
		}
		LevelChunkSection[] sections = chunk.getSections();
		int sectionIndex = chunk.getSectionIndex(y);
		if (sectionIndex < 0 || sectionIndex >= sections.length) {
			return Fluids.EMPTY.defaultFluidState();
		}
		LevelChunkSection section = sections[sectionIndex];
		return section.hasFluid() ? section.getFluidState(x & 15, y & 15, z & 15) : Fluids.EMPTY.defaultFluidState();
	}
}
