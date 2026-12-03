package com.ephemera.render.pacing;

import com.mojang.blaze3d.systems.RenderSystem;

/**
 * Carries the exact Netty receive {@code System.nanoTime()} from {@code PacketProcessor$ListenerAndPacket}
 * construction into packet handlers executing on the render thread (zero allocations, zero locks).
 */
public final class PacketArrivalClock {
	private static long activeArrivalNs;

	private PacketArrivalClock() {}

	public static long enter(long arrivalNs) {
		if (!RenderSystem.isOnRenderThread()) {
			return 0L;
		}
		long prev = activeArrivalNs;
		activeArrivalNs = arrivalNs;
		return prev;
	}

	public static void exit(long prev) {
		if (RenderSystem.isOnRenderThread()) {
			activeArrivalNs = prev;
		}
	}

	public static long currentArrivalNs() {
		if (RenderSystem.isOnRenderThread()) {
			long ts = activeArrivalNs;
			if (ts != 0L) {
				return ts;
			}
		}
		return System.nanoTime();
	}
}
