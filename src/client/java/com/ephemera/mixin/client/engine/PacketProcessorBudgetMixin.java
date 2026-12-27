package com.ephemera.mixin.client.engine;

import com.ephemera.core.pacing.FramePacketBudget;
import com.ephemera.render.pacing.FrameStallDiagnostics;
import com.ephemera.render.pacing.PacketBudgetClassifier;
import com.ephemera.render.pacing.PacketProcessorBudgetAccess;
import java.util.Queue;
import java.util.function.BooleanSupplier;
import net.minecraft.network.PacketProcessor;
import net.minecraft.network.protocol.BundlePacket;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Adds a frame-budgeted FIFO drain method to {@link PacketProcessor} for client {@code runTick}
 * callers while leaving vanilla {@link PacketProcessor#processQueuedPackets()} completely
 * untouched for the integrated/dedicated server thread and all non-gameplay callers.
 *
 * <p>Uses the remappable {@link PacketProcessorEntryAccess} mixin instead of reflective Mojang
 * names so budgeting remains active in intermediary-remapped production jars (e.g. 1.21.11) and
 * degrades cleanly to vanilla drain if the companion mixin did not apply.
 *
 * <p>After the deadline, yield at chunk boundaries. On a simulation tick finish the contiguous
 * gameplay batch. Between ticks, also yield before spawning another entity and limit the tail
 * of lightweight packets. No packet can bypass a deferred entry.
 */
@Mixin(PacketProcessor.class)
abstract class PacketProcessorBudgetMixin implements PacketProcessorBudgetAccess {
	@Shadow @Final private Queue<?> packetsToBeHandled;
	@Shadow private boolean closed;
	@Shadow public abstract void processQueuedPackets();

	@Unique
	private static int ephemera$classifyPacket(Object entry, boolean tick) {
		if (!(entry instanceof PacketProcessorEntryAccess access)) {
			return PacketBudgetClassifier.PKT_HEAVY;
		}
		return PacketBudgetClassifier.classify(access.ephemera$packet(), tick);
	}

	@Override
	public boolean ephemera$hasQueuedPackets() {
		return !this.closed && !this.packetsToBeHandled.isEmpty();
	}

	@Unique
	private static void ephemera$handleTracked(PacketProcessorEntryAccess access) {
		var packet = access.ephemera$packet();
		boolean bundle = packet instanceof BundlePacket<?>;
		if (bundle) FrameStallDiagnostics.beginBundle();
		try {
			long startNs = System.nanoTime();
			access.ephemera$handle();
			long elapsed = System.nanoTime() - startNs;
			if (packet instanceof ClientboundForgetLevelChunkPacket) {
				FrameStallDiagnostics.addChunkUnloadNs(elapsed);
			}
			if (elapsed >= 2_000_000L) FrameStallDiagnostics.recordSlowPacket(elapsed, packet);
		} finally {
			if (bundle) FrameStallDiagnostics.endBundle();
		}
	}

	@Unique
	private void ephemera$drainUnboundedTracked(boolean trackSlowPkt) {
		if (!trackSlowPkt) {
			this.processQueuedPackets();
			return;
		}
		if (this.closed) {
			return;
		}
		while (!this.packetsToBeHandled.isEmpty()) {
			Object peeked = this.packetsToBeHandled.peek();
			if (peeked == null) {
				return;
			}
			if (!(peeked instanceof PacketProcessorEntryAccess)) {
				this.processQueuedPackets();
				return;
			}
			Object entry = this.packetsToBeHandled.poll();
			if (entry == null) {
				return;
			}
			ephemera$handleTracked((PacketProcessorEntryAccess) entry);
		}
	}

	@Override
	public boolean ephemera$processQueuedPacketsBudgeted(long deadlineNs, long hardDeadlineNs, BooleanSupplier keepBudgeting, boolean tick) {
		boolean trackSlowPkt = FrameStallDiagnostics.isEnabled();
		if (deadlineNs == Long.MAX_VALUE) {
			this.ephemera$drainUnboundedTracked(trackSlowPkt);
			return false;
		}
		if (this.closed || this.packetsToBeHandled.isEmpty()) {
			return false;
		}
		int gameplayTailPackets = 0;
		while (!this.closed) {
			Object peeked = this.packetsToBeHandled.peek();
			if (peeked == null) {
				return false;
			}
			// Guard before polling: if the companion accessor mixin did not apply or a foreign
			// entry was queued, fall back to vanilla processQueuedPackets() without dropping it.
			if (!(peeked instanceof PacketProcessorEntryAccess)) {
				this.processQueuedPackets();
				return false;
			}
			Object entry = this.packetsToBeHandled.poll();
			if (entry == null) {
				return false;
			}
			PacketProcessorEntryAccess access = (PacketProcessorEntryAccess) entry;
			if (trackSlowPkt) {
				ephemera$handleTracked(access);
			} else {
				access.ephemera$handle();
			}
			if (this.closed || this.packetsToBeHandled.isEmpty()) {
				return false;
			}
			// If a packet handler disconnected, opened a loading/pause screen, or started a reload,
			// switch to unbounded drain immediately so teardown/loading never stalls.
			if (!keepBudgeting.getAsBoolean()) {
				this.ephemera$drainUnboundedTracked(trackSlowPkt);
				return false;
			}
			// Enforce the shared deadline using a fresh timestamp after packet handling and callback checks;
			// quiet frames with 0 or 1 packet never reach this check.
			long nowNs = System.nanoTime();
			if (nowNs >= deadlineNs) {
				Object next = this.packetsToBeHandled.peek();
				if (next == null) {
					return false;
				}
				int kind = ephemera$classifyPacket(next, tick);
				if (kind != PacketBudgetClassifier.PKT_EXEMPT
					&& FramePacketBudget.shouldYieldAtDeadline(
						kind == PacketBudgetClassifier.PKT_HEAVY, gameplayTailPackets, nowNs, deadlineNs, hardDeadlineNs, tick)) {
					return !this.closed && !this.packetsToBeHandled.isEmpty();
				}
				gameplayTailPackets++;
			}
		}
		return false;
	}
}
