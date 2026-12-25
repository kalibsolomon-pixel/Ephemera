package com.ephemera.mixin.common;

import com.ephemera.engine.chunk.LocalChunkTransfer;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.network.PlayerChunkSender;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.lighting.LevelLightEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.BitSet;

@Mixin(PlayerChunkSender.class)
abstract class LocalChunkSenderMixin {
	@WrapOperation(method = "sendChunk", at = @At(value = "NEW",
		target = "(Lnet/minecraft/world/level/chunk/LevelChunk;Lnet/minecraft/world/level/lighting/LevelLightEngine;Ljava/util/BitSet;Ljava/util/BitSet;)Lnet/minecraft/network/protocol/game/ClientboundLevelChunkWithLightPacket;"))
	private static ClientboundLevelChunkWithLightPacket ephemera$create(
			LevelChunk chunk, LevelLightEngine engine, BitSet sky, BitSet block,
			Operation<ClientboundLevelChunkWithLightPacket> original,
			@Local(argsOnly = true) ServerGamePacketListenerImpl listener,
			@Local(argsOnly = true) ServerLevel level) {
		if (!LocalChunkTransfer.beginCapture(listener, level, chunk)) {
			return original.call(chunk, engine, sky, block);
		}
		try {
			return original.call(chunk, engine, sky, block);
		} finally {
			LocalChunkTransfer.endCapture();
		}
	}
}
