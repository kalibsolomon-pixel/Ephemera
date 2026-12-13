package com.ephemera.core.pacing;

import com.ephemera.core.platform.RawMouseResampler;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class EphemeraFramePacerTest {
	private static final class FakeWaitOps implements EphemeraFramePacer.WaitOps {
		long nowNs;
		long parkOvershootNs;
		long earlyWakeActualNs = -1L;
		boolean interrupted;
		boolean precise;
		final List<Long> parkRequests = new ArrayList<>();
		final List<Long> spinTailDeadlines = new ArrayList<>();
		int spins;

		FakeWaitOps(long startNs) {
			this.nowNs = startNs;
		}

		@Override
		public long nanoTime() {
			return nowNs;
		}

		@Override
		public void parkNanos(long nanos) {
			parkRequests.add(nanos);
			if (earlyWakeActualNs >= 0L) {
				nowNs += earlyWakeActualNs;
				earlyWakeActualNs = -1L;
			} else {
				nowNs += Math.max(0L, nanos + parkOvershootNs);
			}
		}

		@Override
		public void onSpinWait() {
			spins++;
			nowNs += 50_000L; // 50 us spin step
		}

		@Override
		public boolean isInterrupted() {
			return interrupted;
		}

		@Override
		public void beforeSpinTail(long deadlineNs) {
			spinTailDeadlines.add(deadlineNs);
		}

		@Override
		public boolean preciseWakeSource() {
			return precise;
		}
	}

	@Test
	void frameHeadArmsThenPacesAndSuppressesDuplicatePostSwap() {
		FakeWaitOps ops = new FakeWaitOps(1_000_000_000L);
		EphemeraFramePacer pacer = new EphemeraFramePacer(ops);

		// Frame 1: arming returns 0 wait, but frame-head still owns the cadence so vanilla is cancelled
		assertEquals(0L, pacer.paceFrameHead(120, true, 500));
		assertTrue(pacer.pacePostSwap(120, 500), "Vanilla must not sleep on the frame frame-head just armed");

		// Frame 2: on time, waits until exact deadline and suppresses post-swap
		ops.nowNs += 2_000_000L; // 2 ms work, ~6.33 ms left in 120 fps period
		long waited = pacer.paceFrameHead(120, true, 500);
		assertTrue(waited > 5_000_000L && waited < 7_000_000L);
		assertTrue(pacer.pacePostSwap(120, 500), "Post-swap must be cancelled when frame-head already waited");
		assertEquals(1, ops.parkRequests.size());
	}

	@Test
	void frameHeadPostHitchReanchorStillCancelsVanillaPostSwap() {
		FakeWaitOps ops = new FakeWaitOps(1_000_000_000L);
		EphemeraFramePacer pacer = new EphemeraFramePacer(ops);

		assertEquals(0L, pacer.paceFrameHead(120, true, 500));
		assertTrue(pacer.pacePostSwap(120, 500));
		ops.nowNs += 2_000_000L;
		assertTrue(pacer.paceFrameHead(120, true, 500) > 0L);
		assertTrue(pacer.pacePostSwap(120, 500));
		int parksBeforeHitch = ops.parkRequests.size();

		// 50 ms hitch (> 0.75 * 8.33 ms period): frame-head re-anchors without waiting...
		ops.nowNs += 50_000_000L;
		assertEquals(0L, pacer.paceFrameHead(120, true, 500));
		// ...and post-swap must still cancel vanilla so the re-anchored frame is not waited twice.
		assertTrue(pacer.pacePostSwap(120, 500), "Post-hitch re-anchor must not hand the wait back to vanilla");
		assertEquals(parksBeforeHitch, ops.parkRequests.size());
		assertEquals(EphemeraFramePacer.HookPoint.FRAME_HEAD, pacer.activeOwner());
	}

	@Test
	void hugeUptimeNanoTimePreservesExactFractionalCadence() {
		long uptimeNs = 1_000_000_000_000_000L; // ~11.5 days, far beyond double's exact-ns range
		for (int fps : new int[] {144, 240}) {
			EphemeraFramePacer pacer = new EphemeraFramePacer(new FakeWaitOps(uptimeNs));
			double periodNs = 1_000_000_000.0 / fps;
			assertEquals(0L, pacer.advanceDeadline(EphemeraFramePacer.HookPoint.POST_SWAP, fps, uptimeNs));

			int frames = 10_000;
			for (int k = 1; k <= frames; k++) {
				long expected = uptimeNs + Math.round(k * periodNs);
				// Arrive slightly early each frame so only the on-time cadence path is exercised.
				long target = pacer.advanceDeadline(EphemeraFramePacer.HookPoint.POST_SWAP, fps, expected - 1_000L);
				assertEquals(expected, target, "fps=" + fps + " frame=" + k);
			}
		}
	}

	@Test
	void adaptiveOvershootWidensReserveQuicklyOnWindowsTimerJitter() {
		FakeWaitOps ops = new FakeWaitOps(1_000_000_000L);
		ops.parkOvershootNs = 1_600_000L; // 1.6 ms late wakeups
		EphemeraFramePacer pacer = new EphemeraFramePacer(ops);

		int initialMicros = pacer.adaptiveOvershootMicros();
		for (int i = 0; i < 6; i++) {
			pacer.observeParkOvershoot(5_000_000L, 6_600_000L);
		}
		int adaptedMicros = pacer.adaptiveOvershootMicros();
		assertTrue(adaptedMicros > initialMicros + 800,
			"Fast-attack overshoot estimator should adapt within a few frames: " + adaptedMicros);
		assertTrue(pacer.effectiveReserveNs(500_000L) > 1_200_000L);
	}

	@Test
	void earlyWakeupReparksBoundedInsteadOfSpinningForMilliseconds() {
		FakeWaitOps ops = new FakeWaitOps(1_000_000_000L);
		ops.earlyWakeActualNs = 100_000L; // spurious 0.1 ms wake on first park
		EphemeraFramePacer pacer = new EphemeraFramePacer(ops);

		long deadline = ops.nowNs + 10_000_000L; // 10 ms deadline
		pacer.waitUntil(deadline, 500);
		assertEquals(2, ops.parkRequests.size(), "Early wakeup should repark once rather than spinning 9.9 ms");
		assertTrue(ops.nowNs >= deadline);
	}

	@Test
	void mildlyLateFrameAppliesSoftPhaseRecoveryWithoutSawtooth() {
		FakeWaitOps ops = new FakeWaitOps(1_000_000_000L);
		EphemeraFramePacer pacer = new EphemeraFramePacer(ops);

		long period = 10_000_000L; // 100 fps
		assertEquals(0L, pacer.advanceDeadline(EphemeraFramePacer.HookPoint.FRAME_HEAD, 100, ops.nowNs));

		// Frame arrives 3 ms late (within 0.75 * period): returns past deadline (immediate exit)
		// and shifts next deadline forward by half the lateness (+1.5 ms) to damp sawtooth oscillation.
		long lateNow = ops.nowNs + period + 3_000_000L;
		long target1 = pacer.advanceDeadline(EphemeraFramePacer.HookPoint.FRAME_HEAD, 100, lateNow);
		assertEquals(ops.nowNs + period, target1);

		long target2 = pacer.advanceDeadline(EphemeraFramePacer.HookPoint.FRAME_HEAD, 100, lateNow + 1_000_000L);
		assertEquals(ops.nowNs + 2 * period + 1_500_000L, target2);
	}

	@Test
	void captureModeCapsSpinReserveEvenAfterHeavyOvershoot() {
		FakeWaitOps ops = new FakeWaitOps(1_000_000_000L);
		EphemeraFramePacer pacer = new EphemeraFramePacer(ops);

		// Fresh pacer: normal mode uses adaptive reserve (> 300 us), capture mode caps at 300 us
		assertTrue(pacer.effectiveReserveNs(300_000L, false) > 600_000L);
		assertEquals(300_000L, pacer.effectiveReserveNs(300_000L, true));

		// Feed repeated 4 ms overshoots that push adaptive reserve to 3.5 ms in normal mode
		for (int i = 0; i < 20; i++) {
			pacer.observeParkOvershoot(1_000_000L, 5_000_000L);
		}
		assertEquals(3_500_000L, pacer.effectiveReserveNs(300_000L, false));
		assertEquals(300_000L, pacer.effectiveReserveNs(300_000L, true));

		// Clean wake in capture mode: parks almost the full 10 ms and spins <= 300 us (<= 6 * 50 us steps)
		ops.parkOvershootNs = 0L;
		long deadline1 = ops.nowNs + 10_000_000L;
		pacer.waitUntil(deadline1, 300, true);
		assertEquals(1, ops.parkRequests.size());
		assertEquals(9_700_000L, ops.parkRequests.get(0));
		assertTrue(ops.spins <= 6, "Capture spin tail must stay bounded at 300 us, got spins=" + ops.spins);

		// Late wake in capture mode: zero busy-spinning after oversleeping past deadline
		ops.parkRequests.clear();
		ops.spins = 0;
		ops.parkOvershootNs = 800_000L;
		long deadline2 = ops.nowNs + 10_000_000L;
		pacer.waitUntil(deadline2, 300, true);
		assertEquals(1, ops.parkRequests.size());
		assertEquals(0, ops.spins, "Late wake past deadline must not spin");
	}

	@Test
	void endingWorkBeforeLimiterSleepPreservesUploadBudgetHeadroom() {
		FrameBudgetPacer cleanBudget = new FrameBudgetPacer();
		FrameBudgetPacer pollutedBudget = new FrameBudgetPacer();
		long t = 1_000_000_000L;
		long periodNs = 16_666_667L; // 60 fps
		long workNs = 4_000_000L;    // 4 ms pure CPU work

		cleanBudget.setActiveOwner(FrameBudgetPacer.PacerOwner.EPHEMERA, 60);
		pollutedBudget.setActiveOwner(FrameBudgetPacer.PacerOwner.EPHEMERA, 60);

		for (int i = 0; i < 10; i++) {
			cleanBudget.beginFrameWork(t);
			cleanBudget.endFrameWork(t + workNs); // ended before limiter sleep
			pollutedBudget.beginFrameWork(t);
			pollutedBudget.endFrameWork(t + periodNs); // erroneously included sleep
			t += periodNs;
		}

		long cleanUploadNs = cleanBudget.computeUploadBudgetNs(8, true, t);
		long pollutedUploadNs = pollutedBudget.computeUploadBudgetNs(8, true, t);
		assertTrue(cleanUploadNs >= 5_000_000L, "4 ms work at 60 fps should leave >5 ms upload budget, got " + cleanUploadNs);
		assertEquals(0L, pollutedUploadNs, "Including sleep collapses capped budget to 0 ns instead of inflating to a 0.5 ms floor");
	}

	@Test
	void twoStagePredictivePacingEliminates20HzTickSawtoothAt240Fps() {
		FakeWaitOps ops = new FakeWaitOps(10_000_000_000L);
		ops.parkOvershootNs = 0L;
		EphemeraFramePacer pacer = new EphemeraFramePacer(ops);

		int fps = 240;
		long periodNs = Math.round(1_000_000_000.0 / fps); // 4,166,667 ns
		List<Long> presentTimestamps = new ArrayList<>();

		// Simulate 60 frames: every 12th frame is a 20 Hz game tick taking 2.3 ms instead of 0.65 ms.
		for (int f = 0; f < 60; f++) {
			boolean isTick = (f % 12) == 0;
			pacer.paceTwoStageHead(fps, true, isTick, 500, false);
			long workStart = ops.nowNs;
			long cpuWork = isTick ? 2_300_000L : 650_000L;
			ops.nowNs += cpuWork;
			pacer.observeCpuWork(ops.nowNs - workStart, isTick);
			assertTrue(pacer.paceTwoStagePrePresent(fps, 500, false));
			presentTimestamps.add(ops.nowNs);
			// Post-swap must cancel vanilla so we never double-wait.
			assertTrue(pacer.pacePostSwap(fps, 500, false));
		}

		// After initial 15 frames of estimator warmup, EVERY present-to-present interval (including
		// across 20 Hz tick frames!) must be within +/- 100 us of the exact 4.167 ms period.
		long maxDeviationNs = 0L;
		for (int i = 16; i < presentTimestamps.size(); i++) {
			long dt = presentTimestamps.get(i) - presentTimestamps.get(i - 1);
			maxDeviationNs = Math.max(maxDeviationNs, Math.abs(dt - periodNs));
		}
		assertTrue(maxDeviationNs <= 100_000L,
			"Two-stage pacing should hold flat 240 FPS across 20 Hz ticks; max deviation=" + (maxDeviationNs / 1000L) + " us");
	}

	@Test
	void highFpsCapsBoundSpinReserveSo500And1000FpsStillPark() {
		FakeWaitOps ops = new FakeWaitOps(1_000_000_000L);
		EphemeraFramePacer pacer = new EphemeraFramePacer(ops);

		// Inject heavy OS wake jitter (3 ms) that would normally push reserve to 3.5 ms
		for (int i = 0; i < 15; i++) {
			pacer.observeParkOvershoot(1_000_000L, 4_000_000L);
		}
		// At 1000 FPS (1.0 ms period), reserve must clamp <= 600 us so idle time still parks
		long res1000 = pacer.effectiveReserveNs(500_000L, false, 1_000_000L);
		assertTrue(res1000 <= 600_000L && res1000 >= 200_000L, "1000 FPS reserve=" + res1000);
		// At 500 FPS (2.0 ms period), reserve must clamp <= 1.2 ms
		long res500 = pacer.effectiveReserveNs(500_000L, false, 2_000_000L);
		assertTrue(res500 <= 1_200_000L && res500 >= 200_000L, "500 FPS reserve=" + res500);
	}

	@Test
	void preciseWakeSourceDecaysReserveBelowLegacyAdaptiveFloor() {
		FakeWaitOps precise = new FakeWaitOps(1_000_000_000L);
		precise.precise = true;
		EphemeraFramePacer precisePacer = new EphemeraFramePacer(precise);
		FakeWaitOps coarse = new FakeWaitOps(1_000_000_000L);
		EphemeraFramePacer coarsePacer = new EphemeraFramePacer(coarse);

		// Long quiet stretch with exact wakes: precise sources decay to the 80 us estimate floor,
		// coarse LockSupport-style sources keep the conservative 200 us floor.
		for (int i = 0; i < 400; i++) {
			precisePacer.observeParkOvershoot(1_000_000L, 1_000_000L);
			coarsePacer.observeParkOvershoot(1_000_000L, 1_000_000L);
		}
		// Precise steady state at 1000 FPS: adaptive floor ~312.5 us (150 * 1.25 + 125 pad), still
		// well below the coarse LockSupport steady-state reserve.
		long preciseRes = precisePacer.effectiveReserveNs(500_000L, false, 1_000_000L);
		assertTrue(preciseRes >= 250_000L, "Precise reserve must cover Windows waitable timer jitter, got " + preciseRes);
		assertTrue(preciseRes <= 350_000L, "Precise steady reserve=" + preciseRes);
		// Coarse steady state keeps the legacy conservative floor.
		long coarseRes = coarsePacer.effectiveReserveNs(500_000L, false, 1_000_000L);
		assertTrue(coarseRes >= 400_000L, "Coarse steady reserve=" + coarseRes);
		assertTrue(coarseRes <= 600_000L, "Coarse steady reserve=" + coarseRes);
		assertTrue(preciseRes < coarseRes, "Precise reserve must remain below coarse reserve");
	}

	@Test
	void twoStageExactTickTimingAvoidsFalseEarlyWakeAndResistsGcSpike() {
		FakeWaitOps ops = new FakeWaitOps(10_000_000_000L);
		ops.parkOvershootNs = 0L;
		EphemeraFramePacer pacer = new EphemeraFramePacer(ops);

		int fps = 240; // 4.167 ms period
		// Arm and train estimators: non-tick ~0.4 ms, tick ~2.0 ms
		pacer.paceTwoStageHead(fps, true, Long.MAX_VALUE, 500, false);
		pacer.paceTwoStagePrePresent(fps, 500, false);
		for (int i = 0; i < 12; i++) {
			pacer.observeCpuWork(400_000L, false);
			pacer.observeCpuWork(2_000_000L, true);
		}

		// Case 1: Tick is 4.5 ms away (> normalWake + 1 ms) -> must NOT wake early! Stage 1 is
		// park-only, so it stops up to one OS overshoot estimate (~0.35 ms) short of normalWake.
		long start1 = ops.nowNs;
		pacer.paceTwoStageHead(fps, true, 4_500_000L, 500, false);
		long waited1 = ops.nowNs - start1;
		assertTrue(waited1 > 2_950_000L, "Should wait close to normalWake (~3.4 ms), waited=" + (waited1 / 1000L) + " us");
		ops.nowNs += 400_000L;
		pacer.paceTwoStagePrePresent(fps, 500, false);

		// Case 2a (vanilla wall-clock fallback, subMsStableSample=false): tick is 2.6 ms away
		// (after tickWake ~1.8 ms, before normalWake ~3.4 ms) -> must wait until tickDue + 0.5 ms
		// (~3.1 ms, less the park-only overshoot allowance), NOT prematurely at tickWake (~1.8 ms).
		long start2 = ops.nowNs;
		pacer.paceTwoStageHead(fps, true, 2_600_000L, 500, false, false);
		long waited2 = ops.nowNs - start2;
		assertTrue(waited2 > 2_600_000L && waited2 <= 3_100_000L,
			"Wall-clock fallback should wake just after tick boundary (~3.1 ms), waited=" + (waited2 / 1000L) + " us");
		ops.nowNs += 400_000L;
		pacer.paceTwoStagePrePresent(fps, 500, false);

		// Case 2b (sub-ms stable sampling, subMsStableSample=true): tick is 3.7 ms away (inside
		// targetPresent ~4.17 ms, even AFTER normalWake ~3.4 ms!) -> advanceGameTime() samples at
		// targetPresent so the tick WILL run on this frame; Stage 1 must wake immediately at
		// tickWake (~1.8 ms, less overshoot allowance) so the 2.0 ms tick finishes before targetPresent.
		long start2b = ops.nowNs;
		pacer.paceTwoStageHead(fps, true, 3_700_000L, 500, false, true);
		long waited2b = ops.nowNs - start2b;
		long target2b = pacer.latchedTargetPresentNs();
		assertTrue(waited2b < 2_000_000L,
			"Sub-ms stable mode must wake early at tickWake (~1.5-1.8 ms), waited=" + (waited2b / 1000L) + " us");
		ops.nowNs += 2_000_000L; // full 20 Hz tick + render work
		assertTrue(ops.nowNs <= target2b,
			"Full 2.0 ms tick work must still finish before targetPresent! over=" + ((ops.nowNs - target2b) / 1000L) + " us");
		pacer.paceTwoStagePrePresent(fps, 500, false);

		// Case 3: Single 20 ms GC outlier must not blow up predictedTickWorkMs or linger for seconds.
		double beforeGc = pacer.predictedTickWorkMs();
		pacer.observeCpuWork(20_000_000L, true);
		assertTrue(pacer.predictedTickWorkMs() < beforeGc + 0.5,
			"Single GC outlier should stay damped; before=" + beforeGc + " after=" + pacer.predictedTickWorkMs());
		for (int i = 0; i < 12; i++) {
			pacer.observeCpuWork(1_800_000L, true);
		}
		assertTrue(pacer.predictedTickWorkMs() < 2.1, "Tick estimator should decay quickly within 12 ticks");
	}

	@Test
	void prePresentStateResetsOnUncappedTransitionAndAccountsForBlockingSwap() {
		FakeWaitOps ops = new FakeWaitOps(10_000_000_000L);
		EphemeraFramePacer pacer = new EphemeraFramePacer(ops);

		// Arm PRE_PRESENT at 240 FPS
		pacer.paceTwoStageHead(240, true, Long.MAX_VALUE, 500, false);
		pacer.paceTwoStagePrePresent(240, 500, false);
		assertEquals(EphemeraFramePacer.HookPoint.PRE_PRESENT, pacer.activeOwner());

		// Observe a 0.8 ms blocking swap (e.g. GL glfwSwapBuffers)
		ops.nowNs += 800_000L;
		pacer.observePostPresent(ops.nowNs, 240);
		assertEquals(EphemeraFramePacer.HookPoint.PRE_PRESENT, pacer.activeOwner());

		// Transition to uncapped / VSync via paceFrameHead(0, false, ...) must clear PRE_PRESENT ownership
		pacer.paceFrameHead(0, false, 500, false);
		assertEquals(EphemeraFramePacer.HookPoint.NONE, pacer.activeOwner());
		assertEquals(0L, pacer.latchedTargetPresentNs());
	}

	@Test
	void coarseTimerParksWithoutSpinningAndStillWakesAheadOfTargetPresent() {
		FakeWaitOps ops = new FakeWaitOps(10_000_000_000L);
		ops.parkOvershootNs = 60_000L;
		EphemeraFramePacer pacer = new EphemeraFramePacer(ops);
		int fps = 240;

		pacer.paceTwoStageHead(fps, true, Long.MAX_VALUE, 500, false);
		pacer.paceTwoStagePrePresent(fps, 500, false);
		for (int f = 0; f < 40; f++) {
			boolean tick = (f % 12) == 0;
			ops.spins = 0;
			long before = ops.nowNs;
			long waited = pacer.paceTwoStageHead(fps, true, tick ? 0L : Long.MAX_VALUE, 500, false);
			long target = pacer.latchedTargetPresentNs();
			assertEquals(0, ops.spins, "Coarse timers must not spin at Stage 1 (frame " + f + ")");
			assertTrue(waited > 0L && ops.nowNs > before, "Stage 1 must still park (frame " + f + ")");
			assertTrue(target > 0L && ops.nowNs < target, "Stage 1 must wake ahead of targetPresent (frame " + f + ")");
			ops.nowNs += tick ? 1_500_000L : 400_000L;
			pacer.observeCpuWork(tick ? 1_500_000L : 400_000L, tick);
			pacer.paceTwoStagePrePresent(fps, 500, false);
			assertTrue(ops.nowNs >= target, "Stage 2 keeps the exact spin-tail present alignment");
		}
	}

	@Test
	void preciseInputWaitAbsorbsWakeJitterWithoutSignallingThePresentWorker() {
		FakeWaitOps ops = new FakeWaitOps(1_000_000_000L);
		ops.precise = true;
		EphemeraFramePacer pacer = new EphemeraFramePacer(ops);
		for (int i = 0; i < 100; i++) {
			ops.spins = 0;
			ops.parkOvershootNs = (i % 5) * 100_000L;
			long deadline = ops.nowNs + 3_000_000L;
			pacer.waitForInput(deadline, 500, false, 4_166_667L);
			assertEquals(deadline, ops.nowNs);
			assertTrue(ops.spins <= 10, "input spin must fit in 500 us");
		}
		assertEquals(100, ops.parkRequests.size());
		assertTrue(ops.spinTailDeadlines.isEmpty());
	}

	@Test
	void shortInputTailsStillSampleOnTheSame240HzDeadlineAfterAParkSpike() {
		for (int micros : new int[] {100, 150, 250, 350, 450, 500}) {
			FakeWaitOps ops = new FakeWaitOps(1_000_000_000L);
			ops.precise = true;
			EphemeraFramePacer pacer = new EphemeraFramePacer(ops);
			pacer.observeParkOvershoot(1_000_000L, 2_000_000L);
			for (int frame = 0; frame < 60; frame++) {
				long deadline = ops.nowNs + 3_000_000L;
				ops.parkOvershootNs = (frame % 3) * 50_000L;
				ops.spins = 0;
				pacer.waitForInput(deadline, micros, false, 4_166_667L);
				assertEquals(deadline, ops.nowNs, "spin budget in us: " + micros);
				assertTrue(ops.spins * 50 <= micros);
			}
			assertEquals(60, ops.parkRequests.size());
			assertTrue(ops.spinTailDeadlines.isEmpty());
		}
	}

	@Test
	void inputWaitYieldsDuringCaptureSlowCapsInterruptsAndLargeEarlyWakes() {
		FakeWaitOps ops = new FakeWaitOps(1_000_000_000L);
		ops.precise = true;
		EphemeraFramePacer pacer = new EphemeraFramePacer(ops);
		pacer.waitForInput(ops.nowNs + 3_000_000L, 500, true, 4_166_667L);
		pacer.waitForInput(ops.nowNs + 3_000_000L, 500, false, 16_666_667L);
		pacer.waitForInput(ops.nowNs + 100_000L, 500, false, 4_166_667L);
		ops.interrupted = true;
		pacer.waitForInput(ops.nowNs + 3_000_000L, 500, false, 4_166_667L);
		ops.interrupted = false;
		// One millisecond left is too short to re-park but too long to busy-wait.
		ops.earlyWakeActualNs = 2_000_000L;
		pacer.waitForInput(ops.nowNs + 3_000_000L, 500, false, 4_166_667L);
		assertEquals(0, ops.spins);
		int previousParks = ops.parkRequests.size();
		ops.earlyWakeActualNs = 1_000L;
		pacer.waitForInput(ops.nowNs + 3_000_000L, 500, false, 4_166_667L);
		assertEquals(previousParks + 2, ops.parkRequests.size());
		assertTrue(ops.spins <= 10);
	}

	@Test
	void stableSampleLatchesNormalWakeAndClearsOutsideTwoStageCappedFrames() {
		FakeWaitOps ops = new FakeWaitOps(10_000_000_000L);
		ops.parkOvershootNs = 0L;
		EphemeraFramePacer pacer = new EphemeraFramePacer(ops);
		int fps = 240;
		long periodNs = 1_000_000_000L / fps;

		// Arming frames never latch a stable sample.
		pacer.paceTwoStageHead(fps, true, Long.MAX_VALUE, 500, false);
		assertEquals(0L, pacer.latchedStableSampleNs());
		pacer.paceTwoStagePrePresent(fps, 500, false);
		for (int i = 0; i < 12; i++) {
			pacer.observeCpuWork(400_000L, false);
			pacer.observeCpuWork(2_500_000L, true);
		}

		// Tick frame: Stage 1 wakes early, and the stable sample anchors to canonical targetPresent.
		pacer.paceTwoStageHead(fps, true, 0L, 500, false);
		long stable = pacer.latchedStableSampleNs();
		long target = pacer.latchedTargetPresentNs();
		assertEquals(target, stable, "Stable sample must anchor to canonical targetPresent");
		assertTrue(stable > ops.nowNs + 1_500_000L, "Tick frame woke early ahead of targetPresent");
		assertEquals(stable, pacer.stableSampleNs(ops.nowNs));
		// Outside the sanity window (> 1.25 periods ahead, or well behind) falls back to now.
		long maxLead = periodNs + (periodNs >> 2);
		assertEquals(stable - maxLead - 1L, pacer.stableSampleNs(stable - maxLead - 1L));
		assertEquals(stable, pacer.stableSampleNs(ops.nowNs), "An early query must not invalidate this frame");
		assertEquals(stable + 400_000L, pacer.stableSampleNs(stable + 400_000L));
		// Stage 2 consumes it.
		ops.nowNs += 2_500_000L;
		pacer.paceTwoStagePrePresent(fps, 500, false);
		assertEquals(0L, pacer.latchedStableSampleNs());

		// Non-tick frame also latches canonical targetPresent (immune to EWMA work fluctuations).
		pacer.paceTwoStageHead(fps, true, Long.MAX_VALUE, 500, false);
		assertEquals(pacer.latchedTargetPresentNs(), pacer.latchedStableSampleNs());
		ops.nowNs += 400_000L;
		pacer.paceTwoStagePrePresent(fps, 500, false);

		// Hitch before frame start: re-anchor, no stable sample.
		ops.nowNs += 3L * periodNs;
		pacer.paceTwoStageHead(fps, true, 0L, 500, false);
		assertEquals(0L, pacer.latchedStableSampleNs());
		pacer.paceTwoStagePrePresent(fps, 500, false);

		// Low latency off, uncapped, and reset all clear it.
		pacer.paceTwoStageHead(fps, false, 0L, 500, false);
		assertEquals(0L, pacer.latchedStableSampleNs());
		pacer.paceTwoStagePrePresent(fps, 500, false);
		pacer.paceTwoStageHead(fps, true, 0L, 500, false);
		assertTrue(pacer.latchedStableSampleNs() > 0L);
		pacer.paceTwoStageHead(0, true, 0L, 500, false);
		assertEquals(0L, pacer.latchedStableSampleNs());
		assertEquals(ops.nowNs, pacer.stableSampleNs(ops.nowNs));
		pacer.reset();
		assertEquals(0L, pacer.latchedStableSampleNs());
	}

	@Test
	void lateSubmissionKeepsMouseAndWalkingStepsTogether() {
		var ops = new FakeWaitOps(10_000_000_000L);
		var pacer = new EphemeraFramePacer(ops);
		var mouse = new RawMouseResampler();
		long packet = ops.nowNs, previous = 0;
		int sent = 0;
		double travel = 0;
		for (int i = 0; i < 32; i++) {
			pacer.paceTwoStageHead(240, true, Long.MAX_VALUE, 500, false, true, true);
			long target = pacer.latchedTargetPresentNs();
			long walking = pacer.stableSampleNs(ops.nowNs);
			while (packet <= ops.nowNs) {
				mouse.add(1, 0, 1, packet);
				packet += 125_000;
				sent++;
			}
			mouse.sample(ops.nowNs, pacer.mouseSampleNs());
			travel += mouse.dx();
			if (i >= 10) {
				assertEquals(walking - previous, mouse.dx() * 125_000, 65_000, "frame " + i);
				assertEquals(target, pacer.latchedStableSampleNs());
			}
			previous = walking;
			ops.nowNs = i == 15 ? target + 750_000 : ops.nowNs + 500_000;
			pacer.paceTwoStagePrePresent(240, 500, false);
			assertEquals(0, pacer.mouseSampleNs());
		}
		mouse.sample(packet + 1_000_000);
		assertEquals(sent, travel + mouse.dx(), 1e-8);
	}

	@Test
	void smallDeadlineShiftDoesNotSpeedUpOneWalkingFrameOrMoveTheGpuDeadline() {
		for (int fps : new int[]{144, 240, 360}) {
			var a = new FakeWaitOps(10_000_000_000L);
			var b = new FakeWaitOps(a.nowNs);
			var paced = new EphemeraFramePacer(a);
			var reference = new EphemeraFramePacer(b);
			long period = Math.round(1e9 / fps);
			long previous = 0;
			for (int i = 0; i < 36; i++) {
				paced.paceTwoStageHead(fps, true, Long.MAX_VALUE, 500, false, true, true);
				reference.paceTwoStageHead(fps, true, Long.MAX_VALUE, 500, false, true);
				long target = paced.latchedTargetPresentNs();
				long sample = paced.stableSampleNs(a.nowNs);
				assertEquals(reference.latchedTargetPresentNs(), target);
				assertEquals(reference.latchedStableSampleNs(), paced.latchedStableSampleNs());
				if (i >= 20) {
					assertTrue(sample <= target && target - sample <= 1_500_000);
					assertEquals(period, sample - previous, period * .06, fps + " Hz walking frame " + i);
				}
				if (i == 35) assertEquals(target, sample);
				previous = sample;
				a.nowNs = b.nowNs = i == 20 ? target + Math.min(1_562_500L, period * 3 / 8) : a.nowNs + 500_000;
				paced.paceTwoStagePrePresent(fps, 500, false);
				reference.paceTwoStagePrePresent(fps, 500, false);
				assertEquals(b.nowNs, a.nowNs);
			}
		}
	}

	@Test
	void consecutiveLateSubmitsNeverReleaseAllPriorCorrectionInOneStep() {
		var ops = new FakeWaitOps(10_000_000_000L);
		var pacer = new EphemeraFramePacer(ops);
		long previous = 0;
		for (int i = 0; i < 60; i++) {
			pacer.paceTwoStageHead(240, true, Long.MAX_VALUE, 500, false, true, true);
			long target = pacer.latchedTargetPresentNs();
			long sample = pacer.stableSampleNs(ops.nowNs);
			if (i > 10) {
				assertTrue(target - sample <= 1_388_889 && sample <= target);
				assertTrue(sample - previous <= 5_500_000, "walking step " + (sample - previous));
			}
			if (i == 59) assertEquals(target, sample);
			previous = sample;
			ops.nowNs = i >= 20 && i < 40 ? target + 1_562_500 : ops.nowNs + 500_000;
			pacer.paceTwoStagePrePresent(240, 500, false);
		}
	}

	@Test
	void missedRefreshDoesNotAddAnEarlierCorrectionToTheCameraJump() {
		var ops = new FakeWaitOps(10_000_000_000L);
		var pacer = new EphemeraFramePacer(ops);
		long lastTarget = 0;
		long lastSample = 0;
		for (int i = 0; i < 24; i++) {
			pacer.paceTwoStageHead(240, true, Long.MAX_VALUE, 500, false, true, true);
			long target = pacer.latchedTargetPresentNs();
			long sample = pacer.stableSampleNs(ops.nowNs);
			if (i == 11) assertTrue(target - sample > 900_000);
			if (i == 12) {
				long interval = target - lastTarget;
				assertTrue(interval >= 10_000_000);
				assertEquals(interval, sample - lastSample, 210_000.0);
			}
			if (i == 23) assertEquals(target, sample);
			lastTarget = target;
			lastSample = sample;
			ops.nowNs = switch (i) {
				case 10 -> target + 1_450_000L;
				case 11 -> target + 6_000_000L;
				default -> ops.nowNs + 300_000L;
			};
			pacer.paceTwoStagePrePresent(240, 500, false);
		}
	}

	@Test
	void lateWallClockSampleDoesNotShortenTheNextWalkingStep() {
		for (int fps : new int[]{144, 240, 360}) {
			var ops = new FakeWaitOps(10_000_000_000L);
			var pacer = new EphemeraFramePacer(ops);
			long period = Math.round(1e9 / fps);
			long previous = 0L;
			for (int i = 0; i < 20; i++) {
				pacer.paceTwoStageHead(fps, true, Long.MAX_VALUE, 500, false, true, true);
				long target = pacer.latchedTargetPresentNs();
				if (i == 8) ops.nowNs = target + period / 4;
				long sample = pacer.stableSampleNs(ops.nowNs);
				if (i == 8) assertEquals(ops.nowNs, sample);
				if (i > 8) {
					assertEquals(period, sample - previous, period * .06, fps + " Hz step " + i);
					assertTrue(sample <= target);
				}
				if (i == 19) assertEquals(target, sample);
				previous = sample;
				ops.nowNs += period / 6;
				pacer.paceTwoStagePrePresent(fps, 500, false);
			}
		}
	}

	@Test
	void wallClockFallbackCancelsAnUnconsumedCorrection() {
		var ops = new FakeWaitOps(10_000_000_000L);
		var pacer = new EphemeraFramePacer(ops);
		for (int i = 0; i < 8; i++) {
			pacer.paceTwoStageHead(240, true, Long.MAX_VALUE, 500, false, true, true);
			long target = pacer.latchedTargetPresentNs();
			if (i == 6) ops.nowNs = target + 6_000_000;
			long sample = pacer.stableSampleNs(ops.nowNs);
			if (i == 6) assertEquals(ops.nowNs, sample);
			if (i == 7) {
				assertTrue(target > 0);
				assertEquals(target, sample);
			}
			ops.nowNs = i == 5 ? target + 1_450_000L : ops.nowNs + 300_000L;
			pacer.paceTwoStagePrePresent(240, 500, false);
		}
	}

	@Test
	void missedRefreshOrCaptureUsesFullElapsedTimeImmediately() {
		for (boolean capture : new boolean[]{true, false}) {
			var ops = new FakeWaitOps(10_000_000_000L);
			var pacer = new EphemeraFramePacer(ops);
			for (int i = 0; i < 12; i++) {
				pacer.paceTwoStageHead(240, true, Long.MAX_VALUE, 500, capture, true, true);
				long target = pacer.latchedTargetPresentNs();
				if (i > 0) assertEquals(target, pacer.stableSampleNs(ops.nowNs));
				ops.nowNs = target == 0 ? ops.nowNs : target + (capture ? 1_500_000L : 10_000_000L);
				pacer.paceTwoStagePrePresent(240, 500, capture);
			}
		}
	}

	@Test
	void returningToQuickTicksKeepsMouseTravelEvenWithoutMovingPresent() {
		for (int fps : new int[]{144, 240, 360}) {
			var ops = new FakeWaitOps(10_000_000_000L);
			ops.precise = true;
			var pacer = new EphemeraFramePacer(ops);
			long previousLead = 0;
			boolean parked = false;
			for (int frame = 0; frame < 180; frame++) {
				boolean tick = frame % 12 == 0;
				pacer.paceTwoStageHead(fps, true, tick ? 0L : Long.MAX_VALUE, 500, false, true, true);
				long target = pacer.latchedTargetPresentNs();
				long start = ops.nowNs;
				long simulation = tick ? (frame >= 24 && frame <= 84 ? 2_700_000L : 400_000L) : 0;
				ops.nowNs += simulation;
				if (tick) {
					int spins = ops.spins;
					int signals = ops.spinTailDeadlines.size();
					int parks = ops.parkRequests.size();
					long waited = pacer.paceBufferedTick(start, 500);
					assertEquals(waited, ops.nowNs - start - simulation);
					assertEquals(signals, ops.spinTailDeadlines.size());
					assertTrue(ops.spins - spins <= 10);
					if (frame >= 96 && ops.parkRequests.size() > parks) parked = true;
				}
				long lead = target - ops.nowNs;
				if (frame >= 96) assertEquals(previousLead, lead, 100_000.0, fps + " Hz, frame " + frame);
				previousLead = lead;
				ops.nowNs += 650_000;
				pacer.observeCpuWork(simulation + 650_000, tick);
				pacer.paceTwoStagePrePresent(fps, 500, false);
				if (frame >= 96) assertEquals(target, ops.nowNs, 50_000.0);
				pacer.observePostPresent(ops.nowNs += 10_000, fps);
			}
			assertTrue(parked);
		}
	}

	@Test
	void twoExpensiveTicksGiveTheThirdEnoughTimeButAnOutlierDoesNotSetTheBudget() {
		for (boolean sustained : new boolean[]{false, true}) {
			var ops = new FakeWaitOps(10_000_000_000L);
			ops.precise = true;
			var pacer = new EphemeraFramePacer(ops);
			long previousLead = 0;
			for (int frame = 0; frame <= 60; frame++) {
				boolean tick = frame % 12 == 0;
				pacer.paceTwoStageHead(240, true, tick ? 0L : Long.MAX_VALUE, 500, false, true, true);
				long start = ops.nowNs;
				long simulation = tick ? (frame >= 36 && (sustained || frame == 36) ? 2_250_000 : 300_000) : 0;
				ops.nowNs += simulation;
				if (tick) pacer.paceBufferedTick(start, 500);
				long lead = pacer.latchedTargetPresentNs() - ops.nowNs;
				if (frame == 48 && !sustained) {
					assertTrue(ops.nowNs - start - simulation <= 500_000L);
				}
				if (frame == 60) assertEquals(previousLead, lead, 100_000.0);
				previousLead = lead;
				ops.nowNs += 650_000;
				pacer.observeCpuWork(simulation + 650_000, tick);
				pacer.paceTwoStagePrePresent(240, 500, false);
			}
		}
	}

	@Test
	void expensiveRenderingAloneDoesNotFundAnExtraInputPark() {
		var ops = new FakeWaitOps(10_000_000_000L);
		ops.precise = true;
		var pacer = new EphemeraFramePacer(ops);
		pacer.observeCpuWork(650_000L, false);
		for (int frame = 0; frame < 12; frame++) {
			pacer.paceTwoStageHead(240, true, 0L, 500, false, true, true);
			long start = ops.nowNs;
			ops.nowNs += 400_000L;
			int parks = ops.parkRequests.size();
			assertTrue(pacer.paceBufferedTick(start, 500) <= 500_000L);
			assertEquals(parks, ops.parkRequests.size());
			ops.nowNs += 2_000_000L;
			pacer.observeCpuWork(2_400_000L, true);
			pacer.paceTwoStagePrePresent(240, 500, false);
		}
	}

	@Test
	void quickTickUsesTheNormalInputTimeWithoutDelayingPresent() {
		var ops = new FakeWaitOps(10_000_000_000L);
		ops.precise = true;
		var pacer = new EphemeraFramePacer(ops);
		pacer.observeCpuWork(700_000L, false);
		pacer.observeCpuWork(1_450_000L, true);
		pacer.paceTwoStageHead(240, true, Long.MAX_VALUE, 500, false, true, true);
		pacer.paceTwoStagePrePresent(240, 500, false);
		pacer.paceTwoStageHead(240, true, Long.MAX_VALUE, 500, false, true, true);
		long normalLead = pacer.latchedTargetPresentNs() - ops.nowNs;
		pacer.paceTwoStagePrePresent(240, 500, false);
		pacer.paceTwoStageHead(240, true, 0L, 500, false, true, true);
		long target = pacer.latchedTargetPresentNs();
		ops.nowNs += 450_000L;
		int notifications = ops.spinTailDeadlines.size();
		pacer.paceBufferedTick(ops.nowNs - 450_000L, 500);
		assertEquals(normalLead, target - ops.nowNs, 55_000.0);
		assertEquals(notifications, ops.spinTailDeadlines.size());
		ops.nowNs += 700_000L;
		pacer.paceTwoStagePrePresent(240, 500, false);
		assertEquals(target, ops.nowNs, 50_000.0);
	}

	@Test
	void bufferedTickWaitRequiresAStableDeadlineAndFitsTheInputTail() {
		for (String mode : List.of("capture", "low refresh", "no sync", "coarse", "interrupted", "late", "limited")) {
			var ops = new FakeWaitOps(10_000_000_000L);
			ops.precise = !mode.equals("coarse");
			var pacer = new EphemeraFramePacer(ops);
			pacer.observeCpuWork(700_000L, false);
			pacer.observeCpuWork(2_000_000L, true);
			int fps = mode.equals("low refresh") ? 60 : 240;
			boolean capture = mode.equals("capture");
			pacer.paceTwoStageHead(fps, true, 0L, 500, capture, true, true);
			pacer.paceTwoStagePrePresent(fps, 500, capture);
			pacer.paceTwoStageHead(fps, true, 0L, 500, capture, true, !mode.equals("no sync"));
			long start = ops.nowNs;
			ops.nowNs += mode.equals("late") ? 1_900_000L : 400_000L;
			ops.interrupted = mode.equals("interrupted");
			long before = ops.nowNs;
			long wait = pacer.paceBufferedTick(start, 150);
			assertEquals(mode.equals("limited") ? 150_000L : 0L, wait, mode);
			assertEquals(wait, ops.nowNs - before, mode);
			assertEquals(0L, pacer.paceBufferedTick(start, 150), "no duplicate waits");
		}
	}

	@Test
	void heavierRenderingDoesNotHideTheTickBeforeBufferedInput() {
		var ops = new FakeWaitOps(10_000_000_000L);
		ops.precise = true;
		var pacer = new EphemeraFramePacer(ops);
		long previousLead = 0L;
		for (int frame = 0; frame < 120; frame++) {
			boolean tick = frame % 12 == 0;
			pacer.paceTwoStageHead(240, true, tick ? 0L : Long.MAX_VALUE, 500, false, true, true);
			long start = ops.nowNs;
			if (tick) {
				ops.nowNs += 550_000L;
				pacer.paceBufferedTick(start, 500);
			}
			long lead = pacer.latchedTargetPresentNs() - ops.nowNs;
			// Render cost rises between ticks. The camera should still see the same
			// amount of a constant-speed turn on either side of the next tick.
			if (frame >= 84 && (tick || frame % 12 == 1)) {
				assertEquals(previousLead, lead, 75_000.0, "input lead at frame " + frame);
			}
			previousLead = lead;
			ops.nowNs += frame < 73 ? 700_000L : 1_400_000L;
			pacer.observeCpuWork(ops.nowNs - start, tick);
			pacer.paceTwoStagePrePresent(240, 500, false);
		}
	}

	@Test
	void constantMouseTurnTracksPresentIntervalsAcrossEarlyTickWakes() {
		FakeWaitOps ops = new FakeWaitOps(10_000_000_000L);
		EphemeraFramePacer pacer = new EphemeraFramePacer(ops);
		long lastInput = 0L, lastPresent = 0L;
		for (int frame = 0; frame < 240; frame++) {
			boolean tick = frame % 12 == 0;
			pacer.paceTwoStageHead(240, true, tick, 500, false);
			long start = ops.nowNs;
			if (tick) {
				ops.nowNs += 1_900_000L;
			}
			// At constant speed the camera turns in proportion to time between input polls.
			boolean refresh = pacer.shouldRefreshMouseInput(tick, start);
			assertEquals(tick, refresh);
			long input = refresh ? ops.nowNs : start;
			ops.nowNs += 500_000L;
			pacer.observeCpuWork(ops.nowNs - start, tick);
			pacer.paceTwoStagePrePresent(240, 500, false);
			if (frame >= 60) {
				assertEquals(ops.nowNs - lastPresent, input - lastInput, 100_000.0);
			}
			lastInput = input;
			lastPresent = ops.nowNs;
		}
	}

	@Test
	void blockingPresentAfterArmingOrAHitchDoesNotCompressTheNextFrame() {
		for (int fps : new int[]{144, 240, 360}) {
			for (String scenario : new String[]{"arming", "beforeHead", "duringRender"}) {
				var ops = new FakeWaitOps(10_000_000_000L);
				var pacer = new EphemeraFramePacer(ops);
				long period = Math.round(1e9 / fps);
				if (!scenario.equals("arming")) {
					pacer.paceTwoStageHead(fps, true, Long.MAX_VALUE, 500, false, true, true);
					pacer.paceTwoStagePrePresent(fps, 500, false);
					ops.nowNs += 50_000L;
					pacer.observePostPresent(ops.nowNs, fps);
				}
				if (scenario.equals("beforeHead")) ops.nowNs += 2 * period;
				pacer.paceTwoStageHead(fps, true, Long.MAX_VALUE, 500, false, true, true);
				if (scenario.equals("duringRender")) ops.nowNs += 2 * period;
				pacer.paceTwoStagePrePresent(fps, 500, false);
				ops.nowNs += period * 4 / 5;
				long returned = ops.nowNs;
				pacer.observePostPresent(returned, fps);
				pacer.paceTwoStageHead(fps, true, Long.MAX_VALUE, 500, false, true, true);
				assertEquals(period, pacer.latchedTargetPresentNs() - returned, scenario + " at " + fps);
				assertEquals(returned + period, pacer.mouseSampleNs());
				assertEquals(returned + period, pacer.stableSampleNs(ops.nowNs));
			}
		}
	}

	@Test
	void observePostPresentReanchorsAfterSingleFramePresentStall() {
		FakeWaitOps ops = new FakeWaitOps(10_000_000_000L);
		ops.parkOvershootNs = 0L;
		EphemeraFramePacer pacer = new EphemeraFramePacer(ops);

		int fps = 240; // 4.167 ms period
		// Arm and run one clean frame so nextDeadlineNs is advanced one period ahead.
		pacer.paceTwoStageHead(fps, true, Long.MAX_VALUE, 500, false);
		pacer.paceTwoStagePrePresent(fps, 500, false);
		pacer.paceTwoStageHead(fps, true, Long.MAX_VALUE, 500, false);
		pacer.paceTwoStagePrePresent(fps, 500, false);

		// Simulate a 3.2 ms blocking present stall (> 65% of 4.167 ms period, < 1.5 periods).
		ops.nowNs += 3_200_000L;
		long stallEnd = ops.nowNs;
		pacer.observePostPresent(stallEnd, fps);

		// Next frame's Stage 2 target must be ~1 full period after stallEnd (re-anchored cleanly),
		// NOT compressed to ~0.97 ms after stallEnd!
		pacer.paceTwoStageHead(fps, true, Long.MAX_VALUE, 500, false);
		long nextTarget = pacer.latchedTargetPresentNs();
		assertTrue(nextTarget >= stallEnd + 4_000_000L,
			"Single-frame present stall must re-anchor a full period ahead; delta=" + (nextTarget - stallEnd));
	}

	@Test
	void vulkanSubmitKeepsAnEvenCadenceAcrossEarlyAndLateCpuFinishes() {
		FakeWaitOps ops = new FakeWaitOps(1_000_000_000L);
		ops.precise = true;
		EphemeraFramePacer pacer = new EphemeraFramePacer(ops);
		pacer.paceTwoStageHead(240, true, Long.MAX_VALUE, 500, false);
		pacer.paceTwoStagePrePresent(240, 500, false);
		long previousSubmit = 0L;
		for (int i = 0; i < 32; i++) {
			pacer.paceTwoStageHead(240, true, Long.MAX_VALUE, 500, false);
			long target = pacer.latchedTargetPresentNs();
			ops.nowNs = target - (i % 2 == 0 ? 1_250_000L : 620_000L);
			pacer.paceVulkanSubmit(500, false);
			assertEquals(i, ops.spinTailDeadlines.size(), "Only present should wake the worker");
			assertEquals(target, pacer.latchedStableSampleNs());
			if (previousSubmit != 0L) {
				assertEquals(4_166_667L, ops.nowNs - previousSubmit, 50_000L);
			}
			previousSubmit = ops.nowNs;
			assertTrue(target - previousSubmit >= 350_000L, "Keep GPU overlap ahead of present");
			ops.nowNs += 70_000L;
			int parks = ops.parkRequests.size();
			pacer.paceTwoStagePrePresent(240, 500, false);
			assertEquals(parks, ops.parkRequests.size(), "Never park twice for one deadline");
			assertEquals(target, ops.nowNs, 50_000L);
		}
	}

	@Test
	void vulkanSubmitLeavesLateFramesCaptureAndCoarseTimersAlone() {
		FakeWaitOps ops = new FakeWaitOps(1_000_000_000L);
		EphemeraFramePacer pacer = new EphemeraFramePacer(ops);
		assertEquals(0L, pacer.paceVulkanSubmit(500, false));
		pacer.paceTwoStageHead(240, true, Long.MAX_VALUE, 500, false);
		pacer.paceTwoStagePrePresent(240, 500, false);
		pacer.paceTwoStageHead(240, true, Long.MAX_VALUE, 500, false);
		assertEquals(0L, pacer.paceVulkanSubmit(500, false));
		ops.precise = true;
		assertEquals(0L, pacer.paceVulkanSubmit(500, true));
		assertEquals(0L, pacer.paceVulkanSubmit(300, false));
		ops.interrupted = true;
		assertEquals(0L, pacer.paceVulkanSubmit(500, false));
		ops.interrupted = false;
		ops.nowNs = pacer.latchedTargetPresentNs() - 150_000L;
		assertEquals(0L, pacer.paceVulkanSubmit(500, false));
		pacer.reset();
		assertEquals(0L, pacer.paceVulkanSubmit(500, false));
	}

	@Test
	void vulkanSubmitRequiresALatchedHighRefreshFrameAndRoomForGpuOverlap() {
		FakeWaitOps ops = new FakeWaitOps(1_000_000_000L);
		ops.precise = true;
		EphemeraFramePacer pacer = new EphemeraFramePacer(ops);
		for (int fps : new int[]{60, 120, 237, 240, 360, 500, 1000}) {
			pacer.paceTwoStageHead(fps, true, Long.MAX_VALUE, 500, false);
			assertEquals(0L, pacer.paceVulkanSubmit(500, false));
			pacer.paceTwoStagePrePresent(fps, 500, false);
			pacer.paceTwoStageHead(fps, true, Long.MAX_VALUE, 500, false);
			assertEquals(fps >= 120 && fps <= 360, pacer.paceVulkanSubmit(500, false) > 0, "fps=" + fps);
			pacer.paceTwoStagePrePresent(fps, 500, false);
			pacer.paceTwoStageHead(fps, true, Long.MAX_VALUE, 500, false, false);
			assertEquals(0L, pacer.paceVulkanSubmit(500, false));
		}
	}

	@Test
	void beforeSpinTailFiresOnlyForNonCaptureStage2() {
		FakeWaitOps ops = new FakeWaitOps(10_000_000_000L);
		ops.parkOvershootNs = 0L;
		EphemeraFramePacer pacer = new EphemeraFramePacer(ops);

		int fps = 141; // VRR cap below 144 Hz
		// Arm
		pacer.paceTwoStageHead(fps, true, Long.MAX_VALUE, 500, false);
		pacer.paceTwoStagePrePresent(fps, 500, false);
		assertTrue(ops.spinTailDeadlines.isEmpty());

		// Stage 1 (park-only) must NEVER fire beforeSpinTail.
		pacer.paceTwoStageHead(fps, true, Long.MAX_VALUE, 500, false);
		assertTrue(ops.spinTailDeadlines.isEmpty(), "Stage 1 park-only must not pre-wake present worker");

		// Simulate light CPU work then Stage 2 (non-capture): must fire beforeSpinTail once.
		long expectedTarget = pacer.latchedTargetPresentNs();
		ops.nowNs += 500_000L;
		pacer.paceTwoStagePrePresent(fps, 500, false);
		assertEquals(1, ops.spinTailDeadlines.size());
		assertEquals(expectedTarget, ops.spinTailDeadlines.get(0));

		// Capture mode Stage 2 must NOT pre-wake a second spinning core.
		pacer.paceTwoStageHead(fps, true, Long.MAX_VALUE, 500, true);
		ops.nowNs += 500_000L;
		pacer.paceTwoStagePrePresent(fps, 500, true);
		assertEquals(1, ops.spinTailDeadlines.size(), "Capture mode must not pre-wake present worker");

		// Pure frame-head and post-swap waits must NEVER fire beforeSpinTail (next present is a full frame away).
		pacer.reset();
		pacer.paceFrameHead(fps, true, 500, false);
		ops.nowNs += 500_000L;
		pacer.paceFrameHead(fps, true, 500, false);
		assertEquals(1, ops.spinTailDeadlines.size(), "paceFrameHead must not pre-wake present worker");

		pacer.reset();
		pacer.pacePostSwap(fps, 500, false);
		ops.nowNs += 500_000L;
		pacer.pacePostSwap(fps, 500, false);
		assertEquals(1, ops.spinTailDeadlines.size(), "pacePostSwap must not pre-wake present worker");
	}

	@Test
	void twoStageStableSampleStaysFlatUnderSuddenCpuWorkSpikesAt240And360Fps() {
		for (int fps : new int[] {240, 360}) {
			FakeWaitOps ops = new FakeWaitOps(20_000_000_000L);
			ops.parkOvershootNs = 0L;
			EphemeraFramePacer pacer = new EphemeraFramePacer(ops);
			double periodNs = 1_000_000_000.0 / fps;
			long baseWorkNs = Math.round(periodNs * 0.14);
			long spikeWorkNs = Math.round(periodNs * 0.65);

			// Arm and warm up at low CPU work
			pacer.paceTwoStageHead(fps, true, Long.MAX_VALUE, 500, false, true);
			pacer.paceTwoStagePrePresent(fps, 500, false);

			long prevSample = 0L;
			long prevTarget = 0L;
			long maxOnTimeSampleDevNs = 0L;
			int onTimeChecked = 0;
			for (int f = 0; f < 120; f++) {
				pacer.paceTwoStageHead(fps, true, Long.MAX_VALUE, 500, false, true);
				long target = pacer.latchedTargetPresentNs();
				long sample = pacer.stableSampleNs(ops.nowNs);
				if (f >= 2) {
					assertTrue(sample >= prevSample, "Stable sample must never move backwards");
					// Whenever Stage 2 cadence stayed on-time (target advanced by 1 period), the
					// game-time sample must also advance by exact 1 period even while nonTickWorkHighNs
					// swings 4.5x up during bursts and decays back down over the next ~40 frames.
					if (Math.abs((target - prevTarget) - Math.round(periodNs)) <= 2L) {
						long dt = sample - prevSample;
						maxOnTimeSampleDevNs = Math.max(maxOnTimeSampleDevNs, Math.abs(dt - Math.round(periodNs)));
						onTimeChecked++;
					}
				}
				prevSample = sample;
				prevTarget = target;

				// Simulate sudden combat/lunge CPU work bursts (4.5x spikes) and slow EWMA decay
				boolean burst = (f >= 40 && f < 55) || (f >= 80 && f < 90);
				long work = burst ? Math.min(spikeWorkNs, Math.max(baseWorkNs, target - ops.nowNs - 50_000L)) : baseWorkNs;
				ops.nowNs += work;
				// Feed full 4.5x spike into EWMA to stress-test rapid attack + slow decay
				pacer.observeCpuWork(burst ? spikeWorkNs : baseWorkNs, false);
				assertTrue(pacer.paceTwoStagePrePresent(fps, 500, false));
			}
			assertTrue(onTimeChecked >= 110, "Expected >=110 on-time frames, got " + onTimeChecked);
			// Canonical targetPresent sample must stay within 2 ns of exact period across 4.5x EWMA swings!
			assertTrue(maxOnTimeSampleDevNs <= 2L,
				"fps=" + fps + " stableSample must not wobble on CPU EWMA swings, maxDevNs=" + maxOnTimeSampleDevNs);
		}
	}
}
