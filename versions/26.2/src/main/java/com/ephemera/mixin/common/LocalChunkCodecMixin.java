package com.ephemera.mixin.common;

import com.ephemera.engine.chunk.LocalChunkTransferAccess;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(ClientboundLevelChunkPacketData.class)
abstract class LocalChunkCodecMixin {
	@ModifyExpressionValue(method = "write", require = 2, at = @At(value = "FIELD",
		target = "Lnet/minecraft/network/protocol/game/ClientboundLevelChunkPacketData;buffer:[B"))
	private byte[] ephemera$encode(byte[] bytes) {
		return (Object) this instanceof LocalChunkTransferAccess access ? access.ephemera$bytes() : bytes;
	}
}
