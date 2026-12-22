package com.ephemera.render.terrain;

import com.google.common.collect.ImmutableMap;
import java.util.IdentityHashMap;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;

public interface RegionSnapshotCache {
	ThreadLocal<IdentityHashMap<LevelChunk, ImmutableMap<BlockPos, BlockEntity>>> ACTIVE = new ThreadLocal<>();
	void ephemera$clearCopies();

	static ImmutableMap<BlockPos, BlockEntity> copy(LevelChunk chunk, Map<BlockPos, BlockEntity> entities) {
		var cache = ACTIVE.get();
		if (cache == null || entities.isEmpty()) return ImmutableMap.copyOf(entities);
		var existing = cache.get(chunk);
		if (existing != null) return existing;
		var result = ImmutableMap.copyOf(entities);
		cache.put(chunk, result);
		return result;
	}
}
