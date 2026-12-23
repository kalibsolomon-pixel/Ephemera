package com.ephemera.core.pacing;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class VulkanReflexControllerTest {
	@Test
	void completedSubmitStaysRetiredWhenWorkerConfirmsAPause() {
		var ctrl = new VulkanReflexController();
		long t = 1_000_000_000L;
		ctrl.observeHardwareGpuSample(1_000_000, 0, false, t);
		ctrl.observeSubmitArrival(1, t, false, t - 350_000, false, 0, false);
		t += 100_000_000;
		ctrl.observeSubmitArrival(2, t, true, t - 300_000, false, 0, false);
		ctrl.observeGpuCompletion();
		ctrl.observeSubmitArrival(2, t + 50_000, false, t - 300_000, false, 0, false);
		t += 750_000;
		ctrl.observeSubmitArrival(3, t, false, t - 350_000, false, 0, false);
		assertEquals(600_000, ctrl.computePreInputWaitNs(t, false, false));
	}

	@Test
	void lateArrivalTimestampCannotResurrectCompletedGpuWork() {
		var ctrl = new VulkanReflexController();
		long enqueue = 1_000_000_000L;
		ctrl.observeHardwareGpuSample(1_000_000, 0, false, enqueue);
		ctrl.observeSubmitArrival(1, enqueue, true, enqueue - 300_000, false, 0, false);
		assertEquals(0, ctrl.computePreInputWaitNs(enqueue + 400_000, false, true));
		ctrl.observeSubmitArrival(1, enqueue + 50_000, false, enqueue - 300_000, false, 0, false);
		assertEquals(0, ctrl.computePreInputWaitNs(enqueue + 410_000, false, false));
		long next = enqueue + 750_000;
		ctrl.observeSubmitArrival(2, next, false, next - 350_000, false, 0, false);
		assertEquals(600_000, ctrl.computePreInputWaitNs(next, false, false));
	}

	@Test
	void isolatedSubmitStallKeepsTheNextInputQueueShallow() {
		var ctrl = new VulkanReflexController();
		long now = 1_000_000_000L;
		long gpuEnd = now;
		for (int i = 1; i <= 50; i++) {
			long wait = ctrl.computePreInputWaitNs(now, false, now >= gpuEnd);
			long poll = now + wait;
			long enqueue = poll + 400_000L;
			now = poll + (i == 41 ? 1_800_000L : 450_000L);
			long queued = Math.max(0L, gpuEnd - now);
			long idle = Math.max(0L, now - gpuEnd);
			if (i > 41) {
				assertEquals(0L, idle, "recovery must keep the GPU fed");
				assertTrue(queued < 200_000L, "extra queue time after stall: " + queued);
			}
			gpuEnd = Math.max(gpuEnd, now) + 700_000L;
			ctrl.observeSubmitArrival(i, ctrl.provisionalArrivalNs(enqueue), true, poll, false, 0L, false);
			ctrl.observeSubmitArrival(i, now, false, poll, false, 0L, false);
			ctrl.observeHardwareGpuSample(700_000L, idle, wait > 0L, now);
		}
	}

	@Test
	void sustainedCpuSlowdownStillCancelsPreInputWait() {
		var ctrl = new VulkanReflexController();
		long now = 1_000_000_000L;
		for (int i = 1; i <= 6; i++) {
			long poll = now;
			now += i <= 4 ? 450_000L : 1_800_000L;
			ctrl.observeHardwareGpuSample(700_000L, 0L, false, now);
			ctrl.observeSubmitArrival(i, now, false, poll, false, 0L, false);
		}
		assertEquals(0L, ctrl.computePreInputWaitNs(now, false, false));
	}

	@Test
	void locksOntoGpuStartWithNearZeroIdleAndShallowQueue() {
		VulkanReflexController ctrl = new VulkanReflexController();
		long cpuLeadNs = 460_000L; // pollEvents + render + worker submit
		long gpuNs = 620_000L;     // GPU-bound by 160 us
		long nowNs = 1_000_000_000L;
		long prevGpuEndNs = nowNs;

		long totalIdleNs = 0L;
		long totalQueueWaitNs = 0L;
		int measured = 0;

		for (int frame = 0; frame < 80; frame++) {
			boolean prevDone = nowNs >= prevGpuEndNs;
			long waitNs = ctrl.computePreInputWaitNs(nowNs, false, prevDone);
			nowNs += waitNs;
			long waitEndNs = nowNs;

			// CPU work + async worker vkQueueSubmit2KHR arrival
			nowNs += cpuLeadNs;
			long arriveNs = nowNs;
			long gpuStartNs = Math.max(prevGpuEndNs, arriveNs);
			long gpuIdleNs = Math.max(0L, gpuStartNs - prevGpuEndNs);
			long queueWaitNs = Math.max(0L, gpuStartNs - arriveNs);
			long gpuEndNs = gpuStartNs + gpuNs;

			ctrl.observeSubmitArrival(frame + 1L, arriveNs, false, waitEndNs, false, 0L, arriveNs >= prevGpuEndNs);
			ctrl.observeHardwareGpuSample(gpuNs, gpuIdleNs, waitNs > 0L, nowNs);

			prevGpuEndNs = gpuEndNs;
			if (frame >= 20) {
				totalIdleNs += gpuIdleNs;
				totalQueueWaitNs += queueWaitNs;
				measured++;
			}
		}

		long avgIdleNs = totalIdleNs / measured;
		long avgQueueWaitNs = totalQueueWaitNs / measured;
		// GPU stays ~99%+ busy (near-zero idle bubble) while queue wait collapses to ~margin (~20-70 us)
		assertTrue(avgIdleNs <= 10_000L, "Expected near-zero GPU idle gap, got " + avgIdleNs);
		assertTrue(avgQueueWaitNs <= 120_000L, "Expected shallow queue wait <= 120 us, got " + avgQueueWaitNs);
	}

	@Test
	void pendingWorkerSubmissionDoesNotPushWakePastGpuCompletion() {
		VulkanReflexController ctrl = new VulkanReflexController();
		long now = 1_000_000_000L;
		long gpuEnd = now;
		boolean waited = false;
		for (int i = 1; i <= 160; i++) {
			long enqueue = now + 315_000L;
			long arrival = enqueue + 20_000L;
			long idle = Math.max(0L, arrival - gpuEnd);
			gpuEnd = Math.max(arrival, gpuEnd) + 450_000L;
			ctrl.observeHardwareGpuSample(450_000L, idle, waited, enqueue);
			// The next input poll runs before the worker publishes the actual timestamp.
			ctrl.observeSubmitArrival(i, ctrl.provisionalArrivalNs(enqueue), true, now, false, 0L, false);
			long poll = enqueue + 5_000L;
			long wait = ctrl.computePreInputWaitNs(poll, false, false);
			ctrl.observeSubmitArrival(i, arrival, false, now, false, 0L, false);
			now = poll + wait;
			waited = wait > 0L;
			if (i > 10) {
				assertTrue(idle <= 15_000L, "Late submission at frame " + i);
				assertTrue(gpuEnd - arrival <= 600_000L, "Excessive queued work at frame " + i);
			}
		}
	}

	@Test
	void workerTimestampReplacementPreservesGpuFeedbackReceivedSinceEnqueue() {
		var measured = new VulkanReflexController();
		var async = new VulkanReflexController();
		long now = 1_000_000_000L;
		for (int frame = 1; frame <= 32; frame++) {
			long enqueue = now + 400_000L;
			long actual = enqueue + 20_000L;
			async.observeSubmitArrival(frame, async.provisionalArrivalNs(enqueue), true, now, false, 0, false);
			// The GPU timestamp for a retired frame can land before the worker publishes arrival.
			long idle = frame == 12 ? 25_000L : 0L;
			measured.observeHardwareGpuSample(700_000L, idle, true, actual);
			async.observeHardwareGpuSample(700_000L, idle, true, actual);
			measured.observeSubmitArrival(frame, actual, false, now, false, 0, false);
			async.observeSubmitArrival(frame, actual, false, now, false, 0, false);
			assertEquals(measured.marginNs(), async.marginNs(), "frame " + frame);
			assertEquals(measured.computePreInputWaitNs(actual, false, false),
				async.computePreInputWaitNs(actual, false, false));
			now += 700_000L;
		}
	}

	@Test
	void estimateFollowedByRealArrivalMatchesSingleRealObservation() {
		// Both cases: worker arrives later than estimate (real > est) and earlier than estimate (real < est).
		for (long realOffsetNs : new long[] { +40_000L, -35_000L }) {
			VulkanReflexController single = new VulkanReflexController();
			VulkanReflexController upgraded = new VulkanReflexController();

			long nowNs = 1_000_000_000L;
			long gpuNs = 700_000L;
			long leadNs = 450_000L;

			for (int frame = 1; frame <= 50; frame++) {
				long waitEnd = nowNs;
				long estArrive = waitEnd + leadNs;
				long realArrive = estArrive + realOffsetNs;

				// Reference: only receives the real measured arrival once.
				single.observeSubmitArrival(frame, realArrive, false, waitEnd, false, 0L, false);
				// Upgraded: receives provisional estimate first, then real arrival for the same submitIndex.
				upgraded.observeSubmitArrival(frame, estArrive, true, waitEnd, false, 0L, false);
				upgraded.observeSubmitArrival(frame, realArrive, false, waitEnd, false, 0L, false);
				// Duplicate real call must be an idempotent no-op.
				upgraded.observeSubmitArrival(frame, realArrive, false, waitEnd, false, 0L, false);

				single.observeHardwareGpuSample(gpuNs, 0L, frame > 1, realArrive);
				upgraded.observeHardwareGpuSample(gpuNs, 0L, frame > 1, realArrive);

				long probeNs = realArrive + 20_000L;
				assertEquals(
					single.computePreInputWaitNs(probeNs, false, false),
					upgraded.computePreInputWaitNs(probeNs, false, false),
					"Estimate->real upgrade diverged at frame " + frame + " (offset=" + realOffsetNs + ")"
				);
				assertFalse(upgraded.isGovernorSuspended(probeNs));
				nowNs = realArrive + 250_000L;
			}
		}
	}

	@Test
	void dropsWaitOnPredicted20HzTickFramesSoGpuNeverIdles() {
		VulkanReflexController ctrl = new VulkanReflexController();
		long nowNs = 1_000_000_000L;
		long prevGpuEndNs = nowNs;
		for (int i = 0; i < 40; i++) {
			boolean tick = (i % 10 == 0);
			long lead = tick ? 900_000L : 450_000L;
			long waitNs = ctrl.computePreInputWaitNs(nowNs, tick, nowNs >= prevGpuEndNs);
			nowNs += waitNs;
			long waitEnd = nowNs;
			nowNs += lead;
			long gpuStart = Math.max(prevGpuEndNs, nowNs);
			long gpuIdle = Math.max(0L, gpuStart - prevGpuEndNs);
			prevGpuEndNs = gpuStart + 700_000L;
			ctrl.observeSubmitArrival(i + 1L, nowNs, false, waitEnd, tick, 0L, nowNs >= prevGpuEndNs);
			ctrl.observeHardwareGpuSample(700_000L, gpuIdle, waitNs > 0L, nowNs);
		}
		long nonTickWait = ctrl.computePreInputWaitNs(nowNs, false, false);
		long tickWait = ctrl.computePreInputWaitNs(nowNs, true, false);
		assertTrue(nonTickWait > 100_000L, "Non-tick frame should wait to trim queue, got " + nonTickWait);
		assertEquals(0L, tickWait, "Tick frame (lead 900 us > GPU 700 us) must not add pre-input wait");
	}

	@Test
	void safetyGovernorSuspendsWaitWhenIdleBubblesExceedTenPercent() {
		VulkanReflexController ctrl = new VulkanReflexController();
		long nowNs = 1_000_000_000L;
		ctrl.observeSubmitArrival(1L, nowNs, false, nowNs - 400_000L, false, 0L, false);
		for (int i = 0; i < 35; i++) {
			nowNs += 700_000L;
			// Feed 10 frames with 60 us Reflex-caused GPU idle bubbles (> 6/64 threshold)
			long idle = (i < 10) ? 60_000L : 0L;
			ctrl.observeHardwareGpuSample(700_000L, idle, true, nowNs);
		}
		assertTrue(ctrl.isGovernorSuspended(nowNs), "Safety governor must engage when idle rate exceeds 10%");
		assertEquals(0L, ctrl.computePreInputWaitNs(nowNs, false, false));
	}

	@Test
	void staysZeroWhenCpuBoundOrCapped() {
		VulkanReflexController ctrl = new VulkanReflexController();
		long nowNs = 1_000_000_000L;
		for (int i = 0; i < 40; i++) {
			long waitEnd = nowNs;
			nowNs += 650_000L;
			ctrl.observeSubmitArrival(i + 1L, nowNs, false, waitEnd, false, 0L, true);
			// CPU-bound frames have natural GPU idle gaps with reflexWaited == false; must NOT trip governor or inflate margin!
			ctrl.observeHardwareGpuSample(480_000L, 170_000L, false, nowNs);
		}
		assertEquals(0L, ctrl.computePreInputWaitNs(nowNs, false, false));
		assertEquals(0L, ctrl.computePreInputWaitNs(nowNs, false, true));
		assertTrue(!ctrl.isGovernorSuspended(nowNs), "CPU-bound idle gaps must not trip Reflex governor");
		assertTrue(ctrl.marginNs() <= 60_000L, "CPU-bound idle gaps must not inflate margin, got " + ctrl.marginNs());
	}

	@Test
	void steadyGpuBoundRunNeverDriftsIntoGovernorOscillation() {
		VulkanReflexController ctrl = new VulkanReflexController();
		long cpuLeadNs = 450_000L;
		long gpuNs = 700_000L;
		long nowNs = 1_000_000_000L;
		long prevGpuEndNs = nowNs;

		for (int frame = 0; frame < 500; frame++) {
			boolean prevDone = nowNs >= prevGpuEndNs;
			long waitNs = ctrl.computePreInputWaitNs(nowNs, false, prevDone);
			nowNs += waitNs;
			long waitEndNs = nowNs;
			nowNs += cpuLeadNs;
			long arriveNs = nowNs;
			long gpuStartNs = Math.max(prevGpuEndNs, arriveNs);
			long gpuIdleNs = Math.max(0L, gpuStartNs - prevGpuEndNs);
			prevGpuEndNs = gpuStartNs + gpuNs;

			ctrl.observeSubmitArrival(frame + 1L, arriveNs, false, waitEndNs, false, 0L, arriveNs >= prevGpuEndNs);
			ctrl.observeHardwareGpuSample(gpuNs, gpuIdleNs, waitNs > 0L, nowNs);
			assertFalse(ctrl.isGovernorSuspended(nowNs), "Reflex must not drift into governor oscillation at frame " + frame);
		}
	}
}
