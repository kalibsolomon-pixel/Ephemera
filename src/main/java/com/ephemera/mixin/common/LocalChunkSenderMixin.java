package com.ephemera.mixin.common;

import com.ephemera.engine.chunk.LocalChunkTransfer;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.network.PlayerChunkSender;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.lighting.LevelLightEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.BitSet;

@Mixin(PlayerChunkSender.class)
abstract class LocalChunkSenderMixin {
	@Redirect(method = "sendChunk", at = @At(value = "NEW",
		target = "(Lnet/minecraft/world/level/chunk/LevelChunk;Lnet/minecraft/world/level/lighting/LevelLightEngine;Ljava/util/BitSet;Ljava/util/BitSet;)Lnet/minecraft/network/protocol/game/ClientboundLevelChunkWithLightPacket;"))
	private static ClientboundLevelChunkWithLightPacket ephemera$create(LevelChunk chunk, LevelLightEngine engine,
			BitSet sky, BitSet block, ServerGamePacketListenerImpl listener, ServerLevel level, LevelChunk sent) {
		return LocalChunkTransfer.create(listener, level, chunk, engine, sky, block);
	}
}
