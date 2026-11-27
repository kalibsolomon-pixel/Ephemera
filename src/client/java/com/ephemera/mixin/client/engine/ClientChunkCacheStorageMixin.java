package com.ephemera.mixin.client.engine;

import com.ephemera.core.engine.ChunkStorageMath;
import com.ephemera.engine.client.ClientChunkStorageFastLookup;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Combines range check, division-free ring-buffer index calculation (via tear-free packed
 * {@code (viewCenter, floorMod(viewCenter, viewRange))} snapshots), array fetch, and coordinate
 * validation on {@code ClientChunkCache$Storage} into one method.
 */
@Mixin(targets = "net.minecraft.client.multiplayer.ClientChunkCache$Storage")
abstract class ClientChunkCacheStorageMixin implements ClientChunkStorageFastLookup {
	@Shadow @Final private AtomicReferenceArray<LevelChunk> chunks;
	@Shadow @Final private int chunkRadius;
	@Shadow @Final private int viewRange;
	@Shadow private volatile int viewCenterX;
	@Shadow private volatile int viewCenterZ;

	// Initial 0L is valid for center=0 because Math.floorMod(0, viewRange) == 0.
	@Unique private volatile long ephemera$centerXPacked;
	@Unique private volatile long ephemera$centerZPacked;

	@Override
	public @Nullable LevelChunk ephemera$getChunkIfValid(int chunkX, int chunkZ) {
		int r = this.chunkRadius;
		int cx = this.viewCenterX;
		long dx = (long) chunkX - (long) cx;
		if (dx < -r || dx > r) {
			return null;
		}
		int cz = this.viewCenterZ;
		long dz = (long) chunkZ - (long) cz;
		if (dz < -r || dz > r) {
			return null;
		}
		int range = this.viewRange;
		long px = this.ephemera$centerXPacked;
		int centerModX;
		if ((int) (px >>> 32) == cx) {
			centerModX = (int) px;
		} else {
			long packed = ChunkStorageMath.packCenterMod(cx, range);
			this.ephemera$centerXPacked = packed;
			centerModX = (int) packed;
		}
		long pz = this.ephemera$centerZPacked;
		int centerModZ;
		if ((int) (pz >>> 32) == cz) {
			centerModZ = (int) pz;
		} else {
			long packed = ChunkStorageMath.packCenterMod(cz, range);
			this.ephemera$centerZPacked = packed;
			centerModZ = (int) packed;
		}
		int mx = ChunkStorageMath.wrapDelta(centerModX, (int) dx, range);
		int mz = ChunkStorageMath.wrapDelta(centerModZ, (int) dz, range);
		LevelChunk chunk = this.chunks.get(mz * range + mx);
		if (chunk != null) {
			ChunkPos pos = chunk.getPos();
			if (pos.x() == chunkX && pos.z() == chunkZ) {
				return chunk;
			}
		}
		return null;
	}
}
