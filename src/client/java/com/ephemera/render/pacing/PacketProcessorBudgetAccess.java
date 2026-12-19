package com.ephemera.render.pacing;

import java.util.function.BooleanSupplier;

/** Duck interface on {@code net.minecraft.network.PacketProcessor} for frame-budgeted client draining. */
public interface PacketProcessorBudgetAccess {
	boolean ephemera$hasQueuedPackets();

	/**
	 * Drains queued packets in strict FIFO order using the measured cost since {@code startNs}
	 * to decide whether another heavy packet will fit before {@code deadlineNs}
	 * (or unbounded if {@code deadlineNs == Long.MAX_VALUE}), always processing at least one
	 * packet when non-empty. If {@code keepBudgeting} flips {@code false} mid-drain (e.g.,
	 * disconnect, pause, reload, or loading screen), switches to unbounded drain immediately.
	 *
	 * @return {@code true} if packets remain queued after the deadline expired
	 */
	boolean ephemera$processQueuedPacketsBudgeted(long startNs, long deadlineNs, BooleanSupplier keepBudgeting, boolean tick);
}
