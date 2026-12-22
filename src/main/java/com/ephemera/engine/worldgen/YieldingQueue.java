package com.ephemera.engine.worldgen;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Work the game starts long before it needs the result. A few of the pool's threads do it, and each
 * goes to the back of the pool's queue after every task, so newer work does not wait for all of it.
 */
public final class YieldingQueue implements Executor {
	private final Queue<Runnable> tasks = new ConcurrentLinkedQueue<>();
	private final AtomicInteger running = new AtomicInteger();
	private final Executor pool;
	private final int threads;
	private volatile boolean hurried;

	public YieldingQueue(Executor pool, int threads) {
		this.pool = pool;
		this.threads = threads;
	}

	@Override
	public void execute(Runnable task) {
		tasks.add(task);
		if (hurried) drainToPool();
		else startThread();
	}

	/** The result is needed now: hand everything that is left to the whole pool. */
	public void hurry() {
		if (hurried) return;
		hurried = true;
		drainToPool();
	}

	private void drainToPool() {
		for (Runnable task; (task = tasks.poll()) != null; ) pool.execute(task);
	}

	private void startThread() {
		for (int now; (now = running.get()) < threads; ) {
			if (running.compareAndSet(now, now + 1)) {
				pool.execute(this::step);
				return;
			}
		}
	}

	private void step() {
		Runnable task = tasks.poll();
		if (task != null) {
			try {
				task.run();
			} finally {
				pool.execute(this::step);
			}
			return;
		}
		running.decrementAndGet();
		// A task added after the poll above still counted on this thread.
		if (!tasks.isEmpty()) startThread();
	}
}
