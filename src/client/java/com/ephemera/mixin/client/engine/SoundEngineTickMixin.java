package com.ephemera.mixin.client.engine;

import com.ephemera.EphemeraCommon;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.audio.Library;
import net.minecraft.client.sounds.SoundEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Throttles the synchronous OpenAL {@code ALC_CONNECTED} JNI poll ({@link Library#isCurrentDeviceDisconnected()})
 * inside {@link SoundEngine#shouldChangeDevice()} from 20 Hz (every 50 ms tick) to 2 Hz (every 500 ms),
 * while leaving {@code DeviceTracker.tick()} and device-list change handling at their full vanilla cadence
 * and running immediately on the first tick after startup, {@code reload()}, {@code loadLibrary()}, or
 * {@code destroy()}.
 */
@Mixin(SoundEngine.class)
abstract class SoundEngineTickMixin {
	@Unique private static final int EPHEMERA$DISCONNECT_POLL_INTERVAL_TICKS = 10;

	@Unique private int ephemera$disconnectPollCountdown;

	@Inject(method = {"reload", "destroy", "loadLibrary"}, at = @At("HEAD"))
	private void ephemera$resetDisconnectPollCountdown(CallbackInfo ci) {
		this.ephemera$disconnectPollCountdown = 0;
	}

	@WrapOperation(
		method = "shouldChangeDevice",
		at = @At(
			value = "INVOKE",
			target = "Lcom/mojang/blaze3d/audio/Library;isCurrentDeviceDisconnected()Z"
		)
	)
	private boolean ephemera$throttleDisconnectPoll(Library library, Operation<Boolean> original) {
		if (!EphemeraCommon.config().engineIdleShortCircuits) {
			this.ephemera$disconnectPollCountdown = 0;
			return original.call(library);
		}
		int remaining = this.ephemera$disconnectPollCountdown;
		if (remaining > 0) {
			this.ephemera$disconnectPollCountdown = remaining - 1;
			return false;
		}
		this.ephemera$disconnectPollCountdown = EPHEMERA$DISCONNECT_POLL_INTERVAL_TICKS - 1;
		return original.call(library);
	}
}
