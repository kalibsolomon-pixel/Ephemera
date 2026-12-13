package com.ephemera.mixin.client.visuals;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.visuals.CameraZoomSmoothing;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.Camera;
import net.minecraft.client.CameraType;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Smoothly eases the third-person camera back out after brushing past walls, trees, or narrow
 * doorways while always snapping inward immediately on collision so the camera never clips.
 */
@Mixin(Camera.class)
public abstract class CameraSmoothZoomMixin {
	@Shadow @Final private Minecraft minecraft;
	@Shadow private Level level;
	@Shadow private Entity entity;
	@Shadow private Vec3 position;
	@Shadow private boolean detached;

	@Unique private float ephemera$smoothedZoom = -1.0f;
	@Unique private float ephemera$lastDesiredZoom = -1.0f;
	@Unique private long ephemera$lastZoomNs;
	@Unique private int ephemera$lastEntityId = Integer.MIN_VALUE;
	@Unique private int ephemera$lastLevelId;
	@Unique private CameraType ephemera$lastCameraType;
	@Unique private double ephemera$lastX;
	@Unique private double ephemera$lastY;
	@Unique private double ephemera$lastZ;

	@Inject(method = "alignWithEntity", at = @At("RETURN"))
	private void ephemera$resetWhenFirstPerson(float partialTick, CallbackInfo ci) {
		if (!this.detached) {
			this.ephemera$smoothedZoom = -1.0f;
		}
	}

	@WrapOperation(
		method = "alignWithEntity",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Camera;getMaxZoom(F)F")
	)
	private float ephemera$smoothZoomOut(Camera instance, float desiredDistance, Operation<Float> original) {
		float clipped = original.call(instance, desiredDistance);
		// With a clear view and no pending recovery, skip the clock and pose bookkeeping.
		// The first blocked frame will establish the new recovery origin at the clipped distance.
		if (clipped == desiredDistance && (this.ephemera$smoothedZoom < 0f || this.ephemera$smoothedZoom == clipped)) {
			this.ephemera$smoothedZoom = -1f;
			return clipped;
		}
		if (!EphemeraCommon.config().visualSmoothThirdPersonCamera) {
			this.ephemera$smoothedZoom = -1.0f;
			return clipped;
		}
		long nowNs = EphemeraPacerRuntime.visualClockNs(System.nanoTime());
		CameraType camType = this.minecraft != null ? this.minecraft.options.getCameraType() : null;
		int entityId = this.entity != null ? this.entity.getId() : Integer.MIN_VALUE;
		int levelId = System.identityHashCode(this.level);
		Vec3 pos = this.position;
		double px = pos != null ? pos.x : 0.0;
		double py = pos != null ? pos.y : 0.0;
		double pz = pos != null ? pos.z : 0.0;

		boolean reset = this.ephemera$smoothedZoom < 0.0f
			|| camType != this.ephemera$lastCameraType
			|| entityId != this.ephemera$lastEntityId
			|| levelId != this.ephemera$lastLevelId
			|| Math.abs(desiredDistance - this.ephemera$lastDesiredZoom) > 0.01f;
		if (!reset) {
			double dx = px - this.ephemera$lastX;
			double dy = py - this.ephemera$lastY;
			double dz = pz - this.ephemera$lastZ;
			if (dx * dx + dy * dy + dz * dz > CameraZoomSmoothing.MAX_TELEPORT_DIST_SQ) {
				reset = true;
			}
		}

		float result;
		if (reset) {
			result = clipped;
		} else {
			long elapsedNs = nowNs - this.ephemera$lastZoomNs;
			boolean paused = this.minecraft != null && this.minecraft.isPaused();
			float dtSec = !paused && elapsedNs > 0L ? elapsedNs * 1.0e-9f : 0.0f;
			result = CameraZoomSmoothing.step(this.ephemera$smoothedZoom, clipped, dtSec);
		}
		this.ephemera$smoothedZoom = result;
		this.ephemera$lastDesiredZoom = desiredDistance;
		this.ephemera$lastZoomNs = nowNs;
		this.ephemera$lastEntityId = entityId;
		this.ephemera$lastLevelId = levelId;
		this.ephemera$lastCameraType = camType;
		this.ephemera$lastX = px;
		this.ephemera$lastY = py;
		this.ephemera$lastZ = pz;
		return result;
	}
}
