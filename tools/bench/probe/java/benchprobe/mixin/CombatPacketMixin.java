package benchprobe.mixin;

import benchprobe.BenchProbeClient;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientPacketListener.class)
abstract class CombatPacketMixin {
	@Inject(method = "handleMoveEntity", at = @At("RETURN"))
	private void ephemeraBench$observe(ClientboundMoveEntityPacket packet, CallbackInfo ci) {
		BenchProbeClient.observeMovement(packet);
	}
}
