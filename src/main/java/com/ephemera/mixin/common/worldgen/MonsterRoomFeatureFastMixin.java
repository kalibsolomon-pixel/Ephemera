package com.ephemera.mixin.common.worldgen;

import com.ephemera.EphemeraCommon;
import net.minecraft.core.BlockPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Eliminates the two {@code BlockPos.offset(III)} allocations per attempted dungeon inside
 * {@code MonsterRoomFeature.place} (~78 MB / 10s of {@code BlockPos} churn from
 * {@code BlockPos @ BlockPos.offset <- MonsterRoomFeature.place <- Feature.place <-
 * ConfiguredFeature.place} in {@code worldgen_frontier} on MC 26.2/26.3).
 *
 * <p>The read-only ceiling/floor/doorway validation scan runs on every attempted dungeon and the
 * ~95% that fail validation abort before placing anything, so both {@code origin.offset(x, y, z)}
 * call sites (bytecode offsets 124/302 in 26.2 and 106/282 in 26.3 — byte-identical instruction
 * sequence, the only difference being 26.3's widened
 * {@code place(WorldGenLevel, ChunkGenerator, RandomSource, BlockPos)} signature) are redirected
 * onto a two-slot thread-local ring of {@code MutableBlockPos}.
 *
 * <p>Safety, from bytecode: the redirected position's only consumers are {@code getBlockState},
 * {@code isEmptyBlock}, {@code getY}, {@code below} (which returns a fresh immutable), and
 * {@code safeSetBlock}/{@code setBlock}. {@code LevelChunk.setBlockState} reads the coordinates
 * into locals immediately, {@code BlockEntity}'s constructor stores {@code pos.immutable()} (a
 * copy), {@code ServerLevel.updatePOIOnBlockStateChange} early-outs on non-POI states and copies
 * via {@code immutable()} even when it proceeds, and {@code RandomizableContainer.setBlockEntityLootTable}
 * and {@code getBlockEntity} receive a separately allocated {@code new BlockPos} or the origin, so
 * nothing ever retains a ring slot. Usage is strictly sequential — each slot dies before the next
 * {@code offset} call — and no callback inside {@code place} ({@code nextInt}, block queries,
 * {@code setBlock}) can re-enter feature placement on the same thread; the ring additionally
 * absorbs a hypothetical single-level nest by handing the outer and inner live positions
 * different slots.
 */
@Mixin(targets = "net.minecraft.world.level.levelgen.feature.MonsterRoomFeature")
public abstract class MonsterRoomFeatureFastMixin {
	@Unique private static final ThreadLocal<BlockPos.MutableBlockPos[]> EPHEMERA$SCRATCHES =
		ThreadLocal.withInitial(() -> new BlockPos.MutableBlockPos[] {
			new BlockPos.MutableBlockPos(), new BlockPos.MutableBlockPos()
		});
	@Unique private static final ThreadLocal<int[]> EPHEMERA$ROTATION = ThreadLocal.withInitial(() -> new int[1]);

	@Redirect(
		method = {
			"place(Lnet/minecraft/world/level/levelgen/feature/FeaturePlaceContext;)Z",
			"place(Lnet/minecraft/world/level/WorldGenLevel;Lnet/minecraft/world/level/chunk/ChunkGenerator;"
				+ "Lnet/minecraft/util/RandomSource;Lnet/minecraft/core/BlockPos;)Z"
		},
		at = @At(value = "INVOKE",
			target = "Lnet/minecraft/core/BlockPos;offset(III)Lnet/minecraft/core/BlockPos;")
	)
	BlockPos ephemera$offsetWithoutAllocating(BlockPos origin, int x, int y, int z) {
		if (!EphemeraCommon.config().engineFastWorldgenNoise) {
			return origin.offset(x, y, z);
		}
		int[] rotation = EPHEMERA$ROTATION.get();
		int slot = (rotation[0] + 1) & 1;
		rotation[0] = slot;
		return EPHEMERA$SCRATCHES.get()[slot].set(origin.getX() + x, origin.getY() + y, origin.getZ() + z);
	}
}
