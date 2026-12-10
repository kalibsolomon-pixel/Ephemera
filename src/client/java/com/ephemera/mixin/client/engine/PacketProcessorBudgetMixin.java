package com.ephemera.mixin.client.engine;

import com.ephemera.core.pacing.FramePacketBudget;
import com.ephemera.render.pacing.PacketProcessorBudgetAccess;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Queue;
import java.util.function.BooleanSupplier;
import net.minecraft.network.PacketProcessor;
import net.minecraft.network.protocol.Packet;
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
 * <p>When the base frame deadline elapses mid-queue, yields immediately before heavy chunk/light
 * packets (preserving chunk-flight smoothing and strict FIFO order) while allowing a bounded tail
 * of lightweight gameplay/combat/entity packets to finish atomically on the same frame so
 * multiplayer entity motion and combat updates do not visibly split across high-FPS frames.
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
	private static boolean ephemera$isHeavyChunkPacket(Object entry) {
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
		return packet instanceof ClientboundLevelChunkWithLightPacket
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
	public boolean ephemera$processQueuedPacketsBudgeted(long deadlineNs, BooleanSupplier keepBudgeting) {
		MethodHandle handle = EPHEMERA$HANDLE;
		if (handle == null || deadlineNs == Long.MAX_VALUE) {
			this.processQueuedPackets();
			return false;
		}
		if (this.closed || this.packetsToBeHandled.isEmpty()) {
			return false;
		}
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
			if (nowNs >= deadlineNs) {
				Object next = this.packetsToBeHandled.peek();
				if (next == null) {
					return false;
				}
				boolean heavy = ephemera$isHeavyChunkPacket(next);
				if (FramePacketBudget.shouldYieldAtDeadline(heavy, gameplayTailPackets, nowNs, deadlineNs)) {
					return !this.closed && !this.packetsToBeHandled.isEmpty();
				}
				gameplayTailPackets++;
			}
		}
		return false;
	}
}
