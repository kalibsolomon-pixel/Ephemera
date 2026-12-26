package com.ephemera.core.pacing;

import java.util.Queue;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * Pure-Java wall-clock frame budget policy for client packet and task draining inside
 * {@code Minecraft.runTick}.
 *
 * <p>Spreads bursty server chunk/light packets and client task bursts across adjacent render frames
 * while preserving strict FIFO order, clamping every budgeted slice to {@link #MAX_BUDGETED_SLICE_NS}
 * (6 ms) through {@link #BACKLOG_CATCHUP_AGE_NS} (40 ms), and escalating to an unbounded catch-up
 * drain only once continuous backlog age reaches {@link #BACKLOG_DRAIN_AGE_NS} (120 ms), keeping
 * ping/pong transactions, teleportation acks, and chunk-batch rate estimators responsive.
 */
public final class FramePacketBudget {
	public static final long UNCAPPED_BASE_BUDGET_NS = 2_500_000L;  // 2.50 ms: lets normal 20 Hz ticks finish in 1 frame, slices multi-ms storms
	public static final long CAPPED_MIN_BUDGET_NS = 400_000L;       // 0.40 ms
	public static final long CAPPED_MAX_BUDGET_NS = 1_500_000L;     // 1.50 ms
	/** Dedicated minimum tick-frame slice for uncapped play so mixed chunk+combat tick batches finish without delaying PvP movement. */
	public static final long TICK_BURST_BUDGET_NS = 4_000_000L;     // 4.00 ms

	public static final long BACKLOG_STEP1_AGE_NS = 15_000_000L;    // 15 ms -> 2x (clamped to 6 ms)
	public static final long BACKLOG_STEP2_AGE_NS = 30_000_000L;    // 30 ms -> 4x (clamped to 6 ms)
	/** Bounded catch-up slice at 40 ms prevents sustained streaming from triggering sudden unbounded spikes. */
	public static final long BACKLOG_CATCHUP_AGE_NS = 40_000_000L;  // 40 ms -> bounded 6 ms catch-up
	public static final long BACKLOG_CATCHUP_BUDGET_NS = 6_000_000L;
	/** Hard upper bound for every budgeted slice below {@link #BACKLOG_DRAIN_AGE_NS}. */
	public static final long MAX_BUDGETED_SLICE_NS = 6_000_000L;
	/** Hard anti-starvation safety valve if queue remains continuously non-empty for 120 ms. */
	public static final long BACKLOG_DRAIN_AGE_NS = 120_000_000L;   // 120 ms -> unbounded catch-up drain

	/**
	 * Extra tail budget granted after {@code deadlineNs} so lightweight gameplay/combat/entity
	 * packets from the same server tick finish atomically instead of splitting mid-burst across
	 * adjacent high-FPS render frames. Heavy chunk/light packets still yield immediately at
	 * {@code deadlineNs}, preserving chunk-flight smoothness and strict FIFO order.
	 */
	public static final long GAMEPLAY_TAIL_EXTRA_NS = 1_500_000L;
	public static final int MAX_GAMEPLAY_TAIL_PACKETS = 64;
	/** Bounded gameplay tail cap on simulation tick frames (4 ms base + 2 ms tail = 6 ms cumulative ceiling). */
	public static final long TICK_GAMEPLAY_TAIL_EXTRA_NS = 2_000_000L;
	public static final int MAX_TICK_GAMEPLAY_TAIL_PACKETS = 1024;

	/** Only split a single simulation tick's queue when uncapped with many render frames per tick (capped play wakes early for ticks via Stage 1). */
	public static boolean sliceTickBurst(FrameBudgetPacer frame, int ticksDue) {
		return sliceTickBurst(frame, ticksDue, false);
	}

	/**
	 * Keeps slicing single-tick uncapped bursts while an active backlog is draining so consecutive
	 * 6 ms catch-up frames cannot push {@code meanFrameMs()} past 4 ms and disable slicing before
	 * {@link #BACKLOG_DRAIN_AGE_NS}.
	 */
	public static boolean sliceTickBurst(FrameBudgetPacer frame, int ticksDue, boolean hasBacklog) {
		return ticksDue == 1 && frame.owner() == FrameBudgetPacer.PacerOwner.EPHEMERA
			&& frame.effectiveTargetFps() == 0
			&& (hasBacklog || (frame.meanFrameMs() > 0 && frame.meanFrameMs() <= 4.0));
	}

	public static boolean shouldYieldAtDeadline(boolean heavy, int tail, long nowNs, long deadlineNs, boolean tick) {
		long maxTail = tick ? TICK_GAMEPLAY_TAIL_EXTRA_NS : GAMEPLAY_TAIL_EXTRA_NS;
		long hardDeadlineNs = deadlineNs <= Long.MAX_VALUE - maxTail ? deadlineNs + maxTail : Long.MAX_VALUE;
		return shouldYieldAtDeadline(heavy, tail, nowNs, deadlineNs, hardDeadlineNs, tick);
	}

	/**
	 * Decides whether a budgeted packet drain should yield once {@code deadlineNs} has elapsed,
	 * enforcing a single cumulative {@code hardDeadlineNs} ceiling (typically {@code startNs + 6 ms})
	 * so escalated slices plus gameplay tails never combine into an 8-10 ms spike.
	 */
	public static boolean shouldYieldAtDeadline(
		boolean heavy,
		int tail,
		long nowNs,
		long deadlineNs,
		long hardDeadlineNs,
		boolean tick
	) {
		if (nowNs < deadlineNs) {
			return false;
		}
		if (heavy) {
			return true;
		}
		if (nowNs >= hardDeadlineNs) {
			return true;
		}
		if (tick) {
			// Let the tick see normal contiguous combat/movement bursts while bounding cumulative drain.
			return tail >= MAX_TICK_GAMEPLAY_TAIL_PACKETS
				|| (nowNs - deadlineNs) >= TICK_GAMEPLAY_TAIL_EXTRA_NS;
		}
		return tail >= MAX_GAMEPLAY_TAIL_PACKETS
			|| (nowNs - deadlineNs) >= GAMEPLAY_TAIL_EXTRA_NS;
	}

	/**
	 * Decides whether the packet drainer should yield before processing the next queued packet
	 * once the base frame deadline has elapsed.
	 *
	 * @param nextIsHeavyChunkPacket true if the next queued packet is a heavy chunk/light/section
	 *                               update (or unknown)
	 * @param gameplayTailPackets    number of lightweight gameplay packets already drained past
	 *                               {@code deadlineNs} on this frame
	 * @param nowNs                  current monotonic timestamp
	 * @param deadlineNs             base frame packet deadline
	 * @return {@code true} to defer the next packet (and everything after it, preserving FIFO)
	 */
	public static boolean shouldYieldAtDeadline(boolean nextIsHeavyChunkPacket, int gameplayTailPackets,
												long nowNs, long deadlineNs) {
		if (nowNs < deadlineNs) {
			return false;
		}
		if (nextIsHeavyChunkPacket) {
			return true;
		}
		return gameplayTailPackets >= MAX_GAMEPLAY_TAIL_PACKETS
			|| (nowNs - deadlineNs) >= GAMEPLAY_TAIL_EXTRA_NS;
	}

	private long backlogSinceNs;
	private long deferredFrames;
	private long tickDeferredFrames;
	private long escalationDrains;
	private long maxDrainNs;

	/**
	 * Drain at least one poll for forward progress and vanilla's delayed-crash check.
	 * A deadline of {@link Long#MAX_VALUE} means no packets started the timer this frame.
	 * Return true if vanilla should finish draining without a budget.
	 */
	public boolean drainTasks(FrameBudgetPacer frame, long deadline, Queue<?> pending,
							  BooleanSupplier poll, BooleanSupplier keepBudgeting) {
		return drainTasks(frame, deadline, pending, poll, keepBudgeting, System::nanoTime);
	}

	boolean drainTasks(FrameBudgetPacer frame, long deadline, Queue<?> pending,
					   BooleanSupplier poll, BooleanSupplier keepBudgeting, LongSupplier clock) {
		// Charge the first task to the slice, but avoid reading the clock on idle frames.
		if (deadline == Long.MAX_VALUE && !pending.isEmpty()) {
			long now = clock.getAsLong();
			long budget = computeBudgetNs(frame, now);
			if (budget == Long.MAX_VALUE) {
				recordEscalationDrain();
				return true;
			}
			deadline = now + budget;
		}
		while (poll.getAsBoolean()) {
			if (!keepBudgeting.getAsBoolean()) {
				clearBacklog();
				return true;
			}
			long now = clock.getAsLong();
			// A task arriving after the empty check has no start time. Defer any more work.
			if (deadline == Long.MAX_VALUE || now >= deadline) {
				observeDrainResult(!pending.isEmpty(), now);
				return false;
			}
		}
		clearBacklog();
		return false;
	}

	public void reset() {
		backlogSinceNs = 0L;
		deferredFrames = 0L;
		tickDeferredFrames = 0L;
		escalationDrains = 0L;
		maxDrainNs = 0L;
	}

	/** Records observed packet-drain wall time for pacing diagnostics. */
	public void observeDrainDuration(long elapsedNs) {
		if (elapsedNs > maxDrainNs) {
			maxDrainNs = elapsedNs;
		}
	}

	/** Records when a simulation tick frame still had packets left after its tick budget. */
	public void observeTickDeferred() {
		tickDeferredFrames++;
	}

	/**
	 * Budget for simulation tick frames: grants at least {@link #TICK_BURST_BUDGET_NS} so combat
	 * and movement behind a chunk finish in the same tick, while strictly clamping every budgeted
	 * slice below {@link #BACKLOG_DRAIN_AGE_NS} to {@link #MAX_BUDGETED_SLICE_NS} (6 ms).
	 */
	public long computeTickBudgetNs(FrameBudgetPacer frame, long nowNs) {
		long normal = computeBudgetNs(frame, nowNs);
		if (normal == Long.MAX_VALUE) {
			return Long.MAX_VALUE;
		}
		return Math.min(MAX_BUDGETED_SLICE_NS, Math.max(normal, scaleForBacklog(TICK_BURST_BUDGET_NS, nowNs)));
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

	/** Bound heavy uncapped bursts to half a typical frame, with the same minimum slice
	 * as capped play. Keep the full allowance during warmup and on slower machines. */
	public long computeBudgetNs(FrameBudgetPacer frame, long nowNs) {
		int fps = frame.effectiveTargetFps();
		if (fps > 0) {
			long slice = computeBudgetNs(fps, frame.remainingCappedPeriodHeadroomNs(nowNs), nowNs);
			if (!frame.sharingOptionalWork() || slice == Long.MAX_VALUE) return slice;
			return Math.min(slice, scaleForBacklog(Math.max(1L, frame.remainingOptionalNs()), nowNs));
		}
		double meanMs = frame.meanFrameMs();
		long slice = meanMs > 0.0
			? Math.clamp(Math.round(meanMs * 500_000.0), CAPPED_MIN_BUDGET_NS, UNCAPPED_BASE_BUDGET_NS)
			: UNCAPPED_BASE_BUDGET_NS;
		return scaleForBacklog(Math.min(slice, Math.max(1L, frame.remainingOptionalNs())), nowNs);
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
		long base;
		if (cappedTargetFps > 0) {
			long scaled = Math.max(0L, cappedHeadroomNs) * 45L / 100L;
			base = Math.max(CAPPED_MIN_BUDGET_NS, Math.min(CAPPED_MAX_BUDGET_NS, scaled));
		} else {
			base = UNCAPPED_BASE_BUDGET_NS;
		}
		return scaleForBacklog(base, nowNs);
	}

	private long scaleForBacklog(long base, long nowNs) {
		long ageNs = backlogAgeNs(nowNs);
		if (ageNs >= BACKLOG_DRAIN_AGE_NS) {
			return Long.MAX_VALUE;
		}
		long clampedBase = Math.min(MAX_BUDGETED_SLICE_NS, base);
		if (ageNs >= BACKLOG_CATCHUP_AGE_NS) {
			return Math.min(MAX_BUDGETED_SLICE_NS, Math.max(clampedBase * 4L, BACKLOG_CATCHUP_BUDGET_NS));
		}
		if (ageNs >= BACKLOG_STEP2_AGE_NS) {
			return Math.min(MAX_BUDGETED_SLICE_NS, clampedBase * 4L);
		}
		if (ageNs >= BACKLOG_STEP1_AGE_NS) {
			return Math.min(MAX_BUDGETED_SLICE_NS, clampedBase * 2L);
		}
		return clampedBase;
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

	public boolean hasBacklog() {
		return backlogSinceNs != 0L;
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

	public long tickDeferredFrames() {
		return tickDeferredFrames;
	}

	public long escalationDrains() {
		return escalationDrains;
	}

	public long maxDrainNs() {
		return maxDrainNs;
	}
}
