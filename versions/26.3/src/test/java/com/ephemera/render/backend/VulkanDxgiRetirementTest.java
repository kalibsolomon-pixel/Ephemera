package com.ephemera.render.backend;

import com.ephemera.core.render.AcquireSemaphorePool;
import com.ephemera.platform.RenderPlatform;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanQueue;
import java.lang.reflect.Field;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkSubmitInfo2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class VulkanDxgiRetirementTest {
	@BeforeEach
	void setUp() {
		VulkanQueueWait.useTestOps(null);
		VulkanDxgiAsyncPresenter.resetForTest();
		VulkanAsyncPresenter.resetForTest();
	}

	@AfterEach
	void tearDown() throws Exception {
		VulkanQueueWait.useTestOps(null);
		VulkanDxgiAsyncPresenter.resetForTest();
		VulkanAsyncPresenter.stopWorkersForTest();
		VulkanAsyncPresenter.useTestHooks(null, null);
		VulkanAsyncPresenter.resetForTest();
	}

	@Test
	void permanentFallbackStillReapsRetiredImportsAndClearsGpuDrainTimeoutViaFrameHooks() {
		AtomicLong counter = new AtomicLong(4L);
		AtomicInteger destroyed = new AtomicInteger();
		VulkanDxgiAsyncPresenter.RetiredOps ops = new VulkanDxgiAsyncPresenter.RetiredOps() {
			@Override
			public int getCounter(VkDevice dev, long sem, long[] outVal) {
				outVal[0] = counter.get();
				return VK10.VK_SUCCESS;
			}

			@Override
			public void destroyImports(VkDevice dev, long[] imgs, long[] mems) {
				destroyed.incrementAndGet();
			}
		};

		VulkanAsyncPresenter.markGpuDrainTimedOut();
		VulkanDxgiAsyncPresenter.seedRetiredForTest(
			null, new long[]{11L, 12L}, new long[]{21L, 22L},
			new long[]{99L}, new long[]{10L}, true, ops);

		assertFalse(VulkanDxgiAsyncPresenter.isActive(), "permanent fallback must report inactive");
		assertTrue(VulkanDxgiAsyncPresenter.hasRetiredImports(), "retired imports must stay visible for polling");

		RenderPlatform.onRenderFrameEnd();
		assertEquals(0, destroyed.get());
		assertTrue(VulkanDxgiAsyncPresenter.hasRetiredImports());
		assertTrue(VulkanAsyncPresenter.isGpuDrainTimedOut());

		counter.set(10L);
		RenderPlatform.onRenderFrameEnd();
		assertEquals(1, destroyed.get(), "retired imports must be freed even after permanent fallback");
		assertFalse(VulkanDxgiAsyncPresenter.hasRetiredImports());
		assertFalse(VulkanAsyncPresenter.isGpuDrainTimedOut(), "gpuDrainTimedOut must clear once GPU catches up");
	}

	@Test
	void dxgiOnlyFallbackWithDrainedVulkanAllowsSubsequentDualQueueReconfigure() throws Exception {
		AtomicInteger waitIdleCalls = new AtomicInteger();
		VulkanAsyncPresenter.useTestHooks(new VulkanAsyncPresenter.Backend() {
			@Override public void submit(VulkanQueue.Submission submission) {}
			@Override public int present(VulkanAsyncPresenter.Jobs lane, VkQueue q, long sc, long sem, int img, long id) { return VK10.VK_SUCCESS; }
			@Override public long acquire(VulkanAsyncPresenter.Jobs lane, VkDevice dev, long sc, long sem) { return VulkanAsyncPresenter.pack(VK10.VK_SUCCESS, 0); }
			@Override public void waitQueueIdle(VkQueue q) { waitIdleCalls.incrementAndGet(); }
		}, () -> {});

		VkQueue dual = allocate(VkQueue.class);
		VulkanAsyncPresenter.setDualQueue(dual);

		AtomicInteger destroyed = new AtomicInteger();
		VulkanDxgiAsyncPresenter.RetiredOps ops = new VulkanDxgiAsyncPresenter.RetiredOps() {
			@Override public int getCounter(VkDevice dev, long sem, long[] outVal) { return VK10.VK_SUCCESS; }
			@Override public void destroyImports(VkDevice dev, long[] imgs, long[] mems) { destroyed.incrementAndGet(); }
		};

		VulkanAsyncPresenter.markGpuDrainTimedOut();
		VkDevice fakeDev = allocate(VkDevice.class);
		VulkanDxgiAsyncPresenter.simulateDxgiOnlyFallbackAfterVulkanDrainedForTest(
			fakeDev, new long[]{1L}, new long[]{2L}, ops);
		assertEquals(1, destroyed.get(), "drained imports should release immediately");
		assertFalse(VulkanDxgiAsyncPresenter.hasRetiredImports());
		assertFalse(VulkanAsyncPresenter.isGpuDrainTimedOut(), "DXGI-only fallback must not arm sticky gpuDrainTimedOut");

		VulkanAsyncPresenter.setDualQueue(null);
		assertEquals(1, waitIdleCalls.get());
		assertFalse(VulkanAsyncPresenter.isDualQueueActive());
	}

	@Test
	void workerTimelinePendingFramesCaptureRetiredImportsAndReapOnRecovery() throws Exception {
		AtomicLong counter = new AtomicLong(7L);
		AtomicInteger destroyed = new AtomicInteger();
		VulkanDxgiAsyncPresenter.RetiredOps ops = new VulkanDxgiAsyncPresenter.RetiredOps() {
			@Override
			public int getCounter(VkDevice dev, long sem, long[] outVal) {
				outVal[0] = counter.get();
				return VK10.VK_SUCCESS;
			}

			@Override
			public void destroyImports(VkDevice dev, long[] imgs, long[] mems) {
				destroyed.incrementAndGet();
			}
		};

		VkDevice fakeDev = allocate(VkDevice.class);
		long[] imgs = {1L, 2L, 3L, 4L};
		long[] mems = {11L, 12L, 13L, 14L};
		long[] slotSems = {500L, 500L, 500L, 500L};
		long[] slotVals = {9L, 10L, 7L, 8L};
		VulkanAsyncPresenter.markGpuDrainTimedOut();
		assertTrue(VulkanDxgiAsyncPresenter.simulateWorkerTimelinePendingCaptureForTest(
			fakeDev, imgs, mems, slotSems, slotVals, 6L, 4L, ops));
		assertTrue(VulkanDxgiAsyncPresenter.hasRetiredImports());

		counter.set(9L);
		RenderPlatform.onRenderFrameEnd();
		assertEquals(0, destroyed.get());
		assertTrue(VulkanDxgiAsyncPresenter.hasRetiredImports());
		assertTrue(VulkanAsyncPresenter.isGpuDrainTimedOut());

		counter.set(10L);
		RenderPlatform.onRenderFrameEnd();
		assertEquals(1, destroyed.get());
		assertFalse(VulkanDxgiAsyncPresenter.hasRetiredImports());
		assertFalse(VulkanAsyncPresenter.isGpuDrainTimedOut());
	}

	@Test
	void delayedWorkerAfterShutdownStopMakesZeroVulkanCalls() throws Exception {
		AtomicInteger getCounterCalls = new AtomicInteger();
		AtomicInteger waitCalls = new AtomicInteger();
		VulkanDxgiAsyncPresenter.WorkerTimelineOps ops = new VulkanDxgiAsyncPresenter.WorkerTimelineOps() {
			@Override
			public int getCounter(VkDevice dev, long sem, long counterAddr, long[] outVal) {
				getCounterCalls.incrementAndGet();
				outVal[0] = 100L;
				return VK10.VK_SUCCESS;
			}

			@Override
			public int waitSemaphore(VkDevice dev, long sem, long targetVal, long semAddr, long valAddr, long waitInfoAddr, long sliceNs) {
				waitCalls.incrementAndGet();
				return VK10.VK_SUCCESS;
			}
		};

		long[] sems = {500L, 500L, 500L, 500L};
		VulkanDxgiAsyncPresenter.WorkerTimelineHook hook = new VulkanDxgiAsyncPresenter.WorkerTimelineHook(
			null, 3, sems, ops, 0L, 5_000_000L, 50_000_000L, false);

		AtomicBoolean stopFlag = new AtomicBoolean(true);
		assertFalse(hook.awaitReady(1, 2L, 10L, stopFlag));
		assertEquals(0, getCounterCalls.get(), "stopFlag must abort before first vkGetSemaphoreCounterValue");
		assertEquals(0, waitCalls.get());
		assertFalse(VulkanDxgiAsyncPresenter.workerVkTimedOutForTest());
		assertFalse(VulkanDxgiAsyncPresenter.workerVkFatalErrorForTest());

		assertTrue(hook.closeVulkanAccess(0L), "idle hook must close immediately without blocking");
		stopFlag.set(false);
		assertFalse(hook.awaitReady(1, 2L, 10L, stopFlag));
		assertEquals(0, getCounterCalls.get(), "closed hook must never execute vkGetSemaphoreCounterValue");
		assertEquals(0, waitCalls.get());
	}

	@Test
	void inProgressWorkerVulkanWaitBlocksShutdownInterlockUntilNativeCallReturns() throws Exception {
		CountDownLatch enteredWait = new CountDownLatch(1);
		CountDownLatch releaseWait = new CountDownLatch(1);
		AtomicInteger getCounterCalls = new AtomicInteger();
		AtomicInteger waitCalls = new AtomicInteger();
		VulkanDxgiAsyncPresenter.WorkerTimelineOps ops = new VulkanDxgiAsyncPresenter.WorkerTimelineOps() {
			@Override
			public int getCounter(VkDevice dev, long sem, long counterAddr, long[] outVal) {
				getCounterCalls.incrementAndGet();
				outVal[0] = 0L;
				return VK10.VK_SUCCESS;
			}

			@Override
			public int waitSemaphore(VkDevice dev, long sem, long targetVal, long semAddr, long valAddr, long waitInfoAddr, long sliceNs) {
				waitCalls.incrementAndGet();
				enteredWait.countDown();
				try {
					releaseWait.await(5, TimeUnit.SECONDS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
				return VK10.VK_TIMEOUT;
			}
		};

		long[] sems = {500L, 500L, 500L, 500L};
		VulkanDxgiAsyncPresenter.WorkerTimelineHook hook = new VulkanDxgiAsyncPresenter.WorkerTimelineHook(
			null, 3, sems, ops, 0L, 5_000_000L, 2_000_000_000L, false);
		AtomicBoolean stopFlag = new AtomicBoolean(false);
		AtomicBoolean workerResult = new AtomicBoolean(true);

		Thread worker = new Thread(() -> workerResult.set(hook.awaitReady(0, 1L, 10L, stopFlag)), "Test-VkDxgiWorker");
		worker.setDaemon(true);
		worker.start();
		try {
			assertTrue(enteredWait.await(5, TimeUnit.SECONDS), "worker should enter native waitSemaphore");
			assertTrue(hook.isWaitingInVulkan(), "hook must report waitingInVulkan while blocked in waitSemaphore");

			stopFlag.set(true);
			hook.beginClose();
			assertFalse(hook.closeVulkanAccess(25_000_000L), "closeVulkanAccess must fail while native Vulkan wait is still in flight");
			VulkanDxgiAsyncPresenter.registerLingeringHookForTest(hook);
			assertTrue(VulkanDxgiAsyncPresenter.hasLingeringVulkanHooksForTest());

			assertThrows(IllegalStateException.class,
				() -> VulkanDxgiAsyncPresenter.ensureWorkerVulkanStoppedForShutdown(30_000_000L));
			assertTrue(VulkanDxgiAsyncPresenter.hasLingeringVulkanHooksForTest());

			releaseWait.countDown();
			worker.join(5_000L);
			assertFalse(worker.isAlive());
			assertFalse(workerResult.get());

			VulkanDxgiAsyncPresenter.ensureWorkerVulkanStoppedForShutdown(1_000_000_000L);
			assertFalse(VulkanDxgiAsyncPresenter.hasLingeringVulkanHooksForTest());
			int callsBeforeRetry = getCounterCalls.get() + waitCalls.get();
			assertFalse(hook.awaitReady(1, 2L, 11L, new AtomicBoolean(false)));
			assertEquals(callsBeforeRetry, getCounterCalls.get() + waitCalls.get(),
				"closed hook must never touch Vulkan after interlock release");
		} finally {
			releaseWait.countDown();
			worker.join(5_000L);
		}
	}

	@Test
	void workerTimelineHookDistinguishesTimeoutFromFatalVkErrorAndTransientRecoveryEscalatesAtStrikeThree() throws Exception {
		long[] sems = {500L, 500L, 500L, 500L};
		VulkanDxgiAsyncPresenter.WorkerTimelineOps timeoutOps = new VulkanDxgiAsyncPresenter.WorkerTimelineOps() {
			@Override public int getCounter(VkDevice dev, long sem, long counterAddr, long[] outVal) { outVal[0] = 0L; return VK10.VK_SUCCESS; }
			@Override public int waitSemaphore(VkDevice dev, long sem, long targetVal, long semAddr, long valAddr, long waitInfoAddr, long sliceNs) { return VK10.VK_TIMEOUT; }
		};
		VulkanDxgiAsyncPresenter.WorkerTimelineHook timeoutHook = new VulkanDxgiAsyncPresenter.WorkerTimelineHook(
			null, 3, sems, timeoutOps, 0L, 2_000_000L, 6_000_000L, false);
		assertFalse(timeoutHook.awaitReady(0, 1L, 10L, new AtomicBoolean(false)));
		assertTrue(VulkanDxgiAsyncPresenter.workerVkTimedOutForTest());
		assertFalse(VulkanDxgiAsyncPresenter.workerVkFatalErrorForTest());

		VulkanDxgiAsyncPresenter.resetForTest();
		VulkanDxgiAsyncPresenter.WorkerTimelineOps fatalOps = new VulkanDxgiAsyncPresenter.WorkerTimelineOps() {
			@Override public int getCounter(VkDevice dev, long sem, long counterAddr, long[] outVal) { return VK10.VK_ERROR_DEVICE_LOST; }
			@Override public int waitSemaphore(VkDevice dev, long sem, long targetVal, long semAddr, long valAddr, long waitInfoAddr, long sliceNs) { return VK10.VK_ERROR_DEVICE_LOST; }
		};
		VulkanDxgiAsyncPresenter.WorkerTimelineHook fatalHook = new VulkanDxgiAsyncPresenter.WorkerTimelineHook(
			null, 3, sems, fatalOps, 0L, 2_000_000L, 6_000_000L, false);
		assertFalse(fatalHook.awaitReady(0, 1L, 10L, new AtomicBoolean(false)));
		assertFalse(VulkanDxgiAsyncPresenter.workerVkTimedOutForTest());
		assertTrue(VulkanDxgiAsyncPresenter.workerVkFatalErrorForTest());

		assertTrue(VulkanDxgiAsyncPresenter.canRecoverWorkerTimelineTimeout(1, false, true, false, true, true, false, 1));
		assertTrue(VulkanDxgiAsyncPresenter.canRecoverWorkerTimelineTimeout(1, false, false, true, true, true, false, 2));
		assertFalse(VulkanDxgiAsyncPresenter.canRecoverWorkerTimelineTimeout(1, true, true, false, true, true, false, 1));
		assertFalse(VulkanDxgiAsyncPresenter.canRecoverWorkerTimelineTimeout(1, false, true, false, false, true, false, 1));
		assertFalse(VulkanDxgiAsyncPresenter.canRecoverWorkerTimelineTimeout(1, false, true, false, true, false, false, 1));
		assertFalse(VulkanDxgiAsyncPresenter.canRecoverWorkerTimelineTimeout(1, false, true, false, true, true, true, 1));
		assertFalse(VulkanDxgiAsyncPresenter.canRecoverWorkerTimelineTimeout(1, false, true, false, true, true, false, 3));

		VulkanDxgiAsyncPresenter.resetForTest();
		AtomicLong counter = new AtomicLong(4L);
		AtomicInteger destroyed = new AtomicInteger();
		VulkanDxgiAsyncPresenter.RetiredOps retiredOps = new VulkanDxgiAsyncPresenter.RetiredOps() {
			@Override public int getCounter(VkDevice dev, long sem, long[] outVal) { outVal[0] = counter.get(); return VK10.VK_SUCCESS; }
			@Override public void destroyImports(VkDevice dev, long[] imgs, long[] mems) { destroyed.incrementAndGet(); }
		};
		VkDevice fakeDev = allocate(VkDevice.class);
		long[] slotSems = {500L, 500L, 500L, 500L};
		long[] slotVals = {9L, 10L, 7L, 8L};

		assertTrue(VulkanDxgiAsyncPresenter.simulateWorkerTimelineTransientRecoveryForTest(
			fakeDev, new long[]{1L, 2L, 3L, 4L}, new long[]{11L, 12L, 13L, 14L}, slotSems, slotVals, 6L, 4L, true, true, retiredOps));
		assertFalse(VulkanDxgiAsyncPresenter.isPermanentFallbackForTest());
		assertTrue(VulkanDxgiAsyncPresenter.cooldownUntilNsForTest() > 0L);
		assertTrue(VulkanDxgiAsyncPresenter.hasRetiredImports());
		counter.set(10L);
		RenderPlatform.onRenderFrameEnd();
		assertEquals(1, destroyed.get());
		assertFalse(VulkanDxgiAsyncPresenter.hasRetiredImports());

		counter.set(4L);
		assertTrue(VulkanDxgiAsyncPresenter.simulateWorkerTimelineTransientRecoveryForTest(
			fakeDev, new long[]{5L, 6L, 7L, 8L}, new long[]{15L, 16L, 17L, 18L}, slotSems, slotVals, 6L, 4L, true, true, retiredOps));
		assertFalse(VulkanDxgiAsyncPresenter.isPermanentFallbackForTest());
		assertEquals(2, VulkanDxgiAsyncPresenter.transientDrainFailuresForTest());
		counter.set(10L);
		RenderPlatform.onRenderFrameEnd();
		assertEquals(2, destroyed.get());

		counter.set(4L);
		assertFalse(VulkanDxgiAsyncPresenter.simulateWorkerTimelineTransientRecoveryForTest(
			fakeDev, new long[]{9L, 10L, 11L, 12L}, new long[]{19L, 20L, 21L, 22L}, slotSems, slotVals, 6L, 4L, true, true, retiredOps));
		assertTrue(VulkanDxgiAsyncPresenter.isPermanentFallbackForTest());
		assertTrue(VulkanDxgiAsyncPresenter.hasRetiredImports());
		counter.set(10L);
		RenderPlatform.onRenderFrameEnd();
		assertEquals(3, destroyed.get());
		assertFalse(VulkanDxgiAsyncPresenter.hasRetiredImports());
	}

	@Test
	void lateWorkerFatalVulkanErrorDuringTeardownForcesPermanentFallback() throws Exception {
		AtomicInteger destroyed = new AtomicInteger();
		VulkanDxgiAsyncPresenter.RetiredOps ops = new VulkanDxgiAsyncPresenter.RetiredOps() {
			@Override public int getCounter(VkDevice dev, long sem, long[] outVal) { return VK10.VK_ERROR_DEVICE_LOST; }
			@Override public void destroyImports(VkDevice dev, long[] imgs, long[] mems) { destroyed.incrementAndGet(); }
		};
		VulkanDevice fakeOwner = allocate(VulkanDevice.class);
		VkDevice fakeDev = allocate(VkDevice.class);
		long[] slotSems = {500L, 500L, 500L, 500L};
		long[] slotVals = {9L, 10L, 7L, 8L};

		assertTrue(VulkanDxgiAsyncPresenter.simulateLateFatalErrorDuringTransientTeardownForTest(
			fakeOwner, fakeDev, new long[]{1L, 2L, 3L, 4L}, new long[]{11L, 12L, 13L, 14L},
			slotSems, slotVals, 6L, 4L, ops),
			"late workerVkFatalError observed after worker join must force permanentFallback");
		assertTrue(VulkanDxgiAsyncPresenter.isPermanentFallbackForTest());
		assertEquals(0L, VulkanDxgiAsyncPresenter.cooldownUntilNsForTest(),
			"permanent fallback from late fatal error must not arm transient cooldown");
		assertEquals(0, destroyed.get(), "imports must not be destroyed after a fatal Vulkan device error");
		assertFalse(VulkanDxgiAsyncPresenter.workerVkFatalErrorForTest(), "flag resets cleanly after teardown");
	}

	@Test
	void syncAcquireTimeoutMapsToRecoverableOutOfDateAndDefaultsToOneSecond() {
		assertEquals(1_000_000_000L, VulkanAsyncPresenter.acquireTimeoutNs());
		assertEquals(KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR, VulkanAsyncPresenter.mapSyncAcquireResult(VK12.VK_TIMEOUT));
		assertEquals(VK12.VK_SUCCESS, VulkanAsyncPresenter.mapSyncAcquireResult(VK12.VK_SUCCESS));
		assertEquals(KHRSwapchain.VK_SUBOPTIMAL_KHR, VulkanAsyncPresenter.mapSyncAcquireResult(KHRSwapchain.VK_SUBOPTIMAL_KHR));
		assertEquals(VK12.VK_ERROR_DEVICE_LOST, VulkanAsyncPresenter.mapSyncAcquireResult(VK12.VK_ERROR_DEVICE_LOST));
	}

	@Test
	void handoffInvalidationTriggersWhenDrainFailsOrConsumesAllSpareImages() {
		assertTrue(VulkanAsyncPresenter.shouldInvalidateSwapchainAfterDrain(-1, 6, 2));
		assertFalse(VulkanAsyncPresenter.shouldInvalidateSwapchainAfterDrain(0, 6, 2));
		assertFalse(VulkanAsyncPresenter.shouldInvalidateSwapchainAfterDrain(1, 6, 2));
		assertFalse(VulkanAsyncPresenter.shouldInvalidateSwapchainAfterDrain(3, 6, 2));
		assertTrue(VulkanAsyncPresenter.shouldInvalidateSwapchainAfterDrain(4, 6, 2));
		assertTrue(VulkanAsyncPresenter.shouldInvalidateSwapchainAfterDrain(1, 3, 2));
		assertTrue(VulkanAsyncPresenter.shouldInvalidateSwapchainAfterDrain(1, 2, 2));
	}

	@Test
	void slowWsiWarningsAreRateLimitedToFiveSecondCooldown() {
		long t0 = 10_000_000_000L;
		assertTrue(VulkanAsyncPresenter.shouldLogSlowWsi(t0));
		assertFalse(VulkanAsyncPresenter.shouldLogSlowWsi(t0 + 1_000_000_000L));
		assertFalse(VulkanAsyncPresenter.shouldLogSlowWsi(t0 + 4_999_999_999L));
		assertTrue(VulkanAsyncPresenter.shouldLogSlowWsi(t0 + 5_000_000_000L));
		assertFalse(VulkanAsyncPresenter.shouldLogSlowWsi(t0 + 5_000_000_001L));
	}

	@Test
	void boundedQueueWaitRetainsTimedOutFenceReapsOnRecoveryAndDestroysUnusedFenceOnSubmitFailure() throws Exception {
		VkDevice fakeDev = allocate(VkDevice.class);
		VkQueue fakeQueue = allocate(VkQueue.class);
		AtomicLong nextFence = new AtomicLong(100L);
		AtomicInteger submitResult = new AtomicInteger(VK10.VK_SUCCESS);
		AtomicInteger waitResult = new AtomicInteger(VK10.VK_TIMEOUT);
		AtomicInteger statusResult = new AtomicInteger(VK10.VK_NOT_READY);
		AtomicInteger destroyed = new AtomicInteger();
		AtomicLong clock = new AtomicLong(1_000_000L);

		VulkanQueueWait.useTestOps(new VulkanQueueWait.Ops() {
			@Override public long createFence(VkDevice dev) { return nextFence.incrementAndGet(); }
			@Override public int submit(VkQueue q, VkSubmitInfo2.Buffer s, long f) { return submitResult.get(); }
			@Override public int waitFence(VkDevice d, long f, long timeoutNs) {
				clock.addAndGet(timeoutNs);
				return waitResult.get();
			}
			@Override public int getFenceStatus(VkDevice d, long f) { return statusResult.get(); }
			@Override public void destroyFence(VkDevice d, long f) { destroyed.incrementAndGet(); }
			@Override public long nanoTime() { return clock.get(); }
		});

		submitResult.set(VK10.VK_ERROR_OUT_OF_DEVICE_MEMORY);
		assertEquals(VulkanQueueWait.Result.SUBMIT_FAILED,
			VulkanQueueWait.waitQueueBounded(fakeDev, fakeQueue, null, 100_000_000L, "test-oom"));
		assertEquals(1, destroyed.get(), "unused fence must be destroyed on submit failure");
		assertFalse(VulkanQueueWait.hasPendingFences());

		submitResult.set(VK10.VK_SUCCESS);
		waitResult.set(VK10.VK_TIMEOUT);
		assertEquals(VulkanQueueWait.Result.TIMEOUT,
			VulkanQueueWait.waitQueueBounded(fakeDev, fakeQueue, null, 100_000_000L, "test-timeout"));
		assertEquals(1, destroyed.get(), "timed-out in-flight fence must NOT be destroyed");
		assertTrue(VulkanQueueWait.hasPendingFences());
		assertEquals(1, VulkanQueueWait.pendingFenceCountForTest());

		VulkanAsyncPresenter.markGpuDrainTimedOut();
		VulkanAsyncPresenter.clearGpuDrainTimedOut();
		assertTrue(VulkanQueueWait.hasPendingFences(), "DXGI timeout clear must not erase pending VulkanQueueWait fences");

		waitResult.set(VK10.VK_SUCCESS);
		statusResult.set(VK10.VK_SUCCESS);
		assertTrue(VulkanQueueWait.awaitPendingFences(100_000_000L));
		assertEquals(2, destroyed.get(), "reaped fence must be destroyed once VK_SUCCESS is confirmed");
		assertFalse(VulkanQueueWait.hasPendingFences());

		waitResult.set(VK10.VK_ERROR_DEVICE_LOST);
		assertEquals(VulkanQueueWait.Result.ERROR,
			VulkanQueueWait.waitQueueBounded(fakeDev, fakeQueue, null, 100_000_000L, "test-devlost"));
		assertEquals(2, destroyed.get(), "errored fence must NOT be destroyed");
		assertTrue(VulkanQueueWait.hasPendingFences());
		assertFalse(VulkanQueueWait.awaitPendingFences(100_000_000L));
	}

	@Test
	void dualQueueTeardownRecoversAfterGpuStallWithoutCrashingAndFailsCleanlyOnlyIfStillWedged() throws Exception {
		AtomicInteger waitCalls = new AtomicInteger();
		AtomicInteger failWait = new AtomicInteger(0);
		VulkanAsyncPresenter.useTestHooks(new VulkanAsyncPresenter.Backend() {
			@Override public void submit(VulkanQueue.Submission submission) {}
			@Override public int present(VulkanAsyncPresenter.Jobs lane, VkQueue q, long sc, long sem, int img, long id) { return VK10.VK_SUCCESS; }
			@Override public long acquire(VulkanAsyncPresenter.Jobs lane, VkDevice dev, long sc, long sem) { return VulkanAsyncPresenter.pack(VK10.VK_SUCCESS, 0); }
			@Override public void waitQueueIdle(VkQueue q) {
				waitCalls.incrementAndGet();
				if (failWait.get() != 0) {
					throw new IllegalStateException("Bounded dual-queue wait failed (TIMEOUT)");
				}
			}
		}, () -> {});

		VkQueue dual = allocate(VkQueue.class);
		VulkanAsyncPresenter.setDualQueue(dual);
		VulkanAsyncPresenter.markGpuDrainTimedOut();
		VulkanAsyncPresenter.setDualQueue(null);
		assertEquals(1, waitCalls.get());
		assertFalse(VulkanAsyncPresenter.isDualQueueActive());

		VulkanAsyncPresenter.resetForTest();
		VulkanAsyncPresenter.setDualQueue(dual);
		failWait.set(1);
		assertThrows(IllegalStateException.class, () -> VulkanAsyncPresenter.setDualQueue(null));
		assertFalse(VulkanAsyncPresenter.isDualQueueActive(), "dualQueue must be cleared even after failed teardown wait");
	}

	@Test
	void failedLiveAcquireDrainPreservesSignaledSemaphoresUntilRetrySubmissionSucceeds() throws Exception {
		VkDevice fakeDev = allocate(VkDevice.class);
		VkQueue fakeQueue = allocate(VkQueue.class);
		long[] rawSemaphores = {1001L, 1002L, 1003L, 1004L};
		AcquireSemaphorePool pool = new AcquireSemaphorePool(rawSemaphores.length);
		int semA = pool.reserve(0L);
		int semB = pool.reserve(0L);
		pool.acquired(semA, true);
		pool.acquired(semB, true);
		assertTrue(pool.busy(semA, 0L) && pool.busy(semB, 0L));

		AtomicLong nextFence = new AtomicLong(500L);
		AtomicInteger fenceCreateOk = new AtomicInteger(0);
		AtomicInteger submitRes = new AtomicInteger(VK10.VK_ERROR_OUT_OF_DEVICE_MEMORY);
		AtomicInteger waitRes = new AtomicInteger(VK10.VK_SUCCESS);
		AtomicInteger submittedWaitCount = new AtomicInteger();
		long[] submittedSems = new long[4];
		AtomicLong clock = new AtomicLong(1_000_000L);

		VulkanQueueWait.useTestOps(new VulkanQueueWait.Ops() {
			@Override public long createFence(VkDevice dev) {
				return fenceCreateOk.get() != 0 ? nextFence.incrementAndGet() : 0L;
			}
			@Override public int submit(VkQueue q, VkSubmitInfo2.Buffer s, long f) {
				if (s != null && s.pWaitSemaphoreInfos() != null) {
					var waits = s.pWaitSemaphoreInfos();
					submittedWaitCount.set(waits.remaining());
					for (int i = 0; i < waits.remaining(); i++) {
						submittedSems[i] = waits.get(i).semaphore();
					}
				}
				return submitRes.get();
			}
			@Override public int waitFence(VkDevice d, long f, long timeoutNs) {
				clock.addAndGet(timeoutNs);
				return waitRes.get();
			}
			@Override public int getFenceStatus(VkDevice d, long f) { return VK10.VK_SUCCESS; }
			@Override public void destroyFence(VkDevice d, long f) {}
			@Override public long nanoTime() { return clock.get(); }
		});

		VulkanQueueWait.AcquireDrainBuffer buf = new VulkanQueueWait.AcquireDrainBuffer();
		buf.record(semA);
		buf.record(semB);
		buf.record(semA);

		assertEquals(-1, buf.drain(fakeDev, fakeQueue, rawSemaphores, 100_000_000L, pool));
		assertEquals(2, buf.pendingCount(), "fence-create failure must retain signaled semaphore indices");
		assertFalse(buf.canIdlePool());
		assertTrue(pool.busy(semA, 0L) && pool.busy(semB, 0L));

		fenceCreateOk.set(1);
		submitRes.set(VK10.VK_ERROR_OUT_OF_DEVICE_MEMORY);
		assertEquals(-1, buf.drain(fakeDev, fakeQueue, rawSemaphores, 100_000_000L, pool));
		assertEquals(2, buf.pendingCount(), "submit failure must retain signaled semaphore indices for recreation retry");
		assertFalse(buf.canIdlePool());
		assertTrue(pool.busy(semA, 0L) && pool.busy(semB, 0L));

		submitRes.set(VK10.VK_SUCCESS);
		assertEquals(2, buf.drain(fakeDev, fakeQueue, rawSemaphores, 100_000_000L, pool));
		assertEquals(2, submittedWaitCount.get());
		assertEquals(rawSemaphores[semA], submittedSems[0]);
		assertEquals(rawSemaphores[semB], submittedSems[1]);
		assertEquals(0, buf.pendingCount());
		assertTrue(buf.canIdlePool());
		assertFalse(pool.busy(semA, 0L));
		assertFalse(pool.busy(semB, 0L));
	}

	@SuppressWarnings("unchecked")
	private static <T> T allocate(Class<T> type) throws Exception {
		Field f = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
		f.setAccessible(true);
		Object unsafe = f.get(null);
		return (T) unsafe.getClass().getMethod("allocateInstance", Class.class).invoke(unsafe, type);
	}
}
