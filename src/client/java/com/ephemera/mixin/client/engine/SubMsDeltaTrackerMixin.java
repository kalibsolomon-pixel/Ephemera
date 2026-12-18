package com.ephemera.mixin.client.engine;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.pacing.SubMsTimerMath;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.ephemera.render.pacing.SubMsDeltaTrackerBridge;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import it.unimi.dsi.fastutil.floats.FloatUnaryOperator;
import net.minecraft.client.DeltaTracker;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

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
	@Shadow private boolean paused;
	@Shadow private boolean frozen;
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
	@Unique private boolean ephemera$sampleTick;
	@Unique private boolean ephemera$sampleOrdinaryFrame;
	@Unique private final SubMsTimerMath.RenderDelay ephemera$renderDelay = new SubMsTimerMath.RenderDelay();

	@Override
	public long ephemera$lastGameNs() {
		return ephemera$gameNsInit ? ephemera$lastGameNs : 0L;
	}

	@Override
	public float ephemera$effectiveMspt() {
		return this.targetMsptProvider.apply(this.msPerTick);
	}

	/**
	 * @author Ephemera
	 * @reason Replaces cancellable {@code @Inject} to eliminate per-frame {@code CallbackInfoReturnable}
	 *         and boxed {@code Integer} allocations while preserving exact vanilla fallback.
	 */
	@Overwrite
	public int advanceGameTime(long currentMs) {
		ephemera$sampleTick = false;
		ephemera$sampleOrdinaryFrame = false;
		if (!EphemeraCommon.config().framePacerSubMsTimer) {
			ephemera$renderDelay.reset();
			ephemera$gameNsInit = false;
			EphemeraPacerRuntime.clearVisualClock();
			this.deltaTicks = (float) (currentMs - this.lastMs) / this.targetMsptProvider.apply(this.msPerTick);
			this.lastMs = currentMs;
			this.deltaTickResidual += this.deltaTicks;
			int ticks = (int) this.deltaTickResidual;
			this.deltaTickResidual -= (float) ticks;
			return ticks;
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
		boolean realtime = wallAligned && sampleNs == wallNs && targetMspt == 50.0f;
		ephemera$sampleTick = realtime && ticks == 1;
		ephemera$sampleOrdinaryFrame = realtime && ticks == 0;
		return ticks;
	}

	// Only the normal, unpaused getter reads this field. Tick prediction, pause
	// snapshots and simulation all continue to read the unmodified residual.
	@ModifyExpressionValue(method = "getGameTimeDeltaPartialTick",
		at = @At(value = "FIELD", target = "Lnet/minecraft/client/DeltaTracker$Timer;deltaTickResidual:F"))
	private float ephemera$renderPartialTick(float residual) {
		return EphemeraPacerRuntime.renderPartialTick(this, residual);
	}

	/**
	 * @author Ephemera
	 * @reason Replaces cancellable {@code @Inject} to eliminate per-frame {@code CallbackInfo}
	 *         allocations while preserving exact vanilla fallback.
	 */
	@Overwrite
	public void advanceRealTime(long currentMs) {
		if (!EphemeraCommon.config().framePacerSubMsTimer) {
			ephemera$uiNsInit = false;
			ephemera$renderDelay.reset();
			this.realtimeDeltaTicks = (float) (currentMs - this.lastUiMs) / this.msPerTick;
			this.lastUiMs = currentMs;
			return;
		}
		long nowNs = System.nanoTime();
		// advanceRealTime follows acquisition, including on frames without a tick.
		if ((ephemera$sampleTick || ephemera$sampleOrdinaryFrame) && !paused && !frozen
				&& EphemeraPacerRuntime.canSampleRenderDelay(this, ephemera$sampleTick)) {
			long offset = EphemeraPacerRuntime.uncappedRenderOffsetNs(ephemera$renderDelay, deltaTickResidual,
				ephemera$lastGameWallNs, nowNs, ephemera$sampleTick);
			if (offset != 0) EphemeraPacerRuntime.applyRenderDelay(this, offset);
		} else {
			ephemera$renderDelay.reset();
		}
		ephemera$sampleTick = ephemera$sampleOrdinaryFrame = false;
		double elapsedMs = SubMsTimerMath.resolveElapsedMs(
			currentMs, this.lastUiMs, nowNs, ephemera$lastUiNs, ephemera$uiNsInit);
		ephemera$lastUiNs = nowNs;
		ephemera$uiNsInit = true;
		this.lastUiMs = currentMs;
		this.realtimeDeltaTicks = (float) (elapsedMs / (double) this.msPerTick);
	}
}
