package com.ephemera.mixin.common;

import com.ephemera.EphemeraCommon;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Eliminates ~95% of {@link BlockPos} allocations inside {@link ServerLevel#tickChunk} (~7–18.6 MB / 6 s
 * on the server thread): reuses a single per-level {@link BlockPos.MutableBlockPos} to probe
 * {@code section.getBlockState(lx, ly, lz)} with the bit-exact vanilla {@code randValue} LCG step,
 * and promotes to an immutable {@link BlockPos#immutable()} copy only when the sampled block or
 * fluid is actually randomly ticking.
 */
@Mixin(ServerLevel.class)
abstract class ServerLevelTickChunkFastMixin {
	@Unique private final BlockPos.MutableBlockPos ephemera$randomTickPos = new BlockPos.MutableBlockPos();

	@Redirect(
		method = "tickChunk",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/server/level/ServerLevel;getBlockRandomPos(IIII)Lnet/minecraft/core/BlockPos;",
			ordinal = 1
		)
	)
	private BlockPos ephemera$probeRandomTickPos(ServerLevel self, int x, int y, int z, int yMask) {
		if (!EphemeraCommon.config().engineFastChunkLookup || !((Object) self instanceof LevelRandValueAccess rand)) {
			return self.getBlockRandomPos(x, y, z, yMask);
		}
		int next = rand.ephemera$getRandValue() * 3 + 1013904223;
		rand.ephemera$setRandValue(next);
		int r = next >> 2;
		return this.ephemera$randomTickPos.set(x + (r & 15), y + ((r >> 16) & yMask), z + ((r >> 8) & 15));
	}

	@ModifyArg(
		method = "tickChunk",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/world/level/block/state/BlockState;randomTick(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/core/BlockPos;Lnet/minecraft/util/RandomSource;)V"
		),
		index = 1
	)
	private BlockPos ephemera$immutableBlockTickPos(BlockPos pos) {
		return pos == this.ephemera$randomTickPos ? pos.immutable() : pos;
	}

	@ModifyArg(
		method = "tickChunk",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/world/level/material/FluidState;randomTick(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/core/BlockPos;Lnet/minecraft/util/RandomSource;)V"
		),
		index = 1
	)
	private BlockPos ephemera$immutableFluidTickPos(BlockPos pos) {
		return pos == this.ephemera$randomTickPos ? pos.immutable() : pos;
	}
}
