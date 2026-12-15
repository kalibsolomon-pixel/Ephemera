package com.ephemera.engine.worldgen;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.concurrent.CopyOnWriteArrayList;
import net.minecraft.world.level.levelgen.densityfunction.DensityBufferPool;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import org.jspecify.annotations.Nullable;

/**
 * Per-thread {@link DensityBufferPool} manager for 26.3 {@code MaterialRuleContext}.
 * Periodically invokes {@link DensityBufferPool#garbageCollect()} and drops pooled arrays on
 * idle worker threads so world-unload / generation pauses do not permanently retain tens of MB.
 */
public final class MaterialRuleBufferPool {
	private static final int GC_INTERVAL = 8;
	private static final long IDLE_TRIM_NS = 2_000_000_000L;

	private static final CopyOnWriteArrayList<WeakReference<PoolState>> ALL_POOLS =
		new CopyOnWriteArrayList<>();

	private static final ThreadLocal<PoolState> THREAD_STATE = ThreadLocal.withInitial(() -> {
		PoolState state = new PoolState();
		ALL_POOLS.removeIf(ref -> ref.get() == null);
		ALL_POOLS.add(new WeakReference<>(state));
		return state;
	});

	private MaterialRuleBufferPool() {}

	public static void onContextInit() {
		PoolState state = THREAD_STATE.get();
		int count = state.recycleAndGc();
		if ((count & 63) == 0) {
			long nowNs = System.nanoTime();
			for (WeakReference<PoolState> ref : ALL_POOLS) {
				PoolState other = ref.get();
				if (other != null && other != state) {
					other.trimIfIdle(nowNs);
				}
			}
		}
	}

	public static @Nullable ScopedDensityBuffer acquire(int size) {
		return THREAD_STATE.get().acquire(size);
	}

	private static final class PoolState {
		final DensityBufferPool pool = new DensityBufferPool(16);
		final ArrayList<ScopedDensityBuffer> active = new ArrayList<>(4);
		int contextCount;
		long lastUseNs;

		synchronized int recycleAndGc() {
			for (int i = active.size() - 1; i >= 0; i--) {
				active.get(i).close();
			}
			active.clear();
			lastUseNs = System.nanoTime();
			int count = ++contextCount;
			if ((count & (GC_INTERVAL - 1)) == 0) {
				pool.garbageCollect();
			}
			return count;
		}

		synchronized @Nullable ScopedDensityBuffer acquire(int size) {
			if (active.size() >= 8) {
				return null;
			}
			ScopedDensityBuffer buf = pool.acquire(size);
			active.add(buf);
			lastUseNs = System.nanoTime();
			return buf;
		}

		synchronized void trimIfIdle(long nowNs) {
			if (nowNs - lastUseNs >= IDLE_TRIM_NS) {
				for (int i = active.size() - 1; i >= 0; i--) {
					active.get(i).close();
				}
				active.clear();
				pool.clear();
			}
		}
	}
}
