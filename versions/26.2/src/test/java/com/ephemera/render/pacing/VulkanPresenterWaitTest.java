package com.ephemera.render.pacing;

import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.render.backend.VulkanAsyncPresenter;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.*;

/** Exercise the actual render-side wait with a simulated queue, without a GPU or native calls. */
final class VulkanPresenterWaitTest {
	private static VarHandle field(String name, Class<?> type) throws ReflectiveOperationException {
		var presenter = VulkanAsyncPresenter.class;
		return MethodHandles.privateLookupIn(presenter, MethodHandles.lookup())
			.findStaticVarHandle(presenter, name, type);
	}

	@Test
	void waitingForIdleRechecksAfterWakeAndClearsRegistration() throws Exception {
		var head = field("head", long.class);
		var tail = field("tail", long.class);
		var worker = field("worker", Thread.class);
		var waiter = field("renderWaiter", Thread.class);
		long start = (long) head.getVolatile();
		assertEquals(start, (long) tail.getVolatile());
		assertNull(worker.getVolatile());
		var wait = new FutureTask<Void>(VulkanAsyncPresenter::awaitIdle, null);
		var render = Thread.ofPlatform().daemon().unstarted(wait);
		var cfg = new EphemeraConfig();
		cfg.captureOptimizationMode = EphemeraConfig.CaptureOptimizationMode.OFF;
		CaptureOptimizationService.setConfigSupplierForTest(() -> {
			if (Boolean.getBoolean("ephemera.vulkan.deferWakeup")) {
				assertNull(waiter.getVolatile(), "The spinning thread needs no wakeup");
			} else {
				assertSame(Thread.currentThread(), waiter.getVolatile());
			}
			return cfg;
		});
		try {
			worker.setVolatile(Thread.currentThread());
			tail.setVolatile(start + 2);
			render.start();
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
			while (waiter.getVolatile() != render && !wait.isDone() && System.nanoTime() < deadline) {
				Thread.onSpinWait();
			}
			if (wait.isDone()) wait.get();
			assertSame(render, waiter.getVolatile());
			head.setVolatile(start + 1);
			LockSupport.unpark(render);
			assertThrows(java.util.concurrent.TimeoutException.class, () -> wait.get(10, TimeUnit.MILLISECONDS));
			head.setVolatile(start + 2);
			LockSupport.unpark(render);
			wait.get(3, TimeUnit.SECONDS);
			assertNull(waiter.getVolatile());

			// If a worker dies while a job is outstanding the waiter must still be cleared.
			worker.setVolatile(null);
			tail.setVolatile(start + 3);
			assertThrows(IllegalStateException.class, VulkanAsyncPresenter::awaitIdle);
			assertNull(waiter.getVolatile());
		} finally {
			CaptureOptimizationService.setConfigSupplierForTest(null);
			head.setVolatile((long) tail.getVolatile());
			LockSupport.unpark(render);
			render.join(3000);
			head.setVolatile(start);
			tail.setVolatile(start);
			worker.setVolatile(null);
		}
	}
}
