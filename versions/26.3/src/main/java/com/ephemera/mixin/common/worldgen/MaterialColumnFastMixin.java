package com.ephemera.mixin.common.worldgen;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.ProtoChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Caches the current {@link LevelChunkSection} across vertical column reads inside MC 26.3's
 * {@code MaterialSystem$1} ({@code BlockColumn} used by {@code buildSurface}, look-ahead stone runs,
 * {@code erodedBadlandsExtension}, and {@code frozenOceanExtension}). Eliminates repeated
 * {@code ProtoChunk.getBlockState} height/section-index/array lookups while preserving exact
 * {@code VOID_AIR} bounds, live {@code hasOnlyAir()} checks, and {@code columnPos} mutation.
 */
@Mixin(targets = "net.minecraft.world.level.levelgen.material.MaterialSystem$1")
abstract class MaterialColumnFastMixin {
	@Shadow @Final ChunkAccess val$protoChunk;
	@Shadow @Final BlockPos.MutableBlockPos val$columnPos;

	@Unique private byte ephemera$mode; // 0 = unknown, 1 = fast ProtoChunk, 2 = vanilla fallback
	@Unique private int ephemera$chunkMinY;
	@Unique private int ephemera$chunkMaxYExcl;
	@Unique private int ephemera$minSectionY;
	@Unique private int ephemera$secIdx = Integer.MIN_VALUE;
	@Unique private LevelChunkSection ephemera$sec;

	/**
	 * @author Ephemera
	 * @reason Reuses the active LevelChunkSection across vertical column reads in buildSurface.
	 */
	@Overwrite
	public BlockState getBlock(int y) {
		BlockPos.MutableBlockPos pos = this.val$columnPos;
		ChunkAccess chunk = this.val$protoChunk;
		byte mode = this.ephemera$mode;
		if (mode == 0) {
			if (chunk.getClass() == ProtoChunk.class) {
				this.ephemera$chunkMinY = chunk.getMinY();
				this.ephemera$chunkMaxYExcl = this.ephemera$chunkMinY + chunk.getHeight();
				this.ephemera$minSectionY = chunk.getMinSectionY();
				mode = 1;
			} else {
				mode = 2;
			}
			this.ephemera$mode = mode;
		}
		if (mode != 1) {
			return chunk.getBlockState(pos.setY(y));
		}
		pos.setY(y);
		if (y < this.ephemera$chunkMinY || y >= this.ephemera$chunkMaxYExcl) {
			return Blocks.VOID_AIR.defaultBlockState();
		}
		int idx = (y >> 4) - this.ephemera$minSectionY;
		LevelChunkSection sec = this.ephemera$sec;
		if (idx != this.ephemera$secIdx) {
			sec = chunk.getSection(idx);
			this.ephemera$secIdx = idx;
			this.ephemera$sec = sec;
		}
		if (sec.hasOnlyAir()) {
			return Blocks.AIR.defaultBlockState();
		}
		return sec.getBlockState(pos.getX() & 15, y & 15, pos.getZ() & 15);
	}
}
