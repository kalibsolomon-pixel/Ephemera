package com.ephemera.mixin.common;

import com.ephemera.engine.chunk.ChunkLoadParallelism;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.server.level.ThrottlingChunkTaskDispatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** See {@link ChunkLoadParallelism}. */
@Mixin(ThrottlingChunkTaskDispatcher.class)
abstract class ChunkTicketThrottleMixin {
	@ModifyExpressionValue(method = "popTasks", at = @At(value = "FIELD",
		target = "Lnet/minecraft/server/level/ThrottlingChunkTaskDispatcher;maxChunksInExecution:I"))
	private int ephemera$chunksInFlight(int limit) {
		return (Object) this instanceof ChunkLoadParallelism.Backlog queue
			? ChunkLoadParallelism.limit(limit, queue.ephemera$backlog()) : limit;
	}
}
