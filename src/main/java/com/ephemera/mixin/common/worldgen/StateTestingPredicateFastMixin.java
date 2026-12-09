package com.ephemera.mixin.common.worldgen;

import com.ephemera.EphemeraCommon;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Eliminates the per-call {@code BlockPos.offset(Vec3i)} allocation inside
 * {@code StateTestingPredicate.test} (~75 MB / 10s of {@code BlockPos} churn from
 * {@code MutableBlockPos.immutable <- MutableBlockPos.offset <- BlockPos.offset <-
 * StateTestingPredicate.test} in {@code worldgen_frontier} on MC 26.2/26.3).
 *
 * <p>The final {@code test} bridge is {@code return this.test(level.getBlockState(pos.offset(this.offset)))}
 * on 26.2 ({@code WorldGenLevel} parameter) and byte-identical modulo the widened
 * {@code LevelAccessor} parameter on 26.3, so both signatures are targeted here. Bytecode shows the
 * offset position is consumed only by {@code getBlockState} and never passed to the abstract
 * {@code test(BlockState)} or retained, so a thread-local {@code MutableBlockPos} scratch is safe.
 *
 * <p>Re-entrancy is airtight by construction: the {@code getBlockState} release hooks mark
 * "a block query is in flight" around the original call, and any nested {@code test} invoked from
 * inside a query (a modded {@code BlockGetter} re-running worldgen, for example) sees the mark and
 * falls back to vanilla's fresh allocation instead of handing out the scratch. At most one scratch
 * is therefore in flight per thread, and it is overwritten only after the query that read it has
 * returned. Vanilla itself relies on the same contract elsewhere ({@code Feature.markAboveForPostProcessing}
 * passes a {@code MutableBlockPos} to {@code getBlockState}/{@code getChunk}), so implementations
 * that retained the argument would already corrupt vanilla.
 */
@Mixin(targets = "net.minecraft.world.level.levelgen.blockpredicates.StateTestingPredicate")
public abstract class StateTestingPredicateFastMixin {
	@Unique private static final ThreadLocal<BlockPos.MutableBlockPos> EPHEMERA$SCRATCH =
		ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);
	/** Slot {@code [0]} is true while a thread's wrapped {@code getBlockState} call is executing. */
	@Unique private static final ThreadLocal<boolean[]> EPHEMERA$IN_BLOCK_QUERY =
		ThreadLocal.withInitial(() -> new boolean[1]);

	@Redirect(
		method = {
			"test(Lnet/minecraft/world/level/WorldGenLevel;Lnet/minecraft/core/BlockPos;)Z",
			"test(Lnet/minecraft/world/level/LevelAccessor;Lnet/minecraft/core/BlockPos;)Z"
		},
		at = @At(value = "INVOKE",
			target = "Lnet/minecraft/core/BlockPos;offset(Lnet/minecraft/core/Vec3i;)Lnet/minecraft/core/BlockPos;")
	)
	// Package-private so the Wave 7B unit tests in this package can drive the handler directly.
	BlockPos ephemera$offsetWithoutAllocating(BlockPos pos, Vec3i offsetVec) {
		if (!EphemeraCommon.config().engineFastWorldgenNoise) {
			return pos.offset(offsetVec);
		}
		if (offsetVec.getX() == 0 && offsetVec.getY() == 0 && offsetVec.getZ() == 0) {
			// Zero offset: the query position is the caller's own position, bit-exact with zero work.
			return pos;
		}
		if (EPHEMERA$IN_BLOCK_QUERY.get()[0]) {
			// Re-entered from inside a getBlockState implementation: the scratch may still be in
			// flight there, so fall back to vanilla's fresh allocation.
			return pos.offset(offsetVec);
		}
		return EPHEMERA$SCRATCH.get().set(
			pos.getX() + offsetVec.getX(), pos.getY() + offsetVec.getY(), pos.getZ() + offsetVec.getZ());
	}

	/**
	 * Release bracket for 26.2, whose {@code test} invokes {@code WorldGenLevel.getBlockState}.
	 * {@code require = 0} because only one of the two level interfaces exists per game version.
	 */
	@Redirect(
		method = {
			"test(Lnet/minecraft/world/level/WorldGenLevel;Lnet/minecraft/core/BlockPos;)Z",
			"test(Lnet/minecraft/world/level/LevelAccessor;Lnet/minecraft/core/BlockPos;)Z"
		},
		at = @At(value = "INVOKE",
			target = "Lnet/minecraft/world/level/WorldGenLevel;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"),
		require = 0
	)
	// Package-private so the Wave 7B unit tests in this package can drive the handler directly.
	BlockState ephemera$releaseScratchWorldGenLevel(WorldGenLevel level, BlockPos pos) {
		boolean[] inBlockQuery = EPHEMERA$IN_BLOCK_QUERY.get();
		boolean previous = inBlockQuery[0];
		inBlockQuery[0] = true;
		try {
			return level.getBlockState(pos);
		} finally {
			inBlockQuery[0] = previous;
		}
	}

	/**
	 * Release bracket for 26.3, whose {@code test} invokes {@code LevelAccessor.getBlockState}.
	 * {@code require = 0} because only one of the two level interfaces exists per game version.
	 */
	@Redirect(
		method = {
			"test(Lnet/minecraft/world/level/WorldGenLevel;Lnet/minecraft/core/BlockPos;)Z",
			"test(Lnet/minecraft/world/level/LevelAccessor;Lnet/minecraft/core/BlockPos;)Z"
		},
		at = @At(value = "INVOKE",
			target = "Lnet/minecraft/world/level/LevelAccessor;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"),
		require = 0
	)
	// Package-private so the Wave 7B unit tests in this package can drive the handler directly.
	BlockState ephemera$releaseScratchLevelAccessor(LevelAccessor level, BlockPos pos) {
		boolean[] inBlockQuery = EPHEMERA$IN_BLOCK_QUERY.get();
		boolean previous = inBlockQuery[0];
		inBlockQuery[0] = true;
		try {
			return level.getBlockState(pos);
		} finally {
			inBlockQuery[0] = previous;
		}
	}
}
