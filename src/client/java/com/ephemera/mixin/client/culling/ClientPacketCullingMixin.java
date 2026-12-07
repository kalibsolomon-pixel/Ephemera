package com.ephemera.mixin.client.culling;

import com.ephemera.render.culling.EntityOcclusionManager;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityLinkPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Targeted occlusion invalidation on multiplayer chunk/section packets: avoids wiping the entire
 * section opacity cache and particle light cache on every incoming chunk stream or multi-block
 * update packet.
 */
@Mixin(ClientPacketListener.class)
public abstract class ClientPacketCullingMixin {
	@Inject(method = "handleEntityLinkPacket", at = @At("RETURN"))
	private void ephemera$leash(ClientboundSetEntityLinkPacket packet, CallbackInfo ci) {
		EntityOcclusionManager.leashPacket(packet.getDestId());
	}

	@Inject(method = "handleChunkBlocksUpdate", at = @At("RETURN"))
	private void ephemera$sectionBlocks(ClientboundSectionBlocksUpdatePacket packet, CallbackInfo ci) {
		SectionPos pos = ((SectionBlocksUpdatePacketAccessor) packet).ephemera$sectionPos();
		if (pos != null) {
			EntityOcclusionManager.sectionChanged(pos.x(), pos.y(), pos.z());
		} else {
			EntityOcclusionManager.terrainChanged();
		}
	}

	@Inject(method = "handleLevelChunkWithLight", at = @At("RETURN"))
	private void ephemera$chunkWithLight(ClientboundLevelChunkWithLightPacket packet, CallbackInfo ci) {
		LevelChunkWithLightPacketAccessor acc = (LevelChunkWithLightPacketAccessor) (Object) packet;
		EntityOcclusionManager.chunkChanged(acc.ephemera$x(), acc.ephemera$z());
	}

	@Inject(method = "handleForgetLevelChunk", at = @At("RETURN"))
	private void ephemera$forgetChunk(ClientboundForgetLevelChunkPacket packet, CallbackInfo ci) {
		EntityOcclusionManager.chunkChanged(packet.pos().x(), packet.pos().z());
	}
}
