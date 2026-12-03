package com.ephemera.mixin.client.engine;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.pacing.SubMsTimerMath;
import com.ephemera.render.pacing.SubMsDeltaTrackerBridge;
import it.unimi.dsi.fastutil.floats.FloatUnaryOperator;
import net.minecraft.client.DeltaTracker;
import net.minecraft.util.Util;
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
	@Shadow private boolean paused;
	@Shadow private boolean frozen;

	@Unique private long ephemera$lastGameNs;
	@Unique private boolean ephemera$gameNsInit;
	@Unique private double ephemera$preciseResidual;
	@Unique private long ephemera$lastUiNs;
	@Unique private boolean ephemera$uiNsInit;

	@Override
	public long ephemera$lastGameNs() {
		return ephemera$gameNsInit ? ephemera$lastGameNs : 0L;
	}

	@Override
	public void ephemera$syncPartialTickNow() {
		if (!EphemeraCommon.config().framePacerSubMsTimer || !ephemera$gameNsInit || this.paused || this.frozen) {
			return;
		}
		long nowNs = System.nanoTime();
		long deltaNs = nowNs - ephemera$lastGameNs;
		if (deltaNs <= 0L || deltaNs > 50_000_000L) {
			return;
		}
		float targetMspt = this.targetMsptProvider.apply(this.msPerTick);
		if (!(targetMspt > 0.0f)) {
			return;
		}
		double dt = (deltaNs * 1.0e-6) / (double) targetMspt;
		double residual = SubMsTimerMath.syncResidual(ephemera$preciseResidual, this.deltaTickResidual);
		double next = residual + dt;
		if (next >= 0.9999) {
			double allowedDt = Math.max(0.0, 0.9999 - residual);
			long consumedNs = Math.min(deltaNs, Math.round(allowedDt * (double) targetMspt * 1.0e6));
			ephemera$lastGameNs += consumedNs;
			long unconsumedMs = Math.max(0L, (nowNs - ephemera$lastGameNs) / 1_000_000L);
			this.lastMs = Util.getMillis() - unconsumedMs;
			ephemera$preciseResidual = residual + allowedDt;
			this.deltaTickResidual = (float) ephemera$preciseResidual;
			this.deltaTicks += (float) allowedDt;
		} else {
			ephemera$lastGameNs = nowNs;
			this.lastMs = Util.getMillis();
			ephemera$preciseResidual = next;
			this.deltaTickResidual = (float) next;
			this.deltaTicks += (float) dt;
		}
	}

	@Inject(method = "advanceGameTime", at = @At("HEAD"), cancellable = true)
	private void ephemera$advanceGameTimeSubMs(long currentMs, CallbackInfoReturnable<Integer> cir) {
		if (!EphemeraCommon.config().framePacerSubMsTimer) {
			ephemera$gameNsInit = false;
			return;
		}
		long nowNs = System.nanoTime();
		double elapsedMs = SubMsTimerMath.resolveElapsedMs(
			currentMs, this.lastMs, nowNs, ephemera$lastGameNs, ephemera$gameNsInit);
		ephemera$lastGameNs = nowNs;
		ephemera$gameNsInit = true;
		this.lastMs = currentMs;

		float targetMspt = this.targetMsptProvider.apply(this.msPerTick);
		double dt = elapsedMs / (double) targetMspt;
		this.deltaTicks = (float) dt;

		double residual = SubMsTimerMath.syncResidual(ephemera$preciseResidual, this.deltaTickResidual) + dt;
		int ticks = (int) residual;
		residual -= (double) ticks;
		ephemera$preciseResidual = residual;
		this.deltaTickResidual = (float) residual;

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
