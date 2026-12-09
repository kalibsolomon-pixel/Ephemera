package com.ephemera.mixin.common;

import com.ephemera.engine.common.FastChunkLookup;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Exposes O(1) loaded-chunk lookup to the shared physics, fluid, and entity-tick fast paths via
 * {@link FastChunkLookup}, mirroring the client's {@code ClientLevelTickFastMixin} on the server
 * side.
 *
 * <p>{@code ephemera$getLoadedChunk} delegates to {@link ServerChunkCache#getChunkNow}, which on
 * the server thread is a pure "what is loaded now" probe (cache scan, then
 * {@code ChunkHolder.getChunkIfPresent(FULL)}) and returns {@code null} off-thread, making the
 * callers fall back to vanilla's generic chunk dispatch — the same conservative fallback the
 * client lookup gives.
 *
 * <p>{@code ephemera$hasCollidableEntities} conservatively reports {@code true}: persistent
 * entities restored from loaded chunk NBT enter via {@code PersistentEntitySectionManager}
 * without passing {@code ServerLevel.addEntity/addPlayer}, and removals unwind through the
 * entity-section callbacks without touching {@code ServerLevel} either, so any incremental
 * counter can drift too LOW for the remainder of the current tick — the unsafe direction that
 * would skip a real collision. Reporting {@code true} keeps the server entity-collision paths on
 * vanilla behavior while the O(1) chunk lookups above stay active, and avoids the per-tick full
 * entity-scan recount entirely.
 */
@Mixin(ServerLevel.class)
abstract class ServerLevelFastChunkLookupMixin implements FastChunkLookup {
	@Shadow @Final private ServerChunkCache chunkSource;

	@Override
	public @Nullable LevelChunk ephemera$getLoadedChunk(int chunkX, int chunkZ) {
		return this.chunkSource.getChunkNow(chunkX, chunkZ);
	}

	@Override
	public boolean ephemera$hasCollidableEntities() {
		// Conservative: never let a server collision fast path assume an empty entity set.
		return true;
	}
}
