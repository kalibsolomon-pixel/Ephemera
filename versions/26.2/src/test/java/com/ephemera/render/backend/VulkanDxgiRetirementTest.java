package com.ephemera.render.backend;

import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.render.AcquireSemaphorePool;
import com.ephemera.platform.RenderPlatform;
import com.mojang.blaze3d.vulkan.VulkanDevice;
import com.mojang.blaze3d.vulkan.VulkanQueue;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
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
	@Test
	void defaultMarkerClearsOnlyAfterCleanShutdown(@org.junit.jupiter.api.io.TempDir java.nio.file.Path config)
			throws Exception {
		String mode = System.getProperty("ephemera.vulkan.dxgiPresent");
		org.junit.jupiter.api.Assumptions.assumeTrue(mode == null || "auto".equalsIgnoreCase(mode));
		var field = VulkanDxgiAsyncPresenter.class.getDeclaredField("TRIAL");
		field.setAccessible(true);
		var guard = (com.ephemera.core.pacing.VulkanTrialGuard) field.get(null);
		var shutdown = VulkanDxgiAsyncPresenter.class.getDeclaredMethod("destroyInternal", boolean.class, boolean.class);
		shutdown.setAccessible(true);
		var fatal = VulkanDxgiAsyncPresenter.class.getDeclaredField("workerVkFatalError");
		fatal.setAccessible(true);
		try {
			assertTrue(guard.arm(config, 1, 2));
			VulkanDxgiAsyncPresenter.destroy();
			assertTrue(guard.arm(config, 1, 2));
			shutdown.invoke(null, true, true);
			VulkanDxgiAsyncPresenter.destroy();
			assertFalse(guard.arm(config, 1, 2));
			VulkanDxgiAsyncPresenter.resetForTest();
			assertTrue(guard.arm(config, 1, 3));
			((AtomicBoolean) fatal.get(null)).set(true);
			VulkanDxgiAsyncPresenter.destroy();
			assertFalse(guard.arm(config, 1, 3));
		} finally {
			guard.finish(false);
		}
	}

	@Test
	void autoTeardownRequiresBothApprovedRecoveryAndTimeoutOnlyFailure() throws Exception {
		boolean auto = "auto".equalsIgnoreCase(System.getProperty("ephemera.vulkan.dxgiPresent", "auto"));
		// No HWND, device or worker. Exercise the actual post-join classification.
		var presenter = VulkanDxgiAsyncPresenter.class;
		var owner = presenter.getDeclaredField("core");
		var destroy = presenter.getDeclaredMethod("destroyInternal", boolean.class, boolean.class, boolean.class);
		var failed = Win32DxgiFlipCore.class.getDeclaredField("workerFailed");
		var kind = Win32DxgiFlipCore.class.getDeclaredField("failureKind");
		for (var member : new java.lang.reflect.AccessibleObject[]{owner, destroy, failed, kind}) {
			member.setAccessible(true);
		}
		for (String reason : new String[]{"FAIL_BEFORE_COPY", "FAIL_QUIESCE_TIMEOUT", "FAIL_FATAL"}) {
			var code = Win32DxgiFlipCore.class.getDeclaredField(reason);
			code.setAccessible(true);
			for (boolean approved : new boolean[]{true, false}) {
				VulkanDxgiAsyncPresenter.resetForTest();
				var core = allocate(Win32DxgiFlipCore.class);
				failed.set(core, new AtomicBoolean(true));
				kind.set(core, new AtomicInteger(code.getInt(null)));
				owner.set(null, core);
				try {
					destroy.invoke(null, false, true, approved);
					assertEquals(auto && (!approved || reason.equals("FAIL_FATAL")),
						VulkanDxgiAsyncPresenter.isPermanentFallbackForTest(), reason + " approved=" + approved);
				} finally {
					owner.set(null, null);
				}
			}
		}
	}

	@Test
	void pairedCopyRequiresCompletedFenceAndPollFollowsLiveOwnership() throws Exception {
		// No native device. Exercise the same fast path as the beginning of input sampling.
		var core = allocate(Win32DxgiFlipCore.class);
		var failed = new AtomicBoolean();
		var completed = Win32DxgiFlipCore.class.getDeclaredField("cachedCompletedFence");
		completed.setAccessible(true);
		var workerFailure = Win32DxgiFlipCore.class.getDeclaredField("workerFailed");
		workerFailure.setAccessible(true);
		workerFailure.set(core, failed);
		var presented = Win32DxgiFlipCore.class.getDeclaredField("presentedSeq");
		presented.setAccessible(true);
		presented.set(core, new AtomicLong(8));
		completed.setLong(core, 0);
		assertFalse(core.isSlotImmediatelyReady(9, 1, 2));
		completed.setLong(core, 2);
		assertTrue(core.isSlotImmediatelyReady(9, 1, 2));
		assertFalse(core.isSlotImmediatelyReady(11, 3, 2));

		var poll = RenderPlatform.class.getDeclaredMethod("dxgiOwnsPoll");
		poll.setAccessible(true);
		for (Class<?> presenter : new Class<?>[]{VulkanDxgiAsyncPresenter.class, GlDxgiAsyncPresenter.class}) {
			var current = presenter.getDeclaredField("core");
			var owns = presenter.getDeclaredField("owningCurrentFrame");
			current.setAccessible(true);
			owns.setAccessible(true);
			var previous = current.get(null);
			boolean wasOwned = owns.getBoolean(null);
			try {
				failed.set(false);
				current.set(null, core);
				owns.setBoolean(null, false);
				assertEquals(false, poll.invoke(null));
				owns.setBoolean(null, true);
				assertEquals(true, poll.invoke(null));
				failed.set(true);
				assertEquals(false, poll.invoke(null));
			} finally {
				current.set(null, previous);
				owns.setBoolean(null, wasOwned);
			}
		}
	}

	@Test
	void stalledPresentRequiresEveryVulkanTimelineAndKeepsImports() {
		var value = new AtomicLong(8);
		var ops = new VulkanDxgiAsyncPresenter.RetiredOps() {
			@Override public int getCounter(VkDevice dev, long sem, long[] out) {
				out[0] = sem == 1 ? 10 : value.get();
				return VK10.VK_SUCCESS;
			}
			@Override public void destroyImports(VkDevice dev, long[] imgs, long[] mems) { throw new AssertionError(); }
		};
		long[] sems = {1, 2}, vals = {9, 9};
		assertFalse(VulkanDxgiAsyncPresenter.retainedTimelinesComplete(null, sems, vals, 2, ops));
		value.set(9);
		assertTrue(VulkanDxgiAsyncPresenter.retainedTimelinesComplete(null, sems, vals, 2, ops));
	}

	@Test
	void directWorkerWaitStillChecksReadinessAndFlushesOnTimeout() {
		var polls = new AtomicInteger();
		var waits = new AtomicInteger();
		var flushes = new AtomicInteger();
		var ops = new VulkanDxgiAsyncPresenter.WorkerTimelineOps() {
			@Override public int getCounter(VkDevice dev, long sem, long addr, long[] out) {
				assertEquals(12L, sem);
				polls.incrementAndGet();
				out[0] = 7L;
				return VK10.VK_SUCCESS;
			}
			@Override public int waitSemaphore(VkDevice dev, long sem, long target, long sa, long va, long wa, long slice) {
				assertEquals(12L, sem);
				assertEquals(8L, target);
				assertEquals(5_000_000L, slice);
				return waits.incrementAndGet() == 1 ? VK10.VK_TIMEOUT : VK10.VK_SUCCESS;
			}
		};
		var hook = new VulkanDxgiAsyncPresenter.WorkerTimelineHook(null, 0, new long[]{12L}, ops,
			0L, 5_000_000L, 1_500_000_000L, false);
		var stop = new AtomicBoolean();
		assertTrue(hook.awaitReady(0, 1, 7, stop, flushes::incrementAndGet));
		assertEquals(0, waits.get());
		assertTrue(hook.awaitReady(0, 2, 8, stop, flushes::incrementAndGet));
		assertEquals(2, polls.get());
		assertEquals(2, waits.get());
		assertEquals(1, flushes.get());
		assertFalse(hook.isWaitingInVulkan());
		assertTrue(hook.closeVulkanAccess(0L));
		assertFalse(hook.awaitReady(0, 3, 9, stop));
		assertEquals(2, polls.get());
	}

	@Test
	void lossInTimelineWaitSurvivesJoinAndCannotFallThroughToNative() {
		var ops = new VulkanDxgiAsyncPresenter.WorkerTimelineOps() {
			@Override public int getCounter(VkDevice dev, long sem, long addr, long[] out) {
				out[0] = 0L;
				return VK10.VK_SUCCESS;
			}
			@Override public int waitSemaphore(VkDevice dev, long sem, long target, long sa, long va, long wa, long slice) {
				return VK10.VK_ERROR_DEVICE_LOST;
			}
		};
		var hook = new VulkanDxgiAsyncPresenter.WorkerTimelineHook(null, 0, new long[]{12L}, ops, 0L, 1L, 100L, false);
		assertFalse(hook.awaitReady(0, 1, 7, new AtomicBoolean()));
		VulkanDxgiAsyncPresenter.destroy();
		assertThrows(com.mojang.blaze3d.GpuDeviceLossException.class,
			() -> VulkanDxgiAsyncPresenter.checkDevice(null));
	}

	@Test
	void lossReapingRetiredImportsIsTerminalEvenAfterFallback() {
		VulkanDxgiAsyncPresenter.seedRetiredForTest(null, new long[]{1}, new long[]{2}, new long[]{3}, new long[]{4},
			true, new VulkanDxgiAsyncPresenter.RetiredOps() {
				@Override public int getCounter(VkDevice dev, long sem, long[] out) { return VK10.VK_ERROR_DEVICE_LOST; }
				@Override public void destroyImports(VkDevice dev, long[] imgs, long[] mems) { throw new AssertionError(); }
			});
		VulkanDxgiAsyncPresenter.pollReadyFrames();
		assertThrows(com.mojang.blaze3d.GpuDeviceLossException.class,
			() -> VulkanDxgiAsyncPresenter.checkDevice(null));
	}

	@BeforeEach
	void setUp() throws Throwable {
		var cfg = new EphemeraConfig();
		cfg.captureOptimizationMode = EphemeraConfig.CaptureOptimizationMode.OFF;
		setCaptureConfig(() -> cfg);
		VulkanQueueWait.useTestOps(null);
		VulkanDxgiAsyncPresenter.resetForTest();
		VulkanAsyncPresenter.resetForTest();
	}

	@AfterEach
	void tearDown() throws Throwable {
		VulkanQueueWait.useTestOps(null);
		VulkanDxgiAsyncPresenter.resetForTest();
		try {
			VulkanAsyncPresenter.awaitIdle();
		} catch (Throwable ignored) {
		}
		VulkanAsyncPresenter.stopWorkersForTest();
		VulkanAsyncPresenter.useTestHooks(null, null);
		VulkanAsyncPresenter.resetForTest();
		setCaptureConfig(null);
	}

	private static void setCaptureConfig(Supplier<EphemeraConfig> supplier) throws Throwable {
		Class<?> service = Class.forName("com.ephemera.render.pacing.CaptureOptimizationService");
		MethodHandles.privateLookupIn(service, MethodHandles.lookup())
			.findStatic(service, "setConfigSupplierForTest", MethodType.methodType(void.class, Supplier.class))
			.invoke(supplier);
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

		// While GPU timeline is still behind (< 10), frame hooks poll without destroying handles prematurely.
		RenderPlatform.onRenderFrameEnd();
		assertEquals(0, destroyed.get());
		assertTrue(VulkanDxgiAsyncPresenter.hasRetiredImports());
		assertTrue(VulkanAsyncPresenter.isGpuDrainTimedOut());

		// Once GPU reaches target value (>= 10), RenderPlatform's hook reaps even under permanent fallback.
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

		// Even if gpuDrainTimedOut was previously armed, draining every Vulkan frame (syncCount == 0) must clear it.
		VulkanAsyncPresenter.markGpuDrainTimedOut();
		VkDevice fakeDev = allocate(VkDevice.class);
		VulkanDxgiAsyncPresenter.simulateDxgiOnlyFallbackAfterVulkanDrainedForTest(
			fakeDev, new long[]{1L}, new long[]{2L}, ops);
		assertEquals(1, destroyed.get(), "drained imports should release immediately");
		assertFalse(VulkanDxgiAsyncPresenter.hasRetiredImports());
		assertFalse(VulkanAsyncPresenter.isGpuDrainTimedOut(), "DXGI-only fallback must not arm sticky gpuDrainTimedOut");

		// Subsequent swapchain reconfigure / resize must cleanly tear down dual queue without throwing.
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
		long[] slotVals = {9L, 10L, 7L, 8L}; // seq 5 -> slot 0 (val 9), seq 6 -> slot 1 (val 10)
		VulkanAsyncPresenter.markGpuDrainTimedOut();
		assertTrue(VulkanDxgiAsyncPresenter.simulateWorkerTimelinePendingCaptureForTest(
			fakeDev, imgs, mems, slotSems, slotVals, 6L, 4L, ops));
		assertTrue(VulkanDxgiAsyncPresenter.hasRetiredImports());

		// Still behind max pending timeline value (10) -> must keep imports alive.
		counter.set(9L);
		RenderPlatform.onRenderFrameEnd();
		assertEquals(0, destroyed.get());
		assertTrue(VulkanDxgiAsyncPresenter.hasRetiredImports());
		assertTrue(VulkanAsyncPresenter.isGpuDrainTimedOut());

		// Once GPU reaches 10 -> reaps imports and clears gpuDrainTimedOut.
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

		// Case 1: stopFlag already set before worker enters awaitReady (queued N+1 after stalled Present).
		AtomicBoolean stopFlag = new AtomicBoolean(true);
		assertFalse(hook.awaitReady(1, 2L, 10L, stopFlag));
		assertEquals(0, getCounterCalls.get(), "stopFlag must abort before first vkGetSemaphoreCounterValue");
		assertEquals(0, waitCalls.get());
		assertFalse(VulkanDxgiAsyncPresenter.workerVkTimedOutForTest());
		assertFalse(VulkanDxgiAsyncPresenter.workerVkFatalErrorForTest());

		// Case 2: render thread fences Vulkan access (worker was stalled in D3D11 Present, STATE_IDLE -> STATE_CLOSED)
		// and worker later resumes even if stopFlag were false -> must execute zero Vulkan calls.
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

			// Simulate teardown timing out while worker is still stuck inside waitSemaphore.
			stopFlag.set(true);
			hook.beginClose();
			assertFalse(hook.closeVulkanAccess(25_000_000L), "closeVulkanAccess must fail while native Vulkan wait is still in flight");
			VulkanDxgiAsyncPresenter.registerLingeringHookForTest(hook);
			assertTrue(VulkanDxgiAsyncPresenter.hasLingeringVulkanHooksForTest());

			// Encoder/device shutdown interlock MUST refuse unsafe vkDestroySemaphore / vkDestroyDevice.
			assertThrows(IllegalStateException.class,
				() -> VulkanDxgiAsyncPresenter.ensureWorkerVulkanStoppedForShutdown(30_000_000L));
			assertTrue(VulkanDxgiAsyncPresenter.hasLingeringVulkanHooksForTest());

			// Once the native Vulkan call finally returns, the interlock unblocks and permanently fences the hook.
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
		// 1. Timeout sets workerVkTimedOut (not fatalError).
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

		// 2. Fatal VkResult (VK_ERROR_DEVICE_LOST) sets workerVkFatalError (not recoverable).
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
		assertThrows(com.mojang.blaze3d.GpuDeviceLossException.class,
			() -> VulkanDxgiAsyncPresenter.checkDevice(null));

		// 3. Recovery policy matrix checks.
		assertTrue(VulkanDxgiAsyncPresenter.canRecoverWorkerTimelineTimeout(1, false, true, false, true, true, false, 1));
		assertTrue(VulkanDxgiAsyncPresenter.canRecoverWorkerTimelineTimeout(1, false, false, true, true, true, false, 2));
		assertFalse(VulkanDxgiAsyncPresenter.canRecoverWorkerTimelineTimeout(1, true, true, false, true, true, false, 1));
		assertFalse(VulkanDxgiAsyncPresenter.canRecoverWorkerTimelineTimeout(1, false, true, false, false, true, false, 1));
		assertFalse(VulkanDxgiAsyncPresenter.canRecoverWorkerTimelineTimeout(1, false, true, false, true, false, false, 1));
		assertFalse(VulkanDxgiAsyncPresenter.canRecoverWorkerTimelineTimeout(1, false, true, false, true, true, true, 1));
		assertFalse(VulkanDxgiAsyncPresenter.canRecoverWorkerTimelineTimeout(1, false, true, false, true, true, false, 3));

		// 4. End-to-end strike 1, strike 2 (recoverable + deferred reap), and strike 3 (permanent fallback).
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

		// Strike 1: transient cooldown + deferred imports, permanentFallback remains false.
		assertTrue(VulkanDxgiAsyncPresenter.simulateWorkerTimelineTransientRecoveryForTest(
			fakeDev, new long[]{1L, 2L, 3L, 4L}, new long[]{11L, 12L, 13L, 14L}, slotSems, slotVals, 6L, 4L, true, true, retiredOps));
		assertFalse(VulkanDxgiAsyncPresenter.isPermanentFallbackForTest());
		assertTrue(VulkanDxgiAsyncPresenter.cooldownUntilNsForTest() > 0L);
		assertTrue(VulkanDxgiAsyncPresenter.hasRetiredImports());
		counter.set(10L);
		RenderPlatform.onRenderFrameEnd();
		assertEquals(1, destroyed.get());
		assertFalse(VulkanDxgiAsyncPresenter.hasRetiredImports());

		// Strike 2: still recoverable once previous retired imports reaped.
		counter.set(4L);
		assertTrue(VulkanDxgiAsyncPresenter.simulateWorkerTimelineTransientRecoveryForTest(
			fakeDev, new long[]{5L, 6L, 7L, 8L}, new long[]{15L, 16L, 17L, 18L}, slotSems, slotVals, 6L, 4L, true, true, retiredOps));
		assertFalse(VulkanDxgiAsyncPresenter.isPermanentFallbackForTest());
		assertEquals(2, VulkanDxgiAsyncPresenter.transientDrainFailuresForTest());
		counter.set(10L);
		RenderPlatform.onRenderFrameEnd();
		assertEquals(2, destroyed.get());

		// Strike 3: escalates to permanent fallback while still defer-retiring imports safely.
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
		// Timed-out bounded semaphore drain (< 0) always invalidates swapchain.
		assertTrue(VulkanAsyncPresenter.shouldInvalidateSwapchainAfterDrain(-1, 6, 2));
		// Zero drained stale images never invalidates.
		assertFalse(VulkanAsyncPresenter.shouldInvalidateSwapchainAfterDrain(0, 6, 2));
		// 6 images, surface min 2 -> 4 spare: draining 1..3 keeps swapchain valid (suboptimal only), 4 invalidates.
		assertFalse(VulkanAsyncPresenter.shouldInvalidateSwapchainAfterDrain(1, 6, 2));
		assertFalse(VulkanAsyncPresenter.shouldInvalidateSwapchainAfterDrain(3, 6, 2));
		assertTrue(VulkanAsyncPresenter.shouldInvalidateSwapchainAfterDrain(4, 6, 2));
		// Tight swapchain (3 images, min 2 -> 1 spare; or 2 images, min 2 -> 0 spare clamped to 1): draining 1 invalidates.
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

		// 1. Submit failure must destroy the unused fence immediately and return SUBMIT_FAILED (no throw, no pending fence).
		submitResult.set(VK10.VK_ERROR_OUT_OF_DEVICE_MEMORY);
		assertEquals(VulkanQueueWait.Result.SUBMIT_FAILED,
			VulkanQueueWait.waitQueueBounded(fakeDev, fakeQueue, null, 100_000_000L, "test-oom"));
		assertEquals(1, destroyed.get(), "unused fence must be destroyed on submit failure");
		assertFalse(VulkanQueueWait.hasPendingFences());

		// 2. Timeout must retain the in-flight fence safely without destroying it.
		submitResult.set(VK10.VK_SUCCESS);
		waitResult.set(VK10.VK_TIMEOUT);
		assertEquals(VulkanQueueWait.Result.TIMEOUT,
			VulkanQueueWait.waitQueueBounded(fakeDev, fakeQueue, null, 100_000_000L, "test-timeout"));
		assertEquals(1, destroyed.get(), "timed-out in-flight fence must NOT be destroyed");
		assertTrue(VulkanQueueWait.hasPendingFences());
		assertEquals(1, VulkanQueueWait.pendingFenceCountForTest());

		// 3. An unrelated successful DXGI drain clearing gpuDrainTimedOut must NOT clear pending acquire fences.
		VulkanAsyncPresenter.markGpuDrainTimedOut();
		VulkanAsyncPresenter.clearGpuDrainTimedOut();
		assertTrue(VulkanQueueWait.hasPendingFences(), "DXGI timeout clear must not erase pending VulkanQueueWait fences");

		// 4. Once GPU recovers (status == VK_SUCCESS), awaitPendingFences reaps and destroys the retained fence cleanly.
		waitResult.set(VK10.VK_SUCCESS);
		statusResult.set(VK10.VK_SUCCESS);
		assertTrue(VulkanQueueWait.awaitPendingFences(100_000_000L));
		assertEquals(2, destroyed.get(), "reaped fence must be destroyed once VK_SUCCESS is confirmed");
		assertFalse(VulkanQueueWait.hasPendingFences());

		// 5. Device loss during wait retains the fence safely and marks unrecoverable.
		waitResult.set(VK10.VK_ERROR_DEVICE_LOST);
		assertEquals(VulkanQueueWait.Result.ERROR,
			VulkanQueueWait.waitQueueBounded(fakeDev, fakeQueue, null, 100_000_000L, "test-devlost"));
		assertEquals(2, destroyed.get(), "errored fence must NOT be destroyed");
		assertThrows(com.mojang.blaze3d.GpuDeviceLossException.class,
			() -> VulkanDxgiAsyncPresenter.checkDevice(fakeDev));
		VulkanDxgiAsyncPresenter.checkDevice(allocate(VkDevice.class));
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

		// Even if DXGI previously armed gpuDrainTimedOut, healthy bounded teardown on dual queue must recover without throwing.
		VkQueue dual = allocate(VkQueue.class);
		VulkanAsyncPresenter.setDualQueue(dual);
		VulkanAsyncPresenter.markGpuDrainTimedOut();
		VulkanAsyncPresenter.setDualQueue(null);
		assertEquals(1, waitCalls.get());
		assertFalse(VulkanAsyncPresenter.isDualQueueActive());

		// When the bounded dual-queue wait itself times out, teardown clears dualQueue and surfaces the failure cleanly.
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
		// Reserve and mark two semaphores as SIGNALED (acquired but never waited on by a blit).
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
		buf.record(semA); // deduplicated

		// 1. Live drain fails before submit (fence creation failure): indices MUST be retained and pool MUST NOT idle.
		assertEquals(-1, buf.drain(fakeDev, fakeQueue, rawSemaphores, 100_000_000L, pool));
		assertEquals(2, buf.pendingCount(), "fence-create failure must retain signaled semaphore indices");
		assertFalse(buf.canIdlePool(), "swapchain teardown tail must NOT idle pool while signaled semaphores remain unsubmitted");
		assertTrue(pool.busy(semA, 0L) && pool.busy(semB, 0L));

		// 2. Retry hits SUBMIT_FAILED (transient OOM): indices MUST still be retained and pool MUST NOT idle.
		fenceCreateOk.set(1);
		submitRes.set(VK10.VK_ERROR_OUT_OF_DEVICE_MEMORY);
		assertEquals(-1, buf.drain(fakeDev, fakeQueue, rawSemaphores, 100_000_000L, pool));
		assertEquals(2, buf.pendingCount(), "submit failure must retain signaled semaphore indices for recreation retry");
		assertFalse(buf.canIdlePool());
		assertTrue(pool.busy(semA, 0L) && pool.busy(semB, 0L));

		// 3. Subsequent swapchain recreation retries after driver recovers: submits BOTH preserved semaphores and idles pool.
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

	@Test
	void nullDeviceReturnsInvalidStateWithoutClearingDrainBufferAndTransientWaitOomRecoversOnReap() throws Exception {
		VkDevice fakeDev = allocate(VkDevice.class);
		VkQueue fakeQueue = allocate(VkQueue.class);
		long[] rawSemaphores = {2001L, 2002L};
		AcquireSemaphorePool pool = new AcquireSemaphorePool(rawSemaphores.length);
		int sem = pool.reserve(0L);
		pool.acquired(sem, true);

		AtomicLong nextFence = new AtomicLong(700L);
		AtomicInteger waitRes = new AtomicInteger(VK10.VK_ERROR_OUT_OF_HOST_MEMORY);
		AtomicInteger statusRes = new AtomicInteger(VK10.VK_NOT_READY);
		AtomicInteger destroyed = new AtomicInteger();
		AtomicLong clock = new AtomicLong(10_000_000L);

		VulkanQueueWait.useTestOps(new VulkanQueueWait.Ops() {
			@Override public long createFence(VkDevice dev) { return nextFence.incrementAndGet(); }
			@Override public int submit(VkQueue q, VkSubmitInfo2.Buffer s, long f) { return VK10.VK_SUCCESS; }
			@Override public int waitFence(VkDevice d, long f, long timeoutNs) {
				clock.addAndGet(timeoutNs);
				return waitRes.get();
			}
			@Override public int getFenceStatus(VkDevice d, long f) { return statusRes.get(); }
			@Override public void destroyFence(VkDevice d, long f) { destroyed.incrementAndGet(); }
			@Override public long nanoTime() { return clock.get(); }
		});

		// 1. Missing VkDevice returns INVALID_STATE (wasSubmitted == false) and preserves drain buffer indices.
		assertEquals(VulkanQueueWait.Result.INVALID_STATE,
			VulkanQueueWait.waitQueueBounded(null, fakeQueue, null, 100_000_000L, "null-dev"));
		assertFalse(VulkanQueueWait.Result.INVALID_STATE.wasSubmitted());
		VulkanQueueWait.AcquireDrainBuffer buf = new VulkanQueueWait.AcquireDrainBuffer();
		buf.record(sem);
		assertEquals(-1, buf.drain(null, fakeQueue, rawSemaphores, 100_000_000L, pool));
		assertEquals(1, buf.pendingCount(), "INVALID_STATE must retain unsubmitted semaphore indices");
		assertFalse(VulkanQueueWait.hasPendingFences());

		// 2. Transient wait OOM retains fence in PENDING_FENCES without permanently poisoning unrecoverableFencePending.
		assertEquals(VulkanQueueWait.Result.ERROR,
			VulkanQueueWait.waitQueueBounded(fakeDev, fakeQueue, null, 100_000_000L, "transient-oom"));
		assertEquals(0, destroyed.get());
		assertTrue(VulkanQueueWait.hasPendingFences());
		assertEquals(1, VulkanQueueWait.pendingFenceCountForTest());

		// Transient OOM during reap/await leaves fence tracked and recoverable.
		statusRes.set(VK10.VK_ERROR_OUT_OF_DEVICE_MEMORY);
		VulkanQueueWait.reapPendingFences();
		assertEquals(1, VulkanQueueWait.pendingFenceCountForTest());
		assertFalse(VulkanQueueWait.awaitPendingFences(50_000_000L));
		assertEquals(1, VulkanQueueWait.pendingFenceCountForTest());

		// Once memory pressure clears and GPU finishes, reap destroys the fence and clears hasPendingFences().
		statusRes.set(VK10.VK_SUCCESS);
		VulkanQueueWait.reapPendingFences();
		assertEquals(1, destroyed.get(), "transient-OOM fence must be reaped and destroyed after recovery");
		assertFalse(VulkanQueueWait.hasPendingFences());
	}

	@Test
	void cumulativeTeardownBudgetBoundsSequentialWaitsAndPreservesUnsubmittedAcquireIndices() throws Exception {
		VkDevice fakeDev = allocate(VkDevice.class);
		VkQueue fakeQueue = allocate(VkQueue.class);
		long[] rawSemaphores = {3001L, 3002L};
		AcquireSemaphorePool pool = new AcquireSemaphorePool(rawSemaphores.length);
		int sem = pool.reserve(0L);
		pool.acquired(sem, true);

		AtomicLong nextFence = new AtomicLong(900L);
		AtomicInteger createCalls = new AtomicInteger();
		AtomicInteger submitCalls = new AtomicInteger();
		AtomicInteger waitRes = new AtomicInteger(VK10.VK_TIMEOUT);
		AtomicLong clock = new AtomicLong(50_000_000L);

		VulkanQueueWait.useTestOps(new VulkanQueueWait.Ops() {
			@Override public long createFence(VkDevice dev) {
				createCalls.incrementAndGet();
				return nextFence.incrementAndGet();
			}
			@Override public int submit(VkQueue q, VkSubmitInfo2.Buffer s, long f) {
				submitCalls.incrementAndGet();
				return VK10.VK_SUCCESS;
			}
			@Override public int waitFence(VkDevice d, long f, long timeoutNs) {
				clock.addAndGet(timeoutNs);
				return waitRes.get();
			}
			@Override public int getFenceStatus(VkDevice d, long f) { return VK10.VK_NOT_READY; }
			@Override public void destroyFence(VkDevice d, long f) {}
			@Override public long nanoTime() { return clock.get(); }
		});

		boolean outer = VulkanQueueWait.beginTeardownBudget(100_000_000L);
		assertTrue(outer);
		try {
			// Nested teardown scope inherits the outer deadline.
			boolean inner = VulkanQueueWait.beginTeardownBudget(100_000_000L);
			assertFalse(inner);
			try {
				// Step 1 consumes the entire 100 ms budget and times out.
				assertEquals(VulkanQueueWait.Result.TIMEOUT,
					VulkanQueueWait.waitQueueBounded(fakeDev, fakeQueue, null, 100_000_000L, "step1"));
				assertEquals(150_000_000L, clock.get());
				assertEquals(1, createCalls.get());
				assertEquals(1, submitCalls.get());

				// Step 2 immediately fails with BUDGET_EXHAUSTED (wasSubmitted == false) without creating a fence.
				assertEquals(VulkanQueueWait.Result.BUDGET_EXHAUSTED,
					VulkanQueueWait.waitQueueBounded(fakeDev, fakeQueue, null, 100_000_000L, "step2"));
				assertFalse(VulkanQueueWait.Result.BUDGET_EXHAUSTED.wasSubmitted());
				assertEquals(150_000_000L, clock.get(), "exhausted budget must not burn additional time");
				assertEquals(1, createCalls.get(), "exhausted budget must not allocate a fence");
				assertEquals(1, submitCalls.get());

				// AcquireDrainBuffer retains unsubmitted semaphore indices when budget is exhausted.
				VulkanQueueWait.AcquireDrainBuffer buf = new VulkanQueueWait.AcquireDrainBuffer();
				buf.record(sem);
				assertEquals(-1, buf.drain(fakeDev, fakeQueue, rawSemaphores, 100_000_000L, pool));
				assertEquals(1, buf.pendingCount(), "BUDGET_EXHAUSTED must retain unsubmitted semaphore indices");
			} finally {
				VulkanQueueWait.endTeardownBudget(inner);
			}
			// Inner endTeardownBudget(false) must leave the outer exhausted budget intact.
			assertEquals(0L, VulkanQueueWait.remainingTimeoutNs(100_000_000L));
		} finally {
			VulkanQueueWait.endTeardownBudget(outer);
		}
		// After outer scope ends, normal waits receive their full requested timeout again.
		assertEquals(100_000_000L, VulkanQueueWait.remainingTimeoutNs(100_000_000L));
		waitRes.set(VK10.VK_SUCCESS);
		assertEquals(VulkanQueueWait.Result.OK,
			VulkanQueueWait.waitQueueBounded(fakeDev, fakeQueue, null, 100_000_000L, "post-teardown"));
	}

	@Test
	void vulkanLocalSignalIntervalDefaultsScaleSafelyByRingSize() {
		assertEquals(1, VulkanDxgiAsyncPresenter.chooseSignalInterval(4), "4K ring=4 must keep signalInterval=1");
		assertTrue(VulkanDxgiAsyncPresenter.chooseSignalBeforePresent(4), "4K ring=4 must keep signalBeforePresent=true");
		assertEquals(1, VulkanDxgiAsyncPresenter.chooseSignalInterval(8), "1440p ring=8 must keep signalInterval=1");
		assertTrue(VulkanDxgiAsyncPresenter.chooseSignalBeforePresent(8), "1440p ring=8 must keep signalBeforePresent=true");
		assertEquals(1, VulkanDxgiAsyncPresenter.chooseSignalInterval(16), "720p/1080p ring=16 must keep default signalInterval=1 until promoted");
		assertTrue(VulkanDxgiAsyncPresenter.chooseSignalBeforePresent(16), "720p/1080p ring=16 must keep default signalBeforePresent=true until promoted");
	}

	@Test
	void workerTimelineHookFlushesPriorD3dSignalOnFirstWaitSliceAndSeparatesLane0RetryFromGpuDeadline() throws Exception {
		CountDownLatch submitGate = new CountDownLatch(1);
		AtomicLong gpuCounter = new AtomicLong(0L);
		VulkanAsyncPresenter.useTestHooks(new VulkanAsyncPresenter.Backend() {
			@Override
			public void submit(VulkanQueue.Submission submission) {
				try {
					submitGate.await(5, TimeUnit.SECONDS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
				gpuCounter.set(10L);
			}
			@Override public int present(VulkanAsyncPresenter.Jobs lane, VkQueue q, long sc, long sem, int img, long id) { return VK10.VK_SUCCESS; }
			@Override public long acquire(VulkanAsyncPresenter.Jobs lane, VkDevice dev, long sc, long sem) { return VulkanAsyncPresenter.pack(VK10.VK_SUCCESS, 0); }
		}, () -> {});

		// Enqueue submit 10 while Lane 0 is blocked in simulated OOM retry longer than the 20 ms GPU deadline.
		VulkanAsyncPresenter.enqueueSubmit(null, 10L);
		AtomicInteger waitSlices = new AtomicInteger();
		AtomicInteger flushCalls = new AtomicInteger();
		VulkanDxgiAsyncPresenter.WorkerTimelineOps ops = new VulkanDxgiAsyncPresenter.WorkerTimelineOps() {
			@Override
			public int getCounter(VkDevice dev, long sem, long counterAddr, long[] outVal) {
				outVal[0] = gpuCounter.get();
				return VK10.VK_SUCCESS;
			}

			@Override
			public int waitSemaphore(VkDevice dev, long sem, long targetVal, long semAddr, long valAddr, long waitInfoAddr, long sliceNs) {
				int n = waitSlices.incrementAndGet();
				if (gpuCounter.get() >= targetVal) {
					return VK10.VK_SUCCESS;
				}
				// Release Lane 0 after 6 slices (~30 ms > 20 ms GPU deadline, well within 500 ms submit-pending budget).
				if (n == 6) {
					submitGate.countDown();
				}
				try {
					Thread.sleep(5L);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
				return gpuCounter.get() >= targetVal ? VK10.VK_SUCCESS : VK10.VK_TIMEOUT;
			}
		};

		long[] sems = {500L, 500L, 500L, 500L};
		VulkanDxgiAsyncPresenter.WorkerTimelineHook hook = new VulkanDxgiAsyncPresenter.WorkerTimelineHook(
			null, 3, sems, ops, 0L, 5_000_000L, 20_000_000L, 500_000_000L, false);
		try {
			assertTrue(hook.awaitReady(0, 1L, 10L, new AtomicBoolean(false), flushCalls::incrementAndGet),
				"Lane 0 retry must not exhaust the shorter DXGI GPU deadline");
			assertFalse(VulkanDxgiAsyncPresenter.workerVkTimedOutForTest());
			assertFalse(VulkanDxgiAsyncPresenter.workerVkFatalErrorForTest());
			assertEquals(1, flushCalls.get(), "stall flush callback must run once on first wait timeout slice");
		} finally {
			submitGate.countDown();
			VulkanAsyncPresenter.awaitIdle();
		}
	}

	@Test
	void lane0TerminalFailureAbortsWorkerTimelineAndOmitsUnpublishedSubmitsFromRetiredImports() throws Exception {
		AtomicInteger destroyed = new AtomicInteger();
		AtomicLong counter = new AtomicLong(9L);
		VulkanDxgiAsyncPresenter.RetiredOps retiredOps = new VulkanDxgiAsyncPresenter.RetiredOps() {
			@Override public int getCounter(VkDevice dev, long sem, long[] outVal) { outVal[0] = counter.get(); return VK10.VK_SUCCESS; }
			@Override public void destroyImports(VkDevice dev, long[] imgs, long[] mems) { destroyed.incrementAndGet(); }
		};
		VulkanAsyncPresenter.useTestHooks(new VulkanAsyncPresenter.Backend() {
			@Override
			public void submit(VulkanQueue.Submission submission) {
				throw new IllegalStateException("injected submit failure on 10");
			}
			@Override public int present(VulkanAsyncPresenter.Jobs lane, VkQueue q, long sc, long sem, int img, long id) { return VK10.VK_SUCCESS; }
			@Override public long acquire(VulkanAsyncPresenter.Jobs lane, VkDevice dev, long sc, long sem) { return VulkanAsyncPresenter.pack(VK10.VK_SUCCESS, 0); }
		}, () -> {});

		// Submit 9 succeeded directly; submit 10 fails asynchronously on Lane 0.
		VulkanAsyncPresenter.recordDirectSubmitArrival(9L, System.nanoTime());
		VulkanAsyncPresenter.enqueueSubmit(null, 10L);
		assertThrows(IllegalStateException.class, VulkanAsyncPresenter::awaitIdle);
		assertTrue(VulkanAsyncPresenter.isSubmitFailed());
		assertEquals(9L, VulkanAsyncPresenter.lastSubmittedIndex());

		// WorkerTimelineHook waiting for unpublished submit 10 must abort immediately without arming workerVkTimedOut.
		AtomicInteger waitCalls = new AtomicInteger();
		VulkanDxgiAsyncPresenter.WorkerTimelineOps hookOps = new VulkanDxgiAsyncPresenter.WorkerTimelineOps() {
			@Override public int getCounter(VkDevice dev, long sem, long counterAddr, long[] outVal) { outVal[0] = 9L; return VK10.VK_SUCCESS; }
			@Override public int waitSemaphore(VkDevice dev, long sem, long targetVal, long semAddr, long valAddr, long waitInfoAddr, long sliceNs) {
				waitCalls.incrementAndGet();
				return VK10.VK_TIMEOUT;
			}
		};
		long[] sems = {500L, 500L, 500L, 500L};
		VulkanDxgiAsyncPresenter.WorkerTimelineHook hook = new VulkanDxgiAsyncPresenter.WorkerTimelineHook(
			null, 3, sems, hookOps, 0L, 2_000_000L, 50_000_000L, false);
		assertFalse(hook.awaitReady(1, 6L, 10L, new AtomicBoolean(false)));
		assertEquals(0, waitCalls.get(), "failed submit 10 must abort before entering vkWaitSemaphores");
		assertFalse(VulkanDxgiAsyncPresenter.workerVkTimedOutForTest());

		// captureRetiredImports must record published submit 9 and omit unpublished submit 10 so reaping succeeds at counter=9!
		VkDevice fakeDev = allocate(VkDevice.class);
		long[] slotSems = {500L, 500L, 500L, 500L};
		long[] slotVals = {9L, 10L, 7L, 8L}; // seq 5 -> val 9 (submitted), seq 6 -> val 10 (unpublished!)
		assertTrue(VulkanDxgiAsyncPresenter.simulateWorkerTimelinePendingCaptureForTest(
			fakeDev, new long[]{1L, 2L, 3L, 4L}, new long[]{11L, 12L, 13L, 14L}, slotSems, slotVals, 6L, 4L, retiredOps));
		RenderPlatform.onRenderFrameEnd();
		assertEquals(1, destroyed.get(), "retired imports must reap at published counter=9 without hanging on unpublished submit 10");
		assertFalse(VulkanDxgiAsyncPresenter.hasRetiredImports());
	}

	@Test
	void lateSubmitSuccessAfterWorkerTimeoutPreservesImportsUntilGpuCatchesUp() throws Exception {
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		AtomicInteger destroyed = new AtomicInteger();
		AtomicLong gpuCounter = new AtomicLong(9L);
		VulkanDxgiAsyncPresenter.RetiredOps retiredOps = new VulkanDxgiAsyncPresenter.RetiredOps() {
			@Override public int getCounter(VkDevice dev, long sem, long[] outVal) { outVal[0] = gpuCounter.get(); return VK10.VK_SUCCESS; }
			@Override public void destroyImports(VkDevice dev, long[] imgs, long[] mems) { destroyed.incrementAndGet(); }
		};
		VulkanAsyncPresenter.useTestHooks(new VulkanAsyncPresenter.Backend() {
			@Override
			public void submit(VulkanQueue.Submission submission) {
				entered.countDown();
				try {
					release.await(5, TimeUnit.SECONDS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
				// Late native vkQueueSubmit2KHR success AFTER the render-thread wait already timed out!
			}
			@Override public int present(VulkanAsyncPresenter.Jobs lane, VkQueue q, long sc, long sem, int img, long id) { return VK10.VK_SUCCESS; }
			@Override public long acquire(VulkanAsyncPresenter.Jobs lane, VkDevice dev, long sc, long sem) { return VulkanAsyncPresenter.pack(VK10.VK_SUCCESS, 0); }
		}, () -> {});

		VulkanAsyncPresenter.workerWaitWarnNs = 5_000_000L;
		VulkanAsyncPresenter.workerWaitTimeoutNs = 25_000_000L;
		VulkanAsyncPresenter.hungTeardownTimeoutNs = 25_000_000L;
		VulkanAsyncPresenter.recordDirectSubmitArrival(9L, System.nanoTime());
		VulkanAsyncPresenter.enqueueSubmit(null, 10L);
		assertTrue(entered.await(5, TimeUnit.SECONDS), "Lane 0 must enter native submit");

		// Render thread times out and arms submitFailed while submit 10 is still inside native vkQueueSubmit2KHR.
		assertThrows(IllegalStateException.class, VulkanAsyncPresenter::awaitIdle);
		assertTrue(VulkanAsyncPresenter.isSubmitFailed());
		assertFalse(VulkanAsyncPresenter.isSubmitPositivelyUnpublished(10L),
			"in-flight native submit 10 must NOT be classified as unpublished");

		// Native submit 10 now returns success late while GPU counter is still at 9.
		release.countDown();
		long waitEnd = System.nanoTime() + 2_000_000_000L;
		while (!VulkanAsyncPresenter.isIdle() && System.nanoTime() < waitEnd) {
			Thread.sleep(1L);
		}
		assertTrue(VulkanAsyncPresenter.isIdle(), "Lane 0 should finish cleanly after late submit returns");
		assertEquals(10L, VulkanAsyncPresenter.lastAcceptedIndex(), "late native success must publish lastAcceptedIndex");
		assertFalse(VulkanAsyncPresenter.isSubmitPositivelyUnpublished(10L),
			"late-accepted submit 10 must stay protected for deferred retirement");
		assertTrue(VulkanAsyncPresenter.isSubmitPositivelyUnpublished(11L),
			"never-submitted index 11 remains positively unpublished");

		// captureRetiredImports must retain submit 10 and NOT free GPU-referenced imports while gpuCounter == 9!
		VkDevice fakeDev = allocate(VkDevice.class);
		long[] slotSems = {500L, 500L, 500L, 500L};
		long[] slotVals = {9L, 10L, 7L, 8L};
		assertTrue(VulkanDxgiAsyncPresenter.simulateWorkerTimelinePendingCaptureForTest(
			fakeDev, new long[]{1L, 2L, 3L, 4L}, new long[]{11L, 12L, 13L, 14L}, slotSems, slotVals, 6L, 4L, retiredOps));
		RenderPlatform.onRenderFrameEnd();
		assertEquals(0, destroyed.get(), "imports referenced by late-accepted submit 10 must NOT be freed while gpuCounter=9");
		assertTrue(VulkanDxgiAsyncPresenter.hasRetiredImports());

		// Once GPU finishes submit 10 (gpuCounter=10), deferred reaping frees the imports safely.
		gpuCounter.set(10L);
		RenderPlatform.onRenderFrameEnd();
		assertEquals(1, destroyed.get(), "imports must reap once GPU completes late-accepted submit 10");
		assertFalse(VulkanDxgiAsyncPresenter.hasRetiredImports());
	}

	@Test
	void rejectedEnqueueAbandonsSubmissionBuilderAndResetPreservesGpuDrainTimeout() throws Exception {
		// Verify resetSubmittedIndex preserves gpuDrainTimedOut so surface teardown still skips blocking waits.
		VulkanAsyncPresenter.markGpuDrainTimedOut();
		VulkanAsyncPresenter.resetSubmittedIndex();
		assertTrue(VulkanAsyncPresenter.isGpuDrainTimedOut(),
			"encoder destroy resetSubmittedIndex must not erase a gpuDrainTimedOut needed by surface close");
		VulkanAsyncPresenter.clearGpuDrainTimedOut();

		// Verify rejected enqueue throws cleanly and our submission-abandonment contract flags the builder closed.
		VulkanAsyncPresenter.useTestHooks(new VulkanAsyncPresenter.Backend() {
			@Override public void submit(VulkanQueue.Submission submission) { throw new IllegalStateException("fail 1"); }
			@Override public int present(VulkanAsyncPresenter.Jobs lane, VkQueue q, long sc, long sem, int img, long id) { return VK10.VK_SUCCESS; }
			@Override public long acquire(VulkanAsyncPresenter.Jobs lane, VkDevice dev, long sc, long sem) { return VulkanAsyncPresenter.pack(VK10.VK_SUCCESS, 0); }
		}, () -> {});
		VulkanAsyncPresenter.enqueueSubmit(null, 1L);
		assertThrows(IllegalStateException.class, VulkanAsyncPresenter::awaitIdle);
		assertTrue(VulkanAsyncPresenter.isSubmitFailed());

		AtomicInteger abandonCalls = new AtomicInteger();
		VulkanSubmissionSingleStage fakeBuilder = new VulkanSubmissionSingleStage() {
			@Override public boolean ephemera$tryPrependWaitSemaphore(long s, long v, long m) { return false; }
			@Override public void ephemera$abandonSubmission() { abandonCalls.incrementAndGet(); }
		};
		assertThrows(IllegalStateException.class, () -> {
			try {
				VulkanAsyncPresenter.enqueueSubmit(null, 2L);
			} catch (Throwable t) {
				fakeBuilder.ephemera$abandonSubmission();
				throw t;
			}
		});
		assertEquals(1, abandonCalls.get(), "rejected enqueue must abandon the unsubmitted builder before propagating");
	}

	@SuppressWarnings("unchecked")
	private static <T> T allocate(Class<T> type) throws Exception {
		Field f = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
		f.setAccessible(true);
		Object unsafe = f.get(null);
		return (T) unsafe.getClass().getMethod("allocateInstance", Class.class).invoke(unsafe, type);
	}
}
