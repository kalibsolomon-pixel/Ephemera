package com.ephemera.mixin.client.engine;

import com.ephemera.engine.chunk.LocalChunkTransfer;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(ClientPacketListener.class)
abstract class LocalChunkConsumerMixin {
	@Redirect(method = "updateLevelChunk", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/network/protocol/game/ClientboundLevelChunkPacketData;getReadBuffer()Lnet/minecraft/network/FriendlyByteBuf;"))
	private FriendlyByteBuf ephemera$readSections(ClientboundLevelChunkPacketData data) {
		return LocalChunkTransfer.read(data);
	}
}
