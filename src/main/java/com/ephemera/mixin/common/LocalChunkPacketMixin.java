package com.ephemera.mixin.common;

import com.ephemera.engine.chunk.LocalChunkTransferAccess;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(ClientboundLevelChunkWithLightPacket.class)
abstract class LocalChunkPacketMixin implements LocalChunkTransferAccess.Packet {
	@Shadow @Final private ClientboundLevelChunkPacketData chunkData;

	@Override public ClientboundLevelChunkPacketData ephemera$chunkData() { return chunkData; }
}
