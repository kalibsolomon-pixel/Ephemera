package com.ephemera.mixin.client.engine;

import com.ephemera.render.pacing.PacketProcessorBudgetAccess;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Queue;
import java.util.function.BooleanSupplier;
import net.minecraft.network.PacketProcessor;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Adds a frame-budgeted FIFO drain method to {@link PacketProcessor} for client {@code runTick}
 * callers while leaving vanilla {@link PacketProcessor#processQueuedPackets()} completely
 * untouched for the integrated/dedicated server thread and all non-gameplay callers.
 */
@Mixin(PacketProcessor.class)
abstract class PacketProcessorBudgetMixin implements PacketProcessorBudgetAccess {
	@Shadow @Final private Queue<?> packetsToBeHandled;
	@Shadow private boolean closed;
	@Shadow public abstract void processQueuedPackets();

	@Unique
	private static final MethodHandle EPHEMERA$HANDLE = ephemera$resolveHandle();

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

	@Override
	public boolean ephemera$hasQueuedPackets() {
		return !this.closed && !this.packetsToBeHandled.isEmpty();
	}

	@Override
	public boolean ephemera$processQueuedPacketsBudgeted(long deadlineNs, BooleanSupplier keepBudgeting) {
		MethodHandle handle = EPHEMERA$HANDLE;
		if (handle == null || deadlineNs == Long.MAX_VALUE) {
			this.processQueuedPackets();
			return false;
		}
		if (this.closed || this.packetsToBeHandled.isEmpty()) {
			return false;
		}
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
			if (System.nanoTime() >= deadlineNs) {
				return !this.closed && !this.packetsToBeHandled.isEmpty();
			}
		}
		return false;
	}
}
