package com.ephemera.mixin.client.visuals;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.visuals.CameraFovSmoothing;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Replaces vanilla's 20 Hz piecewise-linear FOV modifier interpolation (sprint, bow draw, speed,
 * flight, spyglass zoom) with continuous display-refresh exponential smoothing matching vanilla's
 * exact per-tick decay time constant while leaving vanilla's {@code fovModifier}/{@code oldFovModifier}
 * fields untouched.
 */
@Mixin(Camera.class)
public abstract class CameraSmoothFovMixin {
	@Shadow @Final private Minecraft minecraft;
	@Shadow private Level level;
	@Shadow private boolean isPanoramicMode;

	@Unique private float ephemera$smoothedFov = 1.0f;
	@Unique private boolean ephemera$fovInit;
	@Unique private long ephemera$lastFovNs;
	@Unique private int ephemera$lastFovEntityId = Integer.MIN_VALUE;
	@Unique private int ephemera$lastFovLevelId;

	@Inject(method = "calculateFov", at = @At("HEAD"))
	private void ephemera$updateSmoothFov(float partialTick, CallbackInfoReturnable<Float> cir) {
		if (!EphemeraCommon.config().visualSmoothFov || this.isPanoramicMode || this.minecraft == null) {
			this.ephemera$fovInit = false;
			return;
		}
		Entity camEntity = this.minecraft.getCameraEntity();
		float target;
		if (camEntity instanceof AbstractClientPlayer player) {
			boolean firstPerson = this.minecraft.options.getCameraType().isFirstPerson();
			float effectScale = this.minecraft.options.fovEffectScale().get().floatValue();
			target = player.getFieldOfViewModifier(firstPerson, effectScale);
		} else {
			target = 1.0f;
		}
		long nowNs = EphemeraPacerRuntime.visualClockNs(System.nanoTime());
		int entityId = camEntity != null ? camEntity.getId() : Integer.MIN_VALUE;
		int levelId = System.identityHashCode(this.level);

		if (!this.ephemera$fovInit
			|| entityId != this.ephemera$lastFovEntityId
			|| levelId != this.ephemera$lastFovLevelId) {
			this.ephemera$smoothedFov = CameraFovSmoothing.clamp(target);
			this.ephemera$fovInit = true;
		} else if (!this.minecraft.isPaused()) {
			long elapsedNs = nowNs - this.ephemera$lastFovNs;
			float dtSec = elapsedNs > 0L ? elapsedNs * 1.0e-9f : 0.0f;
			this.ephemera$smoothedFov = CameraFovSmoothing.step(this.ephemera$smoothedFov, target, dtSec);
		}
		this.ephemera$lastFovNs = nowNs;
		this.ephemera$lastFovEntityId = entityId;
		this.ephemera$lastFovLevelId = levelId;
	}

	@ModifyExpressionValue(
		method = "calculateFov",
		at = {
			@At(value = "FIELD", target = "Lnet/minecraft/client/Camera;oldFovModifier:F", opcode = Opcodes.GETFIELD),
			@At(value = "FIELD", target = "Lnet/minecraft/client/Camera;fovModifier:F", opcode = Opcodes.GETFIELD)
		}
	)
	private float ephemera$useSmoothFovModifier(float original) {
		if (this.ephemera$fovInit && EphemeraCommon.config().visualSmoothFov) {
			return this.ephemera$smoothedFov;
		}
		return original;
	}
}
