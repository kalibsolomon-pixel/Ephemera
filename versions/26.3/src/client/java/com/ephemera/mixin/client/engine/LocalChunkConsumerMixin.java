package com.ephemera.mixin.client.engine;

import com.ephemera.engine.chunk.LocalChunkTransfer;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(LevelChunk.class)
abstract class LocalChunkConsumerMixin {
	@Redirect(method = "replaceWithPacketData", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/network/protocol/game/ClientboundLevelChunkPacketData;getReadBuffer()Lnet/minecraft/network/FriendlyByteBuf;"))
	private FriendlyByteBuf ephemera$readSections(ClientboundLevelChunkPacketData data) {
		return LocalChunkTransfer.read(data);
	}
}
