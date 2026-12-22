package com.ephemera.mixin.client.terrain;

import com.ephemera.render.terrain.RegionSnapshotCache;
import com.google.common.collect.ImmutableMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import java.util.IdentityHashMap;
import net.minecraft.client.renderer.chunk.RenderRegionCache;
import net.minecraft.client.renderer.chunk.SectionCopy;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.*;

@Mixin(RenderRegionCache.class)
abstract class RenderRegionCacheMixin implements RegionSnapshotCache {
	@Shadow @Final private Long2ObjectMap<SectionCopy> sectionCopyCache;
	@Unique private IdentityHashMap<LevelChunk, ImmutableMap<BlockPos, BlockEntity>> ephemera$entities;

	@Override
	public void ephemera$clearCopies() {
		sectionCopyCache.clear();
		if (ephemera$entities == null) ephemera$entities = new IdentityHashMap<>();
		else ephemera$entities.clear();
	}

	/** @author Ephemera
	 * @reason Avoid capturing Level and coordinates per lookup. Scope BE sharing to pooled extracts. */
	@Overwrite
	private SectionCopy getSectionDataCopy(Level level, int x, int y, int z) {
		long key = SectionPos.asLong(x, y, z);
		SectionCopy copy = sectionCopyCache.get(key);
		if (copy != null) return copy;
		LevelChunk chunk = level.getChunk(x, z);
		var previous = RegionSnapshotCache.ACTIVE.get();
		RegionSnapshotCache.ACTIVE.set(ephemera$entities);
		try {
			copy = new SectionCopy(chunk, chunk.getSectionIndexFromSectionY(y));
		} finally {
			RegionSnapshotCache.ACTIVE.set(previous);
		}
		sectionCopyCache.put(key, copy);
		return copy;
	}
}
