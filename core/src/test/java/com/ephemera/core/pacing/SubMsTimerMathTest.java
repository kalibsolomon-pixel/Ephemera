package com.ephemera.core.pacing;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class SubMsTimerMathTest {
	@Test
	void lockedAcquisitionStallDoesNotLeaveTheWholeCatchUpForTheNextFrame() {
		var clock = new SubMsTimerMath.VsyncDeltaQuantizer();
		var delay = new SubMsTimerMath.RenderDelay();
		long t = 1_000_000_000L;
		for (int i = 0; i < 130; i++) clock.observePresent(t += 4_155_592L, 240);
		assertTrue(clock.isFixedRefreshLocked());
		// 26.2 Vulkan pan. An image took 7.14 ms to acquire while the timer
		// advanced only one 4.16 ms step. The large step arrived one frame late.
		double first = clock.quantizeElapsedMs(4.155592, 240);
		double residual = clock.errorNs();
		long offset = clock.uncappedRenderOffsetNs(delay, .25f, 7_140_200L, false);
		assertEquals(residual, clock.errorNs());
		clock.observePresent(t + 10_727_700L, 240);
		double next = clock.quantizeElapsedMs(11.0631, 240);
		double firstRendered = first + offset * 1e-6;
		double nextRendered = next - offset * 1e-6;
		assertTrue(firstRendered > 6.0 && firstRendered <= 8.5159, "delayed frame " + firstRendered);
		assertTrue(nextRendered > 0 && nextRendered < 9.25);
		assertEquals(first + next, firstRendered + nextRendered, 1e-9);
	}

	@Test
	void lockedDelayIgnoresNormalWakeJitterAndNeverExtrapolatesOrReverses() {
		for (int hz : new int[]{144, 240, 360}) {
			for (int multiple : new int[]{1, 2}) {
				var clock = new SubMsTimerMath.VsyncDeltaQuantizer();
				var delay = new SubMsTimerMath.RenderDelay();
				long period = Math.round(1e9 / hz);
				long t = 1_000_000_000L;
				for (int i = 0; i < 130; i++) clock.observePresent(t += multiple * period, hz);
				assertTrue(clock.isFixedRefreshLocked());
				assertEquals(0, clock.uncappedRenderOffsetNs(delay, .3f, multiple * period + period / 5, false));
				assertEquals(390_625, clock.uncappedRenderOffsetNs(delay, .9921875f, 4 * period, true));
				for (int i = 1; i <= 12; i++) {
					long wait = (long) i * period;
					long offset = clock.uncappedRenderOffsetNs(delay, 0, wait, false);
					assertTrue(offset <= wait / 2);
					assertTrue(offset <= 50_000_000);
					assertTrue(clock.quantizeElapsedMs(wait * 1e-6, hz) >= offset * 1e-6);
				}
			}
		}
	}

	@Test
	void leavingRefreshLockSettlesClockDebtBeforeResumingOrdinaryDelaySampling() {
		var clock = new SubMsTimerMath.VsyncDeltaQuantizer();
		var delay = new SubMsTimerMath.RenderDelay();
		long t = 1_000_000_000L;
		for (int i = 0; i < 130; i++) clock.observePresent(t += 4_166_667L, 240);
		clock.quantizeElapsedMs(3.6, 240);
		for (int i = 0; i < 3; i++) clock.observePresent(t += 550_000L, 240);
		assertFalse(clock.isFixedRefreshLocked());
		assertTrue(clock.errorNs() < 0);
		assertEquals(0, clock.uncappedRenderOffsetNs(delay, .1f, 7_000_000, true));
		clock.quantizeElapsedMs(12.0, 240);
		assertEquals(0, clock.errorNs());
		assertEquals(0, clock.uncappedRenderOffsetNs(delay, .2f, 25_000, false));
		assertEquals(600_000, clock.uncappedRenderOffsetNs(delay, .3f, 625_000, true));
	}

	@Test
	void repeatedImageWaitsDoNotStopAnOtherwiseSteadyTurnOnTheThirdFrame() {
		var delay = new SubMsTimerMath.RenderDelay();
		delay.offsetNs(.1f, 20_000, false);
		long previous = delay.offsetNs(.2f, 3_600_000, false);
		for (int frame = 2; frame <= 4; frame++) {
			long offset = delay.offsetNs(.2f + .08f * (frame - 1), 3_600_000, false);
			// Both the timer and renderer advance 4 ms between these calls.
			long step = 4_000_000 + offset - previous;
			assertEquals(4_000_000, step, 200_000, "motion step at frame " + frame);
			previous = offset;
		}
		for (int i = 0; i < 20; i++) delay.offsetNs(.5f, 3_600_000, false);
		assertEquals(0, delay.offsetNs(.5f, 3_600_000, false));
		assertEquals(0, delay.offsetNs(.5f, 20_000, false));
		assertEquals(500_000, delay.offsetNs(.01f, 520_000, true));
	}

	@Test
	void aTickDuringTheWaitTransitionKeepsItsOwnExtraWork() {
		var delay = new SubMsTimerMath.RenderDelay();
		delay.offsetNs(.8f, 20_000, false);
		delay.offsetNs(.88f, 3_600_000, false);
		delay.offsetNs(.96f, 3_600_000, false);
		long tickOffset = delay.offsetNs(.04f, 4_100_000, true);
		assertTrue(tickOffset >= 3_880_000 && tickOffset <= 4_080_000);
		assertEquals(tickOffset - 500_000, delay.offsetNs(.12f, 3_600_000, false));
		delay.reset();
		assertEquals(0, delay.offsetNs(.44f, 3_600_000, false));
		assertEquals(0, delay.offsetNs(.52f, 3_600_000, false));
	}

	@Test
	void aSlowAcquisitionDoesNotTransferMotionIntoTheNextTick() {
		var delay = new SubMsTimerMath.RenderDelay();
		assertEquals(0, delay.offsetNs(.98f, 19_000, false));
		assertEquals(244_000, delay.offsetNs(.99f, 263_000, false));
		assertEquals(582_900, delay.offsetNs(.01f, 601_900, true));
		assertEquals(12_000, delay.offsetNs(.02f, 31_000, false));
	}

	@Test
	void sharedWaitsAndResetsDoNotCreateArtificialMotion() {
		var delay = new SubMsTimerMath.RenderDelay();
		for (int i = 0; i < 10; i++) assertEquals(0, delay.offsetNs(.5f, 3_600_000, false));
		assertEquals(500_000, delay.offsetNs(.1f, 4_100_000, true));
		assertEquals(390_625, delay.offsetNs(.9921875f, 5_000_000, false));
		delay.reset();
		assertEquals(0, delay.offsetNs(.5f, 6_000_000, false));
		assertEquals(0, delay.offsetNs(.5f, 6_000_000, false));
	}

	@Test
	void aSharedSurfaceWaitDoesNotMoveTheCameraTwiceOnTickFrames() {
		// A queued 240 Hz swapchain can spend the same 3.6 ms waiting on every frame.
		// Adding that wait only on a tick would turn two equal steps into 7.77 and 0.57 ms.
		assertEquals(0, SubMsTimerMath.tickRenderOffsetNs(0.04f, 3_600_000, 3_600_000));
		assertEquals(0, SubMsTimerMath.tickRenderOffsetNs(0.04f, 3_300_000, 3_600_000));
		assertEquals(500_000, SubMsTimerMath.tickRenderOffsetNs(0.04f, 4_100_000, 3_600_000));
		assertEquals(14_580_000, SubMsTimerMath.tickRenderOffsetNs(0.04f, 14_600_000, 20_000));
		assertEquals(390_625, SubMsTimerMath.tickRenderOffsetNs(0.9921875f, 4_100_000, 3_600_000));
	}

	@Test
	void tickWorkBelongsToTheFrameAboutToRender() {
		// From a 26.2 walk. Clock samples straddling a tick are 0.6204 and 1.3356 ms
		// apart, but the renderer spends another 0.6883 ms on that first frame.
		var timer = new TimerSim();
		long start = 10_000_000_000L;
		timer.advance(start, start);
		timer.residual = 0.99;
		double before = timer.gameTime();
		timer.advance(start + 620_400, start + 620_400);
		assertEquals(1, timer.totalTicks);
		long lateNs = SubMsTimerMath.tickRenderOffsetNs((float) timer.residual, 688_300L);
		double rendered = timer.gameTime() + lateNs / 50_000_000.0;
		assertEquals(1.3087, (rendered - before) * 50, 1e-6);
		timer.advance(start + 1_956_000, start + 1_956_000);
		assertEquals(0.6473, (timer.gameTime() - rendered) * 50, 1e-6);
		assertEquals(1.956, (timer.gameTime() - before) * 50, 1e-6);
	}

	@Test
	void longTickDoesNotSendMissedMotionIntoTheNextShortFrame() {
		// 26.2 Vulkan walk. The tick started 0.5792 ms after the last sample.
		// The camera was extracted 14.58 ms later, before the next timer update.
		var timer = new TimerSim();
		long start = 10_000_000_000L;
		timer.advance(start, start);
		timer.residual = 0.990514;
		double before = timer.gameTime();
		long tick = start + 579_200;
		timer.advance(tick, tick);
		long offset = SubMsTimerMath.tickRenderOffsetNs((float) timer.residual, 14_580_000);
		double rendered = timer.gameTime() + offset / 50_000_000.0;
		assertEquals(15.1592, (rendered - before) * 50, 1e-6);
		timer.advance(tick + 15_322_900, tick + 15_322_900);
		assertEquals(0.7429, (timer.gameTime() - rendered) * 50, 1e-6);
		assertEquals(1, timer.totalTicks);
	}

	@Test
	void lateSampleNeverExtrapolatesBeyondTheLatestPose() {
		assertEquals(0, SubMsTimerMath.tickRenderOffsetNs(0.1f, -1));
		assertEquals(0, SubMsTimerMath.tickRenderOffsetNs(1, 1_000_000));
		assertEquals(0, SubMsTimerMath.tickRenderOffsetNs(Float.NaN, 1_000_000));
		assertEquals(37_500_000, SubMsTimerMath.tickRenderOffsetNs(0.25f, 70_000_000));
		assertEquals(390_625, SubMsTimerMath.tickRenderOffsetNs(0.9921875f, 1_000_000));
	}

	/**
	 * Replays the {@code SubMsDeltaTrackerMixin.advanceGameTime} arithmetic: returns
	 * {ticks, sampleNs, wallNs, preciseResidual} after one frame.
	 */
	private static final class TimerSim {
		long lastSampleNs;
		long lastWallNs;
		long lastMs;
		boolean init;
		double residual;
		long totalTicks;

		double gameTime() {
			return totalTicks + residual;
		}

		void advance(long wallNs, long candidateSampleNs) {
			long currentMs = wallNs / 1_000_000L;
			if (!init) {
				lastMs = currentMs; // vanilla Timer seeds lastMs at construction
			}
			long sampleNs = SubMsTimerMath.monotonicSampleNs(candidateSampleNs, lastSampleNs, init);
			double elapsedMs = SubMsTimerMath.resolveSampledElapsedMs(
				currentMs, lastMs, wallNs, lastWallNs, sampleNs, lastSampleNs, init);
			lastSampleNs = sampleNs;
			lastWallNs = wallNs;
			lastMs = currentMs;
			init = true;
			assertTrue(elapsedMs >= 0.0, "Game time must never run backwards");
			double r = residual + elapsedMs / 50.0;
			int ticks = (int) r;
			assertTrue(ticks <= 1, "A frame must never run a double tick, got " + ticks);
			residual = r - ticks;
			totalTicks += ticks;
		}
	}

	@Test
	void twoStageStableSampleGivesUniformPartialTickAcrossTickFrames() {
		FakeOps ops = new FakeOps(10_000_000_000L);
		EphemeraFramePacer pacer = new EphemeraFramePacer(ops);
		int fps = 240;
		double periodTicks = (1_000.0 / fps) / 50.0;
		TimerSim stable = new TimerSim();
		TimerSim wall = new TimerSim();
		double prevStable = Double.NaN;
		double prevWall = Double.NaN;
		double maxStableDev = 0.0;
		double maxWallDev = 0.0;
		long startNs = ops.nowNs;

		for (int f = 0; f < 240; f++) {
			boolean tick = (f % 12) == 0;
			pacer.paceTwoStageHead(fps, true, tick ? 0L : Long.MAX_VALUE, 500, false);
			long nowNs = ops.nowNs;
			stable.advance(nowNs, pacer.stableSampleNs(nowNs));
			wall.advance(nowNs, nowNs);
			long work = tick ? 2_400_000L : 500_000L;
			ops.nowNs += work;
			pacer.observeCpuWork(work, tick);
			pacer.paceTwoStagePrePresent(fps, 500, false);
			if (f >= 30) {
				maxStableDev = Math.max(maxStableDev, Math.abs(stable.gameTime() - prevStable - periodTicks));
				maxWallDev = Math.max(maxWallDev, Math.abs(wall.gameTime() - prevWall - periodTicks));
			}
			prevStable = stable.gameTime();
			prevWall = wall.gameTime();
		}

		// Wall-time sampling judders on every 20 Hz tick frame (Stage 1 wakes ~2 ms early) ...
		assertTrue(maxWallDev > 0.02, "Expected wall-sampled judder, max dev=" + maxWallDev);
		// ... while the stable sample advances partialTick by one frame period every frame.
		assertTrue(maxStableDev < 0.002, "Stable sampling must be uniform, max dev=" + maxStableDev);
		// No skipped or extra ticks: both clocks ran the same 20 Hz ticks over the same span.
		double spanTicks = (ops.nowNs - startNs) / 50_000_000.0;
		assertTrue(Math.abs(stable.totalTicks - wall.totalTicks) <= 1);
		assertTrue(Math.abs(stable.gameTime() - spanTicks) < 0.2, "stable=" + stable.gameTime() + " span=" + spanTicks);
	}

	@Test
	void switchingBetweenCappedStableSampleAndUncappedWallTimeStaysMonotonic() {
		TimerSim sim = new TimerSim();
		long t = 10_000_000_000L;
		sim.advance(t, t);
		// Capped frame sampled 3 ms ahead of its wake.
		t += 4_000_000L;
		sim.advance(t, t + 3_000_000L);
		double afterLead = sim.gameTime();
		// Uncapped next frame arrives only 1 ms later: wall time is still behind the last
		// sample, so game time holds instead of jumping back.
		t += 1_000_000L;
		sim.advance(t, t);
		assertEquals(afterLead, sim.gameTime(), 1e-12);
		// Then resumes normally once wall time passes the last sample.
		t += 4_000_000L;
		sim.advance(t, t);
		assertEquals(afterLead + 2_000_000L / 50_000_000.0, sim.gameTime(), 1e-9);
		// Overall span matches wall time exactly.
		assertEquals(9_000_000L / 50_000_000.0, sim.gameTime(), 1e-9);
	}

	@Test
	void sampledElapsedStillFallsBackForSyntheticClocks() {
		// Caller ms delta disagrees with wall time (replay/tick warp): use the caller's delta.
		assertEquals(40.0, SubMsTimerMath.resolveSampledElapsedMs(1_040L, 1_000L,
			10_005_000_000L, 10_000_000_000L, 10_007_000_000L, 10_000_000_000L, true), 1e-12);
		// Agreeing wall clock: elapsed is measured between samples, not wall timestamps.
		assertEquals(7.0, SubMsTimerMath.resolveSampledElapsedMs(1_005L, 1_000L,
			10_005_000_000L, 10_000_000_000L, 10_007_000_000L, 10_000_000_000L, true), 1e-12);
		assertEquals(10_000L, SubMsTimerMath.monotonicSampleNs(9_000L, 10_000L, true));
		assertEquals(9_000L, SubMsTimerMath.monotonicSampleNs(9_000L, 10_000L, false));
	}

	private static final class FakeOps implements EphemeraFramePacer.WaitOps {
		long nowNs;

		FakeOps(long startNs) {
			this.nowNs = startNs;
		}

		@Override public long nanoTime() { return nowNs; }
		@Override public void parkNanos(long nanos) { nowNs += Math.max(0L, nanos); }
		@Override public void onSpinWait() { nowNs += 20_000L; }
		@Override public boolean isInterrupted() { return false; }
	}

	@Test
	void eliminatesZeroDeltaStaircaseAt2000Fps() {
		long startNs = 10_000_000_000L;
		long lastNs = startNs;
		long lastMs = startNs / 1_000_000L;
		double preciseResidual = 0.0;
		float vanillaResidual = 0.0f;
		int totalTicks = 0;

		// 2,000 FPS = 0.5 ms per frame for 2 seconds (4,000 frames -> exactly 40 ticks at 20 Hz)
		long stepNs = 500_000L;
		for (int i = 1; i <= 4_000; i++) {
			long nowNs = startNs + i * stepNs;
			long nowMs = nowNs / 1_000_000L;
			double elapsedMs = SubMsTimerMath.resolveElapsedMs(nowMs, lastMs, nowNs, lastNs, true);
			assertEquals(0.5, elapsedMs, 1e-6, "Every 2000 FPS frame must advance smoothly by 0.5 ms");
			lastNs = nowNs;
			lastMs = nowMs;

			double dt = elapsedMs / 50.0;
			preciseResidual = SubMsTimerMath.syncResidual(preciseResidual, vanillaResidual) + dt;
			int ticks = (int) preciseResidual;
			preciseResidual -= ticks;
			vanillaResidual = (float) preciseResidual;
			totalTicks += ticks;
		}
		assertEquals(40, totalTicks);
		assertEquals(0.0, preciseResidual, 1e-4);
	}

	@Test
	void fallsBackToCallerMillisecondsForSyntheticClocks() {
		// Synthetic replay/tick-warp step: caller jumps +50 ms while wall clock only moved +0.5 ms
		double elapsedMs = SubMsTimerMath.resolveElapsedMs(1_050L, 1_000L, 500_000L, 0L, true);
		assertEquals(50.0, elapsedMs, 1e-6);

		// Uninitialized first frame uses caller ms delta
		double firstMs = SubMsTimerMath.resolveElapsedMs(1_016L, 1_000L, 10_000_000L, 0L, false);
		assertEquals(16.0, firstMs, 1e-6);
	}

	@Test
	void resyncsResidualAfterPauseOrExternalMutation() {
		double synced = SubMsTimerMath.syncResidual(0.75, 0.25f);
		assertEquals(0.25, synced, 1e-6);
		// Within float precision retains double precision
		double kept = SubMsTimerMath.syncResidual(0.3333333333, 0.33333334f);
		assertTrue(Math.abs(kept - 0.3333333333) < 1e-9);
	}

	@Test
	void uniformScanoutWithUnevenPresentReturnsKeepsMotionUniform() {
		SubMsTimerMath.VsyncDeltaQuantizer q = new SubMsTimerMath.VsyncDeltaQuantizer();
		// The display scans out every 4.167 ms. The driver returns 0, 180 or 360 us later.
		long previous = 1_000_000_000L;
		q.observePresent(previous, 240);
		double worstStepError = 0.0;
		for (int i = 1; i <= 600; i++) {
			long present = 1_000_000_000L + Math.round(i * 1e9 / 240) + (i % 3) * 180_000L;
			q.observePresent(present, 240);
			double step = q.quantizeElapsedMs((present - previous) * 1e-6, 240);
			if (i > 120) {
				worstStepError = Math.max(worstStepError, Math.abs(step - 1000.0 / 240));
			}
			previous = present;
		}
		assertTrue(worstStepError < 0.025, "Uneven motion despite fixed scanout, worst step error (ms) " + worstStepError);
	}

	@Test
	void asymmetricWakeJitterDoesNotAccumulateIntoACameraJump() {
		for (double rate : new double[]{144, 239.76, 240}) {
			int hz = (int) Math.round(rate);
			var q = new SubMsTimerMath.VsyncDeltaQuantizer();
			long previous = 1_000_000_000L;
			q.observePresent(previous, hz);
			double elapsed = 0, advanced = 0;
			for (int i = 1; i <= 1200; i++) {
				// One late return, then two smaller recoveries. Only the late
				// interval is outside the refresh lock detector's tolerance.
				long delay = i % 24 == 0 ? 900_000 : i % 24 == 1 ? 450_000 : 0;
				long present = 1_000_000_000L + Math.round(i * 1e9 / rate) + delay;
				q.observePresent(present, hz);
				double raw = (present - previous) * 1e-6;
				double step = q.quantizeElapsedMs(raw, hz);
				elapsed += raw;
				advanced += step;
				assertEquals(elapsed, advanced + q.errorNs() * 1e-6, 1e-7);
				if (i > 120) {
					assertTrue(q.isFixedRefreshLocked());
					assertEquals(1000.0 / rate, step, 0.001, rate + " Hz, frame " + i);
				}
				previous = present;
			}
		}
	}

	@Test
	void snapEligibleIntervalsAloneCannotEstablishRefreshLock() {
		var q = new SubMsTimerMath.VsyncDeltaQuantizer();
		for (int i = 0; i < 240; i++) {
			q.observePresent(1_000_000_000L + Math.round(i * 1e9 / 240) + i % 2 * 900_000L, 240);
			assertFalse(q.isFixedRefreshLocked());
		}
	}

	@Test
	void nearRefreshVrrDoesNotRedefineTheMonitorPeriodAndRefreshChangesResetHistory() {
		SubMsTimerMath.VsyncDeltaQuantizer q = new SubMsTimerMath.VsyncDeltaQuantizer();
		long t = 1_000_000_000L;
		for (int i = 0; i < 150; i++) {
			t += Math.round(1e9 / 231);
			q.observePresent(t, 240);
		}
		assertFalse(q.isFixedRefreshLocked());
		for (int i = 0; i < 120; i++) {
			t += i % 10 == 0 ? 8_333_333L : 4_166_667L;
			q.observePresent(t, 240);
		}
		assertTrue(q.isFixedRefreshLocked());
		assertEquals(1e9 / 240, q.effectivePeriodNs(240), 1.0);
		q.observePresent(t + 16_666_667L, 60);
		assertFalse(q.isFixedRefreshLocked());
		assertEquals(1e9 / 60, q.effectivePeriodNs(60), 1.0);
	}

	@Test
	void unlockedBurstAfterAnImageWaitDoesNotRunTheCameraAtHalfSpeed() {
		for (int hz : new int[]{144, 240, 360}) {
			long period = Math.round(1e9 / hz);
			for (int sign : new int[]{-1, 1}) {
				var q = new SubMsTimerMath.VsyncDeltaQuantizer();
				long time = 1_000_000_000L;
				for (int i = 0; i < 130; i++) q.observePresent(time += period, hz);
				assertTrue(q.isFixedRefreshLocked());
				// The driver returns early or late, then stops blocking for a refresh.
				long jittered = period + sign * (period / 8);
				q.observePresent(time += jittered, hz);
				double advanced = q.quantizeElapsedMs(jittered * 1e-6, hz);
				double elapsed = jittered * 1e-6;
				for (int i = 0; i < 64; i++) {
					q.observePresent(time += 550_000, hz);
					double step = q.quantizeElapsedMs(0.55, hz);
					assertEquals(0.55, step, 0.034, hz + " Hz, fast frame " + i);
					if (i >= 2) assertFalse(q.isFixedRefreshLocked());
					advanced += step;
					elapsed += 0.55;
					assertEquals(elapsed, advanced + q.errorNs() * 1e-6, 1e-8);
				}
				assertEquals(elapsed, advanced, 1e-8);
			}
		}
	}

	@Test
	void offCadenceReturnAfterAShortFrameDoesNotDumpTheRemainingCorrection() {
		for (int sign : new int[]{-1, 1}) {
			var q = new SubMsTimerMath.VsyncDeltaQuantizer();
			long time = 1_000_000_000L;
			for (int i = 0; i < 130; i++) q.observePresent(time += 4_166_667L, 240);
			double elapsed = 0.0;
			double advanced = 0.0;
			// Build a residual, then replay short and intermediate frame lengths
			// seen during a 240 Hz pan while the present history still looks stable.
			long initial = 4_166_667L + sign * 700_000L;
			for (long dt : new long[]{initial, initial, 1_493_100L, 5_508_100L, 5_508_100L, 5_508_100L, 5_508_100L}) {
				q.observePresent(time += dt, 240);
				assertTrue(q.isFixedRefreshLocked());
				double raw = dt * 1e-6;
				double step = q.quantizeElapsedMs(raw, 240);
				if (dt != initial) assertEquals(raw, step, 0.06 * raw + 1e-9);
				elapsed += raw;
				advanced += step;
				assertEquals(elapsed, advanced + q.errorNs() * 1e-6, 1e-8);
			}
			assertEquals(elapsed, advanced, 1e-8);
		}
	}

	@Test
	void aSingleShortDriverReturnDoesNotDiscardTheDisplayCadence() {
		var q = new SubMsTimerMath.VsyncDeltaQuantizer();
		long time = 1_000_000_000L;
		for (int i = 0; i < 130; i++) q.observePresent(time += 4_166_667L, 240);
		for (int i = 0; i < 8; i++) {
			q.observePresent(time += 600_000L, 240);
			q.observePresent(time += 4_166_667L, 240);
			assertTrue(q.isFixedRefreshLocked());
		}
	}

	@Test
	void shortFrameAfterEarlyWakesStillAdvancesAndSettlesWithoutDrift() {
		SubMsTimerMath.VsyncDeltaQuantizer q = new SubMsTimerMath.VsyncDeltaQuantizer();
		for (int i = 0; i < 50; i++) {
			q.observePresent(1_000_000_000L + i * 4_166_667L, 240);
		}
		assertTrue(q.isFixedRefreshLocked());
		for (double earlyOrLate : new double[] {3.25, 5.05}) {
			double elapsed = 0.0;
			double advanced = 0.0;
			for (double ms : new double[] {earlyOrLate, earlyOrLate, 0.5, 0.5, 0.5, 25.0}) {
				double step = q.quantizeElapsedMs(ms, 240);
				assertTrue(step >= 0.5 * ms && step <= 1.5 * ms,
					"Residual correction turned a " + ms + " ms frame into " + step + " ms");
				elapsed += ms;
				advanced += step;
				assertEquals(elapsed, advanced + q.errorNs() * 1e-6, 1e-9);
			}
			assertEquals(elapsed, advanced, 1e-9);
			assertEquals(0.0, q.errorNs());
		}
	}

	@Test
	void consecutiveEarlyOrLateReturnsDoNotPutHalfARefreshIntoOneCameraStep() {
		for (int hz : new int[]{144, 240, 360}) {
			for (int sign : new int[]{-1, 1}) {
				var q = new SubMsTimerMath.VsyncDeltaQuantizer();
				long period = Math.round(1e9 / hz);
				long time = 1_000_000_000L;
				for (int i = 0; i < 130; i++) q.observePresent(time += period, hz);
				double elapsed = 0;
				double moved = 0;
				boolean repaid = false;
				for (int i = 0; i < 180; i++) {
					long interval = i < 3 ? period + sign * (period / 5) : period;
					q.observePresent(time += interval, hz);
					assertTrue(q.isFixedRefreshLocked());
					double raw = interval * 1e-6;
					double step = q.quantizeElapsedMs(raw, hz);
					if (i >= 2 && i < 10 && q.errorNs() == 0) repaid = true;
					if (i >= 2) assertEquals(raw, step, raw * .061, hz + " Hz, frame " + i);
					elapsed += raw;
					moved += step;
					assertEquals(elapsed, moved + q.errorNs() * 1e-6, 1e-8);
					assertTrue(Math.abs(q.errorNs()) <= period * .51);
				}
				assertTrue(repaid, "initial burst must settle within the next few frames");
				// The three returns also affect the measured period for 120 frames.
				// Settle that separate clock bias with a pass-through interval.
				assertEquals(elapsed + 50, moved + q.quantizeElapsedMs(50, hz), 1e-8);
				assertEquals(0, q.errorNs());
			}
		}
	}

	@Test
	void resettingTheClockDuringRepaymentRestoresNormalSnapping() {
		for (boolean synthetic : new boolean[]{false, true}) {
			var q = new SubMsTimerMath.VsyncDeltaQuantizer();
			for (int i = 0; i < 130; i++) q.observePresent(1_000_000_000L + i * 4_166_667L, 240);
			for (int i = 0; i < 3; i++) q.quantizeElapsedMs(3.33, 240);
			assertTrue(q.errorNs() < 0);
			if (synthetic) q.resetError();
			else q.quantizeElapsedMs(-1, 240);
			assertEquals(0, q.errorNs());
			assertTrue(q.isFixedRefreshLocked());
			assertEquals(4.166667, q.quantizeElapsedMs(4.4, 240), 1e-9);
		}
	}

	@Test
	void earlyWakeBurstsCannotCreateGameTimeWhenResidualHitsItsLimit() {
		SubMsTimerMath.VsyncDeltaQuantizer q = new SubMsTimerMath.VsyncDeltaQuantizer();
		for (int i = 0; i < 50; i++) {
			q.observePresent(1_000_000_000L + i * 10_000_000L, 100);
		}
		double total = 0;
		for (double ms : new double[] {8, 8, 8, 20, 16}) {
			total += q.quantizeElapsedMs(ms, 100);
		}
		assertEquals(60.0, total, 1e-9);
		assertEquals(0.0, q.errorNs());
	}

	@Test
	void vsyncQuantizerEliminatesFixedRefreshWobbleWithBoundedError() {
		SubMsTimerMath.VsyncDeltaQuantizer q = new SubMsTimerMath.VsyncDeltaQuantizer();
		long t = 1_000_000_000L;
		long p60 = 16_666_667L;
		// Warm up with 40 clean 60 Hz present intervals
		for (int i = 0; i < 40; i++) {
			q.observePresent(t, 60);
			t += p60;
		}
		assertTrue(q.isFixedRefreshLocked(), "Steady 60 Hz present intervals must lock");

		// Wobbling present returns (14.9 / 18.6 / 16.4 ms) snap cleanly to exact 16.67 ms periods
		double[] wobbles = {14.9, 18.6, 16.4, 15.8, 17.5, 16.7, 15.2, 18.1};
		double rawSum = 0.0;
		double quantSum = 0.0;
		for (double raw : wobbles) {
			rawSum += raw;
			double out = q.quantizeElapsedMs(raw, 60);
			assertEquals(1000.0 / 60.0, out, 0.05, "Wobbling VSync delta " + raw + " should quantize to 1 display period");
			quantSum += out;
			assertTrue(Math.abs(q.errorNs()) <= 0.5 * p60 + 1.0, "Accumulated error must stay within +/-P/2");
		}
		assertTrue(Math.abs(quantSum - rawSum) <= 10.0, "Quantized time must not drift from wall time");
	}

	@Test
	void vsyncQuantizerDisengagesUnderVrrAndPassesThroughSpikes() {
		SubMsTimerMath.VsyncDeltaQuantizer q = new SubMsTimerMath.VsyncDeltaQuantizer();
		long t = 1_000_000_000L;
		// Simulate G-Sync/FreeSync variable intervals on a 144 Hz display (varying 8.5..13.5 ms)
		long[] vrrIntervals = {9_200_000L, 11_400_000L, 8_700_000L, 12_800_000L, 10_100_000L, 13_300_000L};
		for (int i = 0; i < 60; i++) {
			q.observePresent(t, 144);
			t += vrrIntervals[i % vrrIntervals.length];
		}
		assertFalse(q.isFixedRefreshLocked(), "Irregular VRR intervals must not engage fixed-refresh quantization");
		assertEquals(11.4, q.quantizeElapsedMs(11.4, 144), 1e-9);

		// Even when locked at 60 Hz, a large spike (> 25% off or > 4 periods) passes through unchanged
		SubMsTimerMath.VsyncDeltaQuantizer locked = new SubMsTimerMath.VsyncDeltaQuantizer();
		long tl = 5_000_000_000L;
		for (int i = 0; i < 40; i++) {
			locked.observePresent(tl, 60);
			tl += 16_666_667L;
		}
		assertTrue(locked.isFixedRefreshLocked());
		assertEquals(95.0, locked.quantizeElapsedMs(95.0, 60), 1e-9, ">4 periods must pass through");
		assertEquals(0.0, locked.errorNs(), 1e-9, "Spike pass-through resets residual error");
		assertEquals(24.5, locked.quantizeElapsedMs(24.5, 60), 1e-9, "Half-period off (>25%) must pass through");
	}

	@Test
	void gradualWakeJitterAndMissedVblanksKeepLockButLongPausesClearIt() {
		var q = new SubMsTimerMath.VsyncDeltaQuantizer();
		long t = 1_000_000_000L;
		for (int i = 0; i < 130; i++) q.observePresent(t += 4_166_667L, 240);
		for (int i = 0; i < 120; i++) {
			// A 400 us delay accumulated over four wakes, followed by recovery.
			long dt = switch (i % 6) {
				case 4 -> 3_766_667L;
				case 5 -> 8_333_333L;
				default -> 4_266_667L;
			};
			q.observePresent(t += dt, 240);
			assertTrue(q.isFixedRefreshLocked());
		}
		q.observePresent(t += 100_000_000L, 240);
		assertFalse(q.isFixedRefreshLocked());
		for (int i = 0; i < 24; i++) q.observePresent(t += 4_166_667L, 240);
		assertTrue(q.isFixedRefreshLocked());
	}

	@Test
	void switchingFromLockedVsyncToVrrDoesNotDumpResidualIntoOneFrame() {
		for (int cap : new int[] {225, 231, 255}) {
			var q = new SubMsTimerMath.VsyncDeltaQuantizer();
			long t = 1_000_000_000L;
			for (int i = 0; i < 130; i++) q.observePresent(t += 4_166_667L, 240);
			assertTrue(q.isFixedRefreshLocked());
			double raw = 1000.0 / cap;
			double advanced = 0;
			double worst = 0;
			for (int i = 1; i <= 60; i++) {
				q.observePresent(t += Math.round(raw * 1e6), 240);
				double step = q.quantizeElapsedMs(raw, 240);
				worst = Math.max(worst, Math.abs(step - raw));
				advanced += step;
				assertEquals(i * raw, advanced + q.errorNs() * 1e-6, 1e-7);
			}
			assertTrue(worst < 0.32, cap + " cap, largest step error (ms) " + worst);
			assertFalse(q.isFixedRefreshLocked());
			assertEquals(60 * raw, advanced, 1e-7);
		}
	}

	@Test
	void vsyncQuantizerNeverDriftsOnSubRefreshVrrCapLikeReflex225On240Hz() {
		SubMsTimerMath.VsyncDeltaQuantizer q = new SubMsTimerMath.VsyncDeltaQuantizer();
		long t = 10_000_000_000L;
		double rawMs = 1000.0 / 225.0; // 4.4444 ms (+6.7% above 240 Hz period of 4.1667 ms)
		long stepNs = Math.round(rawMs * 1_000_000.0);
		double rawSum = 0.0;
		double outSum = 0.0;
		for (int i = 0; i < 1_000; i++) {
			q.observePresent(t, 240);
			t += stepNs;
			rawSum += rawMs;
			outSum += q.quantizeElapsedMs(rawMs, 240);
		}
		assertFalse(q.isFixedRefreshLocked(),
			"Steady 225 fps VRR cap on 240 Hz (+6.7% mean bias) must NOT lock as fixed-refresh VSync");
		assertEquals(rawSum, outSum, 0.5 * (1000.0 / 240.0),
			"Total quantized game time must never drift from raw wall time on sub-refresh VRR");
	}

	@Test
	void vsyncQuantizerLocksAndSmoothsHighRefresh240And360HzWddmJitter() {
		// 240 Hz (4.167 ms period) with +/-0.55 ms zero-mean WDDM present wakeup jitter (~13.2% of period)
		SubMsTimerMath.VsyncDeltaQuantizer q240 = new SubMsTimerMath.VsyncDeltaQuantizer();
		long t = 10_000_000_000L;
		long[] jitter240 = {550_000L, -550_000L, 480_000L, -480_000L, -520_000L, 520_000L};
		double p240 = 1_000_000_000.0 / 240.0;
		for (int i = 0; i < 60; i++) {
			long dt = Math.round(p240) + jitter240[i % jitter240.length];
			t += dt;
			q240.observePresent(t, 240);
		}
		assertTrue(q240.isFixedRefreshLocked(), "240 Hz with +/-0.55 ms zero-mean WDDM jitter must stay locked");
		assertEquals(1000.0 / 240.0, q240.quantizeElapsedMs((p240 + 550_000.0) * 1.0e-6, 240), 0.05);

		// 360 Hz (2.778 ms period) with +/-0.45 ms zero-mean WDDM present wakeup jitter (~16.2% of period)
		SubMsTimerMath.VsyncDeltaQuantizer q360 = new SubMsTimerMath.VsyncDeltaQuantizer();
		long t360 = 20_000_000_000L;
		long[] jitter360 = {450_000L, -450_000L, 400_000L, -400_000L, -420_000L, 420_000L};
		double p360 = 1_000_000_000.0 / 360.0;
		for (int i = 0; i < 60; i++) {
			long dt = Math.round(p360) + jitter360[i % jitter360.length];
			t360 += dt;
			q360.observePresent(t360, 360);
		}
		assertTrue(q360.isFixedRefreshLocked(), "360 Hz with +/-0.45 ms zero-mean WDDM jitter must stay locked");
		assertEquals(1000.0 / 360.0, q360.quantizeElapsedMs((p360 - 450_000.0) * 1.0e-6, 360), 0.05);
	}
}
