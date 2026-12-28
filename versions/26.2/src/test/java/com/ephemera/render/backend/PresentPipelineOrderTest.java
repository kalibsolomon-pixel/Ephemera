package com.ephemera.render.backend;

import com.ephemera.core.config.EphemeraConfig;
import com.mojang.blaze3d.vulkan.VulkanQueue;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkQueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.lwjgl.vulkan.KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR;
import static org.lwjgl.vulkan.VK10.VK_SUCCESS;

/** Runs the real presenter workers against a recording queue, without a GPU or native calls. */
final class PresentPipelineOrderTest {
	private static final long SWAPCHAIN = 1L;

	private final List<String> calls = Collections.synchronizedList(new ArrayList<>());
	private final List<Integer> presentModes = Collections.synchronizedList(new ArrayList<>());
	private final AtomicInteger nextImage = new AtomicInteger();
	private final AtomicLong submitEndNs = new AtomicLong();
	private final AtomicLong presentStartNs = new AtomicLong();
	private volatile long submitDelayMs;
	private volatile RuntimeException submitFailure;
	private volatile RuntimeException waitQueueIdleFailure;
	private volatile int presentResult = VK_SUCCESS;
	private volatile CountDownLatch presentGate;
	private volatile CountDownLatch presentEntered;
	private volatile CountDownLatch submitGate;
	private volatile CountDownLatch submitFailedLatch;

	private final VulkanAsyncPresenter.Backend queue = new VulkanAsyncPresenter.Backend() {
		@Override
		public void submit(VulkanQueue.Submission submission) {
			CountDownLatch gate = submitGate;
			if (gate != null) {
				try {
					gate.await(5, TimeUnit.SECONDS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}
			sleep(submitDelayMs);
			RuntimeException fail = submitFailure;
			if (fail != null) {
				calls.add("submit-fail");
				CountDownLatch failed = submitFailedLatch;
				if (failed != null) failed.countDown();
				throw fail;
			}
			calls.add("submit");
			submitEndNs.set(System.nanoTime());
		}

		@Override
		public int present(VulkanAsyncPresenter.Jobs lane, VkQueue presentQueue, long swapchain, long semaphore,
						   int imageIndex, long presentId) {
			presentModes.add(lane.activePresentMode);
			presentStartNs.set(System.nanoTime());
			CountDownLatch entered = presentEntered;
			if (entered != null) entered.countDown();
			CountDownLatch gate = presentGate;
			if (gate != null) {
				try {
					gate.await(5, TimeUnit.SECONDS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}
			calls.add("present " + imageIndex + " on " + Thread.currentThread().getName());
			return presentResult;
		}

		@Override
		public long acquire(VulkanAsyncPresenter.Jobs lane, VkDevice device, long swapchain, long semaphore) {
			calls.add("acquire " + semaphore);
			return VulkanAsyncPresenter.pack(VK_SUCCESS, nextImage.getAndIncrement());
		}

		@Override
		public void waitQueueIdle(VkQueue q) {
			calls.add("waitQueueIdle");
			RuntimeException fail = waitQueueIdleFailure;
			if (fail != null) {
				throw fail;
			}
		}
	};

	@BeforeEach
	void useRecordingQueue() throws Throwable {
		var cfg = new EphemeraConfig();
		cfg.captureOptimizationMode = EphemeraConfig.CaptureOptimizationMode.OFF;
		setCaptureConfig(() -> cfg);
		VulkanAsyncPresenter.useTestHooks(queue, () -> {});
		VulkanAsyncPresenter.resetForTest();
	}

	@AfterEach
	void restore() throws Throwable {
		CountDownLatch gate = presentGate;
		if (gate != null) gate.countDown();
		CountDownLatch sGate = submitGate;
		if (sGate != null) sGate.countDown();
		waitQueueIdleFailure = null;
		submitFailure = null;
		try {
			VulkanAsyncPresenter.awaitIdle();
		} catch (Throwable ignored) {
		}
		VulkanAsyncPresenter.stopWorkersForTest();
		VulkanAsyncPresenter.useTestHooks(null, null);
		VulkanAsyncPresenter.resetForTest();
		setCaptureConfig(null);
	}

	@Test
	void onlyRepeatedIdleGapsShortenWorkerSpin() {
		long normal = VulkanAsyncPresenter.idleSpinNs(false, false, 0);
		assertEquals(normal, VulkanAsyncPresenter.idleSpinNs(false, false, 7));
		assertEquals(normal, VulkanAsyncPresenter.idleSpinNs(false, true, 8));
		assertTrue(VulkanAsyncPresenter.idleSpinNs(false, false, 8) < normal);
		assertEquals(40_000L, VulkanAsyncPresenter.idleSpinNs(true, true, 8));
	}

	@Test
	void presentationModeIsSnapshottedPerFrameAndClearedForFixedSurfaces() throws InterruptedException {
		presentEntered = new CountDownLatch(1);
		presentGate = new CountDownLatch(1);
		int mailbox = org.lwjgl.vulkan.KHRSurface.VK_PRESENT_MODE_MAILBOX_KHR;
		int immediate = org.lwjgl.vulkan.KHRSurface.VK_PRESENT_MODE_IMMEDIATE_KHR;
		VulkanAsyncPresenter.dispatch(null, null, SWAPCHAIN, 100L, 0, 0L, -1, 1L, mailbox);
		try {
			assertTrue(presentEntered.await(5, TimeUnit.SECONDS));
			VulkanAsyncPresenter.dispatch(null, null, SWAPCHAIN, 101L, 1, 0L, -1, 2L, immediate);
		} finally {
			presentGate.countDown();
		}
		VulkanAsyncPresenter.awaitIdle();
		VulkanAsyncPresenter.dispatch(null, null, SWAPCHAIN + 1, 102L, 0, 0L, -1, 0L);
		VulkanAsyncPresenter.awaitIdle();
		assertEquals(List.of(mailbox, immediate, -1), presentModes);
	}

	@Test
	void singleLanePresentsAfterItsSubmitThenAcquires() {
		VulkanAsyncPresenter.enqueueSubmit(null, 5L);
		VulkanAsyncPresenter.dispatch(null, null, SWAPCHAIN, 100L, 0, 200L, 3, 0L);
		VulkanAsyncPresenter.harvest();
		assertEquals(List.of("submit", "present 0 on Ephemera-VkPresent", "acquire 200"), calls);
		assertTrue(VulkanAsyncPresenter.acquired());
		assertEquals(3, VulkanAsyncPresenter.acquiredSemIndex());
		assertEquals(0, VulkanAsyncPresenter.acquiredImageIndex());
		assertTrue(VulkanAsyncPresenter.isSubmitted(5L));
	}

	@Test
	void preInputWaitLeavesTheImageAndSemaphoreForBlit() {
		assertFalse(VulkanAsyncPresenter.awaitAcquireReady());
		VulkanAsyncPresenter.enqueueSubmit(null, 5L);
		VulkanAsyncPresenter.dispatch(null, null, SWAPCHAIN, 100L, 0, 201L, 3, 0L);
		VulkanAsyncPresenter.awaitAcquireReady();
		assertTrue(calls.contains("acquire 201"));
		assertEquals(1, VulkanAsyncPresenter.outstandingAcquires());
		assertFalse(VulkanAsyncPresenter.awaitAcquireReady());
		VulkanAsyncPresenter.harvest();
		assertTrue(VulkanAsyncPresenter.acquired());
		assertEquals(3, VulkanAsyncPresenter.acquiredSemIndex());
		assertEquals(0, VulkanAsyncPresenter.outstandingAcquires());
	}

	@Test
	void earlyWaitIsNotCountedAgainAsAReadyImageAtHarvest() throws Exception {
		var lookup = MethodHandles.privateLookupIn(VulkanAsyncPresenter.class, MethodHandles.lookup());
		var waiter = lookup.findStaticVarHandle(VulkanAsyncPresenter.class, "renderWaiter", Thread.class);
		var streak = lookup.findStaticVarHandle(VulkanAsyncPresenter.class, "longWaitStreak", int.class);
		var ema = lookup.findStaticVarHandle(VulkanAsyncPresenter.class, "emaPresentWaitNs", long.class);
		long original = (long) ema.get();
		presentGate = new CountDownLatch(1);
		VulkanAsyncPresenter.enqueueSubmit(null, 5L);
		VulkanAsyncPresenter.dispatch(null, null, SWAPCHAIN, 100L, 0, 201L, 3, 0L);
		Thread release = Thread.ofPlatform().daemon().start(() -> {
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
			while (waiter.getVolatile() == null && System.nanoTime() < deadline) sleep(1);
			presentGate.countDown();
		});
		try {
			assertTrue(VulkanAsyncPresenter.awaitAcquireReady());
			// Seed deterministic measurements, independent of worker scheduling and CPU count.
			streak.set(2);
			ema.set(1_000_000L);
			VulkanAsyncPresenter.harvest();
			assertEquals(2, (int) streak.get());
			assertEquals(1_000_000L, (long) ema.get());
			VulkanAsyncPresenter.enqueueAcquire(null, SWAPCHAIN, 202L, 4);
			VulkanAsyncPresenter.awaitIdle();
			VulkanAsyncPresenter.harvest();
			assertEquals(0, (int) streak.get(), "the next ready image resets the streak");
		} finally {
			presentGate.countDown();
			release.join(3500L);
			ema.set(original);
		}
	}

	@Test
	void twoDeepHarvestNeverWaitsForTheLatestPresent() throws Exception {
		VulkanAsyncPresenter.enqueueSubmit(null, 5L);
		VulkanAsyncPresenter.dispatch(null, null, SWAPCHAIN, 100L, 0, 201L, 1, 0L);
		VulkanAsyncPresenter.enqueueAcquire(null, SWAPCHAIN, 202L, 2);
		VulkanAsyncPresenter.awaitIdle();
		VulkanAsyncPresenter.harvest();
		assertEquals(1, VulkanAsyncPresenter.acquiredSemIndex());

		// The next present blocks in the "driver"; the blit still gets the image acquired earlier.
		presentGate = new CountDownLatch(1);
		VulkanAsyncPresenter.enqueueSubmit(null, 6L);
		VulkanAsyncPresenter.dispatch(null, null, SWAPCHAIN, 100L, 1, 203L, 3, 0L);
		long start = System.nanoTime();
		VulkanAsyncPresenter.harvest();
		assertTrue(System.nanoTime() - start < TimeUnit.MILLISECONDS.toNanos(500), "harvest waited for the present");
		assertEquals(2, VulkanAsyncPresenter.acquiredSemIndex());
		assertEquals(1, VulkanAsyncPresenter.outstandingAcquires(), "one acquire queued behind the present");
		presentGate.countDown();
		VulkanAsyncPresenter.harvest();
		assertEquals(3, VulkanAsyncPresenter.acquiredSemIndex());
	}

	@Test
	void secondLanePresentsOnlyAfterTheSubmitWasIssued() throws Exception {
		VulkanAsyncPresenter.setDualQueue(allocate(VkQueue.class));
		submitDelayMs = 50L;
		VulkanAsyncPresenter.enqueueSubmit(null, 7L);
		VulkanAsyncPresenter.dispatch(null, null, SWAPCHAIN, 100L, 4, 300L, 5, 0L);
		VulkanAsyncPresenter.harvest();
		assertTrue(presentStartNs.get() >= submitEndNs.get(), "present ran before its submit was issued");
		assertTrue(calls.contains("present 4 on Ephemera-VkPresent2"), calls.toString());
		assertEquals(5, VulkanAsyncPresenter.acquiredSemIndex());
	}

	@Test
	void failedPresentPublishesNoImageAndDrainOnlyReturnsSignaledOnes() {
		presentResult = VK_ERROR_OUT_OF_DATE_KHR;
		VulkanAsyncPresenter.enqueueSubmit(null, 5L);
		VulkanAsyncPresenter.dispatch(null, null, SWAPCHAIN, 100L, 0, 400L, 4, 0L);
		VulkanAsyncPresenter.enqueueAcquire(null, SWAPCHAIN, 401L, 5);
		VulkanAsyncPresenter.harvest();
		assertEquals(VK_ERROR_OUT_OF_DATE_KHR, VulkanAsyncPresenter.presentResult());
		assertFalse(VulkanAsyncPresenter.acquired());
		List<Integer> drained = new ArrayList<>();
		assertEquals(0, VulkanAsyncPresenter.drainAcquires(drained::add), "no semaphore was signaled");
		assertFalse(calls.stream().anyMatch(c -> c.startsWith("acquire")), calls.toString());

		// A fresh swapchain: two images acquired ahead and never blitted must both be drained, once.
		presentResult = VK_SUCCESS;
		VulkanAsyncPresenter.enqueueSubmit(null, 6L);
		VulkanAsyncPresenter.dispatch(null, null, SWAPCHAIN, 100L, 0, 402L, 6, 0L);
		VulkanAsyncPresenter.enqueueAcquire(null, SWAPCHAIN, 403L, 7);
		assertEquals(2, VulkanAsyncPresenter.drainAcquires(drained::add));
		assertEquals(List.of(6, 7), drained);
		assertEquals(0, VulkanAsyncPresenter.drainAcquires(drained::add));
		assertFalse(VulkanAsyncPresenter.hasPendingAcquire());
	}

	@Test
	void ultraWaitsForEveryQueuedPresent() throws InterruptedException {
		presentGate = new CountDownLatch(1);
		VulkanAsyncPresenter.enqueueSubmit(null, 5L);
		VulkanAsyncPresenter.dispatch(null, null, SWAPCHAIN, 100L, 0, 0L, -1, 0L);
		Thread release = Thread.ofPlatform().daemon().start(() -> {
			sleep(30L);
			presentGate.countDown();
		});
		assertTrue(VulkanAsyncPresenter.awaitPresentDone());
		assertTrue(calls.contains("present 0 on Ephemera-VkPresent"));
		assertFalse(VulkanAsyncPresenter.awaitPresentDone(), "nothing left to wait for");
		assertEquals(0, presentGate.getCount());
		release.join(1000L);
	}

	@Test
	void clearingDualQueueIdlesPreviousPresentationQueue() throws Exception {
		VkQueue lane1 = allocate(VkQueue.class);
		VulkanAsyncPresenter.setDualQueue(lane1);
		VulkanAsyncPresenter.enqueueSubmit(null, 8L);
		VulkanAsyncPresenter.dispatch(null, null, SWAPCHAIN, 100L, 1, 301L, 2, 0L);
		VulkanAsyncPresenter.harvest();
		calls.clear();
		VulkanAsyncPresenter.setDualQueue(null);
		assertEquals(List.of("waitQueueIdle"), calls);
	}

	@Test
	void failedSubmitDoesNotAuthorizePresentOrAcquire() throws Exception {
		VulkanAsyncPresenter.setDualQueue(allocate(VkQueue.class));
		submitGate = new CountDownLatch(1);
		submitFailure = new IllegalStateException("synthetic submit failure");
		VulkanAsyncPresenter.enqueueSubmit(null, 9L);
		VulkanAsyncPresenter.dispatch(null, null, SWAPCHAIN, 100L, 2, 302L, 3, 0L);
		submitGate.countDown();
		assertThrows(IllegalStateException.class, VulkanAsyncPresenter::harvest);
		assertFalse(calls.stream().anyMatch(c -> c.startsWith("present")), calls.toString());
		assertFalse(calls.stream().anyMatch(c -> c.startsWith("acquire")), calls.toString());
		assertFalse(VulkanAsyncPresenter.acquired());
		List<Integer> drained = new ArrayList<>();
		assertEquals(0, VulkanAsyncPresenter.drainAcquires(drained::add));
	}

	@Test
	void earlyErrorConsumptionDoesNotHangDualQueuePresentOrAdvanceWatermark() throws Exception {
		VulkanAsyncPresenter.setDualQueue(allocate(VkQueue.class));
		presentEntered = new CountDownLatch(1);
		presentGate = new CountDownLatch(1);
		// Frame 10 succeeds and blocks lane 1 inside present.
		VulkanAsyncPresenter.enqueueSubmit(null, 10L);
		VulkanAsyncPresenter.dispatch(null, null, SWAPCHAIN, 100L, 0, 0L, -1, 0L);
		assertTrue(presentEntered.await(3, TimeUnit.SECONDS), "lane 1 did not enter present");

		// Frame 11 fails on lane 0 while its present is queued behind frame 10 on lane 1.
		submitGate = new CountDownLatch(1);
		submitFailedLatch = new CountDownLatch(1);
		submitFailure = new IllegalStateException("device lost during submit 11");
		VulkanAsyncPresenter.enqueueSubmit(null, 11L);
		VulkanAsyncPresenter.dispatch(null, null, SWAPCHAIN, 101L, 1, 303L, 4, 0L);
		submitGate.countDown();
		assertTrue(submitFailedLatch.await(3, TimeUnit.SECONDS), "lane 0 did not run failing submit");

		// Wait until lane 0 has published asyncError + submitFailed and finished the slot.
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
		boolean consumed = false;
		while (!consumed && System.nanoTime() < deadline) {
			try {
				VulkanAsyncPresenter.enqueueSubmit(null, 12L);
			} catch (IllegalStateException expected) {
				consumed = true;
			}
		}
		assertTrue(consumed, "render thread did not observe submit failure");

		// Even if submitFailure is cleared and another submit is attempted after asyncError was consumed,
		// sticky submitFailed must reject the new enqueue with the retained root cause and block frame 11's
		// present without hanging lane 1.
		Throwable originalFailure = submitFailure;
		submitFailure = null;
		IllegalStateException rejected = assertThrows(IllegalStateException.class,
			() -> VulkanAsyncPresenter.enqueueSubmit(null, 13L));
		assertEquals(originalFailure, rejected.getCause());
		presentGate.countDown();

		long idleStart = System.nanoTime();
		VulkanAsyncPresenter.awaitIdle();
		assertTrue(System.nanoTime() - idleStart < TimeUnit.SECONDS.toNanos(2), "awaitIdle hung after early error consumption");
		assertFalse(calls.stream().anyMatch(c -> c.startsWith("present 1 ")), "failed submit authorized present 1: " + calls);
		assertFalse(calls.stream().anyMatch(c -> c.startsWith("acquire 303")), "failed submit authorized acquire: " + calls);
		// Already-published submit 10 stays submitted, while unpublished submit 11+ must never pass awaitSubmitted().
		assertTrue(VulkanAsyncPresenter.isSubmitted(10L));
		VulkanAsyncPresenter.awaitSubmitted(10L);
		assertFalse(VulkanAsyncPresenter.isSubmitted(11L));
		IllegalStateException err11 = assertThrows(IllegalStateException.class, () -> VulkanAsyncPresenter.awaitSubmitted(11L));
		assertEquals(originalFailure, err11.getCause());
		assertFalse(VulkanAsyncPresenter.isSubmitted(13L));
		IllegalStateException err13 = assertThrows(IllegalStateException.class, () -> VulkanAsyncPresenter.awaitSubmitted(13L));
		assertEquals(originalFailure, err13.getCause());
	}

	@Test
	void dualQueueTeardownPropagatesWaitQueueIdleFailure() throws Exception {
		VulkanAsyncPresenter.setDualQueue(allocate(VkQueue.class));
		waitQueueIdleFailure = new IllegalStateException("vkQueueWaitIdle failed with VkResult -4");
		assertThrows(IllegalStateException.class, () -> VulkanAsyncPresenter.setDualQueue(null));
		assertFalse(VulkanAsyncPresenter.isDualQueueActive());
	}

	@Test
	void blockedWorkerHitsBoundedDeadlineInsteadOfHangingForever() {
		VulkanAsyncPresenter.workerWaitWarnNs = TimeUnit.MILLISECONDS.toNanos(20);
		VulkanAsyncPresenter.workerWaitTimeoutNs = TimeUnit.MILLISECONDS.toNanos(80);
		submitGate = new CountDownLatch(1);
		VulkanAsyncPresenter.enqueueSubmit(null, 20L);
		long start = System.nanoTime();
		try {
			IllegalStateException ex = assertThrows(IllegalStateException.class, () -> VulkanAsyncPresenter.awaitSubmitted(20L));
			long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
			assertTrue(elapsedMs < 1500L, "awaitSubmitted waited too long: " + elapsedMs + " ms");
			assertTrue(ex.getMessage().contains("Timed out") && ex.getMessage().contains("lane0="), ex.getMessage());
			assertFalse(VulkanAsyncPresenter.isIdle(), "worker is still blocked inside submit");
			assertFalse(VulkanAsyncPresenter.isSubmitted(20L), "timed-out submit must not be reported submitted");
		} finally {
			submitGate.countDown();
		}
		// Once unblocked, the lane drains cleanly and still does not publish the failed index.
		VulkanAsyncPresenter.awaitIdle();
		assertTrue(VulkanAsyncPresenter.isIdle());
		assertFalse(VulkanAsyncPresenter.isSubmitted(20L), "sticky submitFailed must keep empty queue unpublished");
	}

	@Test
	void chainedTeardownAfterWorkerTimeoutFailsFast() {
		VulkanAsyncPresenter.workerWaitWarnNs = TimeUnit.MILLISECONDS.toNanos(30);
		VulkanAsyncPresenter.workerWaitTimeoutNs = TimeUnit.MILLISECONDS.toNanos(120);
		VulkanAsyncPresenter.hungTeardownTimeoutNs = TimeUnit.MILLISECONDS.toNanos(20);
		submitGate = new CountDownLatch(1);
		VulkanAsyncPresenter.enqueueSubmit(null, 21L);
		try {
			// First wait hits the normal timeout and arms workerTimedOut.
			assertThrows(IllegalStateException.class, VulkanAsyncPresenter::awaitIdle);
			// Three chained teardown waits must fail fast using hungTeardownTimeoutNs (~60 ms) instead of 3x normal (~360 ms).
			long chainedStart = System.nanoTime();
			for (int i = 0; i < 3; i++) {
				assertThrows(IllegalStateException.class, VulkanAsyncPresenter::awaitIdle);
			}
			long chainedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - chainedStart);
			assertTrue(chainedMs < 250L, "chained teardown waits took too long (expected ~60 ms): " + chainedMs + " ms");
			assertTrue(VulkanAsyncPresenter.isWorkerTimedOut(), "workerTimedOut must be armed after timeout");
		} finally {
			submitGate.countDown();
		}
		VulkanAsyncPresenter.awaitIdle();
		assertTrue(VulkanAsyncPresenter.isIdle());
		assertFalse(VulkanAsyncPresenter.isWorkerTimedOut(), "workerTimedOut must clear once lanes go idle");
	}

	@Test
	void workerTimedOutClearsEvenOnAlreadyIdleEarlyReturn() {
		VulkanAsyncPresenter.workerWaitWarnNs = TimeUnit.MILLISECONDS.toNanos(20);
		VulkanAsyncPresenter.workerWaitTimeoutNs = TimeUnit.MILLISECONDS.toNanos(60);
		VulkanAsyncPresenter.hungTeardownTimeoutNs = TimeUnit.MILLISECONDS.toNanos(20);
		submitGate = new CountDownLatch(1);
		VulkanAsyncPresenter.enqueueSubmit(null, 22L);
		assertThrows(IllegalStateException.class, VulkanAsyncPresenter::awaitIdle);
		assertTrue(VulkanAsyncPresenter.isWorkerTimedOut());
		submitGate.countDown();
		// Wait until worker finishes on its own so awaitIdle takes the fast early-return branch.
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
		while (!VulkanAsyncPresenter.isIdle() && System.nanoTime() < deadline) {
			sleep(5L);
		}
		assertTrue(VulkanAsyncPresenter.isIdle());
		VulkanAsyncPresenter.awaitIdle();
		assertFalse(VulkanAsyncPresenter.isWorkerTimedOut(), "early-return awaitIdle must clear stale workerTimedOut");
	}

	@Test
	void stickyTerminalSubmitErrorSurvivesAwaitIdleAndRejectsSubsequentEnqueuesAndAwaits() {
		IllegalStateException rootCause = new IllegalStateException("synthetic OOM/device-lost");
		submitFailure = rootCause;
		VulkanAsyncPresenter.enqueueSubmit(null, 30L);
		RuntimeException first = assertThrows(RuntimeException.class, VulkanAsyncPresenter::awaitIdle);
		assertEquals(rootCause, first);
		assertTrue(VulkanAsyncPresenter.isSubmitFailed());
		assertEquals(rootCause, VulkanAsyncPresenter.terminalSubmitError());

		// Subsequent enqueueSubmit must reject immediately with the retained original cause instead of silently dropping work.
		IllegalStateException onEnqueue = assertThrows(IllegalStateException.class,
			() -> VulkanAsyncPresenter.enqueueSubmit(null, 31L));
		assertEquals(rootCause, onEnqueue.getCause());

		// Subsequent awaitSubmitted on unpublished indices must also surface the retained original cause.
		IllegalStateException onAwait = assertThrows(IllegalStateException.class,
			() -> VulkanAsyncPresenter.awaitSubmitted(30L));
		assertEquals(rootCause, onAwait.getCause());
	}

	@Test
	void isSubmitPendingForTracksLiveLane0RetriesUntilPublishedOrFailed() throws Exception {
		submitGate = new CountDownLatch(1);
		VulkanAsyncPresenter.enqueueSubmit(null, 40L);
		try {
			assertTrue(VulkanAsyncPresenter.isSubmitPendingFor(40L), "live queued Lane 0 submit must report pending");
			assertFalse(VulkanAsyncPresenter.isSubmitPendingFor(Long.MIN_VALUE));
		} finally {
			submitGate.countDown();
		}
		VulkanAsyncPresenter.awaitSubmitted(40L);
		assertFalse(VulkanAsyncPresenter.isSubmitPendingFor(40L), "published submit must no longer report pending");
	}

	@Test
	void longWaitStreakNeedsConsecutiveLongWaits() {
		int streak = 0;
		for (int i = 0; i < VulkanAsyncPresenter.LONG_WAIT_STREAK + 3; i++) {
			streak = VulkanAsyncPresenter.nextLongWaitStreak(streak, VulkanAsyncPresenter.LONG_WAIT_NS);
		}
		assertEquals(VulkanAsyncPresenter.LONG_WAIT_STREAK, streak);
		assertEquals(0, VulkanAsyncPresenter.nextLongWaitStreak(streak, VulkanAsyncPresenter.LONG_WAIT_NS - 1));
	}

	private static void sleep(long ms) {
		if (ms <= 0L) return;
		try {
			Thread.sleep(ms);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	@SuppressWarnings("unchecked")
	private static <T> T allocate(Class<T> type) throws Exception {
		Field f = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
		f.setAccessible(true);
		Object unsafe = f.get(null);
		return (T) unsafe.getClass().getMethod("allocateInstance", Class.class).invoke(unsafe, type);
	}

	private static void setCaptureConfig(Supplier<EphemeraConfig> supplier) throws Throwable {
		Class<?> service = Class.forName("com.ephemera.render.pacing.CaptureOptimizationService");
		MethodHandles.privateLookupIn(service, MethodHandles.lookup())
			.findStatic(service, "setConfigSupplierForTest", MethodType.methodType(void.class, Supplier.class))
			.invoke(supplier);
	}
}
