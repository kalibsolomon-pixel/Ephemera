package com.ephemera.mixin.client.engine;

import com.ephemera.render.pacing.PacketArrivalClock;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Stamps each queued packet entry with its Netty-thread {@code System.nanoTime()} arrival time
 * and exposes it via {@link PacketArrivalClock} while {@code handle()} executes on the render thread.
 */
@Mixin(targets = "net.minecraft.network.PacketProcessor$ListenerAndPacket")
abstract class PacketArrivalTimestampMixin {
	@Unique
	private long ephemera$arrivalNs;

	@Inject(method = "<init>", at = @At("TAIL"))
	private void ephemera$stampArrivalTime(CallbackInfo ci) {
		this.ephemera$arrivalNs = System.nanoTime();
	}

	@WrapMethod(method = "handle")
	private void ephemera$exposeArrivalTime(Operation<Void> original) {
		long prev = PacketArrivalClock.enter(this.ephemera$arrivalNs);
		try {
			original.call();
		} finally {
			PacketArrivalClock.exit(prev);
		}
	}
}
