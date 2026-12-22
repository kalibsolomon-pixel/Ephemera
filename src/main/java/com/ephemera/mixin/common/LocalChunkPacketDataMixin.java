package com.ephemera.mixin.common;

import com.ephemera.engine.chunk.LocalChunkSnapshot;
import com.ephemera.engine.chunk.LocalChunkTransfer;
import com.ephemera.engine.chunk.LocalChunkTransferAccess;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(ClientboundLevelChunkPacketData.class)
abstract class LocalChunkPacketDataMixin implements LocalChunkTransferAccess {
	@Shadow @Final private byte[] buffer;
	@Shadow private static int calculateChunkSize(LevelChunk chunk) { throw new AssertionError(); }
	@Unique private LocalChunkSnapshot ephemera$snapshot;

	@Redirect(method = "<init>(Lnet/minecraft/world/level/chunk/LevelChunk;)V", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/network/protocol/game/ClientboundLevelChunkPacketData;calculateChunkSize(Lnet/minecraft/world/level/chunk/LevelChunk;)I"))
	private int ephemera$capture(LevelChunk chunk) {
		ephemera$snapshot = LocalChunkTransfer.capture(chunk);
		return ephemera$snapshot == null ? calculateChunkSize(chunk) : 0;
	}

	@Redirect(method = "<init>(Lnet/minecraft/world/level/chunk/LevelChunk;)V", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/network/protocol/game/ClientboundLevelChunkPacketData;extractChunkData(Lnet/minecraft/network/FriendlyByteBuf;Lnet/minecraft/world/level/chunk/LevelChunk;)V"))
	private void ephemera$extract(FriendlyByteBuf writer, LevelChunk chunk) {
		if (ephemera$snapshot == null) ClientboundLevelChunkPacketData.extractChunkData(writer, chunk);
	}

	@Redirect(method = "getReadBuffer", at = @At(value = "FIELD",
		target = "Lnet/minecraft/network/protocol/game/ClientboundLevelChunkPacketData;buffer:[B"))
	private byte[] ephemera$read(ClientboundLevelChunkPacketData data) {
		return ephemera$bytes();
	}

	@Override public LocalChunkSnapshot ephemera$snapshot() { return ephemera$snapshot; }
	@Override public byte[] ephemera$bytes() { return ephemera$snapshot == null ? buffer : ephemera$snapshot.bytes(); }
}
