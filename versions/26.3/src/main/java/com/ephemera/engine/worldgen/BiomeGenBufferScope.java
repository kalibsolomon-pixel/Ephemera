package com.ephemera.engine.worldgen;

import java.util.Arrays;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityBufferPool;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;

/**
 * Per-thread scope active during MC 26.3's {@code ChunkGenerator.doCreateBiomes}:
 * <ul>
 *   <li>Tracks the chunk's {@link SamplerContext} so its cached {@link ScopedDensityBuffer}s are
 *       closed back into {@code pool} before {@code RandomState.releaseDensityBufferPool(pool)}.</li>
 *   <li>Allows {@code MultiNoiseBiomeSource.createResolverForChunk} to acquire its 6 temporary
 *       climate {@link DensityBuffer}s from {@code pool} instead of allocating unpooled
 *       {@code float[]} arrays (~85 MB / 8s during chunk bursts), closing all of them when
 *       {@code doCreateBiomes} finishes.</li>
 * </ul>
 * Callers outside {@code doCreateBiomes} observe no active scope and fall back to vanilla
 * {@link DensityBuffer#createUnpooled(int)}.
 */
public final class BiomeGenBufferScope {
	private static final class Frame {
		DensityBufferPool pool;
		SamplerContext context;
		ScopedDensityBuffer[] buffers = new ScopedDensityBuffer[8];
		int count;

		void reset() {
			for (int i = 0; i < count; i++) {
				ScopedDensityBuffer buf = buffers[i];
				buffers[i] = null;
				if (buf != null) {
					buf.close();
				}
			}
			count = 0;
			SamplerContext ctx = context;
			context = null;
			if (ctx instanceof SamplerContextBufferReleaser releaser) {
				releaser.ephemera$releaseCachedBuffers();
			}
			pool = null;
		}
	}

	private static final class ThreadScope {
		Frame[] stack = new Frame[] {new Frame()};
		int depth;
	}

	private static final ThreadLocal<ThreadScope> THREAD_SCOPE = ThreadLocal.withInitial(ThreadScope::new);

	private BiomeGenBufferScope() {}

	public static void enter(DensityBufferPool pool) {
		ThreadScope ts = THREAD_SCOPE.get();
		int idx = ts.depth++;
		if (idx >= ts.stack.length) {
			int oldLen = ts.stack.length;
			ts.stack = Arrays.copyOf(ts.stack, oldLen * 2);
			for (int i = oldLen; i < ts.stack.length; i++) {
				ts.stack[i] = new Frame();
			}
		}
		Frame f = ts.stack[idx];
		f.pool = pool;
		f.context = null;
		f.count = 0;
	}

	public static void recordContext(SamplerContext ctx) {
		ThreadScope ts = THREAD_SCOPE.get();
		if (ts.depth > 0) {
			ts.stack[ts.depth - 1].context = ctx;
		}
	}

	public static DensityBuffer acquireOrUnpooled(int size) {
		ThreadScope ts = THREAD_SCOPE.get();
		if (ts.depth > 0) {
			Frame f = ts.stack[ts.depth - 1];
			DensityBufferPool pool = f.pool;
			if (pool != null) {
				ScopedDensityBuffer buf = pool.acquire(size);
				if (f.count >= f.buffers.length) {
					f.buffers = Arrays.copyOf(f.buffers, f.buffers.length * 2);
				}
				f.buffers[f.count++] = buf;
				return buf;
			}
		}
		return DensityBuffer.createUnpooled(size);
	}

	/**
	 * Pops and releases the innermost frame. {@code doCreateBiomes} pairs this with {@link #enter}
	 * through its {@code finally}, so the top frame always belongs to the exiting call; popping it
	 * unconditionally (rather than only when the released pool matches) keeps a frame from leaking
	 * its buffers onto the worker thread if another mod swaps the pool local.
	 */
	public static void exitAndRelease() {
		ThreadScope ts = THREAD_SCOPE.get();
		if (ts.depth <= 0) {
			return;
		}
		ts.stack[--ts.depth].reset();
	}
}
