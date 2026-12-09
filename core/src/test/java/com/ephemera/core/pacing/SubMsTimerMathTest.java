package com.ephemera.core.pacing;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class SubMsTimerMathTest {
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
}
