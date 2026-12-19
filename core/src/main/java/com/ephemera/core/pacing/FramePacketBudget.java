package com.ephemera.core.pacing;

import java.util.Queue;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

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

	/**
	 * Extra tail budget granted after {@code deadlineNs} so lightweight gameplay/combat/entity
	 * packets from the same server tick finish atomically instead of splitting mid-burst across
	 * adjacent high-FPS render frames. Heavy chunk/light packets still yield immediately at
	 * {@code deadlineNs}, preserving chunk-flight smoothness and strict FIFO order.
	 */
	public static final long GAMEPLAY_TAIL_EXTRA_NS = 1_500_000L;
	public static final int MAX_GAMEPLAY_TAIL_PACKETS = 64;

	/** Only split a single simulation tick's queue when there are many render frames per tick. */
	public static boolean sliceTickBurst(FrameBudgetPacer frame, int ticksDue) {
		if (ticksDue != 1 || frame.owner() != FrameBudgetPacer.PacerOwner.EPHEMERA) return false;
		int cap = frame.effectiveTargetFps();
		double ms = frame.meanFrameMs();
		// Require measured headroom too. A high configured cap doesn't guarantee a fast client.
		return ms > 0 && (cap == 0 ? ms <= 4.0 : cap >= 120 && ms <= 1000.0 / 120);
	}

	public static boolean shouldYieldAtDeadline(boolean heavy, int tail, long nowNs, long deadlineNs, boolean tick) {
		// The tick must see the entire contiguous batch of movement/combat updates.
		if (tick && !heavy) return false;
		return shouldYieldAtDeadline(heavy, tail, nowNs, deadlineNs);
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

	// A prediction may stop a heavy entry early, never split a movement batch. Stop
	// reserving as the backlog ages so the hard catch-up deadline remains a last resort.
	private static final long COST_LIFETIME_NS = 100_000_000L;
	private long heavyCostNs;
	private long lastHeavyNs;

	public void observeHeavyPacketCost(long elapsedNs, long nowNs) {
		if (elapsedNs <= 0) return;
		long sample = Math.min(elapsedNs, CAPPED_MAX_BUDGET_NS);
		heavyCostNs = heavyCostNs == 0 || nowNs - lastHeavyNs >= COST_LIFETIME_NS
			? sample : (heavyCostNs * 3 + sample) / 4;
		lastHeavyNs = nowNs;
	}

	/** A predicted overrun can only defer heavy work. Never take time from combat updates. */
	public static boolean shouldDeferNext(boolean heavy, int tail, long nowNs, long deadlineNs,
										  boolean tick, long reserveNs) {
		return heavy ? nowNs >= deadlineNs - reserveNs : shouldYieldAtDeadline(false, tail, nowNs, deadlineNs, tick);
	}

	public long heavyReserveNs(long sliceNs, long nowNs) {
		if (heavyCostNs == 0 || nowNs - lastHeavyNs >= COST_LIFETIME_NS) return 0;
		long age = backlogAgeNs(nowNs);
		if (age >= BACKLOG_STEP1_AGE_NS) return 0;
		return Math.min(heavyCostNs, sliceNs / 2) * (BACKLOG_STEP1_AGE_NS - age) / BACKLOG_STEP1_AGE_NS;
	}

	private long backlogSinceNs;
	private long deferredFrames;
	private long escalationDrains;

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
		clearBacklog();
		heavyCostNs = lastHeavyNs = 0L;
		deferredFrames = 0L;
		escalationDrains = 0L;
	}

	/** Clears backlog tracking when pacing is bypassed (loading screen, pause, disconnect, or empty queues). */
	public void clearBacklog() {
		backlogSinceNs = 0L;
	}

	/** Records an unbounded escalation catch-up drain and clears the active backlog timer. */
	public void recordEscalationDrain() {
		clearBacklog();
		escalationDrains++;
	}

	/** Bound heavy uncapped bursts to half a typical frame, with the same minimum slice
	 * as capped play. Keep the full allowance during warmup and on slower machines. */
	public long computeBudgetNs(FrameBudgetPacer frame, long nowNs) {
		int fps = frame.effectiveTargetFps();
		if (fps > 0) {
			return computeBudgetNs(fps, frame.remainingCappedPeriodHeadroomNs(nowNs), nowNs);
		}
		double meanMs = frame.meanFrameMs();
		long slice = meanMs > 0.0
			? Math.clamp(Math.round(meanMs * 500_000.0), CAPPED_MIN_BUDGET_NS, UNCAPPED_BASE_BUDGET_NS)
			: UNCAPPED_BASE_BUDGET_NS;
		return scaleForBacklog(slice, nowNs);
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
		// Ramp up between the old 2x and 4x steps. Preserve the normal slice for
		// short bursts and the 40 ms failsafe for acknowledgements behind chunk data.
		if (ageNs >= BACKLOG_STEP2_AGE_NS) return base * 4L;
		if (ageNs >= BACKLOG_STEP1_AGE_NS) {
			return 2 * base + 2 * base * (ageNs - BACKLOG_STEP1_AGE_NS)
				/ (BACKLOG_STEP2_AGE_NS - BACKLOG_STEP1_AGE_NS);
		}
		long start = 5_000_000L;
		return ageNs <= start ? base : base + base * (ageNs - start) / (BACKLOG_STEP1_AGE_NS - start);
	}

	/**
	 * Records the outcome of a budgeted drain attempt.
	 *
	 * @param hasRemaining true if packets/tasks remained queued when the budget stopped the drain
	 * @param nowNs        monotonic timestamp
	 */
	public void observeDrainResult(boolean hasRemaining, long nowNs) {
		if (!hasRemaining) {
			clearBacklog();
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
