package com.ephemera.core.platform;

import com.ephemera.core.config.EphemeraConfig;
import java.util.Random;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RawMouseResamplerTest {
	@Test
	void uncertainCadenceReleasesTheRemainderWithoutHoldingMoreInput() {
		var mouse = new RawMouseResampler();
		for (int i = 1; i <= 5; i++) mouse.addRelative(1, 0, i * 125_000L, 125_000);
		mouse.sample(687_500);
		assertEquals(-0.5, mouse.correctionX());
		mouse.addRelative(1, 0, 700_000, 0);
		mouse.sample(730_000);
		assertEquals(0.5, mouse.correctionX());
		mouse.sample(750_000);
		assertEquals(0, mouse.correctionX());
	}

	@Test
	void fractionalMotionAddsOnlyTheRemainderToVanillaAndFlushesAtButtons() {
		var mouse = new RawMouseResampler();
		for (int i = 1; i <= 5; i++) mouse.addRelative(0.25, -0.125, i * 1_000_000L, 1_000_000);
		mouse.sample(5_500_000);
		assertEquals(1.125, 1.25 + mouse.correctionX());
		assertEquals(-0.5625, -0.625 + mouse.correctionY());
		mouse.interruptTurn();
		mouse.addRelative(0.5, -0.25, 5_600_000, 1_000_000);
		mouse.sample(5_600_000);
		assertEquals(0.625, 0.5 + mouse.correctionX());
		assertEquals(-0.3125, -0.25 + mouse.correctionY());
		mouse.sample(6_000_000);
		assertEquals(0.0, mouse.correctionX());
	}

	@Test
	void flickStartAndReversalRampSmoothlyWithoutStallingOrOvershooting() {
		for (long period : new long[]{1_000_000L, 250_000L, 125_000L}) {
			var mouse = new RawMouseResampler();
			double total = 0.0;
			long t = period;
			// Start of a fast flick (+8 per report): report 2 must never stall to zero.
			for (int i = 0; i < 3; i++) {
				mouse.add(8, 0, 1, t);
				mouse.sample(t);
				assertTrue(mouse.dx() >= 5.0, "period=" + period + " report=" + i + " dx=" + mouse.dx());
				total += mouse.dx();
				t += period;
			}
			// Reverse immediately (-8 per report): report 2 of the new direction must move strongly negative.
			mouse.add(-8, 0, 1, t);
			mouse.sample(t);
			total += mouse.dx();
			t += period;
			mouse.add(-8, 0, 1, t);
			mouse.sample(t);
			assertTrue(mouse.dx() <= -5.0, "period=" + period + " reverse report 2 dx=" + mouse.dx());
			total += mouse.dx();
			t += period;
			mouse.add(-8, 0, 1, t);
			mouse.sample(t);
			total += mouse.dx();
			mouse.sample(t + 2_000_000L);
			total += mouse.dx();
			assertEquals(0.0, total, 1e-8, "exact net travel conservation");

			// Unequal short flick + reversal (+8, +8, -2, -2): must never snap strongly in the old direction.
			var unequal = new RawMouseResampler();
			double uTotal = 0.0;
			long ut = period;
			unequal.add(8, 0, 1, ut); unequal.sample(ut); uTotal += unequal.dx(); ut += period;
			unequal.add(8, 0, 1, ut); unequal.sample(ut); assertTrue(unequal.dx() >= 5.0); uTotal += unequal.dx(); ut += period;
			unequal.add(-2, 0, 1, ut); unequal.sample(ut);
			assertTrue(unequal.dx() <= 1.0, "unequal reversal must not lurch strongly in old direction: " + unequal.dx());
			uTotal += unequal.dx(); ut += period;
			unequal.add(-2, 0, 1, ut); unequal.sample(ut);
			assertTrue(unequal.dx() <= -1.25, "unequal reversal report 2 must track new direction: " + unequal.dx());
			uTotal += unequal.dx();
			unequal.sample(ut + 2_000_000L);
			uTotal += unequal.dx();
			assertEquals(12.0, uTotal, 1e-8);
		}
	}

	@Test
	void changingRenderLeadWhileIdleDoesNotDelayTheFirstMovingFrame() {
		for (boolean sdl : new boolean[]{true, false}) {
			var mouse = new RawMouseResampler();
			mouse.sample(42_000_000, 44_000_000);
			mouse.sample(46_916_667, 48_166_667);
			for (int i = 1; i <= 33; i++) {
				long time = 46_916_667L + i * 125_000L;
				if (sdl) mouse.addRelative(1, 0, time, 125_000);
				else mouse.add(1, 0, 1, time);
			}
			mouse.sample(51_083_333, 52_333_333);
			assertEquals(32 + 41_666.0 / 125_000, mouse.dx(), 1e-8);
			mouse.sample(52_083_333);
			assertEquals(1 - 41_666.0 / 125_000, mouse.dx(), 1e-8);
		}
	}

	@Test
	void highRateWakeJitterAndEarlyKeyTransitionsKeepTheTickDeadline() {
		for (boolean keyTransition : new boolean[]{false, true}) {
			var mouse = new RawMouseResampler();
			long packet = 125_000;
			int sent = 0;
			double travel = 0;
			for (int frame = 1; frame <= 240; frame++) {
				long deadline = Math.round(frame * 1e9 / 240);
				boolean tick = frame % 12 == 0;
				long now = deadline + (tick ? 350_000 : 0);
				if (tick && keyTransition) mouse.interruptTurn();
				while (packet <= now) {
					mouse.addRelative(1, 0, packet, 125_000);
					sent++;
					packet = (sent + 1) * 125_000L + (sent % 17 == 0 ? 80_000 : 0);
				}
				mouse.sample(now, deadline);
				travel += mouse.dx();
				assertTrue(travel <= sent + 1e-8);
				if (frame > 1) assertEquals(8000.0 / 240, mouse.dx(), 0.9, "frame " + frame);
			}
			mouse.sample(packet + 1_000_000);
			assertEquals(sent, travel + mouse.dx(), 1e-8);
		}
	}

	@Test
	void shorterRenderLeadAfterCapChangeDoesNotRepeatAnExpiredCorrection() {
		for (long period : new long[]{1_000_000, 500_000, 250_000, 125_000}) {
			for (long phase = 0; phase < period; phase += 10_000) {
				checkCapChange(period, phase);
			}
		}
	}

	private static void checkCapChange(long period, long phase) {
		var mouse = new RawMouseResampler();
		long packet = period;
		double travel = 0;
		// During a steady turn, the cap rises from 60 to 240 FPS
		// and the input read moves 750 us closer to presentation.
		for (int frame = -1; frame <= 24; frame++) {
			long deadline = 20_000_000 + phase + Math.round(frame * 1e9 / (frame < 0 ? 60 : 240));
			long now = deadline - (frame <= 0 ? 2_000_000 : 1_250_000);
			while (packet <= now) {
				mouse.add(1, -2, 1, packet);
				packet += period;
			}
			mouse.sample(now, deadline);
			travel += mouse.dx();
			assertEquals(-2 * mouse.dx(), mouse.dy(), 1e-8);
			if (frame > 0) {
				// Catching up can lengthen a step. No later step should
				// slow down to compensate for counts already released.
				assertTrue(mouse.dx() * period >= 4_166_666 - 1e-6,
					"period " + period + ", phase " + phase + ", frame " + frame);
			}
		}
		mouse.add(-3, 6, 1, packet);
		mouse.sample(packet);
		assertEquals(packet / period - 1 - 3, travel + mouse.dx(), 1e-8);
		assertEquals(-2 * mouse.dx(), mouse.dy(), 1e-8);
	}

	@Test
	void doublingThePollingRateDoesNotLeaveOldReportsInTheTail() {
		for (long period : new long[]{1_000_000, 500_000, 250_000}) {
			var mouse = new RawMouseResampler();
			long now = 0;
			for (int i = 0; i < 20; i++) mouse.add(1, 0, 1, now += period);
			for (int i = 0; i < 6; i++) mouse.add(1, 0, 1, now += period / 2);
			mouse.sample(now);
			// Only the newest report should remain, released over one new period.
			assertEquals(25, mouse.dx(), 1e-8);
			mouse.sample(now + period / 2);
			assertEquals(1, mouse.dx(), 1e-8);
		}
	}

	@Test
	void closelySpacedReportsAfterALateWakePreserveEightKilohertzMotion() {
		for (int fps : new int[]{240, 1800}) {
			var mouse = new RawMouseResampler();
			long packet = 125_000;
			int sent = 0;
			double travel = 0;
			for (int frame = 1; frame <= fps; frame++) {
				long now = Math.round(frame * 1e9 / fps);
				while (packet <= now) {
					mouse.add(1, -2, 1, packet);
					sent++;
					// One 205 us gap followed by 45 us, with no change in polling rate.
					packet = (sent + 1) * 125_000L + (sent % 17 == 0 ? 80_000 : 0);
				}
				mouse.sample(now, fps == 240 ? now + 800_000 : 0);
				travel += mouse.dx();
				assertTrue(mouse.dx() >= 0 && travel <= sent + 1e-8);
				assertEquals(-2 * mouse.dx(), mouse.dy(), 1e-8);
				if (frame > 1) {
					assertEquals(8000.0 / fps, mouse.dx(), 0.65, fps + " FPS, frame " + frame);
				}
			}
			mouse.sample(1_001_000_000L);
			assertEquals(sent, travel + mouse.dx(), 1e-8);
		}
	}

	@Test
	void aDelayedOneKilohertzReportDoesNotRestartASteadyTurn() {
		for (int fps : new int[]{240, 1800}) {
			var mouse = new RawMouseResampler();
			long packet = 1_000_000;
			int sent = 0;
			double travel = 0, error = 0;
			for (int frame = 1; frame <= fps * 5; frame++) {
				long now = Math.round(frame * 1e9 / fps);
				while (packet <= now) {
					mouse.add(1, -2, 1, packet);
					sent++;
					// A late report followed by an on-time one, with no change in device speed.
					packet = (sent + 1) * 1_000_000L + (sent % 17 == 0 ? 400_000 : 0);
				}
				mouse.sample(now);
				travel += mouse.dx();
				assertTrue(mouse.dx() >= 0 && travel <= sent + 1e-8);
				assertEquals(-2 * mouse.dx(), mouse.dy(), 1e-8);
				if (frame > 10) error += Math.abs(mouse.dx() - 1000.0 / fps);
			}
			assertTrue(error / (fps * 5 - 10) < 0.025, fps + " FPS, total step error " + error);
			mouse.sample(5_001_000_000L);
			assertEquals(sent, travel + mouse.dx(), 1e-8);
		}
	}

	@Test
	void switchingToFiveHundredHertzImmediatelyDrainsThePreviousTail() {
		var mouse = new RawMouseResampler();
		for (int i = 1; i <= 20; i++) mouse.add(1, 0, 1, i * 1_000_000L);
		mouse.sample(20_000_000);
		double travel = mouse.dx();
		mouse.add(2, 0, 1, 22_000_000);
		mouse.sample(22_000_000);
		assertEquals(22, travel + mouse.dx(), 1e-8);
		mouse.add(2, 0, 1, 24_000_000);
		mouse.sample(24_000_000);
		assertEquals(2, mouse.dx());
	}

	@Test
	void variableArrivalTimesAtOneKilohertzDoNotSetTheSpeedOfTheTurn() {
		var mouse = new RawMouseResampler();
		var random = new Random(144);
		int sent = 0;
		long packet = 1_000_000;
		double travel = 0;
		double error = 0;
		for (int frame = 1; frame <= 2400; frame++) {
			long now = Math.round(frame * 1e9 / 240);
			while (packet <= now) {
				mouse.add(1, 0, 1, packet);
				sent++;
				packet = (sent + 1) * 1_000_000L + random.nextLong(200_000);
			}
			mouse.sample(now);
			travel += mouse.dx();
			assertTrue(mouse.dx() >= 0 && travel <= sent + 1e-8);
			if (frame > 10) error += Math.abs(mouse.dx() - 1000.0 / 240);
		}
		assertTrue(error / 2390 < 0.055, "mean absolute step error " + error / 2390);
	}

	@Test
	void lateTickInputDoesNotGiveAConstantTurnOneLongStepThenOneShortStep() {
		for (int hz : new int[]{1000, 2000, 4000, 8000}) {
			var mouse = new RawMouseResampler();
			long period = 1_000_000_000L / hz;
			long packet = period;
			double travel = 0;
			int sent = 0;
			for (int frame = 1; frame <= 240; frame++) {
				long ideal = Math.round(frame * 1e9 / 240);
				long now = ideal + (frame % 12 == 0 ? 350_000 : 0);
				while (packet <= now) {
					mouse.add(1, -2, 1, packet);
					packet += period;
					sent++;
				}
				mouse.sample(now, ideal + 800_000);
				travel += mouse.dx();
				assertTrue(travel <= sent + 1e-8);
				assertEquals(-2 * mouse.dx(), mouse.dy(), 1e-8);
				if (frame > 1) {
					assertEquals(1e9 / 240, mouse.dx() * period, 40_000, hz + " Hz, frame " + frame);
				}
			}
			mouse.sample(packet + 1_000_000, 0);
			assertEquals(sent, travel + mouse.dx(), 1e-8);
		}
	}

	@Test
	void eightKilohertzReportsDeliveredTogetherRespectTheSameFrameTarget() {
		var single = new RawMouseResampler();
		var grouped = new RawMouseResampler();
		single.sample(0, 800_000);
		grouped.sample(0, 800_000);
		for (int i = 1; i <= 38; i++) {
			single.add(1, -2, 1, i * 125_000L);
			if (i <= 30) grouped.add(1, -2, 1, i * 125_000L);
		}
		grouped.add(8, -16, 8, 4_750_000);
		single.sample(4_750_000, 4_800_000);
		grouped.sample(4_750_000, 4_800_000);
		assertEquals(single.dx(), grouped.dx(), 1e-8);
		assertEquals(single.dy(), grouped.dy(), 1e-8);
		double travel = grouped.dx();
		grouped.sample(5_750_000);
		assertEquals(38, travel + grouped.dx(), 1e-8);
	}

	@Test
	void delayedSampleNeverDefersAReportForLongerThanOneMillisecond() {
		var mouse = new RawMouseResampler();
		mouse.sample(0, 800_000);
		for (int i = 1; i <= 38; i++) mouse.add(1, 1, 1, i * 125_000L);
		mouse.sample(4_750_000, 4_800_000);
		double travel = mouse.dx();
		assertTrue(travel < 37 && travel >= 30);
		mouse.sample(5_750_000, 4_990_000);
		assertEquals(38, travel + mouse.dx(), 1e-8);
		mouse.sample(5_850_000, 0);
		assertEquals(0, mouse.dx());
		assertEquals(0, mouse.dy());
	}

	@Test
	void reversalClearsAllDeferredSamplesAndAppliesTheNewDirectionAtOnce() {
		var mouse = new RawMouseResampler();
		mouse.sample(0, 800_000);
		for (int i = 1; i <= 38; i++) mouse.add(1, -1, 1, i * 125_000L);
		mouse.sample(4_750_000, 4_800_000);
		double travel = mouse.dx();
		mouse.add(-20, 20, 1, 4_875_000);
		mouse.sample(4_875_000, 4_925_000);
		assertEquals(18, travel + mouse.dx(), 1e-8);
		assertEquals(-mouse.dx(), mouse.dy());
		mouse.sample(5_000_000, 5_050_000);
		assertEquals(0, mouse.dx());
	}

	@Test
	void directByDefaultAndNoDelayOnFirstMotionSlowReportsOrReversals() {
		assertFalse(new EphemeraConfig().windowsMouseResampling);
		var mouse = new RawMouseResampler();
		long time = -10_000_000L;
		for (int dx : new int[]{2, -3, 8, -4}) {
			mouse.add(dx, 0, 1, time);
			mouse.sample(time);
			assertEquals(dx, mouse.dx());
			time += 1_000_000L;
		}
		mouse.add(-4, 0, 1, time + 8_000_000L);
		mouse.sample(time + 8_000_000L);
		assertEquals(-4, mouse.dx());
	}

	@Test
	void onlyOneReportsWorthCanBeHeldAcrossAFrameBoundary() {
		var mouse = new RawMouseResampler();
		mouse.add(3, -1, 1, 0);
		mouse.add(12, -4, 4, 4_000_000);
		mouse.sample(4_000_000);
		assertEquals(12, mouse.dx());
		assertEquals(-4, mouse.dy());
		mouse.sample(4_250_000);
		assertEquals(0.75, mouse.dx());
		assertEquals(-0.25, mouse.dy());
		mouse.sample(5_000_000);
		assertEquals(2.25, mouse.dx());
		assertEquals(-0.75, mouse.dy());
		mouse.sample(6_000_000);
		assertEquals(0, mouse.dx());
		assertEquals(0, mouse.dy());
	}

	@Test
	void rendersBetweenPacketsAndHandlesJitterInReportArrival() {
		for (int hz : new int[]{1000, 2000, 4000, 8000}) {
			for (int fps : new int[]{240, 1800}) {
				var mouse = new RawMouseResampler();
				var random = new Random(1000L * hz + fps);
				long period = 1_000_000_000L / hz;
				long packet = period, previous = 0;
				int sent = 0;
				double rawError = 0, sampledError = 0, travel = 0;
				for (int frame = 1; frame <= fps; frame++) {
					long now = Math.round(frame * 1e9 / fps);
					int count = 0;
					while (packet <= now) {
						mouse.add(1, 0, 1, packet);
						sent++;
						count++;
						packet = (sent + 1) * period + random.nextLong(-period / 20, period / 20);
					}
					mouse.sample(now);
					double expected = (double) (now - previous) / period;
					previous = now;
					travel += mouse.dx();
					assertTrue(mouse.dx() >= 0 && travel <= sent + 1e-8, "no reversal or prediction");
					if (frame > 10) {
						rawError += Math.abs(count - expected);
						sampledError += Math.abs(mouse.dx() - expected);
					}
				}
				assertTrue(sampledError < rawError * 0.5, hz + " Hz at " + fps + " FPS");
				mouse.sample(previous + 1_000_000);
				assertEquals(sent, travel + mouse.dx(), 1e-8);
			}
		}
	}

	@Test
	void preservesTravelAcrossBatchingReversalsAndFrameStalls() {
		var mouse = new RawMouseResampler();
		var random = new Random(240);
		long now = 0, x = 0, y = 0;
		double measuredX = 0, measuredY = 0;
		for (int i = 0; i < 50_000; i++) {
			now += random.nextLong(50_000, 1_500_000);
			if (random.nextBoolean()) {
				int dx = random.nextInt(-60, 61), dy = random.nextInt(-60, 61);
				mouse.add(dx, dy, random.nextInt(1, 6), now);
				x += dx;
				y += dy;
			} else {
				mouse.sample(now);
				measuredX += mouse.dx();
				measuredY += mouse.dy();
			}
		}
		mouse.sample(now + 1_000_000);
		assertEquals(x, measuredX + mouse.dx(), 1e-8);
		assertEquals(y, measuredY + mouse.dy(), 1e-8);
	}
}
