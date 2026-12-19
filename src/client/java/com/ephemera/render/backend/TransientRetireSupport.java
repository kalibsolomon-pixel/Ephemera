package com.ephemera.render.backend;

import it.unimi.dsi.fastutil.objects.ReferenceArrayList;

/**
 * Shared no-op sentinel and pooled retirement callback for {@code TransientBlockAllocator.rotate()},
 * eliminating per-submit {@code ReferenceArrayList.clone()} (x2) and capturing lambda allocations
 * on both MC 26.2 and MC 26.3.
 */
public final class TransientRetireSupport {
	public static final Runnable NOOP = () -> {};
	public static final int MAX_POOLED_TASKS = 8;

	private TransientRetireSupport() {}

	/** Keep retired blocks for the next upload burst. Never grow a pool speculatively. */
	public static int warmBlockLimit(long blockSize) {
		return blockSize <= 0 ? 2 : (int) Math.clamp((8L << 20) / blockSize, 2L, 16L);
	}

	/** Only unused capacity ages out. Two ready blocks cover normal alternating submits. */
	public static boolean hasIdleBlocks(int free, boolean usedThisSubmit) {
		return free > (usedThisSubmit ? 2 : 0);
	}

	@FunctionalInterface
	public interface RetireHandler<T> {
		void retire(ReferenceArrayList<T> used, ReferenceArrayList<T> special);
	}

	public static final class RetireTask<T> implements Runnable {
		private final RetireHandler<T> handler;
		private final RetireTask<T>[] pool;
		private final int[] poolCount;
		public final ReferenceArrayList<T> used = new ReferenceArrayList<>(4);
		public final ReferenceArrayList<T> special = new ReferenceArrayList<>(2);
		private boolean armed;

		public RetireTask(RetireHandler<T> handler, RetireTask<T>[] pool, int[] poolCount) {
			this.handler = handler;
			this.pool = pool;
			this.poolCount = poolCount;
		}

		public void armFrom(ReferenceArrayList<T> srcUsed, ReferenceArrayList<T> srcSpecial) {
			this.used.clear();
			for (int i = 0, n = srcUsed.size(); i < n; i++) {
				this.used.add(srcUsed.get(i));
			}
			srcUsed.clear();
			this.special.clear();
			for (int i = 0, n = srcSpecial.size(); i < n; i++) {
				this.special.add(srcSpecial.get(i));
			}
			srcSpecial.clear();
			this.armed = true;
		}

		@Override
		public void run() {
			if (!this.armed) {
				return;
			}
			this.armed = false;
			try {
				this.handler.retire(this.used, this.special);
			} finally {
				this.used.clear();
				this.special.clear();
				synchronized (this.pool) {
					int c = this.poolCount[0];
					if (c < this.pool.length) {
						this.pool[c] = this;
						this.poolCount[0] = c + 1;
					}
				}
			}
		}
	}
}
