package com.ephemera.render.backend;

import com.ephemera.core.config.EphemeraConfig.VulkanLowLatencyMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.KHRSurface;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.VK10;

import static org.junit.jupiter.api.Assertions.*;

final class VulkanNvDxgiHeartbeatTest {

	private static final class FakeOps implements VulkanNvDxgiHeartbeat.Ops {
		long clockNs = 1_000_000L;
		long clockStepNs = 10_000L;
		int imageCount = 2;
		int createCalls;
		int destroyCalls;
		int acquireCalls;
		int submitCalls;
		int presentCalls;
		int resetCalls;
		boolean failCreate;
		int nextAcquireResult = VK10.VK_SUCCESS;
		int[] scriptedAcquireImages;
		int scriptedAcquireCursor;
		int nextAcquireImage = 0;
		boolean autoRotateImage = true;
		int nextSubmitResult = VK10.VK_SUCCESS;
		int nextPresentResult = VK10.VK_SUCCESS;
		boolean acquireFenceSignalsImmediately = true;
		boolean submitFenceSignalsImmediately = true;
		boolean presentFenceSignalsImmediately = true;
		final Map<Long, Integer> fenceStatus = new HashMap<>();
		final Map<Long, Integer> waitResult = new HashMap<>();
		final List<String> events = new ArrayList<>();
		final List<String> deviceLossOps = new ArrayList<>();
		final List<Integer> presentedImages = new ArrayList<>();
		final List<Long> presentedWaitSems = new ArrayList<>();
		final List<Long> presentedFences = new ArrayList<>();
		final List<Long> submitSignalSems = new ArrayList<>();
		final List<Boolean> submitWasInited = new ArrayList<>();
		final List<Long> lastAcquireTimeouts = new ArrayList<>();
		final List<Long> acquiredFences = new ArrayList<>();
		long nextHandle = 100L;

		@Override
		public VulkanNvDxgiHeartbeat.Generation createGeneration() {
			createCalls++;
			if (failCreate) return null;
			long base = nextHandle;
			nextHandle += 100L;
			int n = imageCount;
			int slots = Math.max(2, n);
			long[] images = new long[n];
			long[] presSems = new long[n];
			long[] presFences = new long[n];
			long[] acqSems = new long[slots];
			long[] acqFences = new long[slots];
			long[] subFences = new long[slots];
			Object[] cbs = new Object[slots];
			for (int i = 0; i < n; i++) {
				images[i] = base + 10 + i;
				presSems[i] = base + 20 + i;
				presFences[i] = base + 30 + i;
				fenceStatus.put(presFences[i], VK10.VK_SUCCESS);
			}
			for (int i = 0; i < slots; i++) {
				acqSems[i] = base + 40 + i;
				acqFences[i] = base + 50 + i;
				subFences[i] = base + 60 + i;
				cbs[i] = "cb" + i + "_" + base;
				fenceStatus.put(acqFences[i], VK10.VK_SUCCESS);
				fenceStatus.put(subFences[i], VK10.VK_SUCCESS);
			}
			return new VulkanNvDxgiHeartbeat.Generation(
				base + 1, base + 2, base + 3, base + 4,
				images, presSems, presFences, acqSems, acqFences, subFences, cbs);
		}

		@Override
		public int getFenceStatus(long fence) {
			return fenceStatus.getOrDefault(fence, VK10.VK_SUCCESS);
		}

		@Override
		public int waitForFence(long fence, long timeoutNs) {
			if (waitResult.containsKey(fence)) return waitResult.get(fence);
			return fenceStatus.getOrDefault(fence, VK10.VK_SUCCESS);
		}

		@Override
		public int resetFence(long fence) {
			resetCalls++;
			events.add("reset:" + fence);
			fenceStatus.put(fence, VK10.VK_NOT_READY);
			return VK10.VK_SUCCESS;
		}

		@Override
		public int acquireNextImage(long swapchain, long timeoutNs, long acqSem, long acqFence, int[] outImageIndex) {
			acquireCalls++;
			lastAcquireTimeouts.add(timeoutNs);
			events.add("acquire:" + nextAcquireResult);
			if (nextAcquireResult == VK10.VK_SUCCESS || nextAcquireResult == KHRSwapchain.VK_SUBOPTIMAL_KHR) {
				int idx;
				if (scriptedAcquireImages != null && scriptedAcquireCursor < scriptedAcquireImages.length) {
					idx = scriptedAcquireImages[scriptedAcquireCursor++];
				} else {
					idx = nextAcquireImage;
					if (autoRotateImage) {
						nextAcquireImage = (nextAcquireImage + 1) % imageCount;
					}
				}
				outImageIndex[0] = idx;
				acquiredFences.add(acqFence);
				if (acquireFenceSignalsImmediately) {
					fenceStatus.put(acqFence, VK10.VK_SUCCESS);
				}
			}
			return nextAcquireResult;
		}

		@Override
		public int submitTransition(Object cmdBuffer, long image, boolean wasInitialized,
									long waitSem, long signalSem, long submitFence) {
			submitCalls++;
			submitWasInited.add(wasInitialized);
			submitSignalSems.add(signalSem);
			events.add("submit:" + image + ":sem=" + signalSem + ":fen=" + submitFence);
			if (nextSubmitResult == VK10.VK_SUCCESS && submitFenceSignalsImmediately) {
				fenceStatus.put(submitFence, VK10.VK_SUCCESS);
			}
			return nextSubmitResult;
		}

		@Override
		public int present(long swapchain, int imageIndex, long waitSem, long presFence) {
			presentCalls++;
			presentedImages.add(imageIndex);
			presentedWaitSems.add(waitSem);
			presentedFences.add(presFence);
			events.add("present:img=" + imageIndex + ":sem=" + waitSem + ":fen=" + presFence);
			if ((nextPresentResult == VK10.VK_SUCCESS || nextPresentResult == KHRSwapchain.VK_SUBOPTIMAL_KHR)
				&& presentFenceSignalsImmediately) {
				fenceStatus.put(presFence, VK10.VK_SUCCESS);
			}
			return nextPresentResult;
		}

		@Override
		public void destroyGeneration(VulkanNvDxgiHeartbeat.Generation gen) {
			destroyCalls++;
			events.add("destroy:" + gen.hwnd);
		}

		@Override
		public void onDeviceLost(String operation) {
			deviceLossOps.add(operation);
		}

		@Override
		public long nanoTime() {
			clockNs += clockStepNs;
			return clockNs;
		}
	}

	@Test
	void eligibilityAndDeviceProfilePreserveAmdIntelAnd4kDefaults() {
		assertTrue(VulkanNvDxgiHeartbeat.isEligibleDevice(
			true, true, false, VulkanModernCapabilities.VENDOR_NVIDIA, true, true, true));
		assertFalse(VulkanNvDxgiHeartbeat.isEligibleDevice(
			false, true, false, VulkanModernCapabilities.VENDOR_NVIDIA, true, true, true));
		assertFalse(VulkanNvDxgiHeartbeat.isEligibleDevice(
			true, false, false, VulkanModernCapabilities.VENDOR_NVIDIA, true, true, true));
		assertFalse(VulkanNvDxgiHeartbeat.isEligibleDevice(
			true, true, true, VulkanModernCapabilities.VENDOR_NVIDIA, true, true, true));
		assertFalse(VulkanNvDxgiHeartbeat.isEligibleDevice(
			true, true, false, VulkanModernCapabilities.VENDOR_AMD, true, true, true));
		assertFalse(VulkanNvDxgiHeartbeat.isEligibleDevice(
			true, true, false, VulkanModernCapabilities.VENDOR_INTEL, true, true, true));
		assertFalse(VulkanNvDxgiHeartbeat.isEligibleDevice(
			true, true, false, VulkanModernCapabilities.VENDOR_NVIDIA, false, true, true));
		assertFalse(VulkanNvDxgiHeartbeat.isEligibleDevice(
			true, true, false, VulkanModernCapabilities.VENDOR_NVIDIA, true, false, true));
		assertFalse(VulkanNvDxgiHeartbeat.isEligibleDevice(
			true, true, false, VulkanModernCapabilities.VENDOR_NVIDIA, true, true, false));

		// AMD Radeon RX strictly resolves to Q2/L2 even when NVIDIA opt-in flag is set.
		assertEquals(2, VulkanDxgiAsyncPresenter.resolveMaxQueued(
			VulkanModernCapabilities.VENDOR_AMD, true, 8, 2560, 1440, null, true, true, false));
		assertEquals(2, VulkanDxgiAsyncPresenter.resolveMaxFrameLatency(
			VulkanModernCapabilities.VENDOR_AMD, true, 8, 2560, 1440, true, true, false));
		// Discrete NVIDIA <= 1440p with opt-in resolves to Q3/L3; 4K (4-slot ring) stays Q2/L2.
		assertEquals(3, VulkanDxgiAsyncPresenter.resolveMaxQueued(
			VulkanModernCapabilities.VENDOR_NVIDIA, true, 8, 2560, 1440, null, true, true, false));
		assertEquals(3, VulkanDxgiAsyncPresenter.resolveMaxFrameLatency(
			VulkanModernCapabilities.VENDOR_NVIDIA, true, 8, 2560, 1440, true, true, false));
		assertEquals(2, VulkanDxgiAsyncPresenter.resolveMaxQueued(
			VulkanModernCapabilities.VENDOR_NVIDIA, true, 4, 3840, 2160, null, true, true, false));
		assertEquals(2, VulkanDxgiAsyncPresenter.resolveMaxFrameLatency(
			VulkanModernCapabilities.VENDOR_NVIDIA, true, 4, 3840, 2160, true, true, false));
		// Explicit override still wins when set.
		assertEquals(2, VulkanDxgiAsyncPresenter.resolveMaxQueued(
			VulkanModernCapabilities.VENDOR_NVIDIA, true, 8, 2560, 1440, 2, true, true, false));
	}

	@Test
	void retirementPollCoversOneFrameAndStaysInsideTheSharedBudget() {
		assertEquals(600_000L, VulkanDxgiAsyncPresenter.retirementPollNs(1080, 720));
		assertEquals(600_000L, VulkanDxgiAsyncPresenter.retirementPollNs(1280, 720));
		assertEquals(1_200_000L, VulkanDxgiAsyncPresenter.retirementPollNs(1920, 1080));
		assertEquals(1_200_000L, VulkanDxgiAsyncPresenter.retirementPollNs(2560, 1440));
		assertTrue(VulkanDxgiAsyncPresenter.retirementPollNs(2560, 1440) < VulkanTimelinePacing.PRE_INPUT_WAIT_BUDGET_NS);
	}

	@Test
	void thirdSlotRequiresRetirementOnThisFrame() {
		var reflex = VulkanLowLatencyMode.REFLEX;
		assertTrue(VulkanDxgiAsyncPresenter.canRetireBeforeInput(true, reflex, true, false, true, 2560, 1440));
		for (var mode : new VulkanLowLatencyMode[]{VulkanLowLatencyMode.OFF, VulkanLowLatencyMode.ULTRA}) {
			assertFalse(VulkanDxgiAsyncPresenter.canRetireBeforeInput(true, mode, true, false, true, 1080, 720));
		}
		assertFalse(VulkanDxgiAsyncPresenter.canRetireBeforeInput(false, reflex, true, false, true, 1080, 720));
		assertFalse(VulkanDxgiAsyncPresenter.canRetireBeforeInput(true, reflex, false, false, true, 1080, 720));
		assertFalse(VulkanDxgiAsyncPresenter.canRetireBeforeInput(true, reflex, true, true, true, 1080, 720));
		assertFalse(VulkanDxgiAsyncPresenter.canRetireBeforeInput(true, reflex, true, false, false, 1080, 720));
		assertFalse(VulkanDxgiAsyncPresenter.canRetireBeforeInput(true, reflex, true, false, true, 2560, 1441));
		assertEquals(3, VulkanDxgiAsyncPresenter.frameQueueLimit(3, true, true));
		assertEquals(2, VulkanDxgiAsyncPresenter.frameQueueLimit(3, true, false));
		assertEquals(2, VulkanDxgiAsyncPresenter.frameQueueLimit(2, false, true));
		assertEquals(4, VulkanDxgiAsyncPresenter.frameQueueLimit(4, false, false));
	}

	@Test
	void warmupHandlesDuplicateAcquiresAndThreeImageSwapchains() {
		FakeOps ops = new FakeOps();
		ops.imageCount = 3;
		ops.scriptedAcquireImages = new int[]{0, 0, 1, 2};
		var ctrl = new VulkanNvDxgiHeartbeat.Controller(ops, 4, 8, 500_000_000L, 1);
		assertTrue(ctrl.ensureReadyAtSafeBoundary());
		assertEquals(4, ops.presentCalls);
		assertEquals(List.of(false, true, false, false), ops.submitWasInited);
		assertEquals(0L, ctrl.submitsSincePresent());

		// 4 submissions trigger gameplay beat with non-blocking acquire timeout=0.
		for (int i = 0; i < 4; i++) ctrl.noteGraphicsSubmit();
		assertEquals(VulkanNvDxgiHeartbeat.BeatOutcome.PRESENTED, ctrl.maybeBeatGameplay());
		assertEquals(0L, ops.lastAcquireTimeouts.get(ops.lastAcquireTimeouts.size() - 1));
		assertEquals(0L, ctrl.submitsSincePresent());

		// Native present resets submission counter.
		ctrl.noteGraphicsSubmit();
		ctrl.noteGraphicsSubmit();
		ctrl.noteNativePresent();
		assertEquals(0L, ctrl.submitsSincePresent());
	}

	@Test
	void acquireTimeoutUsesTimeWindowBeforeRetiringAndNeverSubmits() {
		FakeOps ops = new FakeOps();
		ops.clockStepNs = 100_000_000L; // 100 ms per nanoTime() call
		var ctrl = new VulkanNvDxgiHeartbeat.Controller(ops, 2, 3, 250_000_000L, 1);
		assertTrue(ctrl.ensureReadyAtSafeBoundary());
		int submitsAfterWarmup = ops.submitCalls;

		ctrl.noteGraphicsSubmit();
		ctrl.noteGraphicsSubmit();

		ops.nextAcquireResult = VK10.VK_TIMEOUT;
		assertEquals(VulkanNvDxgiHeartbeat.BeatOutcome.BUSY, ctrl.maybeBeatGameplay());
		ops.nextAcquireResult = VK10.VK_NOT_READY;
		assertEquals(VulkanNvDxgiHeartbeat.BeatOutcome.BUSY, ctrl.maybeBeatGameplay());
		assertEquals(submitsAfterWarmup, ops.submitCalls);

		// 3rd skip is at +200ms (< 250ms window) -> still BUSY!
		assertEquals(VulkanNvDxgiHeartbeat.BeatOutcome.BUSY, ctrl.maybeBeatGameplay());
		// 4th skip is at +300ms (>= 250ms window & >= minSkips=3) -> retires cleanly!
		assertEquals(VulkanNvDxgiHeartbeat.BeatOutcome.RETIRED, ctrl.maybeBeatGameplay());
		assertTrue(ctrl.isPermanentlyRetired());
		assertEquals(1, ops.destroyCalls);
	}

	@Test
	void pendingAcquireFenceBlocksDestructionUntilAcquireCompletes() {
		FakeOps ops = new FakeOps();
		var ctrl = new VulkanNvDxgiHeartbeat.Controller(ops, 1, 8, 500_000_000L, 1);
		assertTrue(ctrl.ensureReadyAtSafeBoundary());

		// Acquire succeeds with pending acquire fence, then image 1's present fence times out before submit.
		ops.autoRotateImage = false;
		ops.nextAcquireImage = 1;
		ops.acquireFenceSignalsImmediately = false;
		long img1PresFence = 131L;
		ops.fenceStatus.put(img1PresFence, VK10.VK_NOT_READY);
		ops.waitResult.put(img1PresFence, VK10.VK_TIMEOUT);
		int submitsBefore = ops.submitCalls;

		ctrl.noteGraphicsSubmit();
		assertEquals(VulkanNvDxgiHeartbeat.BeatOutcome.RETIRED, ctrl.maybeBeatGameplay());
		assertEquals(submitsBefore, ops.submitCalls, "Must not submit with unproven present fence");
		assertEquals(0, ops.destroyCalls, "Must not destroy while acquire and present fences are pending");
		assertTrue(ctrl.hasRetiredGenerations());

		// Even after present fence completes, pending acquire fence must STILL block destruction!
		ops.fenceStatus.put(img1PresFence, VK10.VK_SUCCESS);
		ops.waitResult.remove(img1PresFence);
		assertFalse(ctrl.tryReapRetired(0L));
		assertEquals(0, ops.destroyCalls, "Pending acquire fence must keep acquire semaphore alive");

		// Once acquire fence also signals, deferred reaping destroys the generation cleanly.
		long pendingAcqFence = ops.acquiredFences.get(ops.acquiredFences.size() - 1);
		ops.fenceStatus.put(pendingAcqFence, VK10.VK_SUCCESS);
		assertTrue(ctrl.tryReapRetired(0L));
		assertEquals(1, ops.destroyCalls);
		assertFalse(ctrl.hasRetiredGenerations());
	}

	@Test
	void submitAndPresentOomDoNotPoisonShutdown() {
		// 1. Submit OOM: submitFence is never accepted -> shutdown succeeds once acquire fence signals.
		FakeOps submitOomOps = new FakeOps();
		var c1 = new VulkanNvDxgiHeartbeat.Controller(submitOomOps, 1, 8, 500_000_000L, 1);
		assertTrue(c1.ensureReadyAtSafeBoundary());
		submitOomOps.nextSubmitResult = VK10.VK_ERROR_OUT_OF_HOST_MEMORY;
		c1.noteGraphicsSubmit();
		assertEquals(VulkanNvDxgiHeartbeat.BeatOutcome.RETIRED, c1.maybeBeatGameplay());
		assertTrue(c1.shutdown(50_000_000L), "Rejected submit OOM must not leave submitFence permanently pending");
		assertEquals(1, submitOomOps.destroyCalls);

		// 2. Present OOM: presFence is never accepted -> shutdown succeeds cleanly once submit+acq fences signal.
		FakeOps presentOomOps = new FakeOps();
		var c2 = new VulkanNvDxgiHeartbeat.Controller(presentOomOps, 1, 8, 500_000_000L, 1);
		assertTrue(c2.ensureReadyAtSafeBoundary());
		presentOomOps.nextPresentResult = VK10.VK_ERROR_OUT_OF_DEVICE_MEMORY;
		c2.noteGraphicsSubmit();
		assertEquals(VulkanNvDxgiHeartbeat.BeatOutcome.RETIRED, c2.maybeBeatGameplay());
		assertTrue(c2.shutdown(50_000_000L), "Rejected present OOM must not poison shutdown");
		assertEquals(1, presentOomOps.destroyCalls);
	}

	@Test
	void suboptimalSchedulesSingleRebuildAndDeviceLossDuringReapingLatches() {
		FakeOps ops = new FakeOps();
		var ctrl = new VulkanNvDxgiHeartbeat.Controller(ops, 1, 8, 500_000_000L, 1);
		assertTrue(ctrl.ensureReadyAtSafeBoundary());

		// OUT_OF_DATE on present keeps presFence tracked and schedules 1 rebuild.
		ops.nextPresentResult = KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR;
		ops.presentFenceSignalsImmediately = false;
		ctrl.noteGraphicsSubmit();
		assertEquals(VulkanNvDxgiHeartbeat.BeatOutcome.REBUILD_SCHEDULED, ctrl.maybeBeatGameplay());
		assertEquals(0, ops.destroyCalls);
		assertTrue(ctrl.hasRetiredGenerations());

		// Polling retired generation sees VK_ERROR_DEVICE_LOST -> latches deviceLost and blocks rebuild!
		long pendingPresFence = ops.presentedFences.get(ops.presentedFences.size() - 1);
		ops.fenceStatus.put(pendingPresFence, VK10.VK_ERROR_DEVICE_LOST);
		assertFalse(ctrl.tryReapRetired(0L));
		assertTrue(ctrl.isDeviceLost());
		assertTrue(ctrl.isPermanentlyRetired());
		assertFalse(ctrl.ensureReadyAtSafeBoundary(), "Latched device loss must block scheduled rebuild");
		assertFalse(ops.deviceLossOps.isEmpty());
		// Unproven handles on lost device are leaked safely (destroyCalls stays 0).
		assertFalse(ctrl.shutdown(50_000_000L));
		assertEquals(0, ops.destroyCalls);
	}
}
