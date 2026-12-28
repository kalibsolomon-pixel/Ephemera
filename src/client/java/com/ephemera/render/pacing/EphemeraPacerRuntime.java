package com.ephemera.render.pacing;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.diagnostics.FrameRecorder;
import com.ephemera.core.diagnostics.MixinHealth;
import com.ephemera.core.pacing.CapturePacingPolicy;
import com.ephemera.core.pacing.DxgiOwnershipPolicy;
import com.ephemera.core.pacing.EphemeraFramePacer;
import com.ephemera.core.pacing.FrameBudgetPacer;
import com.ephemera.core.pacing.FramePacketBudget;
import com.ephemera.core.pacing.FrameRateLimitPolicy;
import com.ephemera.core.pacing.LatestReadyOverlap;
import com.ephemera.core.pacing.SubMsTimerMath;
import com.ephemera.core.pacing.UncappedMotion;
import com.ephemera.core.pacing.VsyncEffectivenessMonitor;
import com.ephemera.mixin.client.engine.DeltaTrackerTimerAccessor;
import com.ephemera.platform.PollingRateService;
import com.ephemera.platform.RenderPlatform;
import com.ephemera.platform.Win32BufferedRawMouse;
import com.ephemera.platform.Win32DisplayRuntime;
import com.ephemera.platform.Win32RasterClock;
import com.ephemera.render.engine.ReusableListIterators;
import com.ephemera.visuals.PerformanceRecorder;
import com.ephemera.visuals.VisualsDiagnostics;
import net.minecraft.client.FramerateLimiter;
import net.minecraft.client.Minecraft;
import net.minecraft.util.Util;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.function.BooleanSupplier;
import java.util.function.IntUnaryOperator;

/**
 * Render-thread runtime owner of Ephemera's two-stage precision frame pacer, adaptive
 * terrain-upload budget, extended FPS limit (up to 1000 fps), and cooperative handshake with
 * Aurora Client's frame pacer.
 *
 * <p>For non-VSync capped frames when {@code MinecraftPrePresentPacingMixin} is applied, Ephemera
 * anchors cadence to {@code GpuSurface.present()} (Stage 2, after {@code CommandEncoder.submit()})
 * while Stage 1 at {@code runTick} HEAD sleeps until {@code targetPresent - predictedWork},
 * waking earlier on predicted 20 Hz game-tick frames. This gives low input-to-photon latency
 * without the 20 Hz tick-interval sawtooth that pure frame-head pacing suffers.
 */
public final class EphemeraPacerRuntime {
	private static final Logger LOGGER = LoggerFactory.getLogger("Ephemera/FramePacer");
	private static final int FALLBACK_REFRESH_RATE = 60;

	private static final EphemeraFramePacer PACER = new EphemeraFramePacer(new EphemeraFramePacer.WaitOps() {
		@Override public long nanoTime() { return System.nanoTime(); }
		@Override public void parkNanos(long nanos) { Win32DisplayRuntime.parkNanos(nanos); }
		// Unroll the pause instruction ~8x between nanoTime() reads: the spin tail is hundreds of
		// microseconds, so deadline precision is unchanged while QPC read traffic drops ~8x.
		@Override public void onSpinWait() {
			Thread.onSpinWait();
			Thread.onSpinWait();
			Thread.onSpinWait();
			Thread.onSpinWait();
			Thread.onSpinWait();
			Thread.onSpinWait();
			Thread.onSpinWait();
			Thread.onSpinWait();
		}
		@Override public boolean isInterrupted() { return Thread.currentThread().isInterrupted(); }
		@Override public boolean preciseWakeSource() { return Win32DisplayRuntime.isHighResWaitTimerActive(); }
		@Override public void beforeSpinTail(long deadlineNs) {
			RenderPlatform.holdVulkanPresentSpinUntil(deadlineNs + 150_000L);
		}
	});
	private static final FrameBudgetPacer BUDGET = new FrameBudgetPacer();
	private static final FramePacketBudget PACKET_BUDGET = new FramePacketBudget();
	private static final VsyncEffectivenessMonitor VSYNC_MONITOR = new VsyncEffectivenessMonitor();
	private static final SubMsTimerMath.VsyncDeltaQuantizer VSYNC_QUANTIZER = new SubMsTimerMath.VsyncDeltaQuantizer();

	private static volatile boolean externalBeforeWaitActive;
	private static boolean externalInputConsumedThisFrame;
	private static volatile AuroraLimits auroraLimits;
	private static int postSwapTargetWithoutNativeLimiter;
	private static int prePresentTarget;
	private static long preSubmitWaitNs;
	private static long inputWaitNs;
	private static long surfaceAcquireWaitNs;
	private static int postPresentTarget;
	private static int prePresentSpinTailMicros;
	private static boolean prePresentCapture;
	private static int vanillaExtendedFallbackTarget;
	private static long frameWorkStartNs;
	private static long runPollInputNs;
	private static long stage1PollNs;
	private static boolean nativeReflexPacedFrame;
	private static boolean frameWorkEnded;
	private static boolean frameHadGameTick;
	private static boolean uncappedTickSampling;
	/** This frame runs uncapped, without VSync or capture, in a visible window. */
	private static boolean frameUncappedThroughput;
	/**
	 * Latched at {@code runTick} HEAD before Stage 1 sleep/poll so a mid-frame focus return or
	 * unpause (which flips live {@code isTransientDxgiState} to {@code false} while
	 * {@code frameUncappedThroughput} is still {@code false}) retains sticky DXGI ownership
	 * instead of causing a single-frame DXGI->WSI->DXGI stall.
	 */
	private static boolean frameStartedTransient;
	/** Latched during active in-level foreground frames so Aurora/external gameplay caps remain known on pause/menus. */
	private static boolean lastGameplayUserCapActive;
	private static final UncappedMotion UNCAPPED_MOTION = new UncappedMotion();
	private static long preInputAcquireWaitNs;
	private static SubMsDeltaTrackerBridge renderTimer;
	private static long renderOffsetNs;
	private static float renderOffsetTicks;
	private static long timeToNextTickNs = Long.MAX_VALUE;
	private static long nextTickDeadlineNs = Long.MAX_VALUE;
	private static boolean vsyncBypassLogged;
	private static int rasterFrames;
	private static boolean refreshLockLogged;
	private static long prePresentWallNs;
	private static int lastRefreshHz = FALLBACK_REFRESH_RATE;
	private static boolean lastFrameSoftwarePaced;
	private static boolean prePresentHookConfirmed;
	private static boolean framePacingHooksConfirmed;
	/** Hardware FIFO VSync is requested this frame, so present() blocking feeds the bypass detector. */
	private static boolean vsyncMonitorActive;
	/** Locked hardware VSync frame eligible for VRR-safe VBlank delta quantization. */
	private static boolean vsyncQuantizeActive;
	/** Stabilized monotonic render-frame clock synced to DeltaTracker's smoothed frame delta. */
	private static long visualClockNs;
	private static long visualClockWallNs;
	private static boolean visualClockValid;
	private static boolean vsyncMouseClockReady;
	/**
	 * Whether this frame's diagnostics timestamp was recorded. Starts {@code true} so frames whose
	 * {@code runTick} HEAD hook never ran are left to {@code GuiFrameMetricsMixin}'s fallback.
	 */
	private static boolean diagnosticsSampledThisFrame = true;

	private static final long REFRESH_CACHE_TTL_NS = 1_000_000_000L;
	private static int cachedRefreshRate = FALLBACK_REFRESH_RATE;
	private static int detectedRefreshRate;
	private static int cachedWinX = Integer.MIN_VALUE;
	private static int cachedWinY = Integer.MIN_VALUE;
	private static int cachedWinW = -1;
	private static int cachedWinH = -1;
	private static boolean cachedFullscreen;
	private static long cachedRefreshAtNs = Long.MIN_VALUE;
	private static boolean lastWindowActive = true;
	private static boolean lastWindowMinimized;

	private record AuroraLimits(IntUnaryOperator cap, BooleanSupplier forceVsyncOff) {}

	private EphemeraPacerRuntime() {}

	public static EphemeraFramePacer pacer() {
		return PACER;
	}

	public static FrameBudgetPacer budget() {
		return BUDGET;
	}

	public static FramePacketBudget packetBudget() {
		return PACKET_BUDGET;
	}

	/** Cached monitor refresh rate (1 s TTL, zero per-frame {@code findBestMonitor} allocation). */
	public static int cachedRefreshRate(Minecraft mc) {
		return safeRefreshRate(mc, System.nanoTime());
	}

	/** For the settings screen. Never present a fallback pacing target as a detected monitor mode. */
	public static int detectedRefreshRate(Minecraft mc) {
		if (mc == null || mc.getWindow() == null) return 0;
		safeRefreshRate(mc, System.nanoTime());
		return detectedRefreshRate;
	}

	public static void setAuroraLimits(IntUnaryOperator cap, BooleanSupplier forceVsyncOff) {
		if (MixinHealth.isApplied("MinecraftFramePacingMixin")
			&& MixinHealth.isApplied("FramerateLimiterPacingMixin")) {
			auroraLimits = new AuroraLimits(cap, forceVsyncOff);
		}
	}

	/** Called on the game thread by the optional Aurora Memory tick hook. */
	public static void expectReplayTick(long remainingMs) {
		PACER.expectHeavyTick(remainingMs > 0L ? System.nanoTime() + remainingMs * 1_000_000L : 0L);
	}

	public static boolean ownsAuroraPacing() {
		return auroraLimits != null && EphemeraCommon.config().framePacerEnabled
			&& !MixinHealth.hasFailed("MinecraftFramePacingMixin")
			&& !MixinHealth.hasFailed("FramerateLimiterPacingMixin");
	}

	/**
	 * Effective runtime ownership of per-frame mouse/input sampling, published to companion mods
	 * (such as Aurora Client) via {@code ephemera:frame_pacer.ownsInputSampling}.
	 *
	 * <p>Returns {@code true} only when Ephemera actively owns mouse input delivery on this frame
	 * (active Win32 buffered raw mouse, active SDL3 mouse resampling, or enabled and applied
	 * frame-pacer Stage 1 / late-mouse hooks). On unsupported platforms, with Raw Input or buffered
	 * input disabled, after registration failure or absolute-pointer fallback, when Ixeris forces
	 * stand-down, or when pacing is disabled/uncapped without an active Ephemera mouse path,
	 * returns {@code false} so companion mods retain their fallback decoupled input.
	 */
	public static boolean ownsInputSampling() {
		return ownsInputSampling(Minecraft.getInstance());
	}

	/**
	 * Invoked by companion mods (e.g. Aurora Client's decoupled input at {@code runTick} HEAD)
	 * after consuming this frame's accumulated cursor delta when Ephemera did not claim input
	 * ownership, so Ephemera's mid-frame pre-tick/pre-movement re-poll hooks skip injecting a
	 * second nonzero {@code player.turn()} into the same frame.
	 */
	public static void onExternalInputConsumed() {
		externalInputConsumedThisFrame = true;
	}

	static boolean isExternalInputConsumedThisFrame() {
		return externalInputConsumedThisFrame;
	}

	static boolean consumeExternalInputConsumedThisFrame() {
		boolean consumed = externalInputConsumedThisFrame;
		externalInputConsumedThisFrame = false;
		return consumed;
	}

	static boolean ownsInputSampling(Minecraft mc) {
		EphemeraConfig cfg = EphemeraCommon.config();
		if (cfg == null) {
			return false;
		}
		if (RenderPlatform.ownsBufferedRawMouse(mc, cfg) || RenderPlatform.ownsSdlMouseResampling(cfg)) {
			return true;
		}
		boolean pacerHooksApplied = ownsFrameDiagnostics();
		if (!pacerHooksApplied || !cfg.framePacerEnabled) {
			return false;
		}
		boolean prePresentApplied = isPrePresentHookApplied();
		long now = System.nanoTime();
		boolean managedAurora = ownsAuroraPacing();
		boolean externalPacerOwnsWait = !managedAurora && BUDGET.isExternalPacerActive(now);
		boolean softwareStage1 = false;
		boolean lateMouseDefer = false;
		if (!externalPacerOwnsWait && mc != null && mc.getFramerateLimitTracker() != null) {
			int nativeLimit = mc.getFramerateLimitTracker().getFramerateLimit();
			int activeLimit = resolveUserLimit(mc, nativeLimit, cfg);
			boolean vsync = usesVsync(mc, managedAurora);
			boolean activeFifoLatestReady = RenderPlatform.isVulkanFifoLatestReadyActive();
			boolean fifoLatestReady = vsync && activeFifoLatestReady;
			boolean bypassed = vsync && !fifoLatestReady && VSYNC_MONITOR.isBypassed();
			int refresh = safeRefreshRate(mc, now);
			int target = resolveTargetFps(nativeLimit, activeLimit, managedAurora);
			boolean captureActive = CaptureOptimizationService.isCaptureActive();
			if (captureActive) {
				target = CapturePacingPolicy.resolveCaptureFpsCap(cfg.captureFpsCapMode, refresh, target);
			}
			boolean effectiveVsync = VsyncEffectivenessMonitor.defersToVsync(vsync, fifoLatestReady, bypassed, target);
			boolean subRefreshTwoStage = VsyncEffectivenessMonitor.prePresentPacesUnderVsync(
				vsync, fifoLatestReady, bypassed, target, refresh);
			if (!effectiveVsync && VsyncEffectivenessMonitor.capsToRefresh(vsync, fifoLatestReady, effectiveVsync, target)) {
				target = refresh;
			}
			softwareStage1 = !(effectiveVsync && !subRefreshTwoStage) && target > 0;
			lateMouseDefer = activeFifoLatestReady
				&& !RenderPlatform.isVulkanAsyncPresentActive()
				&& RenderPlatform.canDeferMouse(mc, cfg)
				&& canSampleInGame(mc);
		}
		return evaluateInputSamplingOwnership(
			false,
			false,
			pacerHooksApplied,
			cfg.framePacerEnabled,
			cfg.framePacerLowLatency,
			prePresentApplied,
			externalPacerOwnsWait,
			softwareStage1,
			lateMouseDefer
		);
	}

	static boolean evaluateInputSamplingOwnership(
		boolean bufferedRawMouseOwned,
		boolean sdlMouseResamplingOwned,
		boolean pacerHooksApplied,
		boolean framePacerEnabled,
		boolean framePacerLowLatency,
		boolean prePresentHookApplied,
		boolean externalPacerOwnsWait,
		boolean softwareStage1PacingActive,
		boolean lateMouseDeferActive
	) {
		if (bufferedRawMouseOwned || sdlMouseResamplingOwned) {
			return true;
		}
		if (!pacerHooksApplied || !framePacerEnabled || externalPacerOwnsWait) {
			return false;
		}
		if (softwareStage1PacingActive && (prePresentHookApplied || framePacerLowLatency)) {
			return true;
		}
		return framePacerLowLatency && lateMouseDeferActive;
	}

	private static boolean isPrePresentHookApplied() {
		if (!prePresentHookConfirmed) {
			prePresentHookConfirmed = MixinHealth.isApplied("MinecraftPrePresentPacingMixin");
		}
		return prePresentHookConfirmed && !MixinHealth.hasFailed("MinecraftPrePresentPacingMixin");
	}

	/**
	 * Whether the frame hooks own diagnostics sampling: one present-cadence timestamp per frame,
	 * taken after the Stage 2 pre-present wait (two-stage frames), after {@code GpuSurface.present()}
	 * (VSync, uncapped, post-swap and Aurora frames), or at {@code renderFrame} TAIL when nothing
	 * was presented. When {@code false}, {@code GuiFrameMetricsMixin} samples at HUD extraction.
	 */
	public static boolean ownsFrameDiagnostics() {
		if (!framePacingHooksConfirmed) {
			framePacingHooksConfirmed = MixinHealth.isApplied("MinecraftFramePacingMixin");
		}
		return framePacingHooksConfirmed && !MixinHealth.hasFailed("MinecraftFramePacingMixin");
	}

	private static void recordDiagnosticsFrame(long timestampNs) {
		diagnosticsSampledThisFrame = true;
		VisualsDiagnostics.onFrame(timestampNs, surfaceAcquireWaitNs);
	}

	/**
	 * Invoked by Aurora Client when it still owns the wait, for example with older clients.
	 */
	public static void onAuroraReport(boolean auroraOwnsWait, int effectiveTargetFps, long lastWaitNanos) {
		long now = System.nanoTime();
		BUDGET.reportExternalPacer(auroraOwnsWait, effectiveTargetFps, lastWaitNanos, now);
		if (auroraOwnsWait) {
			PACER.reset();
		}
	}

	/**
	 * Invoked by Aurora Client right before entering a blocking pacer sleep so Ephemera records
	 * clean CPU work end and lets any in-flight Vulkan async presenter job overlap naturally.
	 */
	public static void onAuroraBeforeWait(long plannedWaitNanos) {
		externalBeforeWaitActive = true;
		frameWorkEnded = true;
		BUDGET.endFrameWork(System.nanoTime());
	}

	/**
	 * Invoked by Aurora Client after a park/wait completes so Ephemera's shared adaptive OS
	 * overshoot estimator stays synchronized with real park wake jitter.
	 */
	public static void onAuroraAfterPark(long requestedNanos, long actualNanos) {
		externalBeforeWaitActive = false;
		if (requestedNanos > 0L && actualNanos >= 0L) {
			PACER.observeParkOvershoot(requestedNanos, actualNanos);
		}
	}

	/** Exposed to Aurora's {@code ReflexScheduler} so it knows Vulkan present is overlapped off-thread. */
	public static boolean isVulkanAsyncPresentActive() {
		return RenderPlatform.isVulkanAsyncPresentActive();
	}

	/**
	 * True when an already-active DXGI Flip-Model presenter may retain window ownership across a
	 * transient capped/menu/loading/disconnect/pause/unfocused frame instead of handing the HWND
	 * back to native WSI/WGL. Reads live {@code Minecraft} state so out-of-{@code runTick} renders
	 * (such as {@code Minecraft.disconnect} and {@code clearClientLevel}) never observe stale flags.
	 */
	public static boolean canStayOnDxgiForTransientFrame(Minecraft mc) {
		if (mc == null) {
			return false;
		}
		boolean managedAurora = ownsAuroraPacing();
		boolean nativeRequired = usesVsync(mc, managedAurora)
			|| RenderPlatform.isWindowMinimized(mc)
			|| CaptureOptimizationService.isCaptureActive();
		boolean userCap = hasUserGameplayFpsCap(mc, managedAurora);
		boolean transientState = isTransientDxgiState(mc) || frameStartedTransient;
		return DxgiOwnershipPolicy.shouldUseDxgi(true, nativeRequired, false, userCap, transientState);
	}

	/** Read-only check for whether an explicit user/Aurora gameplay FPS cap is currently active. */
	public static boolean isUserGameplayFpsCapActive(Minecraft mc) {
		return mc != null && hasUserGameplayFpsCap(mc, ownsAuroraPacing());
	}

	/** True when the client is in a transient state (no level, loading/disconnect/pause screen, or unfocused). */
	public static boolean isTransientDxgiState(Minecraft mc) {
		if (mc == null) {
			return false;
		}
		if (mc.isPaused() || !mc.isWindowActive() || needsModalPromptDisplay(mc)) {
			return true;
		}
		return mc.gui != null && mc.gui.screen() instanceof net.minecraft.client.gui.screens.PauseScreen;
	}

	/**
	 * True when fresh DXGI window ownership may be entered on this frame: requires an active,
	 * focused, uncapped gameplay frame (not paused, out-of-level, or on a modal/menu screen so
	 * removing an FPS cap while paused never re-enters DXGI until gameplay resumes).
	 */
	public static boolean canEnterDxgiFresh(Minecraft mc) {
		return frameUncappedThroughput && !isTransientDxgiState(mc);
	}

	/**
	 * True when a DXGI-presented frame needs a brief bounded prompt-display drain so it appears
	 * immediately without waiting for another render tick:
	 * - Any modal/out-of-level transition screen (disconnect, server reconfig, loading, progress,
	 *   overlay, or null level), even if rendered outside {@code runTick()}.
	 * - Any paused frame ({@code mc.isPaused()} or {@code PauseScreen}).
	 * - Any rate-limited transient frame (e.g. unfocused FPS limiter active, {@code targetFps > 0}).
	 * Plain uncapped unfocused gameplay ({@code targetFps <= 0}, in-level, unpaused, no modal
	 * screen) returns {@code false} so it never pays a synchronous per-frame GPU drain.
	 */
	public static boolean needsDxgiPromptDisplay(Minecraft mc) {
		if (mc == null) {
			return false;
		}
		if (needsModalPromptDisplay(mc) || mc.isPaused()) {
			return true;
		}
		if (mc.gui != null && mc.gui.screen() instanceof net.minecraft.client.gui.screens.PauseScreen) {
			return true;
		}
		return !frameUncappedThroughput && BUDGET.effectiveTargetFps() > 0;
	}

	/**
	 * True when the client is on an out-of-level or modal transition screen (disconnect, server
	 * reconfig, loading, progress, overlay, or null level) that may render outside
	 * {@code runTick()} while {@code frameUncappedThroughput} is still stale {@code true}.
	 */
	public static boolean needsModalPromptDisplay(Minecraft mc) {
		if (mc == null) {
			return false;
		}
		if (mc.level == null) {
			return true;
		}
		if (mc.gui != null && mc.gui.overlay() != null) {
			return true;
		}
		if (mc.gui != null && mc.gui.screen() != null) {
			var screen = mc.gui.screen();
			return screen instanceof net.minecraft.client.gui.screens.LevelLoadingScreen
				|| screen instanceof net.minecraft.client.gui.screens.ProgressScreen
				|| screen instanceof net.minecraft.client.gui.screens.GenericMessageScreen
				|| screen instanceof net.minecraft.client.gui.screens.DisconnectedScreen
				|| screen instanceof net.minecraft.client.gui.screens.ConnectScreen
				|| screen instanceof net.minecraft.client.gui.screens.multiplayer.ServerReconfigScreen;
		}
		return false;
	}

	private static boolean hasUserGameplayFpsCap(Minecraft mc, boolean managedAurora) {
		EphemeraConfig cfg = EphemeraCommon.config();
		if (FrameRateLimitPolicy.sanitizeExtended(cfg.extendedFpsLimit) > 0) {
			return true;
		}
		int unlimited = FrameRateLimitPolicy.VANILLA_UNLIMITED_CUTOFF;
		if (mc.options != null && mc.options.framerateLimit().get() < unlimited) {
			return true;
		}
		if (managedAurora) {
			return auroraLimits.cap().applyAsInt(unlimited) > 0;
		}
		long now = System.nanoTime();
		if (!BUDGET.isExternalPacerActive(now)) {
			lastGameplayUserCapActive = false;
			return false;
		}
		if (mc.level != null && mc.isWindowActive() && !mc.isPaused()) {
			boolean extCap = BUDGET.effectiveTargetFps(now, 0) > 0;
			lastGameplayUserCapActive = extCap;
			return extCap;
		}
		return lastGameplayUserCapActive;
	}

	/** Submission latency is independent of mouse capture. Inventory screens can keep rendering. */
	public static boolean allowGlDeepQueue() {
		if (!frameUncappedThroughput) return false;
		Minecraft mc = Minecraft.getInstance();
		return mc.level != null && mc.isWindowActive() && !mc.isPaused();
	}

	/** Free-running foreground gameplay only. Capped, VSync and capture frames keep driver waits. */
	public static boolean allowGlFrameProbe() {
		return uncappedTickSampling && canSampleInGame(Minecraft.getInstance());
	}

	/** Only foreground, uncapped gameplay may move Latest Ready acquisition off-thread. */
	public static int latestReadyOverlapRefreshHz() {
		if (!uncappedTickSampling || !RenderPlatform.isVulkanFifoLatestReadyActive()
				|| nativeReflexPacedFrame
				|| EphemeraCommon.config().backendVulkanLowLatency == EphemeraConfig.VulkanLowLatencyMode.ULTRA
				|| !canSampleInGame(Minecraft.getInstance())) return 0;
		return lastRefreshHz;
	}

	/** Exposed to Aurora's {@code FramePacer} so HYBRID/adaptive paths can reuse measured OS overshoot. */
	public static int recommendedOvershootMicros() {
		return PACER.adaptiveOvershootMicros();
	}

	private static boolean lastPollGateGrabbed;
	private static Object lastPollGateScreen;
	private static long lastInputPollNs;

	/** Called when the window swapchain/surface is configured (VSync toggle, resize, fullscreen switch). */
	public static void onSurfaceConfigured() {
		externalInputConsumedThisFrame = false;
		Win32DisplayRuntime.setPollEventsGateArmed(false);
		PACER.refreshLock().reset();
		refreshLockLogged = false;
		UNCAPPED_MOTION.reset();
		VSYNC_MONITOR.reset();
		VSYNC_QUANTIZER.reset();
		vsyncBypassLogged = false;
		prePresentWallNs = 0L;
		lastFrameSoftwarePaced = false;
	}

	/** Returns the exact FPS cap stored outside vanilla's slider, or zero when none is set. */
	public static int effectiveExtendedLimitForDebug() {
		return FrameRateLimitPolicy.sanitizeExtended(EphemeraCommon.config().extendedFpsLimit);
	}

	/** Called at {@code Minecraft.tick} HEAD to separate 20 Hz tick frames from non-tick frames. */
	public static void onGameTickRan() {
		frameHadGameTick = true;
	}

	/** After packets and tasks, before picking and keybinds. Keep the normal event ordering. */
	public static void beforeSingleTick(Minecraft mc) {
		EphemeraConfig cfg = EphemeraCommon.config();
		var probe = VisualsDiagnostics.inputProbe();
		boolean enabled = cfg.framePacerEnabled && cfg.framePacerLowLatency && cfg.framePacerPreTickInput;
		if ((!enabled && probe == null) || !canSampleInGame(mc) || frameWorkStartNs == 0) return;
		long now = System.nanoTime();
		long gap = now - frameWorkStartNs;
		boolean refresh = enabled && !externalInputConsumedThisFrame
			&& EphemeraFramePacer.inputPollDue(gap) && !CaptureOptimizationService.isCaptureActive();
		if (probe != null) probe.beforeTick(gap, refresh);
		if (!refresh) return;
		try {
			RenderPlatform.pollInputEvents(mc);
		} finally {
			long afterPoll = System.nanoTime();
			lastInputPollNs = afterPoll;
			// Leave frameWorkStartNs untouched for frame-work budgeting while advancing lastInputPollNs
			// so a fast tick right after a pre-tick refresh does not trigger a redundant second poll.
			if (probe != null) probe.endPoll(afterPoll - now);
		}
	}

	/** Estimated nanoseconds until the next 20 Hz game tick (captured immediately before Reflex wait). */
	public static long timeToNextTickNs() {
		return timeToNextTickNs;
	}

	/** Monotonic nanoTime deadline of the next 20 Hz game tick, or {@link Long#MAX_VALUE} when unknown. */
	public static long nextTickDeadlineNs() {
		return nextTickDeadlineNs;
	}

	/**
	 * Called inside {@code Minecraft.run()} immediately BEFORE {@code RenderSystem.pollEvents(...)}.
	 * Runs Vulkan Reflex / Ultra pre-input sync before polling OS events so mouse input is sampled
	 * once right after any GPU wait. The emulated Reflex only runs on uncapped, non-VSync frames
	 * (never colliding with VBlank or Ephemera's two-stage FPS cap pacer); driver-native NVIDIA
	 * Reflex remains available for capped frames even on adapters using the submission timeline when uncapped.
	 */
	public static void onBeforeInputPoll(Minecraft mc) {
		long beforeInputNow = System.nanoTime();
		if (FrameStallDiagnostics.isEnabled()) {
			FrameStallDiagnostics.beginFrame(beforeInputNow);
		}
		nativeReflexPacedFrame = false;
		preInputAcquireWaitNs = 0L;
		boolean cappedOrVsync = isCappedOrVsyncFrame(mc);
		boolean bufferedActive = Win32BufferedRawMouse.isActive();
		PollingRateService.onFrameContext(mc, bufferedActive, RenderPlatform.isBoundedWin32PollActive(), beforeInputNow);
		if (mc != null) {
			Object screen = mc.gui != null ? mc.gui.screen() : null;
			boolean overlayOpen = mc.gui != null && mc.gui.overlay() != null;
			boolean grabbed = mc.mouseHandler != null && mc.mouseHandler.isMouseGrabbed();
			if (screen != lastPollGateScreen || grabbed != lastPollGateGrabbed) {
				lastPollGateScreen = screen;
				lastPollGateGrabbed = grabbed;
				Win32DisplayRuntime.forceNextPollEvents();
				RenderPlatform.forceVanillaNextPoll();
			}
			boolean activeGrabbedGameplay = mc.level != null
				&& mc.isWindowActive()
				&& grabbed
				&& screen == null
				&& !overlayOpen
				&& !mc.isPaused()
				&& !RenderPlatform.isWindowMinimized(mc);
			FrameStallDiagnostics.beginInputDiagFrame(
				activeGrabbedGameplay, PollingRateService.activeModeLabel(), PollingRateService.rawObservedHz());
			// Only throttle glfwPollEvents() while Ephemera's off-thread raw mouse worker actively
			// owns WM_INPUT. When buffered raw mouse is OFF, vanilla GLFW must poll every frame so
			// high-FPS aiming never drops frames between polls.
			boolean gatePoll = bufferedActive
				&& activeGrabbedGameplay
				&& !CaptureOptimizationService.isCaptureActive()
				&& !cappedOrVsync;
			Win32DisplayRuntime.setPollEventsGateArmed(gatePoll);
		} else {
			FrameStallDiagnostics.setFrameForegroundGameplay(false);
			Win32DisplayRuntime.setPollEventsGateArmed(false);
		}
		if (RenderPlatform.isVulkanFifoLatestReadyActive() && RenderPlatform.isVulkanAsyncPresentActive()
				&& LatestReadyOverlap.canWaitBeforeInput(mc.isWindowActive(), RenderPlatform.isWindowMinimized(mc))) {
			long start = System.nanoTime();
			if (RenderPlatform.awaitVulkanAcquireReady()) {
				preInputAcquireWaitNs = System.nanoTime() - start;
				if (FrameStallDiagnostics.isEnabled()) {
					FrameStallDiagnostics.addAcquireNs(preInputAcquireWaitNs);
				}
			}
		}
		boolean foregroundUncapped = !cappedOrVsync && mc != null && mc.isWindowActive()
			&& !RenderPlatform.isWindowMinimized(mc);
		boolean uncappedInLevel = foregroundUncapped && mc.level != null && !mc.isPaused()
			&& !CaptureOptimizationService.isCaptureActive();
		boolean uncappedGameplay = uncappedInLevel && !isTransientDxgiState(mc);
		if (foregroundUncapped) {
			RenderPlatform.awaitDxgiSlotBeforeInput(uncappedGameplay);
		}
		// Only the emulated Vulkan queue controller consumes tick predictions. In particular
		// OpenGL needn't query the tick rate, cap and capture state twice per frame.
		if (RenderPlatform.isVulkanNativeLowLatencyActive()) {
			// A capable swapchain still needs the OFF transition sent to the driver.
			// Only a successful Reflex wait owns timing for the rest of this frame.
			long untilTick = uncappedInLevel ? nsUntilNextGameTick(mc) : Long.MAX_VALUE;
			nextTickDeadlineNs = untilTick < Long.MAX_VALUE ? System.nanoTime() + untilTick : Long.MAX_VALUE;
			long refStart = FrameStallDiagnostics.isEnabled() ? System.nanoTime() : 0L;
			PerformanceRecorder.enter(FrameRecorder.WAIT);
			nativeReflexPacedFrame = RenderPlatform.awaitVulkanLowLatencyPreFrame(false, uncappedInLevel);
			PerformanceRecorder.exit();
			if (refStart != 0L) {
				FrameStallDiagnostics.addReflexWaitNs(System.nanoTime() - refStart);
			}
		} else if (!RenderPlatform.hasVulkanEncoder()) {
			if (FrameStallDiagnostics.isEnabled()) {
				long pollCyclesStart = FrameStallDiagnostics.wantsOuterPollCycles()
					? Win32DisplayRuntime.renderThreadCyclesFast() : 0L;
				FrameStallDiagnostics.markBeforePollEvents(System.nanoTime(), pollCyclesStart);
			}
			return;
		} else if (!cappedOrVsync) {
			long untilTick = nsUntilNextGameTick(mc);
			timeToNextTickNs = untilTick;
			long ewmaFrameNs = Math.round(BUDGET.meanFrameMs() * 1_000_000.0);
			long frameLeadWindowNs = Math.min(1_500_000L, Math.max(400_000L, ewmaFrameNs + 200_000L));
			boolean nextTickSoon = untilTick <= frameLeadWindowNs;
			long refStart = FrameStallDiagnostics.isEnabled() ? System.nanoTime() : 0L;
			PerformanceRecorder.enter(FrameRecorder.WAIT);
			RenderPlatform.awaitVulkanLowLatencyPreFrame(nextTickSoon, uncappedGameplay);
			PerformanceRecorder.exit();
			if (refStart != 0L) {
				FrameStallDiagnostics.addReflexWaitNs(System.nanoTime() - refStart);
			}
		} else {
			RenderPlatform.skipVulkanLowLatencyPreFrame();
		}
		long afterPrePoll = System.nanoTime();
		runPollInputNs = afterPrePoll;
		long pollCyclesStart = FrameStallDiagnostics.wantsOuterPollCycles()
			? Win32DisplayRuntime.renderThreadCyclesFast() : 0L;
		FrameStallDiagnostics.markBeforePollEvents(afterPrePoll, pollCyclesStart);
	}

	/** Only defer if the platform can collect movement across the surface wait. */
	public static boolean prepareLateMouse(Minecraft mc) {
		boolean pacedInput = prePresentTarget > 0 && PACER.hasBufferedInputDeadline();
		boolean synchronousLatestReady = RenderPlatform.isVulkanFifoLatestReadyActive()
			&& !RenderPlatform.isVulkanAsyncPresentActive();
		if (!pacedInput && !synchronousLatestReady) {
			return false;
		}
		EphemeraConfig cfg = EphemeraCommon.config();
		boolean eligible = cfg.framePacerEnabled && cfg.framePacerLowLatency
			&& RenderPlatform.canDeferMouse(mc, cfg) && canSampleInGame(mc);
		return prepareLateMouse(eligible, pacedInput);
	}

	static boolean prepareLateMouse(boolean eligible, boolean pacedInput) {
		// A companion can consume the motion before a pacing transition. Keep the tick
		// deadline and its work estimate, but never schedule a second input refresh.
		boolean defer = eligible && !isExternalInputConsumedThisFrame();
		if (defer && Win32BufferedRawMouse.isActive()) Win32BufferedRawMouse.markDeferred();
		if (eligible && frameHadGameTick && pacedInput && !nativeReflexPacedFrame) {
			PerformanceRecorder.enter(FrameRecorder.LIMITER);
			inputWaitNs = PACER.paceBufferedTick(frameWorkStartNs, prePresentSpinTailMicros);
			PerformanceRecorder.exit();
		}
		return defer;
	}

	public static void refreshLateMouse(Minecraft mc) {
		if (canSampleInGame(mc)) RenderPlatform.refreshLateMouse(mc);
	}

	private static boolean canSampleInGame(Minecraft mc) {
		return mc != null && mc.level != null && mc.isWindowActive()
			&& mc.mouseHandler != null && mc.mouseHandler.isMouseGrabbed()
			&& !mc.isPaused() && mc.gui != null && mc.gui.screen() == null && mc.gui.overlay() == null;
	}

	/** Pick up motion that arrived during simulation before vanilla consumes its deltas.
	 * The Win32 reader already drains at this point. Never poll again for UI, paused frames, or
	 * frames whose cursor deltas were already consumed at frame head by a companion mod. */
	public static void beforeMouseMovement(Minecraft mc) {
		if (consumeExternalInputConsumedThisFrame()
			|| !frameHadGameTick || Win32BufferedRawMouse.isActive() || !canSampleInGame(mc)) {
			return;
		}
		EphemeraConfig cfg = EphemeraCommon.config();
		long sincePollStart = lastInputPollNs != 0L ? lastInputPollNs : frameWorkStartNs;
		if (cfg.framePacerEnabled && cfg.framePacerLowLatency
			&& PACER.shouldRefreshMouseInput(frameHadGameTick, sincePollStart)) {
			RenderPlatform.pollInputEvents(mc);
			lastInputPollNs = System.nanoTime();
		}
	}

	private static boolean isCappedOrVsyncFrame(Minecraft mc) {
		if (mc == null) {
			return false;
		}
		EphemeraConfig cfg = EphemeraCommon.config();
		long now = System.nanoTime();
		int nativeLimit = mc.getFramerateLimitTracker().getFramerateLimit();
		int activeLimit = resolveUserLimit(mc, nativeLimit, cfg);
		boolean managedAurora = ownsAuroraPacing();
		if (mc != null && mc.level != null && mc.isWindowActive() && !mc.isPaused()) {
			int unlimited = FrameRateLimitPolicy.VANILLA_UNLIMITED_CUTOFF;
			boolean optCap = (mc.options != null && mc.options.framerateLimit().get() < unlimited)
				|| FrameRateLimitPolicy.sanitizeExtended(cfg.extendedFpsLimit) > 0;
			boolean extCap = managedAurora
				? auroraLimits.cap().applyAsInt(unlimited) > 0
				: (BUDGET.isExternalPacerActive(now) && BUDGET.effectiveTargetFps(now, 0) > 0);
			lastGameplayUserCapActive = optCap || extCap;
		}
		if (!managedAurora && BUDGET.isExternalPacerActive(now)) {
			return BUDGET.effectiveTargetFps(now, activeLimit) > 0;
		}
		boolean latestReady = RenderPlatform.isVulkanFifoLatestReadyActive();
		if (VsyncEffectivenessMonitor.presentationPacesInput(usesVsync(mc, managedAurora), VSYNC_MONITOR.isBypassed(),
				latestReady, latestReady && RenderPlatform.isVulkanAsyncPresentActive())) {
			return true;
		}
		int target = resolveTargetFps(nativeLimit, activeLimit, managedAurora);
		if (target > 0) {
			return true;
		}
		return isCaptureCapped(cfg, lastRefreshHz);
	}

	static boolean isCaptureCapped(EphemeraConfig cfg, int refreshHz) {
		return cfg.framePacerEnabled && CaptureOptimizationService.isCaptureActive()
			&& CapturePacingPolicy.resolveCaptureFpsCap(cfg.captureFpsCapMode, refreshHz, 0) > 0;
	}

	/**
	 * Called at {@code Minecraft.runTick} HEAD before input and render work.
	 */
	public static void onFrameHead(Minecraft mc) {
		long headNow = System.nanoTime();
		if (FrameStallDiagnostics.markAfterPollEvents(headNow)) {
			FrameStallDiagnostics.finishOuterPollCycles(Win32DisplayRuntime.renderThreadCyclesFast());
		}
		RenderPlatform.onFrameHead();
		ReusableListIterators.resetFrame();
		EphemeraConfig cfg = EphemeraCommon.config();
		long now = headNow;
		int nativeLimit = mc.getFramerateLimitTracker().getFramerateLimit();
		int activeLimit = resolveUserLimit(mc, nativeLimit, cfg);
		boolean managedAurora = ownsAuroraPacing();
		postSwapTargetWithoutNativeLimiter = 0;
		prePresentTarget = 0;
		preSubmitWaitNs = 0L;
		inputWaitNs = 0L;
		surfaceAcquireWaitNs = 0L;
		postPresentTarget = 0;
		vanillaExtendedFallbackTarget = 0;
		prePresentWallNs = 0L;
		stage1PollNs = 0L;
		frameHadGameTick = false;
		uncappedTickSampling = false;
		frameUncappedThroughput = false;
		frameStartedTransient = isTransientDxgiState(mc);
		clearTickSample();
		frameWorkEnded = false;
		vsyncMonitorActive = false;
		vsyncQuantizeActive = false;
		vsyncMouseClockReady = false;
		diagnosticsSampledThisFrame = false;

		if (mc != null && mc.level != null && mc.isWindowActive() && !mc.isPaused()) {
			int unlimited = FrameRateLimitPolicy.VANILLA_UNLIMITED_CUTOFF;
			boolean optCap = (mc.options != null && mc.options.framerateLimit().get() < unlimited)
				|| FrameRateLimitPolicy.sanitizeExtended(cfg.extendedFpsLimit) > 0;
			boolean extCap = managedAurora
				? auroraLimits.cap().applyAsInt(unlimited) > 0
				: (BUDGET.isExternalPacerActive(now) && BUDGET.effectiveTargetFps(now, 0) > 0);
			lastGameplayUserCapActive = optCap || extCap;
		}
		if (!managedAurora && BUDGET.isExternalPacerActive(now)) {
			// Aurora owns the blocking wait; Ephemera only updates frame work & budget state.
			VSYNC_MONITOR.reset();
			VSYNC_QUANTIZER.reset();
			vsyncBypassLogged = false;
			lastFrameSoftwarePaced = false;
			int effective = BUDGET.effectiveTargetFps(now, activeLimit);
			BUDGET.setActiveOwner(FrameBudgetPacer.PacerOwner.AURORA, effective);
			BUDGET.clearCadence();
			beginCpuWorkAfterLowLatencySync(now);
			return;
		}

		boolean vsync = usesVsync(mc, managedAurora);
		boolean activeFifoLatestReady = RenderPlatform.isVulkanFifoLatestReadyActive();
		// FIFO_LATEST_READY never blocks in present(), so the fast-frame bypass detector would
		// always trip there and lock in a software refresh cap that drifts against VBlank.
		boolean fifoLatestReady = vsync && activeFifoLatestReady;
		boolean windowActive = mc.isWindowActive();
		boolean windowMinimized = RenderPlatform.isWindowMinimized(mc);
		if ((windowActive && !lastWindowActive) || (!windowMinimized && lastWindowMinimized)) {
			// Clear any transient occlusion/alt-tab bypass latch when returning to an active visible window.
			VSYNC_MONITOR.reset();
			VSYNC_QUANTIZER.reset();
			vsyncBypassLogged = false;
		}
		lastWindowActive = windowActive;
		lastWindowMinimized = windowMinimized;
		int refresh = safeRefreshRate(mc, now);
		if (refresh != lastRefreshHz) {
			VSYNC_QUANTIZER.reset();
		}
		lastRefreshHz = refresh;
		boolean bypassed = false;
		if (vsync && !fifoLatestReady) {
			vsyncMonitorActive = true;
			boolean wasBypassed = VSYNC_MONITOR.isBypassed();
			int foregroundCap = cfg.framePacerEnabled && windowActive && !windowMinimized ? activeLimit : 0;
			bypassed = VSYNC_MONITOR.observeVsyncFrame(now, refresh, lastFrameSoftwarePaced, foregroundCap);
			if (bypassed && !wasBypassed && !vsyncBypassLogged) {
				vsyncBypassLogged = true;
				LOGGER.info("Hardware VSync appears bypassed by driver/WSI (presenting above {} Hz with VSync On); engaging Ephemera software frame pacer", refresh);
			}
		} else {
			VSYNC_MONITOR.reset();
			vsyncBypassLogged = false;
		}
		lastFrameSoftwarePaced = false;

		if (!cfg.framePacerEnabled) {
			// Adaptive Frame Pacer is disabled: yield standard caps to vanilla/VSync, while still
			// honoring Ephemera's exact cap via vanilla's FramerateLimiter.
			PACER.reset();
			BUDGET.clearCadence();
			boolean effectiveVsync = VsyncEffectivenessMonitor.defersToVsync(vsync, fifoLatestReady, bypassed, activeLimit);
			int fallbackTarget = activeLimit;
			if (VsyncEffectivenessMonitor.capsToRefresh(vsync, fifoLatestReady, effectiveVsync, fallbackTarget)) {
				fallbackTarget = refresh;
			}
			if (nativeLimit >= FrameRateLimitPolicy.VANILLA_UNLIMITED_CUTOFF
				&& fallbackTarget > 0
				&& (!effectiveVsync || fallbackTarget < refresh)) {
				vanillaExtendedFallbackTarget = fallbackTarget;
				lastFrameSoftwarePaced = true;
			}
			int effectiveBudgetFps = effectiveVsync
				? (activeLimit > 0 ? Math.min(activeLimit, refresh) : refresh)
				: fallbackTarget;
			frameUncappedThroughput = !effectiveVsync && fallbackTarget <= 0 && windowActive && !windowMinimized
				&& !CaptureOptimizationService.isCaptureActive();
			BUDGET.setActiveOwner(FrameBudgetPacer.PacerOwner.VANILLA, effectiveBudgetFps);
			beginCpuWorkAfterLowLatencySync(now);
			return;
		}

		int target = resolveTargetFps(nativeLimit, activeLimit, managedAurora);
		boolean captureActive = CaptureOptimizationService.isCaptureActive();
		if (captureActive) {
			target = CapturePacingPolicy.resolveCaptureFpsCap(cfg.captureFpsCapMode, refresh, target);
		}
		int spinTailMicros = CapturePacingPolicy.effectiveSpinTailMicros(
			cfg.framePacerSpinTailMicros, captureActive, Win32DisplayRuntime.isHighResTimerActive());
		boolean effectiveVsync = VsyncEffectivenessMonitor.defersToVsync(vsync, fifoLatestReady, bypassed, target);
		boolean subRefreshTwoStage = VsyncEffectivenessMonitor.prePresentPacesUnderVsync(
			vsync, fifoLatestReady, bypassed, target, refresh);
		if (effectiveVsync && !subRefreshTwoStage) {
			// Never sleep before render or before present when VBlank itself caps the frame: present
			// already blocks on VBlank, so pre-frame/pre-present waits phase-lock into missed VBlanks.
			PACER.paceFrameHead(0, false, spinTailMicros, captureActive);
			BUDGET.clearCadence();
			int effectiveBudgetFps = target > 0 ? Math.min(target, refresh) : refresh;
			boolean softwareSubRefresh = nativeLimit >= FrameRateLimitPolicy.VANILLA_UNLIMITED_CUTOFF && target > 0 && target < refresh;
			if (softwareSubRefresh) {
				postSwapTargetWithoutNativeLimiter = target;
				lastFrameSoftwarePaced = true;
			}
			// VBlank delta quantization applies only on genuine hardware VSync frames (including
			// FIFO_LATEST_READY) when the window is visible and no software sub-refresh sleep runs.
			if (VsyncEffectivenessMonitor.shouldQuantizeVsync(
				true, activeFifoLatestReady, RenderPlatform.isVulkanAsyncPresentActive(), bypassed, softwareSubRefresh, target, windowActive, windowMinimized)) {
				vsyncQuantizeActive = true;
			} else {
				VSYNC_QUANTIZER.resetError();
			}
			BUDGET.setActiveOwner(FrameBudgetPacer.PacerOwner.EPHEMERA, effectiveBudgetFps);
			beginCpuWorkAfterLowLatencySync(now);
			return;
		}
		if (VsyncEffectivenessMonitor.shouldQuantizeVsync(
			false, activeFifoLatestReady, RenderPlatform.isVulkanAsyncPresentActive(), bypassed, false, target, windowActive, windowMinimized)) {
			// Uncapped FIFO_LATEST_READY with VSync Off (e.g. synchronous tear-free fallback):
			// let the VRR-safe quantizer smooth VBlank wakeup jitter when fixed-refresh locked.
			vsyncQuantizeActive = true;
		} else if (activeFifoLatestReady && target <= 0 && (!windowActive || windowMinimized)) {
			VSYNC_QUANTIZER.resetError();
		} else {
			VSYNC_QUANTIZER.reset();
		}

		if (VsyncEffectivenessMonitor.capsToRefresh(vsync, fifoLatestReady, effectiveVsync, target)) {
			// VSync is On with Unlimited cap, but hardware VSync is bypassed: cap to display refresh.
			target = refresh;
		}

		BUDGET.setActiveOwner(FrameBudgetPacer.PacerOwner.EPHEMERA, target);
		frameUncappedThroughput = target <= 0 && !vsync && !captureActive && windowActive && !windowMinimized;
		uncappedTickSampling = target <= 0 && !vsync && !captureActive
			&& windowActive && !windowMinimized && cfg.framePacerLowLatency && cfg.framePacerSubMsTimer;
		boolean twoStage = target > 0 && isPrePresentHookApplied();
		if (!twoStage) {
			// Only two-stage frames feed present-anchored cadence timestamps.
			BUDGET.clearCadence();
		}
		long stage1WaitNs = 0L;
		if (twoStage) {
			long nsUntilTick = nsUntilNextGameTick(mc);
			boolean subMsStable = cfg.framePacerSubMsTimer && mc.getDeltaTracker() instanceof SubMsDeltaTrackerBridge;
			// Leave native low-latency scheduling in charge of its own input deadline.
			boolean smoothRecovery = VsyncEffectivenessMonitor.shouldSmoothRecovery(
				vsync && !bypassed, activeFifoLatestReady, target, refresh, windowActive, windowMinimized)
				&& (activeFifoLatestReady || !nativeReflexPacedFrame);
			// NVIDIA Reflex chooses its own distance to the refresh.
			int divisor = vsync && activeFifoLatestReady && smoothRecovery && subMsStable && !captureActive
				&& cfg.framePacerLowLatency && !nativeReflexPacedFrame
				? VsyncEffectivenessMonitor.refreshesPerFrame(target, refresh) : 0;
			if (divisor > 0) {
				PACER.refreshLock().observeGpu(RenderPlatform.vulkanEstimatedGpuBusyNs());
				if ((rasterFrames++ & 3) == 0) Win32RasterClock.sample(PACER.refreshLock(), refresh);
			}
			PACER.followRefresh(divisor);
			PerformanceRecorder.enter(FrameRecorder.LIMITER);
			stage1WaitNs = PACER.paceTwoStageHead(target, cfg.framePacerLowLatency, nsUntilTick, spinTailMicros, captureActive,
				subMsStable, smoothRecovery);
			PerformanceRecorder.exit();
			now = System.nanoTime();
			if (PACER.isOnRefreshGrid() && !refreshLockLogged) {
				refreshLockLogged = true;
				LOGGER.info("Frames follow the display refresh: {}", String.format(java.util.Locale.ROOT, "measured at %.3f Hz, presenting %.2f ms ahead",
					1e9 / PACER.refreshLock().periodNs(), PACER.refreshLock().leadNs() / 1e6));
			}
			prePresentTarget = target;
			prePresentSpinTailMicros = spinTailMicros;
			prePresentCapture = captureActive;
			lastFrameSoftwarePaced = true;
		} else if (target > 0 && cfg.framePacerLowLatency) {
			// Fallback if pre-present hook stood down: pure frame-head low-latency pacing.
			PerformanceRecorder.enter(FrameRecorder.LIMITER);
			stage1WaitNs = PACER.paceFrameHead(target, true, spinTailMicros, captureActive);
			PerformanceRecorder.exit();
			now = System.nanoTime();
			lastFrameSoftwarePaced = true;
		} else {
			PACER.paceFrameHead(0, false, spinTailMicros, captureActive);
			if (nativeLimit >= FrameRateLimitPolicy.VANILLA_UNLIMITED_CUTOFF && target > 0) {
				postSwapTargetWithoutNativeLimiter = target;
				lastFrameSoftwarePaced = true;
			}
		}
		if (stage1WaitNs > 50_000L) {
			// Re-poll OS input events after Stage 1 sleep so mouse/keyboard movement that arrived
			// while waiting applies to this frame instead of being delayed by a full frame period.
			long beforePoll = now;
			RenderPlatform.pollInputEvents(mc);
			now = System.nanoTime();
			if (twoStage) stage1PollNs = now - beforePoll;
		}
		beginCpuWorkAfterLowLatencySync(now);
		long latchedPresent = PACER.latchedTargetPresentNs();
		if (latchedPresent > 0L) {
			BUDGET.setLatchedPresentTargetNs(latchedPresent);
		}
	}

	private static void beginCpuWorkAfterLowLatencySync(long currentNow) {
		frameWorkStartNs = currentNow;
		lastInputPollNs = currentNow;
		BUDGET.beginFrameWork(currentNow);
	}

	/**
	 * Timestamp {@code DeltaTracker.Timer.advanceGameTime} should sample interpolated game time at
	 * this frame. On two-stage capped frames this is the pacer's stable sample point (a fixed
	 * lead ahead of the present cadence), so 20 Hz tick frames that wake Stage 1 early still
	 * advance {@code partialTick} uniformly; otherwise {@code nowNs}.
	 */
	public static long gameTimeSampleNs(long nowNs) {
		return prePresentTarget > 0 ? PACER.stableSampleNs(nowNs) : nowNs;
	}

	public static boolean canSampleRenderDelay(SubMsDeltaTrackerBridge timer, boolean tick) {
		if (!uncappedTickSampling || frameHadGameTick != tick) return false;
		Minecraft mc = Minecraft.getInstance();
		return mc.getDeltaTracker() == timer && canSampleInGame(mc);
	}

	public static long uncappedRenderOffsetNs(SubMsTimerMath.RenderDelay delay, float residual, long gameNs, long nowNs, boolean tick) {
		long elapsedNs = nowNs - gameNs;
		long offset = vsyncQuantizeActive
			? VSYNC_QUANTIZER.uncappedRenderOffsetNs(delay, residual, elapsedNs, tick)
			: delay.offsetNs(residual, elapsedNs, tick);
		if (vsyncQuantizeActive && (VSYNC_QUANTIZER.isFixedRefreshLocked() || VSYNC_QUANTIZER.errorNs() != 0)) {
			UNCAPPED_MOTION.reset();
			return offset;
		}
		return UNCAPPED_MOTION.sample(gameNs, nowNs, residual, offset, lastRefreshHz);
	}

	public static long surfaceAcquireWaitNs() {
		// The pre-poll wait precedes runTick. Do not subtract it from measured CPU work.
		return Math.max(preInputAcquireWaitNs, surfaceAcquireWaitNs);
	}

	public static void onLatestReadyOverlapChanged() {
		VSYNC_QUANTIZER.resetError();
		UNCAPPED_MOTION.reset();
	}

	/** Positive offsets cover early work. Negative offsets spread catch-up after a late render. */
	public static void applyRenderDelay(SubMsDeltaTrackerBridge timer, long offsetNs) {
		renderOffsetNs = offsetNs;
		renderOffsetTicks = renderOffsetNs / 50_000_000f;
		renderTimer = timer;
	}

	public static float renderPartialTick(SubMsDeltaTrackerBridge timer, float residual) {
		return timer == renderTimer ? Math.clamp(residual + renderOffsetTicks, 0.0f, 1.0f) : residual;
	}

	public static long renderOffsetNs() {
		return renderOffsetNs;
	}

	private static void clearTickSample() {
		renderTimer = null;
		renderOffsetNs = 0L;
	}

	/** Follow the same sample spacing as world interpolation. Zero selects real input time. */
	public static long mouseFrameDeadlineNs() {
		if (prePresentTarget > 0) return PACER.mouseSampleNs();
		return vsyncMouseClockReady && VSYNC_QUANTIZER.isFixedRefreshLocked() ? visualClockNs : 0L;
	}

	/**
	 * Quantizes wall-clock elapsed milliseconds to whole display periods on locked (non-VRR)
	 * hardware VSync frames, eliminating present-return micro-judder while keeping game time
	 * within half a frame of wall time. Returns {@code rawElapsedMs} unchanged otherwise.
	 */
	public static double quantizeGameElapsedMs(double rawElapsedMs) {
		if (!vsyncQuantizeActive || prePresentTarget > 0) {
			return rawElapsedMs;
		}
		return VSYNC_QUANTIZER.quantizeElapsedMs(rawElapsedMs, lastRefreshHz);
	}

	/** Clears the VSync quantizer residual on synthetic-clock fallback (replay mods / tick warp). */
	public static void resetVsyncQuantizerError() {
		VSYNC_QUANTIZER.resetError();
	}

	/**
	 * Advances the stabilized visual clock in lockstep with {@code DeltaTracker.Timer}'s smoothed
	 * frame delta so third-person recovery and light transitions stay free of 20 Hz tick-wake and
	 * VSync wakeup jitter and never double-step when sampled multiple times in one frame.
	 */
	public static void advanceVisualClock(long wallNs, double elapsedMs, boolean wallAligned) {
		if (!visualClockValid || !wallAligned || !Double.isFinite(elapsedMs) || elapsedMs < 0.0 || elapsedMs > 5_000.0) {
			visualClockNs = wallNs;
			vsyncMouseClockReady = false;
		} else {
			visualClockNs += Math.round(elapsedMs * 1_000_000.0);
			vsyncMouseClockReady = vsyncQuantizeActive;
			VisualsDiagnostics.onMotionStep(elapsedMs);
		}
		visualClockWallNs = wallNs;
		visualClockValid = true;
	}

	/** Clears the stabilized visual clock when the sub-ms timer is disabled. */
	public static void clearVisualClock() {
		visualClockValid = false;
		vsyncMouseClockReady = false;
	}

	/**
	 * Monotonic render-frame timestamp aligned to the stabilized game clock when active, falling
	 * back to {@code wallNs} when the sub-ms timer is disabled or hasn't advanced recently.
	 */
	public static long visualClockNs(long wallNs) {
		if (!visualClockValid || Math.abs(wallNs - visualClockWallNs) > 250_000_000L) {
			return wallNs;
		}
		return visualClockNs + renderOffsetNs;
	}

	/** Timestamp when the current frame's CPU work began (after pre-frame waits), for Reflex timing. */
	public static long frameWorkStartNs() {
		return frameWorkStartNs;
	}

	/** Timestamp when the current frame exited pre-input wait (immediately before {@code pollEvents}). */
	public static long runPollInputNs() {
		return runPollInputNs;
	}

	/** Whether a 20 Hz {@code Minecraft.tick()} ran during the current frame. */
	/**
	 * True when the current frame runs uncapped, without VSync or capture, in a visible window.
	 * Encoders and the Vulkan presenter queue one more frame only on such frames, so VSync,
	 * FPS-capped and capture sessions keep vanilla latency.
	 */
	public static boolean isUncappedThroughputFrame() {
		return frameUncappedThroughput;
	}

	public static boolean frameHadGameTick() {
		return frameHadGameTick;
	}

	/** Records blocking WSI/VBlank wait spent acquiring the next swapchain image so CPU work estimators stay accurate. */
	public static void recordSurfaceAcquireWait(long waitNs) {
		if (waitNs > 0L) {
			surfaceAcquireWaitNs += waitNs;
		}
	}

	/** True when Aurora's active pacer integration forces VSync off, so swapchain selection matches runtime pacing. */
	public static boolean auroraForcesVsyncOff() {
		return ownsAuroraPacing() && auroraLimits.forceVsyncOff().getAsBoolean();
	}

	/** Keep FIFO latest-ready submissions steady without starving heavy GPU frames or GUI blur passes. */
	public static void onPreSubmit() {
		if (prePresentTarget > 0 && RenderPlatform.isVulkanFifoLatestReadyActive() && !nativeReflexPacedFrame) {
			Minecraft mc = Minecraft.getInstance();
			if (mc != null && mc.gui.screen() != null && mc.options != null
					&& mc.options.getMenuBackgroundBlurriness() > 0) {
				return;
			}
			long gpuBusyNs = RenderPlatform.vulkanEstimatedGpuBusyNs();
			long requiredLeadNs = gpuBusyNs > 0L ? gpuBusyNs + 200_000L : 0L;
			PerformanceRecorder.enter(FrameRecorder.LIMITER);
			preSubmitWaitNs += PACER.paceVulkanSubmit(prePresentSpinTailMicros, prePresentCapture, requiredLeadNs);
			PerformanceRecorder.exit();
		}
	}

	/**
	 * Called immediately AFTER {@code CommandEncoder.submit()} and BEFORE
	 * {@code GpuSurface.present()} inside {@code Minecraft.renderFrame}.
	 */
	public static void onPrePresent() {
		long now = System.nanoTime();
		UNCAPPED_MOTION.beforePresent(now);
		finishCpuWork(now);
		int target = prePresentTarget;
		prePresentTarget = 0;
		if (target > 0 && EphemeraCommon.config().framePacerEnabled) {
			PerformanceRecorder.enter(FrameRecorder.LIMITER);
			PACER.paceTwoStagePrePresent(target, prePresentSpinTailMicros, prePresentCapture, lastRefreshHz);
			PerformanceRecorder.exit();
			postPresentTarget = target;
			long afterPaceNs = System.nanoTime();
			prePresentWallNs = afterPaceNs;
			BUDGET.observeCadenceTimestamp(afterPaceNs);
			// Stage 2 aligned this present to the flat cadence: that is the frame time the player sees.
			recordDiagnosticsFrame(afterPaceNs);
		} else if (vsyncMonitorActive) {
			// Time present() so genuine VBlank blocking can veto (or, once bypassed, clear) the
			// fast-frame bypass detector even when the reported refresh rate is the wrong monitor's.
			prePresentWallNs = now;
		}
	}

	/**
	 * Called immediately AFTER {@code GpuSurface.present()} returns so blocking GL swaps or WDDM
	 * present stalls feed back into Stage 1 headroom and hitch recovery.
	 */
	public static void onPostPresent() {
		int target = postPresentTarget;
		postPresentTarget = 0;
		long preWall = prePresentWallNs;
		prePresentWallNs = 0L;
		boolean timePresent = preWall > 0L && vsyncMonitorActive;
		boolean feedQuantizer = vsyncQuantizeActive;
		long afterPresentNs = 0L;
		if (target > 0 || timePresent || feedQuantizer) {
			afterPresentNs = System.nanoTime();
			if (timePresent) {
				VSYNC_MONITOR.observePresentBlock(afterPresentNs - preWall, lastRefreshHz);
			}
			if (feedQuantizer) {
				VSYNC_QUANTIZER.observePresent(afterPresentNs, lastRefreshHz);
			}
			if (target > 0 && EphemeraCommon.config().framePacerEnabled) {
				PACER.observePostPresent(afterPresentNs, target);
			}
		}
		if (!diagnosticsSampledThisFrame) {
			// VSync, uncapped, post-swap and Aurora frames: the swap/present return is the cadence.
			recordDiagnosticsFrame(afterPresentNs);
		}
	}

	/** Called at {@code Minecraft.renderFrame} RETURN to measure pure CPU frame work and run any deferred cap. */
	public static void onRenderFrameEnd() {
		RenderPlatform.onRenderFrameEnd();
		long now = System.nanoTime();
		if (FrameStallDiagnostics.isInputDiagEnabled()) {
			Minecraft mc = Minecraft.getInstance();
			boolean grabbedGameplay = mc != null && mc.level != null && mc.isWindowActive()
				&& !mc.isPaused()
				&& (mc.gui == null || (mc.gui.screen() == null && mc.gui.overlay() == null))
				&& mc.mouseHandler != null && mc.mouseHandler.isMouseGrabbed();
			FrameStallDiagnostics.recordGameplayFrameForInputDiag(
				now, grabbedGameplay, PollingRateService.activeModeLabel(), PollingRateService.rawObservedHz());
		}
		if (FrameStallDiagnostics.needsFrameCheck(now)) {
			Minecraft mc = Minecraft.getInstance();
			boolean foregroundGameplay = mc != null && mc.level != null && mc.isWindowActive()
				&& !mc.isPaused() && (mc.gui == null || (mc.gui.screen() == null && mc.gui.overlay() == null));
			if (FrameStallDiagnostics.isOutlierFrame(now)) {
				long expectedPeriodNs = 0L;
				if (foregroundGameplay) {
					int targetFps = 0;
					if (mc.options != null && mc.options.enableVsync().get()) {
						targetFps = lastRefreshHz > 0 ? lastRefreshHz : 60;
					}
					int limit = resolveUserLimit(mc, mc.getFramerateLimitTracker().getFramerateLimit(), EphemeraCommon.config());
					if (limit > 0 && (targetFps <= 0 || limit < targetFps)) {
						targetFps = limit;
					}
					if (targetFps > 0) {
						expectedPeriodNs = 1_000_000_000L / targetFps;
					}
				}
				long ewmaFrameNs = foregroundGameplay ? Math.round(BUDGET.meanFrameMs() * 1_000_000.0) : 0L;
				FrameStallDiagnostics.finishFrame(now, foregroundGameplay, expectedPeriodNs, ewmaFrameNs);
			} else {
				FrameStallDiagnostics.finishSubThresholdFrame(now, foregroundGameplay);
			}
		} else {
			FrameStallDiagnostics.clearFrame();
		}
		finishCpuWork(now);
		externalBeforeWaitActive = false;
		externalInputConsumedThisFrame = false;

		int preTarget = prePresentTarget;
		prePresentTarget = 0;
		if (preTarget > 0 && EphemeraCommon.config().framePacerEnabled) {
			// Surface was not acquired this frame (e.g., minimized/occluded); still honor cadence.
			PerformanceRecorder.enter(FrameRecorder.LIMITER);
			PACER.paceTwoStagePrePresent(preTarget, prePresentSpinTailMicros, prePresentCapture, lastRefreshHz);
			PerformanceRecorder.exit();
			now = System.nanoTime();
		}
		if (!diagnosticsSampledThisFrame) {
			// Nothing was presented (minimized/occluded surface) or the pre-present hook stood down.
			UNCAPPED_MOTION.reset();
			recordDiagnosticsFrame(now);
		}
		clearTickSample();

		int target = postSwapTargetWithoutNativeLimiter;
		postSwapTargetWithoutNativeLimiter = 0;
		if (target > 0 && EphemeraCommon.config().framePacerEnabled) {
			boolean captureActive = CaptureOptimizationService.isCaptureActive();
			int spinTailMicros = CapturePacingPolicy.effectiveSpinTailMicros(
				EphemeraCommon.config().framePacerSpinTailMicros,
				captureActive,
				Win32DisplayRuntime.isHighResTimerActive());
			PerformanceRecorder.enter(FrameRecorder.LIMITER);
			PACER.pacePostSwap(target, spinTailMicros, captureActive);
			PerformanceRecorder.exit();
		}

		int fallback = vanillaExtendedFallbackTarget;
		vanillaExtendedFallbackTarget = 0;
		if (fallback > 0 && !EphemeraCommon.config().framePacerEnabled) {
			FramerateLimiter.limitDisplayFPS(fallback);
		}
	}

	/**
	 * Called at {@code FramerateLimiter.limitDisplayFPS(int)} HEAD.
	 *
	 * @return {@code true} if Ephemera handled the wait and vanilla's limiter should be cancelled
	 */
	public static boolean onPostSwapLimit(int fps) {
		postSwapTargetWithoutNativeLimiter = 0;
		long now = System.nanoTime();
		finishCpuWork(now);
		EphemeraConfig cfg = EphemeraCommon.config();
		boolean managedAurora = ownsAuroraPacing();
		if ((!managedAurora && BUDGET.isExternalPacerActive(now)) || !cfg.framePacerEnabled) {
			return false;
		}
		Minecraft mc = Minecraft.getInstance();
		boolean captureActive = CaptureOptimizationService.isCaptureActive();
		int activeLimit = resolveUserLimit(mc, fps, cfg);
		int active = resolveTargetFps(fps, activeLimit, managedAurora);
		if (captureActive) {
			active = CapturePacingPolicy.resolveCaptureFpsCap(cfg.captureFpsCapMode, safeRefreshRate(mc, now), active);
		}
		if (active <= 0) {
			PACER.reset();
			return false;
		}
		boolean vsync = usesVsync(mc, managedAurora);
		if (PACER.activeOwner() == EphemeraFramePacer.HookPoint.PRE_PRESENT) {
			// Two-stage pre-present already paced this frame (including VRR VSync + sub-refresh cap).
			return PACER.pacePostSwap(active, cfg.framePacerSpinTailMicros, captureActive);
		}
		// Same deferral rule as onFrameHead: under FIFO_LATEST_READY an explicit cap is software
		// paced (resetting the pacer here would drop the frame-head cadence every frame).
		boolean effectiveVsync = VsyncEffectivenessMonitor.defersToVsync(
			vsync, vsync && RenderPlatform.isVulkanFifoLatestReadyActive(), VSYNC_MONITOR.isBypassed(), active);
		if (effectiveVsync && active >= safeRefreshRate(mc, now)) {
			// Working VBlank already caps this frame; neither Ephemera nor vanilla should sleep on top of it.
			PACER.reset();
			return true;
		}
		int spinTailMicros = CapturePacingPolicy.effectiveSpinTailMicros(
			cfg.framePacerSpinTailMicros, captureActive, Win32DisplayRuntime.isHighResTimerActive());
		// Non-VSync, bypassed VSync, or VSync with a sub-refresh cap (e.g. 60 fps menu on a 240 Hz display).
		lastFrameSoftwarePaced = true;
		return PACER.pacePostSwap(active, spinTailMicros, captureActive);
	}

	private static void finishCpuWork(long now) {
		if (!externalBeforeWaitActive && !frameWorkEnded) {
			frameWorkEnded = true;
			// Include the actual submit cost. Counting waits or VBlank acquire stalls as CPU work
			// inflates Stage 1 wake lead and starves adaptive chunk-upload budgets.
			now -= preSubmitWaitNs;
			long excludedWaitNs = inputWaitNs + surfaceAcquireWaitNs;
			BUDGET.endFrameWork(now, excludedWaitNs);
			long start = frameWorkStartNs;
			if (start > 0L) {
				long workNs = now - start - excludedWaitNs;
				if (workNs > 0L) {
					// The pre-render wake must cover the extra poll. Keep tick and
					// streaming budgets anchored to the time the poll finished.
					PACER.observeCpuWork(workNs + stage1PollNs, frameHadGameTick);
				}
			}
		}
	}

	private static long nsUntilNextGameTick(Minecraft mc) {
		if (mc == null || mc.level == null) {
			return Long.MAX_VALUE;
		}
		if (!(mc.getDeltaTracker() instanceof DeltaTrackerTimerAccessor timer) || timer.ephemera$paused()) {
			return Long.MAX_VALUE;
		}
		float mspt;
		if (mc.getDeltaTracker() instanceof SubMsDeltaTrackerBridge subMs) {
			mspt = subMs.ephemera$effectiveMspt();
			if (mspt <= 0.0f) {
				return Long.MAX_VALUE;
			}
			long lastNs = subMs.ephemera$lastGameNs();
			if (lastNs != 0L) {
				// Compute exact tick-due timestamp in game-sample coordinates without clamping
				// (now - lastNs) at 0, so a sample anchored slightly ahead at targetPresent never
				// over-predicts time until the next 20 Hz tick.
				long tickDueNs = lastNs + Math.round((1.0 - timer.ephemera$deltaTickResidual()) * (double) mspt * 1_000_000.0);
				long remaining = tickDueNs - System.nanoTime();
				return remaining > 0L ? remaining : 0L;
			}
		} else {
			mspt = timer.ephemera$msPerTick();
		}
		if (mspt <= 0.0f) {
			return Long.MAX_VALUE;
		}
		double elapsedMs = Math.max(0L, Util.getMillis() - timer.ephemera$lastMs());
		double msUntilTick = (1.0 - timer.ephemera$deltaTickResidual()) * mspt - elapsedMs;
		if (msUntilTick <= 0.0) {
			return 0L;
		}
		return Math.round(msUntilTick * 1_000_000.0);
	}

	private static int resolveUserLimit(Minecraft mc, int nativeFps, EphemeraConfig cfg) {
		int saved = cfg.extendedFpsLimit;
		if (saved > 0 && nativeFps < FrameRateLimitPolicy.VANILLA_UNLIMITED_CUTOFF && mc != null && mc.options != null) {
			return FrameRateLimitPolicy.resolveEffectiveLimit(nativeFps, mc.options.framerateLimit().get(), saved);
		}
		return FrameRateLimitPolicy.resolveEffectiveLimit(nativeFps, saved);
	}

	private static int resolveTargetFps(int nativeFps, int activeUserLimit, boolean managedAurora) {
		if (!managedAurora) {
			return activeUserLimit;
		}
		int auroraCap = auroraLimits.cap().applyAsInt(nativeFps);
		if (auroraCap > 0 && activeUserLimit > 0) {
			return Math.min(auroraCap, activeUserLimit);
		}
		return auroraCap > 0 ? auroraCap : activeUserLimit;
	}

	private static boolean usesVsync(Minecraft mc, boolean managedAurora) {
		return mc != null && mc.options != null && mc.options.enableVsync().get()
			&& !(managedAurora && auroraLimits.forceVsyncOff().getAsBoolean());
	}

	/**
	 * Cached monitor refresh rate: avoids calling {@code Window.findBestMonitor()} every frame
	 * (which triggers Log4j {@code Monitor.toString()} / {@code VideoMode.toString()} formatting
	 * worth ~390 MB per 45s on the render thread!). Re-queries immediately on window move, resize,
	 * or fullscreen toggle, and at most once per second otherwise.
	 */
	private static int safeRefreshRate(Minecraft mc, long nowNs) {
		if (mc == null) {
			return FALLBACK_REFRESH_RATE;
		}
		var win = mc.getWindow();
		if (win == null) {
			return FALLBACK_REFRESH_RATE;
		}
		int x = win.getX();
		int y = win.getY();
		int w = win.getWidth();
		int h = win.getHeight();
		boolean fs = mc.options != null && mc.options.fullscreen().get();
		if (x == cachedWinX && y == cachedWinY && w == cachedWinW && h == cachedWinH && fs == cachedFullscreen
			&& (nowNs - cachedRefreshAtNs) < REFRESH_CACHE_TTL_NS) {
			return cachedRefreshRate;
		}
		int refresh = RenderPlatform.refreshRate(mc);
		detectedRefreshRate = refresh;
		cachedRefreshRate = refresh > 0 ? refresh : FALLBACK_REFRESH_RATE;
		cachedWinX = x;
		cachedWinY = y;
		cachedWinW = w;
		cachedWinH = h;
		cachedFullscreen = fs;
		cachedRefreshAtNs = nowNs;
		return cachedRefreshRate;
	}

	/**
	 * Latches ONE shared per-frame chunk-streaming budget used by BOTH section snapshots
	 * ({@code LevelExtractorSectionUpdatesMixin}) and Vulkan mesh uploads ({@code ChunkRenderBatcher}).
	 * Returns {@code true} when adaptive streaming budgeting is active for this frame.
	 */
	public static boolean beginFrameStreamingBudget() {
		EphemeraConfig cfg = EphemeraCommon.config();
		if (!cfg.framePacerAdaptiveUploadBudget) {
			return false;
		}
		long captureMaxNs = CapturePacingPolicy.effectiveUploadBudgetNs(
			Math.max(1, cfg.maxSectionUploadsPerFrameMs) * 1_000_000L,
			CaptureOptimizationService.isCaptureActive()
		);
		BUDGET.resolveStreamingDeadlineNs(
			cfg.maxSectionUploadsPerFrameMs,
			true,
			captureMaxNs,
			System.nanoTime()
		);
		return true;
	}

	/**
	 * Shared per-frame chunk-streaming deadline in {@code System.nanoTime()} ticks (or
	 * {@code Long.MAX_VALUE} when uncapped / adaptive budgeting is off).
	 */
	public static long currentStreamingDeadlineNs() {
		EphemeraConfig cfg = EphemeraCommon.config();
		if (!cfg.framePacerAdaptiveUploadBudget) {
			return Long.MAX_VALUE;
		}
		long captureMaxNs = CapturePacingPolicy.effectiveUploadBudgetNs(
			Math.max(1, cfg.maxSectionUploadsPerFrameMs) * 1_000_000L,
			CaptureOptimizationService.isCaptureActive()
		);
		return BUDGET.resolveStreamingDeadlineNs(
			cfg.maxSectionUploadsPerFrameMs,
			true,
			captureMaxNs,
			System.nanoTime()
		);
	}

	/** Read-only deadline for pre-streaming work such as queued light updates. */
	public static long peekStreamingDeadlineNs(long nowNs) {
		return BUDGET.peekStreamingDeadlineNs(nowNs);
	}

	/** Human-readable status summary for Diagnostics HUD / Settings. */
	public static String statusLine() {
		FrameBudgetPacer.PacerOwner owner = BUDGET.owner();
		int fps = BUDGET.effectiveTargetFps();
		String target = fps > 0 ? (fps + " fps") : "Uncapped";
		return owner.name() + " · " + target + (PACER.isOnRefreshGrid() ? " · refresh lock" : "")
			+ " · jitter " + String.format(java.util.Locale.ROOT, "%.2f ms", BUDGET.jitterMs())
			+ " · OS wake +" + PACER.adaptiveOvershootMicros() + " us";
	}
}
