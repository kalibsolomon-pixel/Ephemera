package com.ephemera.mixin.common;

import com.ephemera.engine.chunk.LocalChunkTransfer;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.nbt.CompoundTag;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(targets = "net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData$BlockEntityInfo")
abstract class LocalChunkBlockEntityMixin {
	// Unique call in create. Its Provider argument moved from HolderLookup to HolderGetter in 26.4.
	@ModifyExpressionValue(method = "create", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/world/level/block/entity/BlockEntity;getUpdateTag"), require = 1)
	private static CompoundTag ephemera$isolate(CompoundTag tag) {
		return tag != null && LocalChunkTransfer.capturing() ? tag.copy() : tag;
	}
}
