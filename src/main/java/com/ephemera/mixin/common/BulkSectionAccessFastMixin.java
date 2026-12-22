package com.ephemera.mixin.common;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.chunk.BulkSectionAccess;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Eliminates the capturing {@code Long2ObjectFunction} lambda allocated by
 * {@link BulkSectionAccess#getSection(BlockPos)} on every section-cache miss during ore placement.
 */
@Mixin(BulkSectionAccess.class)
abstract class BulkSectionAccessFastMixin {
	@Shadow @Final private LevelAccessor level;
	@Shadow @Final private Long2ObjectMap<LevelChunkSection> acquiredSections;
	@Shadow private @Nullable LevelChunkSection lastSection;
	@Shadow private long lastSectionKey;

	@Redirect(method = "<init>", at = @At(value = "NEW", target = "Lit/unimi/dsi/fastutil/longs/Long2ObjectOpenHashMap;"))
	private Long2ObjectOpenHashMap<LevelChunkSection> ephemera$smallSectionMap() {
		return new Long2ObjectOpenHashMap<>(2);
	}

	/**
	 * @author Ephemera
	 * @reason Replaces computeIfAbsent capturing lambda with plain get/put while preserving exact acquire/release semantics.
	 */
	@Overwrite
	public @Nullable LevelChunkSection getSection(BlockPos pos) {
		int sectionIdx = this.level.getSectionIndex(pos.getY());
		if (sectionIdx < 0 || sectionIdx >= this.level.getSectionsCount()) {
			return null;
		}
		long key = SectionPos.asLong(pos);
		LevelChunkSection section = this.lastSection;
		if (section == null || this.lastSectionKey != key) {
			section = this.acquiredSections.get(key);
			if (section == null) {
				ChunkAccess chunk = this.level.getChunk(
					SectionPos.blockToSectionCoord(pos.getX()),
					SectionPos.blockToSectionCoord(pos.getZ()));
				section = chunk.getSection(sectionIdx);
				section.acquire();
				this.acquiredSections.put(key, section);
			}
			this.lastSection = section;
			this.lastSectionKey = key;
		}
		return section;
	}
}
