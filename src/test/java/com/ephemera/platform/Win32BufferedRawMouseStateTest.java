package com.ephemera.platform;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class Win32BufferedRawMouseStateTest {
	@BeforeEach
	@AfterEach
	void resetState() {
		Win32BufferedRawMouse.resetStateForTest();
	}

	@Test
	void rapidReleaseThenGrabDoesNotMisreportActiveBeforeActivationApplies() {
		// Initial activation completes on gen 1.
		long gen1 = Win32BufferedRawMouse.beginSyncStateForTest(true, false, 1L);
		assertFalse(Win32BufferedRawMouse.isActive(), "Must stay inactive while activation is still in flight");
		Win32BufferedRawMouse.completeAppliedForTest(true, gen1);
		assertTrue(Win32BufferedRawMouse.isActive());

		// Rapid deactivate -> activate while input thread has not yet cleared stale registered=true.
		long gen2 = Win32BufferedRawMouse.beginSyncStateForTest(false, true, 1L);
		assertFalse(Win32BufferedRawMouse.isActive(), "Deactivate must immediately report inactive");
		long gen3 = Win32BufferedRawMouse.beginSyncStateForTest(true, true, 1L);
		assertTrue(gen3 > gen2);
		assertFalse(Win32BufferedRawMouse.isActive(),
			"Stale registered=true from prior cycle must not make isActive() lie before gen3 applies");

		// Reasserting while already active must not flicker isActive() off.
		Win32BufferedRawMouse.completeAppliedForTest(true, gen3);
		assertTrue(Win32BufferedRawMouse.isActive());
		long reassertGen = Win32BufferedRawMouse.bumpReassertGenForTest();
		assertTrue(reassertGen > gen3);
		assertTrue(Win32BufferedRawMouse.isActive(), "Async reassert should not drop isActive()");
	}

	@Test
	void awaitAppliedWakesPromptlyOnceInputThreadCompletesDeactivate() throws Exception {
		long deactGen = Win32BufferedRawMouse.beginSyncStateForTest(false, true, 1L);
		CountDownLatch waiterStarted = new CountDownLatch(1);
		ExecutorService exec = Executors.newSingleThreadExecutor();
		try {
			Future<Long> waitNanos = exec.submit(() -> {
				waiterStarted.countDown();
				long t0 = System.nanoTime();
				Win32BufferedRawMouse.awaitAppliedForTest(deactGen, TimeUnit.SECONDS.toNanos(2));
				return System.nanoTime() - t0;
			});

			assertTrue(waiterStarted.await(2, TimeUnit.SECONDS));
			Thread.sleep(15L);
			Win32BufferedRawMouse.completeAppliedForTest(false, deactGen);

			long elapsed = waitNanos.get(2, TimeUnit.SECONDS);
			assertTrue(elapsed < TimeUnit.MILLISECONDS.toNanos(500),
				"awaitApplied should wake immediately on notifyAll, not hit timeout");
			assertFalse(Win32BufferedRawMouse.isActive());
		} finally {
			exec.shutdownNow();
		}
	}

	@Test
	void pendingXYPacksSignedDeltasAtomicallyAndClearsOnDrain() {
		Win32BufferedRawMouse.addPendingXY(-17, 42);
		Win32BufferedRawMouse.addPendingXY(5, -100);
		long packed = Win32BufferedRawMouse.takePendingXY();
		assertEquals(-12, Win32BufferedRawMouse.unpackDx(packed));
		assertEquals(-58, Win32BufferedRawMouse.unpackDy(packed));
		assertEquals(0L, Win32BufferedRawMouse.takePendingXY());
	}
}
