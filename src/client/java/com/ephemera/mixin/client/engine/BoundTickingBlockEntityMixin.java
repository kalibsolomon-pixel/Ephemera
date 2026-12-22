package com.ephemera.mixin.client.engine;

import com.ephemera.core.terrain.BlockValidity;
import java.util.Set;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(targets = "net.minecraft.world.level.chunk.LevelChunk$BoundTickingBlockEntity")
abstract class BoundTickingBlockEntityMixin {
	@Unique private BlockEntityType<?> ephemera$type;
	@Unique private Set<Block> ephemera$valid;
	@Unique private Block ephemera$block;

	@Redirect(method = "tick", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/world/level/block/entity/BlockEntityType;isValid(Lnet/minecraft/world/level/block/state/BlockState;)Z"))
	private boolean ephemera$validBlock(BlockEntityType<?> type, BlockState state) {
		if (type.getClass() != BlockEntityType.class || !((Object) type instanceof BlockEntityTypeAccessor access)) {
			return type.isValid(state);
		}
		Set<Block> valid = access.ephemera$validBlocks();
		Block block = state.getBlock();
		if (block == ephemera$block && type == ephemera$type && valid == ephemera$valid) return true;
		if (!type.isValid(state)) return false;
		if (BlockValidity.stable(valid)) {
			ephemera$block = block;
			ephemera$type = type;
			ephemera$valid = valid;
		}
		return true;
	}
}
