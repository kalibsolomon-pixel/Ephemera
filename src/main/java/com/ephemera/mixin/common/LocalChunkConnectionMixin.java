package com.ephemera.mixin.common;

import com.ephemera.engine.chunk.LocalChunkTransfer;
import io.netty.channel.Channel;
import net.minecraft.network.Connection;
import net.minecraft.network.ProtocolInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Connection.class)
abstract class LocalChunkConnectionMixin {
	@Shadow private Channel channel;

	@Inject(method = "setupOutboundProtocol", at = @At("RETURN"))
	private void ephemera$localTransport(ProtocolInfo<?> protocol, CallbackInfo ci) {
		LocalChunkTransfer.configure((Connection) (Object) this, channel, protocol);
	}
}
