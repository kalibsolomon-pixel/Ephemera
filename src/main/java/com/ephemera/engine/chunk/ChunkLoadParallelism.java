package com.ephemera.engine.chunk;

import net.fabricmc.api.EnvType;
import net.fabricmc.loader.api.FabricLoader;

/**
 * Minecraft works on the four nearest chunks around a player that are not ready, on every machine.
 * Each of them waits for its neighbours, for the disk and for the server thread, so with more than a
 * few processors most of them have nothing to do while a world fills in after a join or a teleport.
 *
 * <p>Crossing a chunk border only asks for a row of chunks far away. Those keep Minecraft's limit:
 * nobody waits for them, and loading them in bursts costs frame time.
 */
public final class ChunkLoadParallelism {
	private static final int MAX = 32;
	private static final int WAITING_PER_CHUNK = 16;
	private static final long HEAP_PER_CHUNK = 128L << 20;
	private static final int PROCESSORS = processors(Runtime.getRuntime().availableProcessors(), Runtime.getRuntime().maxMemory());

	private ChunkLoadParallelism() {}

	public interface Backlog {
		int ephemera$backlog();
	}

	/** A dedicated server keeps its limit: there it also decides how players share the server. */
	public static int limit(int vanilla, int waiting) {
		if (FabricLoader.getInstance().getEnvironmentType() == EnvType.SERVER) return vanilla;
		return limit(vanilla, waiting, PROCESSORS);
	}

	/** Chunks that are being generated are large, so a small heap counts like a small processor. */
	static int processors(int available, long heapBytes) {
		return (int) Math.min(available, heapBytes / HEAP_PER_CHUNK);
	}

	static int limit(int vanilla, int waiting, int processors) {
		return Math.max(vanilla, Math.min(waiting / WAITING_PER_CHUNK, Math.min(processors, MAX)));
	}
}
