package com.ephemera.mixin.client.culling;

import com.ephemera.engine.common.LightPacketOwnership;
import com.ephemera.render.culling.EntityOcclusionManager;
import com.ephemera.render.pacing.FrameStallDiagnostics;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.SectionPos;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketListener;
import net.minecraft.network.protocol.BundlePacket;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityLinkPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Targeted occlusion invalidation on multiplayer chunk/section packets and zero-copy light section
 * byte-array ownership transfer when exclusivity is guaranteed (never when replay mods may retain
 * packet references or on published LAN servers).
 */
@Mixin(ClientPacketListener.class)
public abstract class ClientPacketCullingMixin {
	@Unique
	private static final boolean EPHEMERA$REPLAY_MOD_LOADED =
		FabricLoader.getInstance().isModLoaded("replaymod")
			|| FabricLoader.getInstance().isModLoaded("flashback");

	@Unique
	private boolean ephemera$canTakeLightBytes;

	// Measure only the vanilla dispatch. Never enumerate a bundle a second time,
	// split it across frames, or count a nested bundle as well as its children.
	@WrapOperation(method = "handleBundlePacket", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/network/protocol/Packet;handle(Lnet/minecraft/network/PacketListener;)V"), require = 0)
	private void ephemera$timeBundleChild(Packet<?> packet, PacketListener listener, Operation<Void> original) {
		if (!FrameStallDiagnostics.timingBundle() || packet instanceof BundlePacket<?>) {
			original.call(packet, listener);
			return;
		}
		long start = System.nanoTime();
		original.call(packet, listener);
		long elapsed = System.nanoTime() - start;
		FrameStallDiagnostics.recordBundleChild(packet.getClass(), elapsed, packet instanceof ClientboundLevelChunkWithLightPacket);
		if (packet instanceof ClientboundForgetLevelChunkPacket) FrameStallDiagnostics.addChunkUnloadNs(elapsed);
	}

	@WrapMethod(method = "applyLightData")
	private void ephemera$scopeLightPacketBytes(
		int x, int z, ClientboundLightUpdatePacketData lightData, boolean trustEdges, Operation<Void> original
	) {
		boolean prev = this.ephemera$canTakeLightBytes;
		boolean claimed = false;
		if (!EPHEMERA$REPLAY_MOD_LOADED && (Object) lightData instanceof LightPacketOwnership own) {
			Connection conn = ((ClientPacketListener) (Object) this).getConnection();
			boolean memoryConn = conn != null && conn.isMemoryConnection();
			boolean allowNetwork = conn != null && !memoryConn;
			IntegratedServer server = memoryConn ? Minecraft.getInstance().getSingleplayerServer() : null;
			boolean allowLocal = memoryConn && server != null
				&& !server.isDedicatedServer()
				&& server.isSingleplayer()
				&& !server.isPublished();
			claimed = own.ephemera$claimByteOwnership(allowNetwork, allowLocal);
		}
		this.ephemera$canTakeLightBytes = claimed;
		try {
			original.call(x, z, lightData, trustEdges);
		} finally {
			this.ephemera$canTakeLightBytes = prev;
		}
	}

	/**
	 * Skips the redundant 2 KB {@code byte[].clone()} inside {@code readSectionList} when exclusive
	 * ownership was claimed for the enclosing {@code applyLightData} call, without overwriting
	 * {@code readSectionList} so other mods' injections stay intact.
	 */
	@WrapOperation(
		method = "readSectionList",
		at = @At(value = "INVOKE", target = "clone()Ljava/lang/Object;")
	)
	private Object ephemera$skipOwnedLightClone(byte[] raw, Operation<Object> original) {
		return this.ephemera$canTakeLightBytes ? raw : original.call(raw);
	}

	@Inject(method = "handleEntityLinkPacket", at = @At("RETURN"))
	private void ephemera$leash(ClientboundSetEntityLinkPacket packet, CallbackInfo ci) {
		EntityOcclusionManager.leashPacket(packet.getDestId());
	}

	@Inject(method = "handleChunkBlocksUpdate", at = @At("RETURN"))
	private void ephemera$sectionBlocks(ClientboundSectionBlocksUpdatePacket packet, CallbackInfo ci) {
		if ((Object) packet instanceof SectionBlocksUpdatePacketAccessor acc) {
			SectionPos pos = acc.ephemera$sectionPos();
			if (pos != null) {
				EntityOcclusionManager.sectionChanged(pos.x(), pos.y(), pos.z());
				return;
			}
		}
		EntityOcclusionManager.terrainChanged();
	}

	@Inject(method = "handleLevelChunkWithLight", at = @At("RETURN"))
	private void ephemera$chunkWithLight(ClientboundLevelChunkWithLightPacket packet, CallbackInfo ci) {
		if ((Object) packet instanceof LevelChunkWithLightPacketAccessor acc) {
			EntityOcclusionManager.chunkChanged(acc.ephemera$x(), acc.ephemera$z());
		} else {
			EntityOcclusionManager.terrainChanged();
		}
	}

	@Inject(method = "handleForgetLevelChunk", at = @At("RETURN"))
	private void ephemera$forgetChunk(ClientboundForgetLevelChunkPacket packet, CallbackInfo ci) {
		EntityOcclusionManager.chunkChanged(packet.pos().x(), packet.pos().z());
	}

	@Inject(method = {"handleSetEntityPassengersPacket", "handleEntityLinkPacket",
		"handleSetPlayerTeamPacket", "handleSetDisplayObjective", "handleSetScore", "handleResetScore",
		"handleAddObjective", "handleSetEntityData", "handleUpdateAttributes"}, at = @At("RETURN"))
	private void ephemera$invalidateExclusions(CallbackInfo ci) {
		EntityOcclusionManager.invalidateExclusions();
	}
}
