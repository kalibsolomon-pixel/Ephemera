package com.ephemera.core.terrain;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Only for SectionRenderDispatcher. Both execute sites signal the same runTask pump.
 * The vanilla queue owns the jobs. Keep at most one pending wake per worker, including
 * self-reschedules. The empty check covers cancellation between poll and runTask.
 */
public final class ChunkBuildExecutor extends ThreadPoolExecutor {
	private final BooleanSupplier hasWork;
	private int workers, pending;

	public static int threads(int requested, int packs, int processors) {
		int limit = requested == 0 ? Math.min(8, Math.max(1, processors / 4)) : requested;
		return Math.max(1, Math.min(packs, Math.min(processors, limit)));
	}

	public ChunkBuildExecutor(int count, ThreadFactory factory, BooleanSupplier hasWork) {
		super(count, count, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(count), factory);
		this.hasWork = hasWork;
		allowCoreThreadTimeOut(true);
	}

	@Override
	public synchronized void execute(Runnable pump) {
		if (isShutdown()) return;
		int limit = getMaximumPoolSize();
		if (pending < limit) pending++;
		if (workers < limit) {
			workers++;
			super.execute(() -> drain(pump));
		}
	}

	private void drain(Runnable pump) {
		boolean retired = false;
		try {
			for (;;) {
				boolean queued = hasWork.getAsBoolean();
				synchronized (this) {
					if (isShutdown() || (pending == 0 && !queued)) {
						workers--;
						retired = true;
						return;
					}
					if (pending > 0) pending--;
				}
				pump.run();
			}
		} finally {
			if (!retired) {
				synchronized (this) {
					workers--;
					if (pending > 0) execute(pump);
				}
			}
		}
	}

	@Override
	public synchronized void shutdown() {
		pending = 0;
		super.shutdown();
	}
}
