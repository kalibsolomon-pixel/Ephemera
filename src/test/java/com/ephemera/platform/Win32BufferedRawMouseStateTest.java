package com.ephemera.platform;

import com.ephemera.core.diagnostics.InputTiming;
import com.ephemera.core.platform.RawMouseResampler;
import com.ephemera.core.platform.Win32RawMouseParser;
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
	void batchTimingFollowsTheMotionDrainAndSkipsIdleFrames() {
		for (var sampler : new RawMouseResampler[]{null, new RawMouseResampler()}) {
			var timing = new InputTiming();
			var batch = new Win32RawMouseParser.BatchResult();
			Win32BufferedRawMouse.sampleMotion(timing, sampler, 0);
			Win32BufferedRawMouse.deliverMotion(batch, sampler);
			assertEquals(0, Win32BufferedRawMouse.sampleMotion(timing, sampler, 0).dx());
			assertEquals(0, timing.snapshot().motionFrames());

			Win32BufferedRawMouse.markDeferred();
			batch.dx = 41;
			Win32BufferedRawMouse.deliverMotion(batch, sampler);
			assertEquals(41, Win32BufferedRawMouse.sampleMotion(timing, sampler, 0).dx());
			assertEquals(1, timing.snapshot().lateFrames());
			assertEquals(1, timing.snapshot().motionFrames());
			assertEquals(0, Win32BufferedRawMouse.sampleMotion(timing, sampler, 0).dx());
			assertEquals(1, timing.snapshot().motionFrames());
			Win32BufferedRawMouse.sampleMotion(null, sampler, 0);
		}
	}

	@Test
	void timingToggleDoesNotDropOrRestampPendingDirectInput() {
		var timing = new InputTiming();
		var batch = new Win32RawMouseParser.BatchResult();
		batch.dx = 3;
		Win32BufferedRawMouse.sampleMotion(timing);
		Win32BufferedRawMouse.deliverMotion(batch, null);
		Win32BufferedRawMouse.markDeferred();
		Win32BufferedRawMouse.deliverMotion(batch, null);
		assertEquals(6, Win32BufferedRawMouse.sampleMotion(timing).dx());
		assertEquals(1, timing.snapshot().lateFrames());
		Win32BufferedRawMouse.deliverMotion(batch, null);
		assertEquals(3, Win32BufferedRawMouse.sampleMotion(null).dx());
		Win32BufferedRawMouse.deliverMotion(batch, null);
		assertEquals(3, Win32BufferedRawMouse.sampleMotion(timing).dx());
		assertEquals(1, timing.snapshot().motionFrames());
	}

	@Test
	void concurrentBatchesAreCountedOnExactlyTheFramesThatConsumeThem() throws Exception {
		var timing = new InputTiming();
		var batch = new Win32RawMouseParser.BatchResult();
		batch.dx = 1;
		Win32BufferedRawMouse.sampleMotion(timing);
		try (var pool = Executors.newSingleThreadExecutor()) {
			var producer = pool.submit(() -> {
				for (int i = 0; i < 10_000; i++) Win32BufferedRawMouse.deliverMotion(batch, null);
			});
			int delivered = 0;
			long frames = 0;
			do {
				double dx = Win32BufferedRawMouse.sampleMotion(timing).dx();
				if (dx > 0) frames++;
				delivered += (int) dx;
				assertEquals(frames, timing.snapshot().motionFrames());
			} while (!producer.isDone());
			producer.get(5, TimeUnit.SECONDS);
			double tail = Win32BufferedRawMouse.sampleMotion(timing).dx();
			assertEquals(10_000, delivered + tail);
			assertEquals(frames + (tail > 0 ? 1 : 0), timing.snapshot().motionFrames());
		}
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
	void constantSpeedMouseProducesEvenMovementAt240Hz() {
		RawMouseResampler sampler = new RawMouseResampler();
		long packetNs = 1_000_000;
		double rawError = 0, maxError = 0, total = 0;
		for (int frame = 1; frame <= 240; frame++) {
			long frameNs = Math.round(frame * 1e9 / 240);
			while (packetNs <= frameNs) {
				Win32BufferedRawMouse.addPendingXY(1, -2);
				sampler.add(1, -2, 1, packetNs);
				packetNs += 1_000_000;
			}
			long packed = Win32BufferedRawMouse.takePendingXY();
			double step = Win32BufferedRawMouse.unpackDx(packed);
			rawError = Math.max(rawError, Math.abs(step - 1000.0 / 240));
			sampler.sample(frameNs);
			total += sampler.dx();
			assertEquals(-2 * sampler.dx(), sampler.dy(), 1e-9);
			if (frame > 1) maxError = Math.max(maxError, Math.abs(sampler.dx() - 1000.0 / 240));
		}
		assertEquals(5.0 - 1000.0 / 240, rawError, 1e-5);
		assertEquals(0, maxError, 1e-5);
		sampler.sample(packetNs);
		assertEquals(1000, total + sampler.dx(), 1e-8);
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

	@Test
	void glfwRawInputRestoreCyclesFalseThenTrueAfterWorkerUnregistersAndRunsOnce() {
		var calls = new java.util.ArrayList<Boolean>();
		// Worker still registered with pending deactivation gen 5 -> restore MUST wait.
		Win32BufferedRawMouse.armPendingGlfwRestoreForTest(5L, true, true, false);
		assertFalse(Win32BufferedRawMouse.tryCompletePendingGlfwRestore(calls::add, true, true, true));
		assertTrue(calls.isEmpty(), "Must not restore GLFW while worker RIDEV_REMOVE is still in flight");

		// Worker completes RIDEV_REMOVE for gen 5 -> restore forces false -> true to bypass GLFW no-op.
		Win32BufferedRawMouse.completeAppliedForTest(false, 5L);
		assertTrue(Win32BufferedRawMouse.tryCompletePendingGlfwRestore(calls::add, true, true, true));
		assertEquals(java.util.List.of(false, true), calls);

		// Second call is a no-op (exactly-once restoration).
		calls.clear();
		assertFalse(Win32BufferedRawMouse.tryCompletePendingGlfwRestore(calls::add, true, true, true));
		assertTrue(calls.isEmpty());
	}

	@Test
	void glfwRawInputRestorePreservesDisabledOptionAndCancelsOnRapidRegrab() {
		var calls = new java.util.ArrayList<Boolean>();
		// Option disabled -> single false call (never toggles true).
		Win32BufferedRawMouse.armPendingGlfwRestoreForTest(2L, true, false, false);
		Win32BufferedRawMouse.completeAppliedForTest(false, 2L);
		assertTrue(Win32BufferedRawMouse.tryCompletePendingGlfwRestore(calls::add, false, true, true));
		assertEquals(java.util.List.of(false), calls);

		// Rapid re-grab before worker finished -> cancels pending restore cleanly.
		calls.clear();
		Win32BufferedRawMouse.armPendingGlfwRestoreForTest(3L, true, true, true);
		assertFalse(Win32BufferedRawMouse.tryCompletePendingGlfwRestore(calls::add, true, true, true));
		assertTrue(calls.isEmpty());
		// Subsequent call after worker stops must stay silent because pending restore was cancelled.
		Win32BufferedRawMouse.completeAppliedForTest(false, 3L);
		assertFalse(Win32BufferedRawMouse.tryCompletePendingGlfwRestore(calls::add, true, true, true));
		assertTrue(calls.isEmpty());
	}

	@Test
	void absolutePointerOrFailureFallbackRestoresGlfwExactlyOnce() {
		var calls = new java.util.ArrayList<Boolean>();
		Win32BufferedRawMouse.markUnavailableForTest(true);
		assertFalse(Win32BufferedRawMouse.isSupported());
		assertTrue(Win32BufferedRawMouse.tryCompletePendingGlfwRestore(calls::add, true, true, true));
		assertEquals(java.util.List.of(false, true), calls);

		calls.clear();
		assertFalse(Win32BufferedRawMouse.tryCompletePendingGlfwRestore(calls::add, true, true, true));
		assertTrue(calls.isEmpty());
	}

	@Test
	void registrationFailureClearsRequestAvoidsSpinAndRestoresGlfw() {
		long gen = Win32BufferedRawMouse.beginSyncStateForTest(true, false, 1L);
		assertTrue(Win32BufferedRawMouse.hasPendingRegistrationChange());
		assertTrue(Win32BufferedRawMouse.shouldSkipWaitMessage());

		// Exercise the exact production failure transition in applyRegistrationAction.
		Win32BufferedRawMouse.applyRegistrationAction(true, gen, () -> false, () -> fail("unexpected disable"));

		assertFalse(Win32BufferedRawMouse.isSupported(), "Permanent failure must mark backend unavailable");
		assertFalse(Win32BufferedRawMouse.isRegistered());
		assertFalse(Win32BufferedRawMouse.isRequested(), "Outstanding registration request must be cleared");
		assertFalse(Win32BufferedRawMouse.hasPendingRegistrationChange(),
			"Worker must not observe a pending registration change after permanent failure");
		assertFalse(Win32BufferedRawMouse.shouldSkipWaitMessage(),
			"Worker must reach WaitMessage instead of spinning after RegisterRawInputDevices failure");

		// A subsequent racing activation request must not re-arm a spin or bump TARGET_GEN.
		assertEquals(0L, Win32BufferedRawMouse.requestSyncForTest(true));
		assertFalse(Win32BufferedRawMouse.shouldSkipWaitMessage());

		// GLFW raw-input restoration must still run once on the next frame.
		var calls = new java.util.ArrayList<Boolean>();
		assertTrue(Win32BufferedRawMouse.tryCompletePendingGlfwRestore(calls::add, true, true, true));
		assertEquals(java.util.List.of(false, true), calls);
		calls.clear();
		assertFalse(Win32BufferedRawMouse.tryCompletePendingGlfwRestore(calls::add, true, true, true));
		assertTrue(calls.isEmpty());
	}
}
