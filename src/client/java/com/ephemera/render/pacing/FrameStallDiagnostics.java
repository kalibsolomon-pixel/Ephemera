package com.ephemera.render.pacing;

import com.ephemera.core.platform.BoundedPumpPolicy;
import com.ephemera.core.pacing.VulkanFlipPresent.SlowPresent;
import com.ephemera.platform.Win32DisplayRuntime;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Allocation-free per-frame outlier stall attribution for foreground gameplay frames.
 *
 * <p>Records disjoint render-thread phase durations in plain primitive fields (zero heap
 * allocations on the hot path) and emits a single rate-limited diagnostic line only when a
 * foreground gameplay frame exceeds {@code -Dephemera.diag.stallMs} (default 8 ms; 0 disables).
 * Captures Vulkan timeline progress ({@code vkSub} vs non-blocking {@code vkDone}) and DXGI ring
 * sequence counters at stall end so multi-frame combat hitches can be attributed immediately to
 * CPU/native work versus GPU stalls.
 */
public final class FrameStallDiagnostics {
	private static final Logger LOGGER = LoggerFactory.getLogger("Ephemera/StallDiag");
	private static final int DEFAULT_THRESHOLD_MS = Integer.getInteger("ephemera.diag.stallMs", 8);
	private static final long DEFAULT_THRESHOLD_NS = DEFAULT_THRESHOLD_MS > 0 ? DEFAULT_THRESHOLD_MS * 1_000_000L : 0L;
	private static final boolean DEFAULT_INPUT_DIAG = Boolean.getBoolean("ephemera.diag.input");
	private static final long INPUT_DIAG_INTERVAL_NS = 10_000_000_000L;

	/** Pre-input DXGI wait cause bitmask. */
	public static final int PREIN_QUEUE_LIMIT = 1;
	public static final int PREIN_VK_TIMELINE = 2;
	public static final int PREIN_D3D_FENCE = 4;

	private static final int TOKEN_BURST = 8;
	private static final long TOKEN_REFILL_NS = 250_000_000L;

	@FunctionalInterface
	public interface Sink {
		void log(String message);
	}

	/** Populates {@code out[0..5]} with {vkSub, vkDone, dxRen, dxEnq, dxPres, dxFence}; only called on outlier frames. */
	@FunctionalInterface
	public interface BackendSnapshotter {
		void snapshot(long[] out);
	}

	private static volatile long thresholdNs = DEFAULT_THRESHOLD_NS;
	private static volatile boolean inputDiagEnabled = DEFAULT_INPUT_DIAG;
	private static volatile Sink sink = LOGGER::info;
	private static volatile BackendSnapshotter snapshotter;
	private static final long[] SNAPSHOT_BUF = new long[6];

	private static boolean frameForegroundGameplay;
	private static long inputActiveNs;
	private static String inputWindowMode;
	private static long inputFrames;
	private static long inputFramesGt2ms;
	private static long inputFramesGt4_17ms;
	private static long inputFramesGt8ms;
	private static long inputTickFrames;
	private static long inputTickGt2ms;
	private static long inputTickGt4_17ms;
	private static long inputTickGt8ms;
	private static long inputMaxFrameNs;
	private static long inputPolls;
	private static long inputBoundedPolls;
	private static long inputVanillaPolls;
	private static long inputSkippedPolls;
	private static long inputHandoffs;
	private static int inputLastHandoffReason;
	private static long inputMsgs;
	private static long inputMovesRemoved;
	private static long inputBudgetExits;
	private static long inputMaxPeekNs;
	private static long inputMaxDispatchNs;
	private static long inputMaxPollNs;
	private static long inputPollsGe3ms;
	private static long inputMotionFrames;
	private static long inputZeroMotionGaps;
	private static long inputLastMotionNs;
	private static int inputPendingZeroFrames;

	private static long frameStartNs;
	private static long afterPrePollNs;
	private static long preInNs;
	private static int preInReason;
	private static long reflexNs;
	private static long pollNs;
	private static int pollCount;
	private static long pollCycles;
	private static long pollStartCycles;
	private static boolean pollCyclesOwnedByMixin;
	private static int frameHandoffReason;
	private static int frameBoundedAttempts;
	private static int frameBoundedPolls;
	private static int frameVanillaPolls;
	private static long frameBoundedPollNs;
	private static long frameVanillaPollNs;
	private static long longestVanillaNs;
	private static String vanillaPath;
	private static int framePollBudgetExits;
	private static int framePollMessages, framePollSlowMessage;
	private static long framePollMaxPeekNs;
	private static long framePollMaxDispatchNs;
	private static long pktNs;
	private static long slowestPktNs;
	private static String slowestPktName;
	// Only the render thread's scheduled packet drain opens this scope. Keep two
	// scratch records so subsequent bundles can't overwrite the slowest one.
	private static BundleSample currentBundle = new BundleSample();
	private static BundleSample slowestBundle = new BundleSample();
	private static boolean timingBundle;
	private static int teamWarnings;

	private static final class BundleSample {
		int saves, loads;
		long saveNs, loadNs;
		long createNs, addNs, peakSpawnNs;
		Class<?> peakSpawnType;
		int count, chunks;
		long childNs, chunkNs, maxNs;
		Class<?> slowest;

		void reset() {
			saves = loads = 0;
			saveNs = loadNs = 0;
			createNs = addNs = peakSpawnNs = 0;
			peakSpawnType = null;
			count = chunks = 0;
			childNs = chunkNs = maxNs = 0L;
			slowest = null;
		}
	}
	private static long taskNs;
	private static long tickNs;
	private static int tickDepth;
	private static long tickNestedNs;
	private static long sndNs;
	private static long extNs;
	private static long blockEntityExtractNs, regionSnapshotNs, chunkUnloadNs;
	private static int regionSnapshots, chunkUnloads;
	private static long uplNs;
	private static long renNs;
	private static long worldNs, renderCycles, longestPassNs;
	private static long worldStart, stageStart, longestStageNs;
	private static String worldStage, longestStage;
	private static String longestPass;
	private static int glDepth, glLimit, glLatency, glTarget, glPending;
	private static long guiNs;
	private static long acqNs;
	private static String workerStallPhase;
	private static SlowPresent slowPresent;
	private static long tickStartCycles, tickCycles, hudExtractNs, spreadNs;
	private static long workerStallNs;
	private static long workerStallSeq;
	private static long pairedSignals;
	private static long pipeNs;
	private static int pipeCount;
	private static long slowestPipeNs;
	private static String slowestPipeName;
	private static long bufNs;
	private static int bufCount;
	private static long slowestBufNs;
	private static String slowestBufLabel;
	private static long fenceNs;
	private static long slowGlWaitNs, slowGlDepth, slowGlProbeNs;
	private static boolean slowGlDeferred, slowGlDxgi;
	private static int fenceCount;
	private static long submitNs;
	private static int submitCount;
	private static long commitNs;

	private static int tokens = TOKEN_BURST;
	private static long lastRefillNs;
	private static int suppressedCount;
	private static long suppressedMaxNs;
	private static long sub2To4MsCount;
	private static long sub4To8MsCount;

	private FrameStallDiagnostics() {}

	public static boolean isEnabled() {
		return thresholdNs > 0L || inputDiagEnabled;
	}

	public static boolean isInputDiagEnabled() {
		return inputDiagEnabled;
	}

	public static void setFrameForegroundGameplay(boolean foregroundGameplay) {
		frameForegroundGameplay = foregroundGameplay;
	}

	/**
	 * Called at frame head BEFORE {@code RenderSystem.pollEvents()} so an input-mode transition
	 * flushes the prior mode's summary before the new mode's polls accumulate into the counters.
	 */
	public static void beginInputDiagFrame(boolean foregroundGameplay, String mode, int rawHz) {
		frameForegroundGameplay = foregroundGameplay;
		if (!inputDiagEnabled || !foregroundGameplay) {
			return;
		}
		if (inputWindowMode != null && !inputWindowMode.equals(mode)) {
			if (inputFrames > 0L) {
				flushInputDiag(rawHz);
			} else {
				inputWindowMode = mode;
			}
		}
		if (inputWindowMode == null) {
			inputWindowMode = mode;
		}
	}

	public static void setBackendSnapshotter(BackendSnapshotter provider) {
		snapshotter = provider;
	}

	/** Called at {@code Minecraft.run()} loop head immediately before pre-input waits and {@code pollEvents()}. */
	public static void beginFrame(long nowNs) {
		if (thresholdNs <= 0L && !inputDiagEnabled) {
			frameStartNs = 0L;
			return;
		}
		frameStartNs = nowNs;
		afterPrePollNs = 0L;
		preInNs = 0L;
		preInReason = 0;
		reflexNs = 0L;
		pollNs = 0L;
		pollCount = 0;
		pollCycles = 0L;
		pollStartCycles = 0L;
		frameHandoffReason = BoundedPumpPolicy.HANDOFF_NONE;
		frameBoundedAttempts = 0;
		frameBoundedPolls = 0;
		frameVanillaPolls = 0;
		frameBoundedPollNs = 0L;
		frameVanillaPollNs = 0L;
		longestVanillaNs = 0L;
		vanillaPath = null;
		framePollBudgetExits = 0;
		framePollMessages = 0;
		framePollSlowMessage = -1;
		framePollMaxPeekNs = 0L;
		framePollMaxDispatchNs = 0L;
		pktNs = 0L;
		slowestPktNs = 0L;
		slowestPktName = null;
		timingBundle = false;
		slowestBundle.reset();
		taskNs = 0L;
		tickNs = 0L;
		tickDepth = 0;
		tickNestedNs = 0L;
		sndNs = 0L;
		extNs = 0L;
		blockEntityExtractNs = regionSnapshotNs = chunkUnloadNs = 0L;
		regionSnapshots = chunkUnloads = 0;
		uplNs = 0L;
		renNs = 0L;
		worldNs = renderCycles = longestPassNs = 0L;
		longestPass = null;
		worldStart = stageStart = longestStageNs = 0L;
		worldStage = longestStage = null;
		glLimit = 0;
		guiNs = 0L;
		acqNs = 0L;
		workerStallPhase = null;
		slowPresent = null;
		tickStartCycles = tickCycles = hudExtractNs = spreadNs = 0L;
		workerStallNs = 0L;
		workerStallSeq = 0L;
		pairedSignals = 0L;
		pipeNs = 0L;
		pipeCount = 0;
		slowestPipeNs = 0L;
		slowestPipeName = null;
		bufNs = 0L;
		bufCount = 0;
		slowestBufNs = 0L;
		slowestBufLabel = null;
		fenceNs = 0L;
		slowGlWaitNs = 0L;
		fenceCount = 0;
		submitNs = 0L;
		submitCount = 0;
		commitNs = 0L;
	}

	/** Marks that {@code RenderSystemPollEventsMixin} measures poll CPU cycles directly around GLFW polls. */
	public static void markPollCyclesOwnedByMixin() {
		pollCyclesOwnedByMixin = true;
	}

	/** True on SDL3 (26.3+) or when the GLFW poll mixin is absent so outer poll cycles are sampled instead. */
	public static boolean wantsOuterPollCycles() {
		return thresholdNs > 0L && !pollCyclesOwnedByMixin;
	}

	/** Marks exit from {@code onBeforeInputPoll} immediately before {@code RenderSystem.pollEvents()}. */
	public static void markBeforePollEvents(long nowNs) {
		markBeforePollEvents(nowNs, 0L);
	}

	/** Variant recording render-thread CPU cycles before {@code pollEvents()} for SDL3 / fallback attribution. */
	public static void markBeforePollEvents(long nowNs, long startThreadCycles) {
		if (frameStartNs != 0L) {
			afterPrePollNs = nowNs;
			pollStartCycles = startThreadCycles;
		}
	}

	/**
	 * Marks entry into {@code Minecraft.runTick} immediately after {@code RenderSystem.pollEvents()}.
	 * Returns {@code true} iff outer poll-cycle sampling is active and this poll exceeded 0.5 ms so
	 * the caller should pass the post-poll cycle count to {@link #finishOuterPollCycles(long)}.
	 */
	public static boolean markAfterPollEvents(long nowNs) {
		long start = afterPrePollNs;
		afterPrePollNs = 0L;
		if (pollCyclesOwnedByMixin) {
			// RenderSystemPollEventsMixin records exact matched poll wall time and CPU cycles directly.
			pollStartCycles = 0L;
			return false;
		}
		if (start != 0L && nowNs > start) {
			long elapsed = nowNs - start;
			pollNs += elapsed;
			pollCount++;
			if (pollStartCycles != 0L && elapsed >= 500_000L) {
				return true;
			}
		}
		pollStartCycles = 0L;
		return false;
	}

	/** Records a poll skipped by the pure user-mode 250 us gate during buffered-raw-mouse gameplay. */
	public static void recordSkippedPoll() {
		if (inputDiagEnabled && frameForegroundGameplay) {
			inputSkippedPolls++;
		}
	}

	/**
	 * Records matched wall time, CPU cycles, and bounded-pump metrics for a single executed OS
	 * input poll on the render thread.
	 */
	public static void recordExecutedPoll(
		long wallNs,
		long cycles,
		boolean ranBounded,
		boolean ranVanilla,
		BoundedPumpPolicy.PollMetrics metrics
	) {
		recordExecutedPoll(wallNs, cycles, ranBounded, ranVanilla,
			ranBounded ? wallNs : 0L, ranVanilla ? wallNs : 0L, metrics);
	}

	/**
	 * Records matched wall time, CPU cycles, bounded/vanilla split timing, and bounded-pump metrics
	 * for a single executed OS input poll on the render thread.
	 */
	public static void recordExecutedPoll(
		long wallNs,
		long cycles,
		boolean ranBounded,
		boolean ranVanilla,
		long boundedNs,
		long vanillaNs,
		BoundedPumpPolicy.PollMetrics metrics
	) {
		recordExecutedPoll(wallNs, cycles, ranBounded || boundedNs > 0L, ranBounded, ranVanilla, boundedNs, vanillaNs, metrics);
	}

	/**
	 * Full variant tracking bounded poll attempts separately from successful bounded polls so
	 * handoffs after a failed bounded attempt never report {@code b=0} alongside nonzero bounded time.
	 */
	public static void recordExecutedPoll(
		long wallNs,
		long cycles,
		boolean attemptedBounded,
		boolean ranBounded,
		boolean ranVanilla,
		long boundedNs,
		long vanillaNs,
		BoundedPumpPolicy.PollMetrics metrics
	) {
		if (frameStartNs != 0L) {
			pollCount++;
			if (wallNs > 0L) {
				pollNs += wallNs;
			}
			if (cycles > 0L) {
				pollCycles += cycles;
			}
			if (attemptedBounded || ranBounded) {
				frameBoundedAttempts++;
			}
			if (ranBounded) {
				frameBoundedPolls++;
			}
			if (ranVanilla) {
				frameVanillaPolls++;
			}
			if ((attemptedBounded || ranBounded) && boundedNs > 0L) {
				frameBoundedPollNs += boundedNs;
			}
			if (vanillaNs > 0L) {
				frameVanillaPollNs += vanillaNs;
			}
			if (metrics != null) {
				if (metrics.budgetExhausted) {
					framePollBudgetExits++;
				}
				framePollMessages += metrics.messagesDispatched;
				if (Math.max(metrics.maxPeekNs, metrics.maxDispatchNs) > Math.max(framePollMaxPeekNs, framePollMaxDispatchNs)) {
					framePollSlowMessage = metrics.slowestMessage;
				}
				if (metrics.maxPeekNs > framePollMaxPeekNs) {
					framePollMaxPeekNs = metrics.maxPeekNs;
				}
				if (metrics.maxDispatchNs > framePollMaxDispatchNs) {
					framePollMaxDispatchNs = metrics.maxDispatchNs;
				}
				if (metrics.handoffVanilla && metrics.handoffReason > BoundedPumpPolicy.HANDOFF_NONE) {
					if (metrics.handoffReason > BoundedPumpPolicy.HANDOFF_INELIGIBLE
						|| frameHandoffReason == BoundedPumpPolicy.HANDOFF_NONE) {
						frameHandoffReason = metrics.handoffReason;
					}
				}
			}
		}
		if (!inputDiagEnabled || !frameForegroundGameplay) {
			return;
		}
		inputPolls++;
		if (ranBounded) inputBoundedPolls++;
		if (ranVanilla) inputVanillaPolls++;
		if (wallNs > inputMaxPollNs) inputMaxPollNs = wallNs;
		if (wallNs >= 3_000_000L) inputPollsGe3ms++;
		if (metrics != null) {
			inputMsgs += metrics.messagesDispatched;
			inputMovesRemoved += metrics.staleMovesRemoved;
			if (metrics.budgetExhausted) inputBudgetExits++;
			if (metrics.maxPeekNs > inputMaxPeekNs) inputMaxPeekNs = metrics.maxPeekNs;
			if (metrics.maxDispatchNs > inputMaxDispatchNs) inputMaxDispatchNs = metrics.maxDispatchNs;
			if (metrics.handoffVanilla && metrics.handoffReason > BoundedPumpPolicy.HANDOFF_INELIGIBLE) {
				inputHandoffs++;
				inputLastHandoffReason = metrics.handoffReason;
			}
		}
	}

	/** Records per-frame mouse-motion presence during continuous foreground gameplay for {@code -Dephemera.diag.input=true}. */
	public static void recordGameplayMouseSample(boolean hasMotion, long nowNs) {
		if (!inputDiagEnabled) {
			return;
		}
		if (hasMotion) {
			inputMotionFrames++;
			if (inputPendingZeroFrames > 0 && inputLastMotionNs != 0L && (nowNs - inputLastMotionNs) <= 2_000_000L) {
				inputZeroMotionGaps += inputPendingZeroFrames;
			}
			inputPendingZeroFrames = 0;
			inputLastMotionNs = nowNs;
		} else if (inputLastMotionNs != 0L && (nowNs - inputLastMotionNs) <= 2_000_000L) {
			inputPendingZeroFrames++;
		} else {
			inputPendingZeroFrames = 0;
		}
	}

	/** Updates rolling 10-second active-gameplay input/frame diagnostics when {@code -Dephemera.diag.input=true} is enabled. */
	public static void recordGameplayFrameForInputDiag(long nowNs, boolean foregroundGameplay, String mode, int rawHz) {
		if (!inputDiagEnabled) {
			return;
		}
		long start = frameStartNs;
		if (!foregroundGameplay || start == 0L || nowNs <= start) {
			inputPendingZeroFrames = 0;
			inputLastMotionNs = 0L;
			return;
		}
		if (inputWindowMode == null) {
			inputWindowMode = mode;
		} else if (!inputWindowMode.equals(mode) && inputFrames > 0L) {
			flushInputDiag(rawHz);
			inputWindowMode = mode;
		}
		long dur = nowNs - start;
		inputFrames++;
		inputActiveNs += dur;
		if (dur > inputMaxFrameNs) inputMaxFrameNs = dur;
		if (dur >= 2_000_000L) inputFramesGt2ms++;
		if (dur >= 4_170_000L) inputFramesGt4_17ms++;
		if (dur >= 8_000_000L) inputFramesGt8ms++;
		if (tickNs > 0L) {
			inputTickFrames++;
			if (dur >= 2_000_000L) inputTickGt2ms++;
			if (dur >= 4_170_000L) inputTickGt4_17ms++;
			if (dur >= 8_000_000L) inputTickGt8ms++;
		}
		if (inputActiveNs >= INPUT_DIAG_INTERVAL_NS) {
			flushInputDiag(rawHz);
		}
	}

	private static void flushInputDiag(int rawHz) {
		double sec = Math.max(0.001, inputActiveNs / 1e9);
		String mode = inputWindowMode != null ? inputWindowMode : "unknown";
		String handoffDetail = inputHandoffs > 0L
			? inputHandoffs + "/" + BoundedPumpPolicy.handoffReasonName(inputLastHandoffReason)
			: "0";
		String tickSummary = inputTickFrames > 0L
			? String.format(Locale.ROOT, " tickFrames=%d(>2ms=%d >4.17ms=%d >8ms=%d)",
				inputTickFrames, inputTickGt2ms, inputTickGt4_17ms, inputTickGt8ms)
			: "";
		sink.log(String.format(Locale.ROOT,
			"InputDiag [%.1fs active mode=%s hz=%d]: frames=%d (>2ms=%d >4.17ms=%d >8ms=%d max=%.2fms)%s polls=%d (bounded=%d vanilla=%d skip=%d handoff=%s msgs=%d movesRm=%d budgetExits=%d maxPeek=%dus maxDisp=%dus maxPoll=%dus >=3ms=%d) motion=%d zeroGaps=%d",
			sec, mode, rawHz,
			inputFrames, inputFramesGt2ms, inputFramesGt4_17ms, inputFramesGt8ms, inputMaxFrameNs / 1e6,
			tickSummary,
			inputPolls, inputBoundedPolls, inputVanillaPolls, inputSkippedPolls, handoffDetail,
			inputMsgs, inputMovesRemoved, inputBudgetExits,
			inputMaxPeekNs / 1_000L, inputMaxDispatchNs / 1_000L, inputMaxPollNs / 1_000L, inputPollsGe3ms,
			inputMotionFrames, inputZeroMotionGaps));
		resetInputDiagCounters();
	}

	private static void resetInputDiagCounters() {
		inputActiveNs = 0L;
		inputWindowMode = null;
		inputFrames = 0L;
		inputFramesGt2ms = 0L;
		inputFramesGt4_17ms = 0L;
		inputFramesGt8ms = 0L;
		inputTickFrames = 0L;
		inputTickGt2ms = 0L;
		inputTickGt4_17ms = 0L;
		inputTickGt8ms = 0L;
		inputMaxFrameNs = 0L;
		inputPolls = 0L;
		inputBoundedPolls = 0L;
		inputVanillaPolls = 0L;
		inputSkippedPolls = 0L;
		inputHandoffs = 0L;
		inputLastHandoffReason = BoundedPumpPolicy.HANDOFF_NONE;
		inputMsgs = 0L;
		inputMovesRemoved = 0L;
		inputBudgetExits = 0L;
		inputMaxPeekNs = 0L;
		inputMaxDispatchNs = 0L;
		inputMaxPollNs = 0L;
		inputPollsGe3ms = 0L;
		inputMotionFrames = 0L;
		inputZeroMotionGaps = 0L;
		inputLastMotionNs = 0L;
		inputPendingZeroFrames = 0;
	}

	/** Completes outer poll-cycle sampling when {@link #markAfterPollEvents(long)} returned {@code true}. */
	public static void finishOuterPollCycles(long endThreadCycles) {
		long start = pollStartCycles;
		pollStartCycles = 0L;
		if (frameStartNs != 0L && start != 0L && endThreadCycles > start) {
			pollCycles += endThreadCycles - start;
		}
	}

	public static void recordPreInputWait(long ns, int reasonBits) {
		if (frameStartNs != 0L && ns > 0L) {
			preInNs += ns;
			preInReason |= reasonBits;
		}
	}

	public static void addReflexWaitNs(long ns) {
		if (frameStartNs != 0L && ns > 0L) {
			reflexNs += ns;
		}
	}

	public static void addPollCycles(long cycles) {
		if (frameStartNs != 0L && cycles > 0L) {
			pollCycles += cycles;
		}
	}

	public static void addPacketNs(long ns) {
		if (frameStartNs != 0L && ns > 0L) {
			pktNs += ns;
		}
	}

	public static void recordVanillaPath(String path, long elapsedNs) {
		if (frameStartNs != 0L && elapsedNs > longestVanillaNs) {
			longestVanillaNs = elapsedNs;
			vanillaPath = path;
		}
	}

	public static void beginBundle() {
		teamWarnings = 0;
		currentBundle.reset();
		timingBundle = frameStartNs != 0L && thresholdNs > 0L;
	}

	public static boolean timingBundle() {
		return timingBundle;
	}

	/** Keep the first vanilla warning per client bundle. No throttling outside tracked bundles. */
	public static boolean repeatedTeamWarning() {
		return timingBundle && ++teamWarnings > 1;
	}

	public static void recordSpawn(Class<?> type, boolean create, long ns) {
		if (!timingBundle) return;
		BundleSample sample = currentBundle;
		if (create) sample.createNs += ns;
		else sample.addNs += ns;
		if (ns > sample.peakSpawnNs) {
			sample.peakSpawnType = type;
			sample.peakSpawnNs = ns;
		}
	}

	public static void recordBobbyWork(boolean save, long elapsedNs) {
		if (!timingBundle) return;
		if (save) {
			currentBundle.saves++;
			currentBundle.saveNs += elapsedNs;
		} else {
			currentBundle.loads++;
			currentBundle.loadNs += elapsedNs;
		}
	}

	public static void recordBundleChild(Class<?> type, long elapsedNs, boolean chunk) {
		if (!timingBundle) return;
		BundleSample sample = currentBundle;
		sample.count++;
		sample.childNs += elapsedNs;
		if (chunk) {
			sample.chunks++;
			sample.chunkNs += elapsedNs;
		}
		if (sample.slowest == null || elapsedNs > sample.maxNs) {
			sample.maxNs = elapsedNs;
			sample.slowest = type;
		}
	}

	public static void endBundle() {
		timingBundle = false;
		currentBundle.reset();
		if (teamWarnings > 1) LOGGER.warn("Received {} duplicate team creation requests in one bundle", teamWarnings);
		teamWarnings = 0;
	}

	/** Records the slowest individual packet (&ge; 2 ms) handled during this frame for stall attribution. */
	public static void recordSlowPacket(long elapsedNs, Object packet) {
		if (frameStartNs != 0L && elapsedNs >= 2_000_000L && elapsedNs >= slowestPktNs && packet != null) {
			slowestPktNs = elapsedNs;
			if (timingBundle) {
				BundleSample old = slowestBundle;
				slowestBundle = currentBundle;
				currentBundle = old;
			} else {
				slowestBundle.reset();
			}
			String fullName = packet.getClass().getName();
			int dot = fullName.lastIndexOf('.');
			slowestPktName = dot >= 0 && dot + 1 < fullName.length() ? fullName.substring(dot + 1) : fullName;
		}
	}

	// Inclusive subdivisions of extract/packet time. Never subtract these from otherNs.
	public static void addBlockEntityExtractNs(long ns) {
		if (frameStartNs != 0L) blockEntityExtractNs += ns;
	}

	public static void addRegionSnapshotNs(long ns) {
		if (frameStartNs != 0L) {
			regionSnapshotNs += ns;
			regionSnapshots++;
		}
	}

	public static void addChunkUnloadNs(long ns) {
		if (frameStartNs != 0L) {
			chunkUnloadNs += ns;
			chunkUnloads++;
		}
	}

	public static void addTaskNs(long ns) {
		if (frameStartNs != 0L && ns > 0L) {
			taskNs += ns;
		}
	}

	/** Records the longest DXGI worker phase observed during a >= 2 ms pre-input or acquire wait in this frame. */
	public static void recordDxgiWorkerStall(String phase, long elapsedNs, long seq) {
		recordDxgiWorkerStall(phase, elapsedNs, seq, 0L);
	}

	public static void recordDxgiWorkerStall(String phase, long elapsedNs, long seq, long pairs) {
		recordDxgiWorkerStall(phase, elapsedNs, seq, pairs, null);
	}

	public static void recordDxgiWorkerStall(String phase, long elapsedNs, long seq, long pairs, SlowPresent sample) {
		if (frameStartNs != 0L && phase != null && (workerStallPhase == null || elapsedNs >= workerStallNs)) {
			slowPresent = sample != null && sample.seq() == seq && "PRESENT".equals(phase) ? sample : null;
			workerStallPhase = phase;
			workerStallNs = Math.max(0L, elapsedNs);
			workerStallSeq = seq;
			pairedSignals = pairs;
		}
	}

	public static void beginTick() {
		if (frameStartNs != 0L) {
			if (tickDepth++ == 0) {
				tickStartCycles = Win32DisplayRuntime.renderThreadCyclesFast();
				tickNestedNs = 0L;
			}
		}
	}

	public static void endTick(long elapsedNs) {
		if (frameStartNs != 0L && tickDepth > 0) {
			if (--tickDepth == 0 && elapsedNs > 0L) {
				if (tickStartCycles > 0L) tickCycles += Math.max(0L, Win32DisplayRuntime.renderThreadCyclesFast() - tickStartCycles);
				long net = elapsedNs - tickNestedNs;
				if (net > 0L) {
					tickNs += net;
				}
				tickNestedNs = 0L;
			}
		}
	}

	public static void addHudExtractNs(long ns) {
		if (frameStartNs != 0L && ns > 0L) hudExtractNs += ns;
	}

	public static void addSpreadNs(long ns) {
		if (frameStartNs != 0L && ns > 0L) spreadNs += ns;
	}

	public static void addTickNs(long ns) {
		if (frameStartNs != 0L && ns > 0L) {
			tickNs += ns;
		}
	}

	public static void addSoundNs(long ns) {
		if (frameStartNs != 0L && ns > 0L) {
			sndNs += ns;
			if (tickDepth > 0) {
				tickNestedNs += ns;
			}
		}
	}

	/** Inclusive wall time of {@code GameRenderer.extract()} (reported separately to avoid double-subtracting nested GPU calls). */
	public static void addExtractNs(long ns) {
		if (frameStartNs != 0L && ns > 0L) {
			extNs += ns;
		}
	}

	/** Inclusive wall time of terrain/meshlet GPU upload pacing. */
	public static void addUploadNs(long ns) {
		if (frameStartNs != 0L && ns > 0L) {
			uplNs += ns;
		}
	}

	/** Inclusive wall time of {@code GameRenderer.render()}. */
	public static void recordGlQueue(int depth, int limit, int applied, int target, int pending) {
		if (frameStartNs == 0L) return;
		glDepth = depth;
		glLimit = limit;
		glLatency = applied;
		glTarget = target;
		glPending = pending;
	}

	/** Subdivide world time without charging nested stages to the frame twice. */
	public static void beginWorld(long now) {
		if (frameStartNs == 0L) return;
		worldStart = stageStart = now;
		worldStage = "setup";
	}

	public static void worldStage(String next) {
		if (worldStart != 0L) worldStage(next, System.nanoTime());
	}

	static void worldStage(String next, long now) {
		if (worldStart == 0L) return;
		long elapsed = now - stageStart;
		if (elapsed > longestStageNs && (next != null || stageStart != worldStart)) {
			longestStageNs = elapsed;
			longestStage = worldStage;
		}
		stageStart = now;
		worldStage = next;
	}

	public static void endWorld(long now) {
		if (worldStart == 0L) return;
		worldStage(null, now);
		recordWorldRender(now - worldStart);
		worldStart = 0L;
	}

	public static void recordWorldRender(long ns) {
		if (frameStartNs != 0L && ns > 0L) worldNs += ns;
	}

	public static void recordRenderCycles(long cycles) {
		if (frameStartNs != 0L && cycles > 0L) renderCycles += cycles;
	}

	public static void recordGraphPass(String name, long ns) {
		if (frameStartNs != 0L && ns > longestPassNs) {
			longestPass = name;
			longestPassNs = ns;
		}
	}

	public static void addRenderNs(long ns) {
		if (frameStartNs != 0L && ns > 0L) {
			renNs += ns;
		}
	}

	/** Inclusive wall time of {@code GuiRenderer.render()}. */
	public static void addGuiNs(long ns) {
		if (frameStartNs != 0L && ns > 0L) {
			guiNs += ns;
		}
	}

	public static void addAcquireNs(long ns) {
		if (frameStartNs != 0L && ns > 0L) {
			acqNs += ns;
		}
	}

	public static void addPipelineCompileNs(long ns) {
		addPipelineCompileNs(ns, null);
	}

	public static void addPipelineCompileNs(long ns, String pipelineName) {
		if (frameStartNs != 0L && ns > 0L) {
			pipeNs += ns;
			pipeCount++;
			if (pipelineName != null && !pipelineName.isEmpty() && ns >= slowestPipeNs) {
				slowestPipeNs = ns;
				slowestPipeName = pipelineName;
			}
			if (tickDepth > 0) {
				tickNestedNs += ns;
			}
		}
	}

	public static void addBufferCreateNs(long ns) {
		addBufferCreateNs(ns, null);
	}

	public static void addBufferCreateNs(long ns, String label) {
		if (frameStartNs != 0L && ns > 0L) {
			bufNs += ns;
			bufCount++;
			if (label != null && !label.isEmpty() && ns >= slowestBufNs) {
				slowestBufNs = ns;
				slowestBufLabel = label;
			}
			if (tickDepth > 0) {
				tickNestedNs += ns;
			}
		}
	}

	/** Detail for the longest GL wait only. Its duration is already included in fenceNs. */
	public static void recordGlWait(long ns, long depth, boolean deferred, boolean dxgi, long probeNs) {
		if (frameStartNs == 0L || ns <= slowGlWaitNs) return;
		slowGlWaitNs = ns;
		slowGlDepth = depth;
		slowGlDeferred = deferred;
		slowGlDxgi = dxgi;
		slowGlProbeNs = probeNs;
	}

	public static void addFenceWaitNs(long ns) {
		if (frameStartNs != 0L && ns > 0L) {
			fenceNs += ns;
			fenceCount++;
			if (tickDepth > 0) {
				tickNestedNs += ns;
			}
		}
	}

	public static void addSubmitNs(long ns) {
		if (frameStartNs != 0L && ns > 0L) {
			submitNs += ns;
			submitCount++;
			if (tickDepth > 0) {
				tickNestedNs += ns;
			}
		}
	}

	public static void addCommitNs(long ns) {
		if (frameStartNs != 0L && ns > 0L) {
			commitNs += ns;
		}
	}

	/** Fast check at {@code renderFrame} end; skips Minecraft state lookups on normal {@code < 2 ms} frames. */
	public static boolean needsFrameCheck(long nowNs) {
		long thresh = thresholdNs;
		long start = frameStartNs;
		if (thresh <= 0L || start == 0L) {
			return false;
		}
		long dur = nowNs - start;
		return dur >= 2_000_000L || dur >= thresh;
	}

	/** Fast check at {@code renderFrame} end; avoids querying Vulkan/DXGI state on normal frames. */
	public static boolean isOutlierFrame(long nowNs) {
		long thresh = thresholdNs;
		long start = frameStartNs;
		return thresh > 0L && start != 0L && (nowNs - start) >= thresh;
	}

	/**
	 * Records a foreground gameplay frame that ended below the base outlier threshold into bounded
	 * {@code [2, 4) ms} / {@code [4, 8) ms} rolling counters and clears per-frame markers.
	 */
	public static void finishSubThresholdFrame(long nowNs, boolean foregroundGameplay) {
		long start = frameStartNs;
		if (foregroundGameplay && thresholdNs > 0L && start != 0L) {
			recordSubThresholdBucket(nowNs - start);
		}
		clearFrame();
	}

	private static void recordSubThresholdBucket(long durNs) {
		if (durNs >= 2_000_000L && durNs < 4_000_000L) {
			sub2To4MsCount++;
		} else if (durNs >= 4_000_000L && durNs < 8_000_000L) {
			sub4To8MsCount++;
		}
	}

	/** Clears the current frame marker when a frame ends below threshold or outside foreground gameplay. */
	public static void clearFrame() {
		frameStartNs = 0L;
		afterPrePollNs = 0L;
		pollStartCycles = 0L;
		tickDepth = 0;
		tickNestedNs = 0L;
	}

	/**
	 * Render-thread fast end-of-frame hook: returns in one branch on normal frames, querying the
	 * registered backend snapshotter ONLY when a foreground gameplay frame exceeds threshold.
	 */
	public static boolean finishFrame(long nowNs, boolean foregroundGameplay) {
		return finishFrame(nowNs, foregroundGameplay, 0L, 0L);
	}

	/**
	 * Variant that scales the outlier threshold for intentionally capped or VSync-paced frames so
	 * normal 60/120 FPS frames never log false-positive stalls while genuine overruns still do.
	 */
	public static boolean finishFrame(long nowNs, boolean foregroundGameplay, long expectedFramePeriodNs) {
		return finishFrame(nowNs, foregroundGameplay, expectedFramePeriodNs, 0L);
	}

	/**
	 * Full variant scaling the outlier floor by both intentional cap/VSync period and sustained
	 * moving-average frame time ({@code ewmaFrameNs}) so low-FPS uncapped systems never log
	 * normal frames repeatedly while high-FPS systems still catch every genuine {@code >= 8 ms} hitch.
	 */
	public static boolean finishFrame(long nowNs, boolean foregroundGameplay, long expectedFramePeriodNs, long ewmaFrameNs) {
		long thresh = effectiveThresholdNs(expectedFramePeriodNs, ewmaFrameNs);
		long start = frameStartNs;
		if (thresh <= 0L || start == 0L) {
			clearFrame();
			return false;
		}
		if (!foregroundGameplay || (nowNs - start) < thresh) {
			if (foregroundGameplay) {
				recordSubThresholdBucket(nowNs - start);
			}
			clearFrame();
			return false;
		}
		long[] snap = SNAPSHOT_BUF;
		snap[0] = snap[1] = snap[2] = snap[3] = snap[4] = snap[5] = -1L;
		BackendSnapshotter provider = snapshotter;
		if (provider != null) {
			try {
				provider.snapshot(snap);
			} catch (Throwable ignored) {
			}
		}
		return finishOutlierFrame(nowNs, true, thresh, snap[0], snap[1], snap[2], snap[3], snap[4], snap[5]);
	}

	private static long effectiveThresholdNs(long expectedFramePeriodNs, long ewmaFrameNs) {
		long base = thresholdNs;
		if (base <= 0L) {
			return 0L;
		}
		long floor = base;
		if (expectedFramePeriodNs > 0L) {
			// Normal capped/VSync frames intentionally last ~expectedFramePeriodNs; only flag genuine
			// overruns past 1.5x the target period + 2 ms.
			long capFloor = expectedFramePeriodNs + (expectedFramePeriodNs >>> 1) + 2_000_000L;
			if (capFloor > floor) {
				floor = capFloor;
			}
		}
		if (ewmaFrameNs > 0L) {
			// On lower-FPS uncapped rigs (<333 FPS), scale threshold to 2x average frame time + 2 ms
			// so genuine PvP hitches (e.g. 12 ms at 250 FPS) are still caught while normal 60 FPS
			// frames (16.7 ms -> 35.3 ms threshold) never log false positives.
			long adaptiveFloor = ewmaFrameNs * 2L + 2_000_000L;
			if (adaptiveFloor > floor) {
				floor = adaptiveFloor;
			}
		}
		return floor;
	}

	/**
	 * Finalizes an outlier foreground gameplay frame and emits a rate-limited attribution line.
	 * Pass {@code -1L} for unavailable backend counters.
	 */
	public static boolean finishOutlierFrame(
		long nowNs,
		boolean foregroundGameplay,
		long vkSubmitted,
		long vkCompleted,
		long dxRendered,
		long dxEnqueued,
		long dxPresented,
		long dxFence
	) {
		return finishOutlierFrame(nowNs, foregroundGameplay, thresholdNs,
			vkSubmitted, vkCompleted, dxRendered, dxEnqueued, dxPresented, dxFence);
	}

	private static boolean finishOutlierFrame(
		long nowNs,
		boolean foregroundGameplay,
		long effectiveThreshNs,
		long vkSubmitted,
		long vkCompleted,
		long dxRendered,
		long dxEnqueued,
		long dxPresented,
		long dxFence
	) {
		long start = frameStartNs;
		frameStartNs = 0L;
		afterPrePollNs = 0L;
		if (effectiveThreshNs <= 0L || !foregroundGameplay || start == 0L) {
			return false;
		}
		long totalNs = nowNs - start;
		if (totalNs < effectiveThreshNs) {
			return false;
		}
		if (lastRefillNs == 0L) {
			lastRefillNs = nowNs;
		} else {
			long elapsed = nowNs - lastRefillNs;
			if (elapsed >= TOKEN_REFILL_NS) {
				long added = elapsed / TOKEN_REFILL_NS;
				tokens = (int) Math.min(TOKEN_BURST, (long) tokens + added);
				lastRefillNs += added * TOKEN_REFILL_NS;
			}
		}
		if (tokens <= 0) {
			suppressedCount++;
			if (totalNs > suppressedMaxNs) {
				suppressedMaxNs = totalNs;
			}
			return false;
		}
		tokens--;
		long measured = preInNs + reflexNs + pollNs + pktNs + taskNs + tickNs + sndNs + acqNs + pipeNs + bufNs + fenceNs + submitNs + commitNs;
		long otherNs = Math.max(0L, totalNs - measured);
		StringBuilder sb = new StringBuilder(320);
		String pollSuffix;
		if (pollCycles > 0L && pollCount > 1) {
			pollSuffix = String.format(Locale.ROOT, "(%.1fMcyc,%dx)", pollCycles / 1e6, pollCount);
		} else if (pollCycles > 0L) {
			pollSuffix = String.format(Locale.ROOT, "(%.1fMcyc)", pollCycles / 1e6);
		} else if (pollCount > 1) {
			pollSuffix = "(" + pollCount + "x)";
		} else {
			pollSuffix = "";
		}
		String pktDetail = slowestPktName != null
			? String.format(Locale.ROOT, "(%s:%.2fms)", slowestPktName, slowestPktNs / 1e6)
			: "";
		if (slowestBundle.slowest != null) {
			// Inclusive breakdown only. Time outside child dispatch can include recorder hooks.
			pktDetail += String.format(Locale.ROOT, " bundle(children=%d/%.2fms chunks=%d/%.2fms max=%s/%.2fms)",
				slowestBundle.count, slowestBundle.childNs / 1e6, slowestBundle.chunks, slowestBundle.chunkNs / 1e6,
				slowestBundle.slowest.getSimpleName(), slowestBundle.maxNs / 1e6);
			if (slowestBundle.saves + slowestBundle.loads > 0) {
				pktDetail += String.format(Locale.ROOT, " bobby(save=%d/%.2fms load=%d/%.2fms)",
					slowestBundle.saves, slowestBundle.saveNs / 1e6, slowestBundle.loads, slowestBundle.loadNs / 1e6);
			}
			if (slowestBundle.peakSpawnType != null) {
				pktDetail += String.format(Locale.ROOT, " spawn(create=%.2fms add=%.2fms peak=%s/%.2fms)",
					slowestBundle.createNs / 1e6, slowestBundle.addNs / 1e6,
					slowestBundle.peakSpawnType.getSimpleName(), slowestBundle.peakSpawnNs / 1e6);
			}
		}
		String taskSegment = taskNs > 0L ? String.format(Locale.ROOT, " task=%.2fms", taskNs / 1e6) : "";
		String sndSegment = sndNs > 0L ? String.format(Locale.ROOT, " snd=%.2fms", sndNs / 1e6) : "";
		String pipeDetail = slowestPipeName != null ? pipeCount + ":" + slowestPipeName : Integer.toString(pipeCount);
		String bufDetail = slowestBufLabel != null ? bufCount + ":" + slowestBufLabel : Integer.toString(bufCount);
		sb.append(String.format(Locale.ROOT,
			"Frame stall %.2fms: preIn=%.2fms(%d) reflex=%.2fms poll=%.2fms%s pkt=%.2fms%s%s tick=%.2fms%s acq=%.2fms pipe=%.2fms(%s) buf=%.2fms(%s) fence=%.2fms(%d) submit=%.2fms(%d) commit=%.2fms other=%.2fms",
			totalNs / 1e6,
			preInNs / 1e6, preInReason,
			reflexNs / 1e6,
			pollNs / 1e6, pollSuffix,
			pktNs / 1e6, pktDetail,
			taskSegment,
			tickNs / 1e6,
			sndSegment,
			acqNs / 1e6,
			pipeNs / 1e6, pipeDetail,
			bufNs / 1e6, bufDetail,
			fenceNs / 1e6, fenceCount,
			submitNs / 1e6, submitCount,
			commitNs / 1e6,
			otherNs / 1e6));
		if (slowGlWaitNs > 0L) {
			sb.append(" glWait(").append(slowGlDeferred ? "deferred" : "other")
				.append(" depth=").append(slowGlDepth).append(" dxgi=").append(slowGlDxgi);
			if (slowGlProbeNs >= 0L) {
				long probe = slowGlProbeNs == 0L ? slowGlWaitNs : slowGlProbeNs;
				sb.append(String.format(Locale.ROOT, " probe=%.2fms block=%.2fms", probe / 1e6, (slowGlWaitNs - probe) / 1e6));
			}
			sb.append(')');
		}
		if (extNs > 0L || uplNs > 0L || renNs > 0L || guiNs > 0L) {
			sb.append(" [");
			boolean sep = false;
			if (extNs > 0L) { sb.append(String.format(Locale.ROOT, "ext=%.2fms", extNs / 1e6)); sep = true; }
			if (uplNs > 0L) { if (sep) sb.append(' '); sb.append(String.format(Locale.ROOT, "upl=%.2fms", uplNs / 1e6)); sep = true; }
			if (renNs > 0L) { if (sep) sb.append(' '); sb.append(String.format(Locale.ROOT, "ren=%.2fms", renNs / 1e6)); sep = true; }
			if (guiNs > 0L) { if (sep) sb.append(' '); sb.append(String.format(Locale.ROOT, "gui=%.2fms", guiNs / 1e6)); }
			sb.append(']');
		}
		if (renNs >= 2_000_000L && (worldNs != 0L || renderCycles != 0L || longestPass != null)) {
			sb.append(String.format(Locale.ROOT, " renderDet(world=%.2fms", worldNs / 1e6));
			if (renderCycles != 0L) sb.append(String.format(Locale.ROOT, " cpu=%.1fMcyc", renderCycles / 1e6));
			if (longestStage != null) {
				sb.append(String.format(Locale.ROOT, " stage=%s/%.2fms", longestStage, longestStageNs / 1e6));
			}
			if (longestPass != null) {
				sb.append(" pass=").append(longestPass, 0, Math.min(longestPass.length(), 64));
				sb.append(String.format(Locale.ROOT, "/%.2fms", longestPassNs / 1e6));
			}
			sb.append(')');
		}
		if (blockEntityExtractNs > 0L) sb.append(String.format(Locale.ROOT, " blockEntities=%.2fms", blockEntityExtractNs / 1e6));
		if (regionSnapshots > 0) sb.append(String.format(Locale.ROOT, " snapshots=%.2fms(%d)", regionSnapshotNs / 1e6, regionSnapshots));
		if (chunkUnloads > 0) sb.append(String.format(Locale.ROOT, " unload=%.2fms(%d)", chunkUnloadNs / 1e6, chunkUnloads));
		if ((frameBoundedAttempts > 0 || frameBoundedPolls > 0 || frameVanillaPolls > 0)
			&& (pollNs >= 1_000_000L || framePollBudgetExits > 0 || frameHandoffReason > BoundedPumpPolicy.HANDOFF_NONE)) {
			String boundedCount = frameBoundedAttempts > frameBoundedPolls
				? frameBoundedPolls + "(" + frameBoundedAttempts + "att)"
				: Integer.toString(frameBoundedPolls);
			sb.append(String.format(Locale.ROOT,
				" pollDet(b=%s/%.2fms v=%d/%.2fms pk=%.2fms dp=%.2fms ex=%d)",
				boundedCount, frameBoundedPollNs / 1e6,
				frameVanillaPolls, frameVanillaPollNs / 1e6,
				framePollMaxPeekNs / 1e6, framePollMaxDispatchNs / 1e6,
				framePollBudgetExits));
			if (vanillaPath != null) sb.append(" glfw=").append(vanillaPath);
			if (frameBoundedAttempts > 0) {
				sb.append(" msgs=").append(framePollMessages);
				if (framePollSlowMessage >= 0) sb.append(" slowMsg=0x").append(Integer.toHexString(framePollSlowMessage));
			}
		}
		if (frameHandoffReason > BoundedPumpPolicy.HANDOFF_NONE) {
			sb.append(" handoff=").append(BoundedPumpPolicy.handoffReasonName(frameHandoffReason));
		}
		if (tickNs >= 1_000_000L && tickCycles > 0L) sb.append(String.format(Locale.ROOT, " tickInclusive=%.1fMcyc", tickCycles / 1e6));
		if (extNs >= 1_000_000L) sb.append(String.format(Locale.ROOT, " hudExtract=%.2fms", hudExtractNs / 1e6));
		if (spreadNs >= 100_000L) sb.append(String.format(Locale.ROOT, " spread=%.2fms", spreadNs / 1e6));
		if (workerStallPhase != null) {
			sb.append(String.format(Locale.ROOT, " wStall=%s(%.2fms,#%d)", workerStallPhase, workerStallNs / 1e6, workerStallSeq));
			if (pairedSignals > 0) sb.append(" vkPairsTotal=").append(pairedSignals);
			if (slowPresent != null) sb.append(String.format(Locale.ROOT,
				" present(first=%.2fms flush=%.2fms retries=%d maxCall=%.2fms total=%.2fms)",
				slowPresent.firstNs() / 1e6, slowPresent.flushNs() / 1e6, slowPresent.retries(),
				slowPresent.longestCallNs() / 1e6, slowPresent.totalNs() / 1e6));
			if (glLimit > 0) sb.append(" queue=").append(glDepth).append('/').append(glLimit)
				.append(" latency=").append(glLatency).append('/').append(glTarget)
				.append(" pendingGlAfter=").append(glPending);
		}
		if (sub2To4MsCount > 0L || sub4To8MsCount > 0L) {
			sb.append(" sub(2-4ms=").append(sub2To4MsCount).append(",4-8ms=").append(sub4To8MsCount).append(')');
			sub2To4MsCount = 0L;
			sub4To8MsCount = 0L;
		}
		if (vkSubmitted >= 0L) {
			long behind = vkCompleted >= 0L ? Math.max(0L, vkSubmitted - vkCompleted) : -1L;
			sb.append(" | vkSub=").append(vkSubmitted)
				.append(" vkDone=").append(vkCompleted)
				.append("(behind=").append(behind).append(')');
		}
		if (dxRendered >= 0L) {
			sb.append(" dx=").append(dxRendered)
				.append('/').append(dxEnqueued)
				.append('/').append(dxPresented)
				.append('/').append(dxFence);
		}
		if (suppressedCount > 0) {
			sb.append(String.format(Locale.ROOT, " [+%d suppressed, max=%.2fms]", suppressedCount, suppressedMaxNs / 1e6));
			suppressedCount = 0;
			suppressedMaxNs = 0L;
		}
		sink.log(sb.toString());
		return true;
	}

	/** Package-private test seams. */
	static void configureForTest(long testThresholdNs, Sink testSink) {
		thresholdNs = testThresholdNs;
		inputDiagEnabled = false;
		sink = testSink != null ? testSink : LOGGER::info;
		pollCyclesOwnedByMixin = false;
		frameForegroundGameplay = false;
		tokens = TOKEN_BURST;
		lastRefillNs = 0L;
		suppressedCount = 0;
		suppressedMaxNs = 0L;
		sub2To4MsCount = 0L;
		sub4To8MsCount = 0L;
		resetInputDiagCounters();
		clearFrame();
	}

	static void configureInputDiagForTest(boolean enabled, Sink testSink) {
		inputDiagEnabled = enabled;
		if (testSink != null) {
			sink = testSink;
		}
		frameForegroundGameplay = false;
		resetInputDiagCounters();
	}

	static void restoreDefaultsForTest() {
		configureForTest(DEFAULT_THRESHOLD_NS, LOGGER::info);
		inputDiagEnabled = DEFAULT_INPUT_DIAG;
	}
}
