package com.ephemera.mixin.client.visuals;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.visuals.CameraEyeHeightSmoothing;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Replaces vanilla's 20 Hz piecewise-linear crouch/swim/crawl/elytra eye-height interpolation with
 * frame-rate-independent exponential smoothing matching vanilla's exact per-tick decay time
 * constant while leaving vanilla's {@code eyeHeight}/{@code eyeHeightOld} fields untouched.
 */
@Mixin(Camera.class)
public abstract class CameraSmoothEyeHeightMixin {
	@Shadow @Final private Minecraft minecraft;
	@Shadow private Level level;
	@Shadow private Entity entity;

	@Unique private float ephemera$smoothedEyeHeight;
	@Unique private boolean ephemera$eyeHeightInit;
	@Unique private long ephemera$lastEyeNs;
	@Unique private int ephemera$lastEyeEntityId = Integer.MIN_VALUE;
	@Unique private int ephemera$lastEyeLevelId;

	@Inject(method = "alignWithEntity", at = @At("HEAD"))
	private void ephemera$updateSmoothEyeHeight(float partialTick, CallbackInfo ci) {
		if (!EphemeraCommon.config().visualSmoothEyeHeight || this.entity == null) {
			this.ephemera$eyeHeightInit = false;
			return;
		}
		long nowNs = EphemeraPacerRuntime.visualClockNs(System.nanoTime());
		float target = this.entity.getEyeHeight();
		int entityId = this.entity.getId();
		int levelId = System.identityHashCode(this.level);

		if (!this.ephemera$eyeHeightInit
			|| entityId != this.ephemera$lastEyeEntityId
			|| levelId != this.ephemera$lastEyeLevelId) {
			this.ephemera$smoothedEyeHeight = target;
			this.ephemera$eyeHeightInit = true;
		} else if (this.minecraft == null || !this.minecraft.isPaused()) {
			long elapsedNs = nowNs - this.ephemera$lastEyeNs;
			float dtSec = elapsedNs > 0L ? elapsedNs * 1.0e-9f : 0.0f;
			this.ephemera$smoothedEyeHeight = CameraEyeHeightSmoothing.step(
				this.ephemera$smoothedEyeHeight, target, dtSec);
		}
		this.ephemera$lastEyeNs = nowNs;
		this.ephemera$lastEyeEntityId = entityId;
		this.ephemera$lastEyeLevelId = levelId;
	}

	@ModifyExpressionValue(
		method = "alignWithEntity",
		at = {
			@At(value = "FIELD", target = "Lnet/minecraft/client/Camera;eyeHeightOld:F", opcode = Opcodes.GETFIELD),
			@At(value = "FIELD", target = "Lnet/minecraft/client/Camera;eyeHeight:F", opcode = Opcodes.GETFIELD)
		}
	)
	private float ephemera$useSmoothEyeHeight(float original) {
		if (this.ephemera$eyeHeightInit && EphemeraCommon.config().visualSmoothEyeHeight) {
			return this.ephemera$smoothedEyeHeight;
		}
		return original;
	}
}
