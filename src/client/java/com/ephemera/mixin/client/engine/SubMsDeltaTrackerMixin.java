package com.ephemera.mixin.client.engine;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.pacing.SubMsTimerMath;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.ephemera.render.pacing.SubMsDeltaTrackerBridge;
import it.unimi.dsi.fastutil.floats.FloatUnaryOperator;
import net.minecraft.client.DeltaTracker;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Upgrades {@code DeltaTracker.Timer} from integer milliseconds ({@code Util.getMillis()}) to
 * monotonic nanosecond resolution so entity, weapon, projectile, and camera interpolation stays
 * completely smooth above 1,000 FPS instead of freezing for 0 ms and jumping by 1 ms.
 *
 * <p>Automatically falls back to caller-supplied millisecond deltas whenever a synthetic clock
 * (replay mods, tick warp, or debugger pauses) diverges from wall time.
 *
 * <p>On two-stage capped frames, game time is sampled at the frame pacer's stable sample point
 * instead of the wake time, so 20 Hz tick frames (which wake Stage 1 early but still present on
 * the fixed cadence) do not lag {@code partialTick} and judder camera/entity motion.
 */
@Mixin(DeltaTracker.Timer.class)
abstract class SubMsDeltaTrackerMixin implements SubMsDeltaTrackerBridge {
	@Shadow private float deltaTicks;
	@Shadow private float deltaTickResidual;
	@Shadow private float realtimeDeltaTicks;
	@Shadow private long lastMs;
	@Shadow private long lastUiMs;
	@Shadow @Final private float msPerTick;
	@Shadow @Final private FloatUnaryOperator targetMsptProvider;

	@Unique private long ephemera$lastGameNs;
	@Unique private long ephemera$lastGameWallNs;
	@Unique private boolean ephemera$gameNsInit;
	@Unique private double ephemera$preciseResidual;
	@Unique private long ephemera$lastUiNs;
	@Unique private boolean ephemera$uiNsInit;

	@Override
	public long ephemera$lastGameNs() {
		return ephemera$gameNsInit ? ephemera$lastGameNs : 0L;
	}

	@Override
	public float ephemera$effectiveMspt() {
		return this.targetMsptProvider.apply(this.msPerTick);
	}

	@Inject(method = "advanceGameTime", at = @At("HEAD"), cancellable = true)
	private void ephemera$advanceGameTimeSubMs(long currentMs, CallbackInfoReturnable<Integer> cir) {
		if (!EphemeraCommon.config().framePacerSubMsTimer) {
			ephemera$gameNsInit = false;
			EphemeraPacerRuntime.clearVisualClock();
			return;
		}
		long wallNs = System.nanoTime();
		long sampleNs = SubMsTimerMath.monotonicSampleNs(
			EphemeraPacerRuntime.gameTimeSampleNs(wallNs), ephemera$lastGameNs, ephemera$gameNsInit);
		boolean wallAligned = ephemera$gameNsInit
			&& SubMsTimerMath.wallClockAgrees(currentMs, this.lastMs, wallNs, ephemera$lastGameWallNs);
		double elapsedMs = wallAligned
			? EphemeraPacerRuntime.quantizeGameElapsedMs(Math.max(0L, sampleNs - ephemera$lastGameNs) * 1.0e-6)
			: (double) (currentMs - this.lastMs);
		if (!wallAligned) {
			EphemeraPacerRuntime.resetVsyncQuantizerError();
		}
		EphemeraPacerRuntime.advanceVisualClock(wallNs, elapsedMs, wallAligned);
		ephemera$lastGameNs = sampleNs;
		ephemera$lastGameWallNs = wallNs;
		ephemera$gameNsInit = true;
		this.lastMs = currentMs;

		float targetMspt = this.targetMsptProvider.apply(this.msPerTick);
		double dt = elapsedMs / (double) targetMspt;
		this.deltaTicks = (float) dt;

		double residual = SubMsTimerMath.syncResidual(ephemera$preciseResidual, this.deltaTickResidual) + dt;
		int ticks = (int) residual;
		residual -= (double) ticks;
		ephemera$preciseResidual = residual;
		float fResidual = (float) residual;
		if (fResidual >= 1.0f) {
			fResidual = Math.nextDown(1.0f);
		}
		this.deltaTickResidual = fResidual;

		cir.setReturnValue(ticks);
	}

	@Inject(method = "advanceRealTime", at = @At("HEAD"), cancellable = true)
	private void ephemera$advanceRealTimeSubMs(long currentMs, CallbackInfo ci) {
		if (!EphemeraCommon.config().framePacerSubMsTimer) {
			ephemera$uiNsInit = false;
			return;
		}
		long nowNs = System.nanoTime();
		double elapsedMs = SubMsTimerMath.resolveElapsedMs(
			currentMs, this.lastUiMs, nowNs, ephemera$lastUiNs, ephemera$uiNsInit);
		ephemera$lastUiNs = nowNs;
		ephemera$uiNsInit = true;
		this.lastUiMs = currentMs;
		this.realtimeDeltaTicks = (float) (elapsedMs / (double) this.msPerTick);
		ci.cancel();
	}
}
