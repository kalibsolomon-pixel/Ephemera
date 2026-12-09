package com.ephemera.mixin.common;

import com.ephemera.EphemeraCommon;
import com.ephemera.engine.common.EntityClassIndex;
import com.ephemera.engine.common.FastChunkLookup;
import java.util.function.BooleanSupplier;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Exposes O(1) loaded-chunk lookup and collidable-entity tracking to the shared physics, fluid,
 * and entity-tick fast paths via {@link FastChunkLookup}, mirroring the client's
 * {@code ClientLevelTickFastMixin} on the server side.
 *
 * <p>{@code ephemera$getLoadedChunk} delegates to {@link ServerChunkCache#getChunkNow}, which on
 * the server thread is a pure "what is loaded now" probe (cache scan, then
 * {@code ChunkHolder.getChunkIfPresent(FULL)}) and returns {@code null} off-thread, making the
 * callers fall back to vanilla's generic chunk dispatch — the same conservative fallback the
 * client lookup gives.
 *
 * <p>The collidable counter follows the client mixin's authoritative-recount design: entities
 * entering through the private {@code addEntity} funnel ({@code addFreshEntity},
 * {@code addWithUUID}, {@code addDuringTeleport}) or {@code addPlayer} increment immediately,
 * but persistent entities restored from loaded chunk NBT enter via
 * {@code PersistentEntitySectionManager} directly, so {@code tick} HEAD recounts the whole
 * entity getter every tick. Removals bypass {@code ServerLevel} entirely ({@code discard()}
 * unwinds through the entity-section callbacks), so they can only leave the count too HIGH —
 * the safe direction that merely skips the fast path — and the next recount corrects it. Chunk
 * loads can only leave it too LOW for the remainder of the current tick, bounding any drift to
 * a single tick exactly like the client implementation.
 */
@Mixin(ServerLevel.class)
abstract class ServerLevelFastChunkLookupMixin implements FastChunkLookup {
	@Shadow @Final private ServerChunkCache chunkSource;
	@Shadow @Final private PersistentEntitySectionManager<Entity> entityManager;

	@Unique private int ephemera$collidableEntities;

	@Override
	public @Nullable LevelChunk ephemera$getLoadedChunk(int chunkX, int chunkZ) {
		return this.chunkSource.getChunkNow(chunkX, chunkZ);
	}

	@Override
	public boolean ephemera$hasCollidableEntities() {
		return this.ephemera$collidableEntities > 0;
	}

	@Inject(method = "tick(Ljava/util/function/BooleanSupplier;)V", at = @At("HEAD"))
	private void ephemera$reconcileCollidableEntities(BooleanSupplier shouldTickTime, CallbackInfo ci) {
		if (!EphemeraCommon.config().engineFastCollisions) {
			return;
		}
		int count = 0;
		for (Entity entity : this.entityManager.getEntityGetter().getAll()) {
			if (!entity.isRemoved() && EntityClassIndex.canCollideOverride(entity.getClass())) {
				count++;
			}
		}
		this.ephemera$collidableEntities = count;
	}

	@Inject(method = "addEntity(Lnet/minecraft/world/entity/Entity;)Z", at = @At("RETURN"))
	private void ephemera$onAddEntity(Entity entity, CallbackInfoReturnable<Boolean> cir) {
		if (cir.getReturnValue() && entity != null && EntityClassIndex.canCollideOverride(entity.getClass())) {
			this.ephemera$collidableEntities++;
		}
	}

	@Inject(method = "addPlayer(Lnet/minecraft/server/level/ServerPlayer;)V", at = @At("RETURN"))
	private void ephemera$onAddPlayer(ServerPlayer player, CallbackInfo ci) {
		if (player != null && !player.isRemoved() && EntityClassIndex.canCollideOverride(player.getClass())) {
			this.ephemera$collidableEntities++;
		}
	}
}
