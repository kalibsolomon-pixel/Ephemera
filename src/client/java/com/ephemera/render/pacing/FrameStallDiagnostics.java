package com.ephemera.render.pacing;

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
	private static volatile Sink sink = LOGGER::info;
	private static volatile BackendSnapshotter snapshotter;
	private static final long[] SNAPSHOT_BUF = new long[6];

	private static long frameStartNs;
	private static long afterPrePollNs;
	private static long preInNs;
	private static int preInReason;
	private static long reflexNs;
	private static long pollNs;
	private static long pktNs;
	private static long tickNs;
	private static long acqNs;
	private static long pipeNs;
	private static int pipeCount;
	private static long bufNs;
	private static int bufCount;
	private static long fenceNs;
	private static int fenceCount;
	private static long submitNs;
	private static int submitCount;
	private static long commitNs;

	private static int tokens = TOKEN_BURST;
	private static long lastRefillNs;
	private static int suppressedCount;
	private static long suppressedMaxNs;

	private FrameStallDiagnostics() {}

	public static boolean isEnabled() {
		return thresholdNs > 0L;
	}

	public static void setBackendSnapshotter(BackendSnapshotter provider) {
		snapshotter = provider;
	}

	/** Called at {@code Minecraft.run()} loop head immediately before pre-input waits and {@code pollEvents()}. */
	public static void beginFrame(long nowNs) {
		if (thresholdNs <= 0L) {
			frameStartNs = 0L;
			return;
		}
		frameStartNs = nowNs;
		afterPrePollNs = 0L;
		preInNs = 0L;
		preInReason = 0;
		reflexNs = 0L;
		pollNs = 0L;
		pktNs = 0L;
		tickNs = 0L;
		acqNs = 0L;
		pipeNs = 0L;
		pipeCount = 0;
		bufNs = 0L;
		bufCount = 0;
		fenceNs = 0L;
		fenceCount = 0;
		submitNs = 0L;
		submitCount = 0;
		commitNs = 0L;
	}

	/** Marks exit from {@code onBeforeInputPoll} immediately before {@code RenderSystem.pollEvents()}. */
	public static void markBeforePollEvents(long nowNs) {
		if (frameStartNs != 0L) {
			afterPrePollNs = nowNs;
		}
	}

	/** Marks entry into {@code Minecraft.runTick} immediately after {@code RenderSystem.pollEvents()}. */
	public static void markAfterPollEvents(long nowNs) {
		long start = afterPrePollNs;
		if (start != 0L && nowNs > start) {
			pollNs += nowNs - start;
		}
		afterPrePollNs = 0L;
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

	public static void addPacketNs(long ns) {
		if (frameStartNs != 0L && ns > 0L) {
			pktNs += ns;
		}
	}

	public static void addTickNs(long ns) {
		if (frameStartNs != 0L && ns > 0L) {
			tickNs += ns;
		}
	}

	public static void addAcquireNs(long ns) {
		if (frameStartNs != 0L && ns > 0L) {
			acqNs += ns;
		}
	}

	public static void addPipelineCompileNs(long ns) {
		if (frameStartNs != 0L && ns > 0L) {
			pipeNs += ns;
			pipeCount++;
		}
	}

	public static void addBufferCreateNs(long ns) {
		if (frameStartNs != 0L && ns > 0L) {
			bufNs += ns;
			bufCount++;
		}
	}

	public static void addFenceWaitNs(long ns) {
		if (frameStartNs != 0L && ns > 0L) {
			fenceNs += ns;
			fenceCount++;
		}
	}

	public static void addSubmitNs(long ns) {
		if (frameStartNs != 0L && ns > 0L) {
			submitNs += ns;
			submitCount++;
		}
	}

	public static void addCommitNs(long ns) {
		if (frameStartNs != 0L && ns > 0L) {
			commitNs += ns;
		}
	}

	/** Fast check at {@code renderFrame} end; avoids querying Vulkan/DXGI state on normal frames. */
	public static boolean isOutlierFrame(long nowNs) {
		long thresh = thresholdNs;
		long start = frameStartNs;
		return thresh > 0L && start != 0L && (nowNs - start) >= thresh;
	}

	/** Clears the current frame marker when a frame ends below threshold or outside foreground gameplay. */
	public static void clearFrame() {
		frameStartNs = 0L;
		afterPrePollNs = 0L;
	}

	/**
	 * Render-thread fast end-of-frame hook: returns in one branch on normal frames, querying the
	 * registered backend snapshotter ONLY when a foreground gameplay frame exceeds threshold.
	 */
	public static boolean finishFrame(long nowNs, boolean foregroundGameplay) {
		return finishFrame(nowNs, foregroundGameplay, 0L);
	}

	/**
	 * Variant that scales the outlier threshold for intentionally capped or VSync-paced frames so
	 * normal 60/120 FPS frames never log false-positive stalls while genuine overruns still do.
	 */
	public static boolean finishFrame(long nowNs, boolean foregroundGameplay, long expectedFramePeriodNs) {
		long thresh = effectiveThresholdNs(expectedFramePeriodNs);
		long start = frameStartNs;
		if (thresh <= 0L || start == 0L) {
			frameStartNs = 0L;
			afterPrePollNs = 0L;
			return false;
		}
		if (!foregroundGameplay || (nowNs - start) < thresh) {
			frameStartNs = 0L;
			afterPrePollNs = 0L;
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

	private static long effectiveThresholdNs(long expectedFramePeriodNs) {
		long base = thresholdNs;
		if (base <= 0L || expectedFramePeriodNs <= 0L) {
			return base;
		}
		// Normal capped/VSync frames intentionally last ~expectedFramePeriodNs; only flag genuine
		// overruns past 1.5x the target period + 2 ms (at least base threshold).
		long capFloor = expectedFramePeriodNs + (expectedFramePeriodNs >>> 1) + 2_000_000L;
		return Math.max(base, capFloor);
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
		long measured = preInNs + reflexNs + pollNs + pktNs + tickNs + acqNs + pipeNs + bufNs + fenceNs + submitNs + commitNs;
		long otherNs = Math.max(0L, totalNs - measured);
		StringBuilder sb = new StringBuilder(224);
		sb.append(String.format(Locale.ROOT,
			"Frame stall %.2fms: preIn=%.2fms(%d) reflex=%.2fms poll=%.2fms pkt=%.2fms tick=%.2fms acq=%.2fms pipe=%.2fms(%d) buf=%.2fms(%d) fence=%.2fms(%d) submit=%.2fms(%d) commit=%.2fms other=%.2fms",
			totalNs / 1e6,
			preInNs / 1e6, preInReason,
			reflexNs / 1e6,
			pollNs / 1e6,
			pktNs / 1e6,
			tickNs / 1e6,
			acqNs / 1e6,
			pipeNs / 1e6, pipeCount,
			bufNs / 1e6, bufCount,
			fenceNs / 1e6, fenceCount,
			submitNs / 1e6, submitCount,
			commitNs / 1e6,
			otherNs / 1e6));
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
		sink = testSink != null ? testSink : LOGGER::info;
		tokens = TOKEN_BURST;
		lastRefillNs = 0L;
		suppressedCount = 0;
		suppressedMaxNs = 0L;
		clearFrame();
	}

	static void restoreDefaultsForTest() {
		configureForTest(DEFAULT_THRESHOLD_NS, LOGGER::info);
	}
}
