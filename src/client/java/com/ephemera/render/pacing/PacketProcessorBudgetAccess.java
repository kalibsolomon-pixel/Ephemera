package com.ephemera.render.pacing;

import java.util.function.BooleanSupplier;

/** Duck interface on {@code net.minecraft.network.PacketProcessor} for frame-budgeted client draining. */
public interface PacketProcessorBudgetAccess {
	boolean ephemera$hasQueuedPackets();

	/**
	 * Drains queued packets in strict FIFO order while {@code System.nanoTime() < deadlineNs}
	 * (or unbounded if {@code deadlineNs == Long.MAX_VALUE}), always processing at least one
	 * packet when non-empty. If {@code keepBudgeting} flips {@code false} mid-drain (e.g.,
	 * disconnect, pause, reload, or loading screen), switches to unbounded drain immediately.
	 *
	 * @return {@code true} if packets remain queued after the deadline expired
	 */
	boolean ephemera$processQueuedPacketsBudgeted(long deadlineNs, BooleanSupplier keepBudgeting, boolean tick);
}
