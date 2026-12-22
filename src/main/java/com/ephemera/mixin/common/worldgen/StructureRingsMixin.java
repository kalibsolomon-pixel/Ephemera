package com.ephemera.mixin.common.worldgen;

import com.ephemera.engine.worldgen.YieldingQueue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

/**
 * Opening a world looks for a place for each of its 128 strongholds, which keeps every worker thread
 * busy for most of a second while the chunks around the player wait to be read. Only newly generated
 * chunks and {@code /locate} need the result.
 */
@Mixin(ChunkGeneratorStructureState.class)
abstract class StructureRingsMixin {
	@Unique private volatile YieldingQueue ephemera$rings;

	@WrapOperation(method = "generateRingPositions", at = @At(value = "INVOKE",
		target = "Ljava/util/concurrent/CompletableFuture;supplyAsync(Ljava/util/function/Supplier;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"))
	private CompletableFuture<ChunkPos> ephemera$searchLater(Supplier<ChunkPos> search, Executor pool,
			Operation<CompletableFuture<ChunkPos>> original) {
		YieldingQueue rings = ephemera$rings;
		if (rings == null) {
			rings = ephemera$rings = new YieldingQueue(pool, Math.max(1, Runtime.getRuntime().availableProcessors() / 8));
		}
		return original.call(search, rings);
	}

	@Inject(method = "getRingPositionsFor", at = @At(value = "INVOKE", target = "Ljava/util/concurrent/CompletableFuture;join()Ljava/lang/Object;"))
	private void ephemera$searchNow(CallbackInfoReturnable<List<ChunkPos>> cir) {
		YieldingQueue rings = ephemera$rings;
		if (rings != null) rings.hurry();
	}
}
