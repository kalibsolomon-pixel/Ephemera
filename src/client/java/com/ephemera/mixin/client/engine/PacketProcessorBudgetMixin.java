package com.ephemera.mixin.client.engine;

import com.ephemera.core.pacing.FramePacketBudget;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.ephemera.render.pacing.PacketProcessorBudgetAccess;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Queue;
import java.util.function.BooleanSupplier;
import net.minecraft.network.PacketProcessor;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundChunksBiomesPacket;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Adds a frame-budgeted FIFO drain method to {@link PacketProcessor} for client {@code runTick}
 * callers while leaving vanilla {@link PacketProcessor#processQueuedPackets()} completely
 * untouched for the integrated/dedicated server thread and all non-gameplay callers.
 *
 * <p>Near the deadline, reserve time for expensive packets and yield at chunk boundaries. On a simulation tick finish the contiguous
 * gameplay batch. Between ticks, also yield before spawning another entity and limit the tail
 * of lightweight packets. No packet can bypass a deferred entry.
 */
@Mixin(PacketProcessor.class)
abstract class PacketProcessorBudgetMixin implements PacketProcessorBudgetAccess {
	@Shadow @Final private Queue<?> packetsToBeHandled;
	@Shadow private boolean closed;
	@Shadow public abstract void processQueuedPackets();

	@Unique
	private static final MethodHandle EPHEMERA$HANDLE = ephemera$resolveHandle();
	@Unique
	private static final MethodHandle EPHEMERA$PACKET = ephemera$resolvePacketGetter();

	@Unique
	private static MethodHandle ephemera$resolveHandle() {
		try {
			Class<?> entryClass = Class.forName("net.minecraft.network.PacketProcessor$ListenerAndPacket");
			MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(entryClass, MethodHandles.lookup());
			MethodHandle mh = lookup.findVirtual(entryClass, "handle", MethodType.methodType(void.class));
			return mh.asType(MethodType.methodType(void.class, Object.class));
		} catch (Throwable t) {
			return null;
		}
	}

	@Unique
	private static MethodHandle ephemera$resolvePacketGetter() {
		try {
			Class<?> entryClass = Class.forName("net.minecraft.network.PacketProcessor$ListenerAndPacket");
			MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(entryClass, MethodHandles.lookup());
			MethodHandle mh = lookup.findVirtual(entryClass, "packet", MethodType.methodType(Packet.class));
			return mh.asType(MethodType.methodType(Object.class, Object.class));
		} catch (Throwable t) {
			return null;
		}
	}

	@Unique
	private static boolean ephemera$isHeavyPacket(Object entry, boolean tick) {
		MethodHandle getter = EPHEMERA$PACKET;
		if (getter == null || entry == null) {
			return true;
		}
		Object packet;
		try {
			packet = getter.invokeExact(entry);
		} catch (Throwable t) {
			return true;
		}
		// Spawn waves are expensive, but retain vanilla entity ordering on simulation ticks.
		return (!tick && packet instanceof ClientboundAddEntityPacket)
			|| packet instanceof ClientboundLevelChunkWithLightPacket
			|| packet instanceof ClientboundLightUpdatePacket
			|| packet instanceof ClientboundForgetLevelChunkPacket
			|| packet instanceof ClientboundChunksBiomesPacket
			|| packet instanceof ClientboundSectionBlocksUpdatePacket;
	}

	@Override
	public boolean ephemera$hasQueuedPackets() {
		return !this.closed && !this.packetsToBeHandled.isEmpty();
	}

	@Override
	public boolean ephemera$processQueuedPacketsBudgeted(long startNs, long deadlineNs, BooleanSupplier keepBudgeting, boolean tick) {
		MethodHandle handle = EPHEMERA$HANDLE;
		if (handle == null || deadlineNs == Long.MAX_VALUE) {
			this.processQueuedPackets();
			return false;
		}
		if (this.closed || this.packetsToBeHandled.isEmpty()) {
			return false;
		}
		FramePacketBudget budget = EphemeraPacerRuntime.packetBudget();
		long previousNs = startNs;
		int gameplayTailPackets = 0;
		while (!this.closed) {
			Object entry = this.packetsToBeHandled.poll();
			if (entry == null) {
				return false;
			}
			try {
				handle.invokeExact(entry);
			} catch (RuntimeException | Error e) {
				throw e;
			} catch (Throwable t) {
				throw new RuntimeException(t);
			}
			if (this.closed || this.packetsToBeHandled.isEmpty()) {
				return false;
			}
			// If a packet handler disconnected, opened a loading/pause screen, or started a reload,
			// switch to vanilla unbounded drain immediately so teardown/loading never stalls.
			if (!keepBudgeting.getAsBoolean()) {
				this.processQueuedPackets();
				return false;
			}
			// Enforce the shared deadline (which includes packet #1's cost) before polling packet #2;
			// quiet frames with 0 or 1 packet never read System.nanoTime() here.
			long nowNs = System.nanoTime();
			// A run of tiny movement packets says nothing about the next chunk update.
			if (ephemera$isHeavyPacket(entry, tick)) {
				budget.observeHeavyPacketCost(nowNs - previousNs, nowNs);
			}
			previousNs = nowNs;
			long reserveNs = budget.heavyReserveNs(deadlineNs - startNs, nowNs);
			if (nowNs >= deadlineNs - reserveNs) {
				Object next = this.packetsToBeHandled.peek();
				if (next == null) {
					return false;
				}
				boolean heavy = ephemera$isHeavyPacket(next, tick);
				if (FramePacketBudget.shouldDeferNext(heavy, gameplayTailPackets, nowNs, deadlineNs, tick, reserveNs)) {
					return !this.closed && !this.packetsToBeHandled.isEmpty();
				}
				if (nowNs >= deadlineNs) gameplayTailPackets++;
			}
		}
		return false;
	}
}
