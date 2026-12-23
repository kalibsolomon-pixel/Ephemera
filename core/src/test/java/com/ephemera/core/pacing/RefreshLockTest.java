package com.ephemera.core.pacing;

import java.util.Random;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class RefreshLockTest {
	/** Time passes only through waits and explicit work. */
	private static final class Clock implements EphemeraFramePacer.WaitOps {
		long now = 10_000_000_000L;
		/** The next wait comes back this much too late. */
		long oversleepNs;
		@Override public long nanoTime() { return now; }
		@Override public void parkNanos(long nanos) { now += nanos; }
		@Override public void onSpinWait() {
			now += 2_000L;
			now += oversleepNs;
			oversleepNs = 0L;
		}
		@Override public boolean isInterrupted() { return false; }
		@Override public boolean preciseWakeSource() { return true; }
	}

	/** A display with its own clock, slightly off the nominal rate. */
	private record Display(double period, long origin) {
		double untilVblank(long now) {
			double at = (now - origin) / period;
			return Math.ceil(at) - at;
		}

		long refreshIndex(long readyNs) {
			return (long) Math.ceil((readyNs - origin) / period);
		}
	}

	private static final class Game {
		final Clock clock = new Clock();
		final EphemeraFramePacer pacer = new EphemeraFramePacer(clock);
		final Display display;
		final int hz;
		final int fps;
		boolean lock = true;
		int frames;
		/** Lateness of the next wait before the present. */
		long latePresentNs;

		Game(int hz, int fps, double realHz) {
			this.hz = hz;
			this.fps = fps;
			display = new Display(1e9 / realHz, clock.now + 1_234_567L);
		}

		/** Runs one frame and returns when its present call was made. */
		long frame(long workNs) {
			if (frames++ % 4 == 0) pacer.refreshLock().observe(clock.now, display.untilVblank(clock.now), hz);
			pacer.followRefresh(lock ? hz / fps : 0);
			pacer.paceTwoStageHead(fps, true, Long.MAX_VALUE, 500, false, true, true);
			clock.now += workNs;
			pacer.observeCpuWork(workNs, false);
			clock.oversleepNs = latePresentNs;
			latePresentNs = 0L;
			pacer.paceTwoStagePrePresent(fps, 500, false, hz);
			return clock.now;
		}

		double leadBeforeRefresh(long present) {
			return display.untilVblank(present) * display.period;
		}
	}

	@Test
	void learnsAnOffNominalPeriodFromNoisyReads() {
		for (double realHz : new double[]{59.94, 143.9, 239.76, 240.3}) {
			int hz = (int) Math.round(realHz);
			var display = new Display(1e9 / realHz, 5_000L);
			var random = new Random(7);
			var lock = new RefreshLock();
			long now = 1_000_000_000L;
			for (int i = 0; i < 400; i++) {
				now += Math.round(display.period * 4) + random.nextInt(200_000) - 100_000;
				assertTrue(i > 20 || !lock.ready());
				lock.observe(now + random.nextInt(20_000), display.untilVblank(now), hz);
			}
			assertTrue(lock.ready(), "" + realHz);
			assertEquals(display.period, lock.periodNs(), display.period * 5e-4, "" + realHz);
		}
	}

	@Test
	void presentsSettleBeforeTheRefreshAndStayThere() {
		for (int[] mode : new int[][]{{240, 240}, {240, 120}, {144, 144}, {60, 60}}) {
			for (double drift : new double[]{-0.001, 0.0, 0.001}) {
				var game = new Game(mode[0], mode[1], mode[0] * (1 + drift));
				for (int i = 0; i < 1500; i++) game.frame(600_000);
				assertTrue(game.pacer.isOnRefreshGrid());
				double ideal = game.pacer.refreshLock().leadNs();
				for (int i = 0; i < 2000; i++) {
					long present = game.frame(600_000);
					assertEquals(ideal, game.leadBeforeRefresh(present), 60_000.0, mode[1] + " on " + mode[0] + " " + drift);
				}
			}
		}
	}

	@Test
	void everyRefreshGetsExactlyOneFrameWhereAPlainCapRepeatsAndDrops() {
		int[] wrong = new int[2];
		for (int locked = 0; locked < 2; locked++) {
			var game = new Game(240, 240, 239.9);
			game.lock = locked == 1;
			var random = new Random(3);
			long previous = 0;
			for (int i = 0; i < 12_000; i++) {
				long present = game.frame(500_000 + random.nextInt(500_000));
				long shown = game.display.refreshIndex(present + 250_000 + random.nextInt(400_000));
				if (i > 1000 && shown != previous + 1) wrong[locked]++;
				previous = shown;
			}
		}
		assertTrue(wrong[0] > 100, "plain " + wrong[0]);
		assertEquals(0, wrong[1]);
	}

	@Test
	void slowGpuWorkStillFinishesBeforeTheRefresh() {
		for (int hz : new int[]{60, 144, 240}) {
			for (long gpu = 300_000L; gpu < 850_000_000L / hz; gpu += 400_000L) {
				var game = new Game(hz, hz, hz * 0.9996);
				var random = new Random(5);
				long previous = 0;
				int wrong = 0;
				for (int i = 0; i < 2500; i++) {
					game.pacer.refreshLock().observeGpu(gpu + random.nextInt(200_000) - 100_000);
					long present = game.frame(400_000 + random.nextInt(200_000));
					long ready = present + Math.max(0, gpu - 350_000) + 100_000 + random.nextInt(300_000);
					long shown = game.display.refreshIndex(ready);
					if (i > 1500 && shown != previous + 1) wrong++;
					previous = shown;
				}
				assertEquals(0, wrong, gpu + " ns at " + hz + " Hz");
			}
		}
	}

	@Test
	void aLateFrameDoesNotMoveTheOnesAfterIt() {
		for (long work : new long[]{4_600_000, 5_500_000, 7_500_000, 12_000_000, 60_000_000}) {
			var game = new Game(240, 240, 239.97);
			for (int i = 0; i < 1000; i++) game.frame(600_000);
			game.frame(work);
			for (int i = 0; i < 20; i++) {
				long before = game.clock.now;
				long present = game.frame(600_000);
				assertEquals(game.pacer.refreshLock().leadNs(), game.leadBeforeRefresh(present), 80_000.0, "after " + work);
				assertTrue(present - before >= 1_400_000, "room to render after " + work);
				assertTrue(present - before <= 6_000_000, "no extra hold after " + work + ": " + (present - before));
			}
		}
	}

	@Test
	void sustainedOverloadFallsBackToThePlainScheduleAndRecovers() {
		var game = new Game(240, 240, 240.0);
		for (int i = 0; i < 600; i++) game.frame(600_000);
		long start = game.clock.now;
		for (int i = 0; i < 200; i++) game.frame(5_000_000);
		assertFalse(game.pacer.isOnRefreshGrid());
		assertEquals(5_000_000, (game.clock.now - start) / 200.0, 150_000.0);
		for (int i = 0; i < 1000; i++) game.frame(600_000);
		assertTrue(game.pacer.isOnRefreshGrid());
	}

	@Test
	void lateWakesKeepTheAlignment() {
		for (long late : new long[]{700_000, 3_300_000, 5_500_000, 9_700_000}) {
			for (boolean beforePresent : new boolean[]{false, true}) {
				var game = new Game(240, 240, 239.97);
				for (int i = 0; i < 1000; i++) game.frame(600_000);
				for (int stall = 0; stall < 40; stall++) {
					if (beforePresent) game.latePresentNs = late;
					else game.clock.oversleepNs = late;
					game.frame(600_000);
					for (int i = 0; i < 30; i++) {
						long present = game.frame(600_000);
						assertEquals(game.pacer.refreshLock().leadNs(), game.leadBeforeRefresh(present), 80_000.0,
							late + (beforePresent ? " before present" : " before input") + ", stall " + stall + " frame " + i);
					}
				}
				assertTrue(game.pacer.isOnRefreshGrid());
			}
		}
	}

	@Test
	void aChoppyWorldLoadDoesNotSwitchItOffForGood() {
		for (int seed = 0; seed < 20; seed++) {
			var game = new Game(240, 240, 239.97);
			var random = new Random(seed);
			for (int i = 0; i < 40; i++) {
				int smooth = 20 + random.nextInt(150);
				for (int j = 0; j < smooth; j++) game.frame(600_000);
				int slow = 6 + random.nextInt(20);
				for (int j = 0; j < slow; j++) game.frame(4_300_000 + random.nextInt(6_000_000));
			}
			for (int i = 0; i < 1000; i++) game.frame(600_000);
			assertTrue(game.pacer.isOnRefreshGrid(), "seed " + seed);
			assertEquals(game.pacer.refreshLock().leadNs(), game.leadBeforeRefresh(game.frame(600_000)), 80_000.0, "seed " + seed);
		}
	}

	@Test
	void givesUpOnADisplayThatFollowsTheFrames() {
		var clock = new Clock();
		var pacer = new EphemeraFramePacer(clock);
		long shown = clock.now;
		long started = clock.now;
		for (int i = 0; i < 6000; i++) {
			// Variable refresh: the raster restarts 2.5 ms after each present, whenever that is.
			pacer.refreshLock().observe(clock.now, Math.clamp((shown + 4_166_667L - clock.now) / 4_166_667.0, 0, 1), 240);
			pacer.followRefresh(1);
			pacer.paceTwoStageHead(240, true, Long.MAX_VALUE, 500, false, true, true);
			clock.now += 600_000;
			pacer.paceTwoStagePrePresent(240, 500, false, 240);
			shown = clock.now + 2_500_000L;
		}
		assertFalse(pacer.isOnRefreshGrid());
		assertEquals(4_166_667.0, (clock.now - started) / 6000.0, 15_000.0);
	}

	@Test
	void capsThatDoNotDivideTheRefreshRateKeepTheirOwnRate() {
		var game = new Game(240, 200, 240.0);
		game.lock = false;
		for (int i = 0; i < 500; i++) game.frame(600_000);
		long start = game.clock.now;
		for (int i = 0; i < 1000; i++) game.frame(600_000);
		assertEquals(5_000_000.0, (game.clock.now - start) / 1000.0, 2_000.0);
		assertFalse(game.pacer.isOnRefreshGrid());
	}
}
