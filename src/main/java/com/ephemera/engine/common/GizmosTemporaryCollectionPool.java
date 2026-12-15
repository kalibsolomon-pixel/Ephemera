package com.ephemera.engine.common;

import net.minecraft.gizmos.GizmoCollector;
import org.jspecify.annotations.Nullable;

/**
 * Per-thread bounded 4-slot pool for {@code Gizmos$TemporaryCollection}, eliminating per-tick and
 * per-frame {@code TemporaryCollection} allocations in {@code Minecraft.collectPerTickGizmos()}
 * and server tick gizmo scopes (~1.7 MB / 6 s).
 */
public final class GizmosTemporaryCollectionPool {
	public interface PooledScope {
		void ephemera$reinit(@Nullable GizmoCollector previous);
	}

	private static final int MAX_PER_THREAD = 4;

	private static final class ThreadPool {
		final Object[] stack = new Object[MAX_PER_THREAD];
		int count;
	}

	private static final ThreadLocal<ThreadPool> POOL = ThreadLocal.withInitial(ThreadPool::new);

	private GizmosTemporaryCollectionPool() {}

	public static @Nullable Object poll() {
		ThreadPool tp = POOL.get();
		int c = tp.count;
		if (c > 0) {
			Object obj = tp.stack[--c];
			tp.stack[c] = null;
			tp.count = c;
			return obj;
		}
		return null;
	}

	public static boolean offer(Object scope) {
		ThreadPool tp = POOL.get();
		int c = tp.count;
		if (c < MAX_PER_THREAD) {
			tp.stack[c] = scope;
			tp.count = c + 1;
			return true;
		}
		return false;
	}

	static int pooledCountForTest() {
		return POOL.get().count;
	}

	static void clearCurrentThreadForTest() {
		ThreadPool tp = POOL.get();
		for (int i = 0; i < MAX_PER_THREAD; i++) {
			tp.stack[i] = null;
		}
		tp.count = 0;
	}
}
