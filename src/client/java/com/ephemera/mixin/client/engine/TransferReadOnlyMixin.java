package com.ephemera.mixin.client.engine;

import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import net.minecraft.client.multiplayer.ClientCommonPacketListenerImpl;
import net.minecraft.network.Connection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(ClientCommonPacketListenerImpl.class)
abstract class TransferReadOnlyMixin {
	// Transfer normally awaits close first. Disabling auto-read afterwards can enqueue
	// removeReadOp behind deregistration, when Netty no longer has a registration.
	// Preserve the call if another mod kept this connection open.
	@WrapWithCondition(method = "handleTransfer", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/network/Connection;setReadOnly()V"))
	private boolean ephemera$needsReadStop(Connection connection) {
		return connection.isConnected();
	}
}
