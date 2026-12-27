package com.ephemera.mixin.client.engine;

import com.ephemera.render.pacing.FrameStallDiagnostics;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(ClientPacketListener.class)
abstract class EntitySpawnTimingMixin {
	@WrapOperation(method = "handleAddEntity", require = 0, at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/multiplayer/ClientPacketListener;createEntityFromPacket(Lnet/minecraft/network/protocol/game/ClientboundAddEntityPacket;)Lnet/minecraft/world/entity/Entity;"))
	private Entity ephemera$timeCreation(ClientPacketListener listener, ClientboundAddEntityPacket packet, Operation<Entity> op) {
		if (!FrameStallDiagnostics.timingBundle()) return op.call(listener, packet);
		long start = System.nanoTime();
		Entity result = op.call(listener, packet);
		if (result != null) FrameStallDiagnostics.recordSpawn(result.getClass(), true, System.nanoTime() - start);
		return result;
	}

	@WrapOperation(method = "handleAddEntity", require = 0, at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/multiplayer/ClientLevel;addEntity(Lnet/minecraft/world/entity/Entity;)V"))
	private void ephemera$timeRegistration(ClientLevel level, Entity entity, Operation<Void> op) {
		if (!FrameStallDiagnostics.timingBundle()) {
			op.call(level, entity);
			return;
		}
		long start = System.nanoTime();
		op.call(level, entity);
		FrameStallDiagnostics.recordSpawn(entity.getClass(), false, System.nanoTime() - start);
	}
}
