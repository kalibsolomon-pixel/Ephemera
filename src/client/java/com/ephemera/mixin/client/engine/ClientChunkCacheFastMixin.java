package com.ephemera.mixin.client.engine;

import com.ephemera.engine.client.ClientChunkCacheFastAccess;
import com.ephemera.engine.client.ClientChunkStorageFastLookup;
import com.ephemera.engine.common.FastLightUpdateTarget;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.jspecify.annotations.Nullable;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;

/**
 * Eliminates two redundant {@code volatile} reads of {@code ClientChunkCache.storage} (and the
 * view-radius-swap TOCTOU window) on every client chunk lookup by mirroring the active storage
 * reference through {@link ClientChunkStorageFastLookup}.
 */
@Mixin(ClientChunkCache.class)
abstract class ClientChunkCacheFastMixin implements ClientChunkCacheFastAccess, FastLightUpdateTarget {
	@Shadow @Final private LevelChunk emptyChunk;
	@Shadow volatile ClientChunkCache.Storage storage;
	@Unique private volatile @Nullable ClientChunkStorageFastLookup ephemera$storage;

	@Shadow
	private static boolean isValidChunk(@Nullable LevelChunk chunk, int x, int z) {
		throw new AssertionError();
	}

	@Override
	public @Nullable ClientChunkStorageFastLookup ephemera$storageLookup() {
		return this.ephemera$storage;
	}

	@Override
	public void ephemera$onLightUpdate(LightLayer layer, long sectionNode) {
		Minecraft.getInstance().levelExtractor.setSectionDirty(
			SectionPos.x(sectionNode), SectionPos.y(sectionNode), SectionPos.z(sectionNode));
	}

	@WrapOperation(
		method = {"<init>", "updateViewRadius"},
		at = @At(
			value = "FIELD",
			target = "Lnet/minecraft/client/multiplayer/ClientChunkCache;storage:Lnet/minecraft/client/multiplayer/ClientChunkCache$Storage;",
			opcode = Opcodes.PUTFIELD
		)
	)
	private void ephemera$mirrorStorage(
		ClientChunkCache instance,
		@Coerce Object value,
		Operation<Void> original
	) {
		original.call(instance, value);
		this.ephemera$storage = (value instanceof ClientChunkStorageFastLookup lookup) ? lookup : null;
	}

	/**
	 * @author Ephemera
	 * @reason Single-volatile-read client chunk lookup without MixinExtras {@code @WrapMethod}
	 *         {@code Operation} closure allocations on every block/light/entity lookup.
	 */
	@Overwrite
	public @Nullable LevelChunk getChunk(int x, int z, ChunkStatus status, boolean load) {
		ClientChunkStorageFastLookup lookup = this.ephemera$storage;
		if (lookup != null) {
			LevelChunk chunk = lookup.ephemera$getChunkIfValid(x, z);
			if (chunk != null) {
				return chunk;
			}
			return load ? this.emptyChunk : null;
		}
		// Companion ClientChunkCacheStorageMixin absent: fall back cleanly to vanilla storage lookup.
		ClientChunkCache.Storage s = this.storage;
		if (s != null && s.inRange(x, z)) {
			LevelChunk chunk = s.getChunk(s.getIndex(x, z));
			if (isValidChunk(chunk, x, z)) {
				return chunk;
			}
		}
		return load ? this.emptyChunk : null;
	}
}
