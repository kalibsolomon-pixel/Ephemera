package com.ephemera.mixin.client.engine;

import com.ephemera.platform.SdlMouseInput;
import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MouseHandler.class)
abstract class SdlMouseInputMixin {
	@Shadow @Final private Minecraft minecraft;
	@Shadow private double accumulatedDX;
	@Shadow private double accumulatedDY;

	// The first write is the grabbed, active-window branch after vanilla ignores its warp event.
	@Inject(method = "onMove", at = @At(value = "FIELD", target = "Lnet/minecraft/client/MouseHandler;accumulatedDX:D",
		opcode = Opcodes.PUTFIELD, ordinal = 0))
	private void ephemera$acceptedMotion(long window, double x, double y, double dx, double dy, CallbackInfo ci) {
		SdlMouseInput.accept(dx, dy);
	}

	@Inject(method = {"setIgnoreFirstMove", "cursorEntered"}, at = @At("HEAD"))
	private void ephemera$invalidateMotionClock(CallbackInfo ci) {
		SdlMouseInput.resetCadence();
	}

	@Inject(method = "releaseMouse", at = @At("HEAD"))
	private void ephemera$release(CallbackInfo ci) {
		SdlMouseInput.reset();
	}

	@Inject(method = "handleAccumulatedMovement", at = @At("HEAD"))
	private void ephemera$applyTiming(CallbackInfo ci) {
		var sample = SdlMouseInput.sample(minecraft);
		if (sample != null) {
			accumulatedDX += sample.correctionX();
			accumulatedDY += sample.correctionY();
		}
	}
}
