package com.ephemera.core.pacing;

/**
 * Pure-Java wall-clock frame budget policy for client packet and task draining inside
 * {@code Minecraft.runTick}.
 *
 * <p>Spreads bursty server chunk/light packets and client task bursts across adjacent render frames
 * while preserving strict FIFO order and escalating by wall-clock backlog age ({@code backlogSinceNs})
 * to an unbounded catch-up drain once backlog age reaches {@link #BACKLOG_DRAIN_AGE_NS} (40 ms,
 * evaluated per frame), keeping ping/pong transactions, teleportation acks, and chunk-batch rate
 * estimators responsive.
 */
public final class FramePacketBudget {
	public static final long UNCAPPED_BASE_BUDGET_NS = 2_500_000L;  // 2.50 ms: lets normal 20 Hz ticks finish in 1 frame, slices multi-ms storms
	public static final long CAPPED_MIN_BUDGET_NS = 400_000L;       // 0.40 ms
	public static final long CAPPED_MAX_BUDGET_NS = 1_500_000L;     // 1.50 ms

	public static final long BACKLOG_STEP1_AGE_NS = 15_000_000L;    // 15 ms -> 2x
	public static final long BACKLOG_STEP2_AGE_NS = 30_000_000L;    // 30 ms -> 4x
	public static final long BACKLOG_DRAIN_AGE_NS = 40_000_000L;    // 40 ms -> unbounded catch-up drain

	private long backlogSinceNs;
	private long deferredFrames;
	private long escalationDrains;

	public void reset() {
		backlogSinceNs = 0L;
		deferredFrames = 0L;
		escalationDrains = 0L;
	}

	/** Clears backlog tracking when pacing is bypassed (loading screen, pause, disconnect, or empty queues). */
	public void clearBacklog() {
		backlogSinceNs = 0L;
	}

	/** Records an unbounded escalation catch-up drain and clears the active backlog timer. */
	public void recordEscalationDrain() {
		backlogSinceNs = 0L;
		escalationDrains++;
	}

	/**
	 * Computes the current frame's packet+task drain budget in nanoseconds, or {@link Long#MAX_VALUE}
	 * when the oldest deferred item has reached {@link #BACKLOG_DRAIN_AGE_NS}.
	 *
	 * @param cappedTargetFps  active FPS cap (&gt; 0 when capped, 0 when uncapped)
	 * @param cappedHeadroomNs estimated remaining headroom before next present deadline (&gt;= 0)
	 * @param nowNs            monotonic timestamp
	 */
	public long computeBudgetNs(int cappedTargetFps, long cappedHeadroomNs, long nowNs) {
		long ageNs = backlogAgeNs(nowNs);
		if (ageNs >= BACKLOG_DRAIN_AGE_NS) {
			return Long.MAX_VALUE;
		}
		long base;
		if (cappedTargetFps > 0) {
			long scaled = Math.max(0L, cappedHeadroomNs) * 45L / 100L;
			base = Math.max(CAPPED_MIN_BUDGET_NS, Math.min(CAPPED_MAX_BUDGET_NS, scaled));
		} else {
			base = UNCAPPED_BASE_BUDGET_NS;
		}
		if (ageNs >= BACKLOG_STEP2_AGE_NS) {
			return base * 4L;
		}
		if (ageNs >= BACKLOG_STEP1_AGE_NS) {
			return base * 2L;
		}
		return base;
	}

	/**
	 * Records the outcome of a budgeted drain attempt.
	 *
	 * @param hasRemaining true if packets/tasks remained queued when the budget stopped the drain
	 * @param nowNs        monotonic timestamp
	 */
	public void observeDrainResult(boolean hasRemaining, long nowNs) {
		if (!hasRemaining) {
			backlogSinceNs = 0L;
			return;
		}
		deferredFrames++;
		if (backlogSinceNs == 0L) {
			backlogSinceNs = nowNs;
		}
	}

	public long backlogAgeNs(long nowNs) {
		if (backlogSinceNs == 0L) {
			return 0L;
		}
		long age = nowNs - backlogSinceNs;
		return age > 0L ? age : 0L;
	}

	public long deferredFrames() {
		return deferredFrames;
	}

	public long escalationDrains() {
		return escalationDrains;
	}
}
