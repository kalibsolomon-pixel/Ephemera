package com.ephemera.core.platform;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Allocation-free mouse polling-rate observer and stall-verified high-polling-rate warning policy.
 *
 * <p>Measures mouse report frequency in 100 ms continuous-motion windows (using four 25 ms
 * sub-buckets so brief flicks neither under-report nor falsely inflate low-rate mice). Never warns
 * on polling rate alone: a one-time, non-intrusive session warning is armed only after two separate
 * bursts of actual {@code >= 3 ms} render-thread input-poll stalls coincide with confirmed
 * {@code >= 2,500 Hz} polling, and is delivered only once the player opens a menu or leaves
 * grabbed gameplay.
 */
public final class PollingRateMonitor {
	public enum Source {
		NONE,
		BUFFERED_RAW,
		VANILLA_RAW
	}

	public static final long DEFAULT_COOLDOWN_NS = 2_000_000_000L;
	public static final long DEFAULT_WINDOW_NS = 100_000_000L;
	public static final long DEFAULT_MIN_WINDOW_NS = 80_000_000L;
	public static final long DEFAULT_MAX_WINDOW_NS = 500_000_000L;
	public static final int DEFAULT_MIN_PACKETS_PER_WINDOW = 40;
	public static final int DEFAULT_HIGH_RATE_THRESHOLD_HZ = 2_500;
	public static final long DEFAULT_HIGH_RATE_TTL_NS = 2_000_000_000L;
	public static final long DEFAULT_QUALIFYING_POLL_NS = 3_000_000L;
	public static final long DEFAULT_BURST_WINDOW_NS = 20_000_000_000L;
	public static final int DEFAULT_STALLS_PER_BURST = 3;
	public static final long DEFAULT_DISTINCT_INTERVAL_NS = 250_000_000L;
	public static final int DEFAULT_MIN_DISTINCT_INTERVALS = 2;
	public static final long DEFAULT_MIN_BURST_GAP_NS = 5_000_000_000L;
	public static final long DEFAULT_TWO_BURSTS_WINDOW_NS = 600_000_000_000L;

	private static final int MAX_RECENT_WINDOWS = 3;
	private static final int STALL_RING_SIZE = 16;

	private final long cooldownNs;
	private final long windowNs;
	private final long minWindowNs;
	private final long maxWindowNs;
	private final int minPacketsPerWindow;
	private final int highRateThresholdHz;
	private final long highRateTtlNs;
	private final long qualifyingPollNs;
	private final long burstWindowNs;
	private final int stallsPerBurst;
	private final long distinctIntervalNs;
	private final int minDistinctIntervals;
	private final long minBurstGapNs;
	private final long twoBurstsWindowNs;

	/** Lock-free cross-thread counter written by the off-thread Win32 raw mouse worker. */
	private final AtomicInteger pendingBufferedPackets = new AtomicInteger();

	// Render-thread state (readable safely via volatile summaries for UI/diagnostics).
	private volatile Source activeSource = Source.NONE;
	private volatile int displayedHz;
	private volatile int rawObservedHz;

	private boolean gameplayEligible;
	private long cooldownUntilNs;
	private long lastFrameNs;

	// Current 100 ms measurement window split into 4 x 25 ms sub-buckets.
	private long windowStartNs;
	private long bucket1StartNs;
	private long bucket3StartNs;
	private int b0;
	private int b1;
	private int b2;
	private int b3;
	private long maxFrameGapNs;

	// Rolling median of the last 3 valid continuous-motion windows.
	private final int[] recentHz = new int[MAX_RECENT_WINDOWS];
	private int recentHzCount;
	private int recentHzWriteIdx;

	// High-rate confirmation (requires >= 2 recent high-rate windows within TTL).
	private int recentHighWindows;
	private long lastHighWindowNs;
	private long highRateConfirmedUntilNs;

	// Stall-verified burst detection state.
	private final long[] stallRing = new long[STALL_RING_SIZE];
	private int stallRingCount;
	private int stallRingHead;
	private long firstBurstNs;
	private long suppressStallsUntilNs;
	private boolean pendingWarning;
	private int pendingWarningHz;
	private boolean sessionWarned;

	public PollingRateMonitor() {
		this(
			DEFAULT_COOLDOWN_NS,
			DEFAULT_WINDOW_NS,
			DEFAULT_MIN_WINDOW_NS,
			DEFAULT_MAX_WINDOW_NS,
			DEFAULT_MIN_PACKETS_PER_WINDOW,
			DEFAULT_HIGH_RATE_THRESHOLD_HZ,
			DEFAULT_HIGH_RATE_TTL_NS,
			DEFAULT_QUALIFYING_POLL_NS,
			DEFAULT_BURST_WINDOW_NS,
			DEFAULT_STALLS_PER_BURST,
			DEFAULT_DISTINCT_INTERVAL_NS,
			DEFAULT_MIN_DISTINCT_INTERVALS,
			DEFAULT_MIN_BURST_GAP_NS,
			DEFAULT_TWO_BURSTS_WINDOW_NS
		);
	}

	public PollingRateMonitor(
		long cooldownNs,
		long windowNs,
		long minWindowNs,
		long maxWindowNs,
		int minPacketsPerWindow,
		int highRateThresholdHz,
		long highRateTtlNs,
		long qualifyingPollNs,
		long burstWindowNs,
		int stallsPerBurst,
		long distinctIntervalNs,
		int minDistinctIntervals,
		long minBurstGapNs,
		long twoBurstsWindowNs
	) {
		this.cooldownNs = cooldownNs;
		this.windowNs = windowNs;
		this.minWindowNs = minWindowNs;
		this.maxWindowNs = maxWindowNs;
		this.minPacketsPerWindow = minPacketsPerWindow;
		this.highRateThresholdHz = highRateThresholdHz;
		this.highRateTtlNs = highRateTtlNs;
		this.qualifyingPollNs = qualifyingPollNs;
		this.burstWindowNs = burstWindowNs;
		this.stallsPerBurst = stallsPerBurst;
		this.distinctIntervalNs = distinctIntervalNs;
		this.minDistinctIntervals = minDistinctIntervals;
		this.minBurstGapNs = minBurstGapNs;
		this.twoBurstsWindowNs = twoBurstsWindowNs;
	}

	/** Called from the off-thread Win32 raw mouse worker on every parsed mouse batch. */
	public void recordBufferedPackets(int packetCount) {
		if (packetCount > 0) {
			pendingBufferedPackets.addAndGet(packetCount);
		}
	}

	/** Called on the render thread when vanilla raw mouse input delivers a nonzero cursor move. */
	public void recordVanillaRawMove(long nowNs) {
		if (activeSource == Source.VANILLA_RAW && gameplayEligible && nowNs >= cooldownUntilNs) {
			accumulatePackets(1, nowNs);
		}
	}

	/**
	 * Render-thread per-frame context update. Drains buffered packet counts, maintains grab/focus
	 * and mode-switch cooldowns, and finalizes 100 ms continuous-motion windows.
	 */
	public void onFrameContext(
		boolean foregroundGameplay,
		boolean grabbed,
		boolean bufferedActive,
		boolean vanillaRawInput,
		long nowNs
	) {
		int bufferedDrain = pendingBufferedPackets.getAndSet(0);
		boolean eligible = foregroundGameplay && grabbed;
		Source nextSource = !eligible
			? Source.NONE
			: (bufferedActive ? Source.BUFFERED_RAW : (vanillaRawInput ? Source.VANILLA_RAW : Source.NONE));

		if (nextSource != activeSource || eligible != gameplayEligible) {
			activeSource = nextSource;
			gameplayEligible = eligible;
			resetWindowAndConfirmation(nowNs);
			lastFrameNs = nowNs;
			return;
		}

		if (lastFrameNs != 0L && nowNs > lastFrameNs) {
			long dt = nowNs - lastFrameNs;
			if (dt > maxFrameGapNs) {
				maxFrameGapNs = dt;
			}
		}
		lastFrameNs = nowNs;

		if (!eligible || nextSource == Source.NONE || nowNs < cooldownUntilNs) {
			resetCurrentWindow();
			return;
		}

		if (nextSource == Source.BUFFERED_RAW && bufferedDrain > 0) {
			accumulatePackets(bufferedDrain, nowNs);
		} else if (windowStartNs != 0L && (nowNs - windowStartNs) >= windowNs) {
			closeWindow(nowNs);
		}
	}

	/** Explicit cooldown trigger on world join/unload, server transfer, or settings change. */
	public void onLifecycleTransition(long nowNs) {
		pendingBufferedPackets.set(0);
		resetWindowAndConfirmation(nowNs);
		lastFrameNs = nowNs;
	}

	/**
	 * Records an actual executed OS input poll duration on the render thread.
	 * Only polls {@code >= 3 ms} during confirmed high-rate active gameplay count toward bursts.
	 */
	public void onPollCompleted(long pollDurationNs, long nowNs, boolean warningEnabled) {
		if (!warningEnabled || sessionWarned || pendingWarning) {
			return;
		}
		if (pollDurationNs < qualifyingPollNs) {
			return;
		}
		if (!gameplayEligible || activeSource == Source.NONE || nowNs < cooldownUntilNs) {
			return;
		}
		if (nowNs > highRateConfirmedUntilNs || rawObservedHz < highRateThresholdHz) {
			return;
		}
		if (nowNs < suppressStallsUntilNs) {
			return;
		}

		// Record qualifying stall into fixed-size ring.
		if (stallRingCount < STALL_RING_SIZE) {
			stallRing[(stallRingHead + stallRingCount) % STALL_RING_SIZE] = nowNs;
			stallRingCount++;
		} else {
			stallRing[stallRingHead] = nowNs;
			stallRingHead = (stallRingHead + 1) % STALL_RING_SIZE;
		}

		long windowCutoff = nowNs - burstWindowNs;
		int inWindow = 0;
		int distinctIntervals = 0;
		long lastIntervalAnchor = Long.MIN_VALUE;
		for (int i = 0; i < stallRingCount; i++) {
			long ts = stallRing[(stallRingHead + i) % STALL_RING_SIZE];
			if (ts < windowCutoff) {
				continue;
			}
			inWindow++;
			if (lastIntervalAnchor == Long.MIN_VALUE || (ts - lastIntervalAnchor) >= distinctIntervalNs) {
				distinctIntervals++;
				lastIntervalAnchor = ts;
			}
		}

		if (inWindow >= stallsPerBurst && distinctIntervals >= minDistinctIntervals) {
			// Completed one verified stall burst.
			stallRingCount = 0;
			stallRingHead = 0;
			suppressStallsUntilNs = nowNs + minBurstGapNs;
			if (firstBurstNs != 0L && (nowNs - firstBurstNs) <= twoBurstsWindowNs) {
				pendingWarning = true;
				int hz = displayedHz;
				pendingWarningHz = hz > 0 ? hz : roundForDisplay(rawObservedHz);
				firstBurstNs = 0L;
			} else {
				firstBurstNs = nowNs;
			}
		}
	}

	/**
	 * Consumes a pending high-polling-rate warning ONLY when it is safe to show a toast
	 * (menu/screen open or cursor ungrabbed — never mid-combat).
	 *
	 * @return the rounded observed Hz to display in the toast, or {@code 0} if no toast should be shown.
	 */
	public int consumePendingWarningIfSafe(boolean safeToShowToast, boolean warningEnabled) {
		if (!safeToShowToast || !warningEnabled || !pendingWarning || sessionWarned) {
			return 0;
		}
		pendingWarning = false;
		sessionWarned = true;
		return pendingWarningHz > 0 ? pendingWarningHz : Math.max(highRateThresholdHz, displayedHz);
	}

	/** Rounded last trustworthy mouse report rate in Hz for Settings UI, or {@code 0} if not yet measured. */
	public int displayedHz() {
		return displayedHz;
	}

	/** Unrounded median observed mouse report rate in Hz, or {@code 0} if not yet measured. */
	public int rawObservedHz() {
		return rawObservedHz;
	}

	public Source activeSource() {
		return activeSource;
	}

	public boolean isWarningPending() {
		return pendingWarning;
	}

	public boolean hasWarnedThisSession() {
		return sessionWarned;
	}

	private void accumulatePackets(int count, long nowNs) {
		if (windowStartNs == 0L) {
			windowStartNs = nowNs;
			bucket1StartNs = 0L;
			bucket3StartNs = 0L;
			b0 = b1 = b2 = b3 = 0;
			maxFrameGapNs = 0L;
		}
		long elapsed = nowNs - windowStartNs;
		if (elapsed >= windowNs) {
			closeWindow(nowNs);
			windowStartNs = nowNs;
			bucket1StartNs = 0L;
			bucket3StartNs = 0L;
			b0 = b1 = b2 = b3 = 0;
			maxFrameGapNs = 0L;
			elapsed = 0L;
		}
		long quarter = windowNs >>> 2;
		if (elapsed < quarter) {
			b0 += count;
		} else if (elapsed < (quarter << 1)) {
			if (bucket1StartNs == 0L) bucket1StartNs = nowNs;
			b1 += count;
		} else if (elapsed < quarter * 3L) {
			if (bucket1StartNs == 0L) bucket1StartNs = nowNs;
			b2 += count;
		} else {
			if (bucket3StartNs == 0L) bucket3StartNs = nowNs;
			b3 += count;
		}
	}

	private void closeWindow(long nowNs) {
		long elapsed = nowNs - windowStartNs;
		int total = b0 + b1 + b2 + b3;
		int c0 = b0;
		int c1 = b1;
		int c2 = b2;
		int c3 = b3;
		long gap = maxFrameGapNs;
		long t1 = bucket1StartNs;
		long t3 = bucket3StartNs;
		resetCurrentWindow();

		if (elapsed < minWindowNs || elapsed > maxWindowNs || total < minPacketsPerWindow) {
			return;
		}
		// Require motion across all 4 quarters so brief micro-flicks do not under-report,
		// and use the unclipped interior 50 ms span when frame timing was smooth (<= 8 ms max gap),
		// falling back to full-window average if a frame stall occurred during the window.
		if (c0 <= 0 || c1 <= 0 || c2 <= 0 || c3 <= 0) {
			return;
		}
		int windowHz;
		long interiorSpan = (t1 > 0L && t3 > t1) ? (t3 - t1) : 0L;
		long minInterior = (windowNs * 35L) / 100L;
		long maxInterior = (windowNs * 70L) / 100L;
		if (gap <= 8_000_000L && interiorSpan >= minInterior && interiorSpan <= maxInterior) {
			windowHz = (int) Math.min(32_000L, Math.round((c1 + c2) * 1_000_000_000.0 / interiorSpan));
		} else {
			windowHz = (int) Math.min(32_000L, Math.round(total * 1_000_000_000.0 / elapsed));
		}

		recentHz[recentHzWriteIdx] = windowHz;
		recentHzWriteIdx = (recentHzWriteIdx + 1) % MAX_RECENT_WINDOWS;
		if (recentHzCount < MAX_RECENT_WINDOWS) {
			recentHzCount++;
		}
		int smoothed = medianRecentHz();
		rawObservedHz = smoothed;
		displayedHz = roundForDisplay(smoothed);

		if (windowHz >= highRateThresholdHz) {
			if (lastHighWindowNs != 0L && (nowNs - lastHighWindowNs) <= highRateTtlNs) {
				recentHighWindows = Math.min(4, recentHighWindows + 1);
			} else {
				recentHighWindows = 1;
			}
			lastHighWindowNs = nowNs;
			if (recentHighWindows >= 2) {
				highRateConfirmedUntilNs = nowNs + highRateTtlNs;
			}
		} else {
			recentHighWindows = 0;
			highRateConfirmedUntilNs = 0L;
		}
	}

	private int medianRecentHz() {
		if (recentHzCount == 1) {
			return recentHz[0];
		}
		if (recentHzCount == 2) {
			return (recentHz[0] + recentHz[1]) >>> 1;
		}
		int a = recentHz[0];
		int b = recentHz[1];
		int c = recentHz[2];
		if (a > b) { int t = a; a = b; b = t; }
		if (b > c) { int t = b; b = c; c = t; }
		if (a > b) { b = a; }
		return b;
	}

	private void resetWindowAndConfirmation(long nowNs) {
		resetCurrentWindow();
		cooldownUntilNs = nowNs + cooldownNs;
		recentHighWindows = 0;
		lastHighWindowNs = 0L;
		highRateConfirmedUntilNs = 0L;
	}

	private void resetCurrentWindow() {
		windowStartNs = 0L;
		bucket1StartNs = 0L;
		bucket3StartNs = 0L;
		b0 = b1 = b2 = b3 = 0;
		maxFrameGapNs = 0L;
	}

	public static int roundForDisplay(int hz) {
		if (hz <= 0) {
			return 0;
		}
		if (hz >= 1000) {
			return ((hz + 50) / 100) * 100;
		}
		return Math.max(50, ((hz + 25) / 50) * 50);
	}
}
