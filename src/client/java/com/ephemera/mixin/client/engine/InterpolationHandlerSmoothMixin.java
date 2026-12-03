package com.ephemera.mixin.client.engine;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.pacing.RemotePlayerJitterBuffer;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.ephemera.render.pacing.PacketArrivalClock;
import net.minecraft.client.player.RemotePlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.InterpolationHandler;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Replaces vanilla's tick-boundary-quantized 3-step {@link InterpolationHandler} with a
 * zero-extrapolation adaptive {@link RemotePlayerJitterBuffer} for {@link RemotePlayer}s.
 *
 * <p>Eliminates ~2.5x velocity jerk on strafing opponents and off-cadence knockback/jump
 * {@code needsSync} packets while matching or beating vanilla latency and keeping {@code xo/x},
 * hitboxes, {@code pick()}, teleports, and leg animations 100% consistent.
 */
@Mixin(InterpolationHandler.class)
abstract class InterpolationHandlerSmoothMixin {
	@Shadow @Final private Entity entity;
	@Shadow private int interpolationSteps;
	@Shadow private @Nullable Vec3 previousTickPosition;
	@Shadow private @Nullable Vec2 previousTickRot;
	@Shadow public abstract void cancel();

	@Unique private @Nullable RemotePlayerJitterBuffer ephemera$jitterBuffer;

	@Inject(method = "interpolateTo(Lnet/minecraft/world/phys/Vec3;FF)V", at = @At("TAIL"))
	private void ephemera$recordRemotePlayerSample(Vec3 pos, float yRot, float xRot, CallbackInfo ci) {
		if (!(this.entity instanceof RemotePlayer)) {
			return;
		}
		if (!EphemeraCommon.config().engineSmoothPlayerInterpolation
			|| this.interpolationSteps <= 0
			|| this.entity.isPassenger()) {
			if (this.ephemera$jitterBuffer != null) {
				this.ephemera$jitterBuffer.reset();
			}
			return;
		}
		RemotePlayerJitterBuffer buf = this.ephemera$jitterBuffer;
		if (buf == null) {
			buf = new RemotePlayerJitterBuffer();
			this.ephemera$jitterBuffer = buf;
		}
		long arrivalNs = PacketArrivalClock.currentArrivalNs();
		buf.push(
			arrivalNs,
			pos.x, pos.y, pos.z, yRot, xRot,
			this.entity.getX(), this.entity.getY(), this.entity.getZ(),
			this.entity.getYRot(), this.entity.getXRot()
		);
	}

	@Inject(method = "interpolate()V", at = @At("HEAD"), cancellable = true)
	private void ephemera$sampleRemotePlayerSmooth(CallbackInfo ci) {
		RemotePlayerJitterBuffer buf = this.ephemera$jitterBuffer;
		if (buf == null || !buf.isActive() || !(this.entity instanceof RemotePlayer)) {
			return;
		}
		if (!EphemeraCommon.config().engineSmoothPlayerInterpolation || this.entity.isPassenger()) {
			buf.reset();
			return;
		}
		long tickNowNs = EphemeraPacerRuntime.currentClientTickNs();
		boolean keepActive = buf.sample(tickNowNs);
		this.entity.setPos(buf.sampledX(), buf.sampledY(), buf.sampledZ());
		this.entity.setYRot(buf.sampledYRot() % 360.0f);
		this.entity.setXRot(buf.sampledXRot() % 360.0f);
		this.previousTickPosition = this.entity.position();
		this.previousTickRot = new Vec2(this.entity.getXRot(), this.entity.getYRot());
		if (!keepActive) {
			buf.deactivate();
			this.cancel();
		}
		ci.cancel();
	}

	@Inject(method = "cancel()V", at = @At("TAIL"))
	private void ephemera$onCancel(CallbackInfo ci) {
		if (this.ephemera$jitterBuffer != null) {
			this.ephemera$jitterBuffer.reset();
		}
	}
}
