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

	@Test
	void shallowDiagonalQuantizationStaysContinuousWithoutFlushSpikes() {
		for (int hz : new int[]{1000, 2000, 4000, 8000}) {
			var mouse = new RawMouseResampler();
			long period = 1_000_000_000L / hz;
			long t = 0L;
			double totalX = 0.0, totalY = 0.0;
			int sentX = 0, sentY = 0;
			// Establish steady +X sweep, then alternate small orthogonal (0,+1) quantization steps
			// typical of shallow diagonal tracking at 1-8 kHz.
			for (int i = 1; i <= 40; i++) {
				t += period;
				int rx = (i > 10 && i % 4 == 0) ? 0 : 1;
				int ry = (i > 10 && i % 4 == 0) ? 1 : 0;
				mouse.add(rx, ry, 1, t);
				sentX += rx;
				sentY += ry;
				mouse.sample(t);
				totalX += mouse.dx();
				totalY += mouse.dy();
				if (i > 12) {
					// If (0,+1) wrongly reset smoothing, held +X carry would dump (~1.0 extra count)
					// on the orthogonal report and make the next (+1,0) stall.
					assertTrue(mouse.dx() <= 1.25, hz + " Hz step " + i + " dx spike=" + mouse.dx());
					assertTrue(mouse.dy() <= 1.25, hz + " Hz step " + i + " dy spike=" + mouse.dy());
				}
			}
			mouse.sample(t + 2_000_000L);
			totalX += mouse.dx();
			totalY += mouse.dy();
			assertEquals(sentX, totalX, 1e-8);
			assertEquals(sentY, totalY, 1e-8);
		}
	}

	@Test
	void reversalThroughPerpendicularAndLargeOrthogonalFlickFlushImmediately() {
		// 1. Single-report reversal routed through a perpendicular report: (+1,0) -> (0,+1) -> (-1,0).
		var mouse = new RawMouseResampler();
		long p = 250_000L; // 4 kHz
		long t = 0L;
		double totalX = 0.0, totalY = 0.0;
		for (int i = 0; i < 8; i++) {
			t += p;
			mouse.add(1, 0, 1, t);
			mouse.sample(t);
			totalX += mouse.dx();
			totalY += mouse.dy();
		}
		// Small orthogonal step keeps smoothing continuous (still holding partial motion).
		t += p;
		mouse.add(0, 1, 1, t);
		mouse.sample(t);
		totalX += mouse.dx();
		totalY += mouse.dy();
		assertTrue(totalY < 1.0 - 1e-6, "small orthogonal step should stay interpolated: totalY=" + totalY);
		// Immediate (-1, 0) reverses the recent +X turn direction despite dotLast == 0 with (0,+1):
		// must flush all held carry immediately.
		t += p;
		mouse.add(-1, 0, 1, t);
		mouse.sample(t);
		totalX += mouse.dx();
		totalY += mouse.dy();
		assertEquals(7.0, totalX, 1e-8, "reversal through perpendicular must flush X immediately");
		assertEquals(1.0, totalY, 1e-8, "reversal through perpendicular must flush Y immediately");

		// 2. Deliberate large 90-degree snap flick: (+8,0) steady -> (0,+8) must flush immediately.
		var flick = new RawMouseResampler();
		double fX = 0.0, fY = 0.0;
		long ft = 0L;
		for (int i = 0; i < 6; i++) {
			ft += p;
			flick.add(8, 0, 1, ft);
			flick.sample(ft);
			fX += flick.dx();
			fY += flick.dy();
		}
		ft += p;
		flick.add(0, 8, 1, ft);
		flick.sample(ft);
		fX += flick.dx();
		fY += flick.dy();
		assertEquals(48.0, fX, 1e-8, "large 90-degree snap flick must flush prior X immediately");
		assertEquals(8.0, fY, 1e-8, "large 90-degree snap flick must apply new Y immediately");

		// 3. Multi-report Win32 batch containing hidden reversal through perpendicular: [(0,+1), (-1,0)].
		var batched = new RawMouseResampler();
		var batch = new Win32RawMouseParser.BatchResult();
		double bX = 0.0, bY = 0.0;
		long bt = 0L;
		for (int i = 0; i < 8; i++) {
			bt += p;
			batched.add(1, 0, 1, bt);
			batched.sample(bt);
			bX += batched.dx();
			bY += batched.dy();
		}
		java.nio.ByteBuffer raw = packRawMouseBatch(new int[][]{{0, 1}, {-1, 0}});
		Win32RawMouseParser.parseBuffer(raw, raw.capacity(), 2, batch, true);
		bt += p * 2;
		batched.add(batch, bt);
		batched.sample(bt);
		bX += batched.dx();
		bY += batched.dy();
		assertEquals(7.0, bX, 1e-8, "batched reversal through perpendicular must flush X");
		assertEquals(1.0, bY, 1e-8, "batched reversal through perpendicular must flush Y");

		// 4. Multi-report Win32 batch reversing internally [(+5,0), (-1,0)] resets batchDir so the
		// following (-1,0) report continues cleanly in the new negative direction.
		var internalRev = new RawMouseResampler();
		java.nio.ByteBuffer revBuf = packRawMouseBatch(new int[][]{{5, 0}, {-1, 0}});
		Win32RawMouseParser.parseBuffer(revBuf, revBuf.capacity(), 2, batch, true);
		internalRev.add(batch, p * 2);
		internalRev.sample(p * 2);
		assertEquals(4.0, internalRev.dx(), 1e-8);
		internalRev.add(-1, 0, 1, p * 3);
		internalRev.sample(p * 3);
		assertTrue(internalRev.dx() > -1.0 && internalRev.dx() < 0.0,
			"following (-1,0) after internal reversal must ramp smoothly instead of resetting twice: " + internalRev.dx());
	}

	private static java.nio.ByteBuffer packRawMouseBatch(int[][] deltas) {
		int recSize = Win32RawMouseParser.MIN_MOUSE_RECORD_SIZE_X64;
		java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(recSize * deltas.length)
			.order(java.nio.ByteOrder.LITTLE_ENDIAN);
		for (int i = 0; i < deltas.length; i++) {
			int off = i * recSize;
			buf.putInt(off, Win32RawMouseParser.RIM_TYPEMOUSE);
			buf.putInt(off + 4, recSize);
			buf.putShort(off + 24, (short) 0);
			buf.putInt(off + 36, deltas[i][0]);
			buf.putInt(off + 40, deltas[i][1]);
		}
		return buf;
	}

	@Test
	void expiredSidewaysWobbleDoesNotFlushWhileImmediateOppositeWobbleStillFlushes() {
		long p = 125_000L; // 8 kHz
		// 1. Steady +X sweep with alternating +-1 Y wobble every 8 reports: minor Y direction
		// decays below deadband between wobbles, so neither +1 nor -1 sideways wobble flushes.
		var wobble = new RawMouseResampler();
		long t = 0L;
		double totalX = 0.0, totalY = 0.0;
		int sentX = 0, sentY = 0;
		int wobbleSign = 1;
		for (int i = 1; i <= 120; i++) {
			t += p;
			int rx = 1;
			int ry = 0;
			if (i > 12 && i % 8 == 0) {
				rx = 0;
				ry = wobbleSign;
				wobbleSign = -wobbleSign;
			}
			wobble.add(rx, ry, 1, t);
			sentX += rx;
			sentY += ry;
			wobble.sample(t);
			totalX += wobble.dx();
			totalY += wobble.dy();
			if (i > 12 && i % 8 == 0) {
				assertTrue(Math.abs(wobble.dy()) < 0.75, "expired sideways wobble must stay interpolated at report " + i + ": dy=" + wobble.dy());
			}
		}
		wobble.sample(t + 2_000_000L);
		assertEquals(sentX, totalX + wobble.dx(), 1e-8);
		assertEquals(sentY, totalY + wobble.dy(), 1e-8);

		// 2. Immediate opposite Y reversal (0,+1) -> (0,-1) still flushes immediately.
		var imm = new RawMouseResampler();
		long it = 0L;
		double ix = 0.0, iy = 0.0;
		for (int i = 0; i < 8; i++) {
			it += p;
			imm.add(1, 0, 1, it);
			imm.sample(it);
			ix += imm.dx();
			iy += imm.dy();
		}
		it += p; imm.add(0, 1, 1, it); imm.sample(it); ix += imm.dx(); iy += imm.dy();
		it += p; imm.add(0, -1, 1, it); imm.sample(it); ix += imm.dx(); iy += imm.dy();
		assertEquals(8.0, ix, 1e-8, "immediate Y reversal must flush held X");
		assertEquals(0.0, iy, 1e-8, "immediate Y reversal must flush held Y");
	}

	@Test
	void batchedWin32ReportsMatchSplitReportsForReversalsAndOrthogonalRuns() {
		long p = 250_000L; // 4 kHz
		// Case 1 (Astra P2): After steady +X, [(1,1), (-1,1)] must flush identically whether split or batched.
		var split1 = new RawMouseResampler();
		var batch1 = new RawMouseResampler();
		long t = 0L;
		double sx = 0.0, sy = 0.0, bx = 0.0, by = 0.0;
		for (int i = 0; i < 8; i++) {
			t += p;
			split1.add(1, 0, 1, t); split1.sample(t); sx += split1.dx(); sy += split1.dy();
			batch1.add(1, 0, 1, t); batch1.sample(t); bx += batch1.dx(); by += batch1.dy();
		}
		split1.add(1, 1, 1, t + p);
		split1.add(-1, 1, 1, t + 2 * p);
		split1.sample(t + 2 * p);
		sx += split1.dx(); sy += split1.dy();

		var br = new Win32RawMouseParser.BatchResult();
		java.nio.ByteBuffer raw1 = packRawMouseBatch(new int[][]{{1, 1}, {-1, 1}});
		Win32RawMouseParser.parseBuffer(raw1, raw1.capacity(), 2, br, true);
		batch1.add(br, t + 2 * p);
		batch1.sample(t + 2 * p);
		bx += batch1.dx(); by += batch1.dy();
		assertEquals(8.0, sx, 1e-8, "split [(1,1),(-1,1)] must flush X");
		assertEquals(8.0, bx, 1e-8, "batched [(1,1),(-1,1)] must flush X identically to split");
		assertEquals(2.0, sy, 1e-8);
		assertEquals(2.0, by, 1e-8);

		// Subsequent samples after seeded in-batch reversal (Astra P2 repro):
		// deliver (0,1) then (3,1) and verify post-reversal direction memory matches split exactly.
		long tAfter = t + 2 * p;
		split1.add(0, 1, 1, tAfter + p);
		split1.sample(tAfter + p);
		batch1.add(0, 1, 1, tAfter + p);
		batch1.sample(tAfter + p);
		assertEquals(split1.dx(), batch1.dx(), 1e-8, "post-reversal (0,1) dx must match split");
		assertEquals(split1.dy(), batch1.dy(), 1e-8, "post-reversal (0,1) dy must match split");

		split1.add(3, 1, 1, tAfter + 2 * p);
		split1.sample(tAfter + 2 * p);
		batch1.add(3, 1, 1, tAfter + 2 * p);
		batch1.sample(tAfter + 2 * p);
		assertEquals(3.0, split1.dx(), 1e-8, "split post-reversal (3,1) must flush horizontal reversal");
		assertEquals(split1.dx(), batch1.dx(), 1e-8, "batched post-reversal (3,1) dx must match split");
		assertEquals(split1.dy(), batch1.dy(), 1e-8, "batched post-reversal (3,1) dy must match split");

		// Case 2 (Astra P2): After steady +X, [(0,1),(0,1),(0,1)] must continue identically whether split or batched.
		var split2 = new RawMouseResampler();
		var batch2 = new RawMouseResampler();
		t = 0L;
		sx = sy = bx = by = 0.0;
		for (int i = 0; i < 8; i++) {
			t += p;
			split2.add(1, 0, 1, t); split2.sample(t); sx += split2.dx(); sy += split2.dy();
			batch2.add(1, 0, 1, t); batch2.sample(t); bx += batch2.dx(); by += batch2.dy();
		}
		for (int i = 1; i <= 3; i++) {
			split2.add(0, 1, 1, t + i * p);
		}
		split2.sample(t + 3 * p);
		sx += split2.dx(); sy += split2.dy();

		java.nio.ByteBuffer raw2 = packRawMouseBatch(new int[][]{{0, 1}, {0, 1}, {0, 1}});
		Win32RawMouseParser.parseBuffer(raw2, raw2.capacity(), 3, br, true);
		batch2.add(br, t + 3 * p);
		batch2.sample(t + 3 * p);
		bx += batch2.dx(); by += batch2.dy();
		assertEquals(sx, bx, 1e-8, "batched [(0,1)x3] X must match split");
		assertEquals(sy, by, 1e-8, "batched [(0,1)x3] Y must match split");
		assertTrue(by < 3.0 - 1e-6, "[(0,1)x3] should remain smoothly interpolated instead of flushing: by=" + by);

		// Case 3 (Astra P2 + Opus P3): After steady +X, [(0,1), (3,0)] has parser-local changedDirection=true
		// (since parser lacks incoming +X), yet seeded replay must continue identically to split reports.
		var split3 = new RawMouseResampler();
		var batch3 = new RawMouseResampler();
		t = 0L;
		sx = sy = bx = by = 0.0;
		for (int i = 0; i < 8; i++) {
			t += p;
			split3.add(1, 0, 1, t); split3.sample(t); sx += split3.dx(); sy += split3.dy();
			batch3.add(1, 0, 1, t); batch3.sample(t); bx += batch3.dx(); by += batch3.dy();
		}
		split3.add(0, 1, 1, t + p);
		split3.add(3, 0, 1, t + 2 * p);
		split3.sample(t + 2 * p);
		sx += split3.dx(); sy += split3.dy();

		java.nio.ByteBuffer raw3 = packRawMouseBatch(new int[][]{{0, 1}, {3, 0}});
		Win32RawMouseParser.parseBuffer(raw3, raw3.capacity(), 2, br, true);
		batch3.add(br, t + 2 * p);
		batch3.sample(t + 2 * p);
		bx += batch3.dx(); by += batch3.dy();
		assertEquals(sx, bx, 1e-8, "batched [(0,1),(3,0)] X must match split");
		assertEquals(sy, by, 1e-8, "batched [(0,1),(3,0)] Y must match split");
		assertTrue(bx < 11.0 - 1e-6, "[(0,1),(3,0)] after steady +X must stay interpolated, not flush: bx=" + bx);

		// Case 4 (Astra P2): Reversal followed by continued motion within one batch [(2,0), (-2,0), (-2,0)]
		// flushes held motion and seeds post-batch -X direction so subsequent -X motion continues smoothly.
		var batch4 = new RawMouseResampler();
		t = 0L;
		bx = 0.0;
		for (int i = 0; i < 8; i++) {
			t += p;
			batch4.add(2, 0, 1, t); batch4.sample(t); bx += batch4.dx();
		}
		java.nio.ByteBuffer raw4 = packRawMouseBatch(new int[][]{{2, 0}, {-2, 0}, {-2, 0}});
		Win32RawMouseParser.parseBuffer(raw4, raw4.capacity(), 3, br, true);
		t += 3 * p;
		batch4.add(br, t);
		batch4.sample(t);
		bx += batch4.dx();
		assertEquals(14.0, bx, 1e-8, "reversal inside batch must flush held +X and net delta immediately");
		// Following -X reports immediately ramp smoothly instead of reversing against stale +X.
		t += p; batch4.add(-2, 0, 1, t); batch4.sample(t); bx += batch4.dx();
		t += p; batch4.add(-2, 0, 1, t); batch4.sample(t); bx += batch4.dx();
		assertTrue(bx > 10.0 + 1e-6 && bx < 14.0, "post-reversal -X motion should interpolate smoothly: bx=" + bx);

		// Case 5 (Opus P3): Batch arriving after an incoming minor Y axis expired below deadband
		// matches split reports identically (does not false-flush on opposite +-1 wobble).
		var split5 = new RawMouseResampler();
		var batch5 = new RawMouseResampler();
		t = 0L;
		sx = sy = bx = by = 0.0;
		for (int i = 0; i < 4; i++) {
			t += p;
			split5.add(1, 0, 1, t); split5.sample(t); sx += split5.dx(); sy += split5.dy();
			batch5.add(1, 0, 1, t); batch5.sample(t); bx += batch5.dx(); by += batch5.dy();
		}
		t += p;
		split5.add(0, 1, 1, t); split5.sample(t); sx += split5.dx(); sy += split5.dy();
		batch5.add(0, 1, 1, t); batch5.sample(t); bx += batch5.dx(); by += batch5.dy();
		for (int i = 0; i < 10; i++) {
			t += p;
			split5.add(1, 0, 1, t); split5.sample(t); sx += split5.dx(); sy += split5.dy();
			batch5.add(1, 0, 1, t); batch5.sample(t); bx += batch5.dx(); by += batch5.dy();
		}
		split5.add(0, -1, 1, t + p);
		split5.add(1, 0, 1, t + 2 * p);
		split5.sample(t + 2 * p);
		sx += split5.dx(); sy += split5.dy();

		java.nio.ByteBuffer raw5 = packRawMouseBatch(new int[][]{{0, -1}, {1, 0}});
		Win32RawMouseParser.parseBuffer(raw5, raw5.capacity(), 2, br, true);
		batch5.add(br, t + 2 * p);
		batch5.sample(t + 2 * p);
		bx += batch5.dx(); by += batch5.dy();
		assertEquals(sx, bx, 1e-8, "expired incoming Y batch X must match split");
		assertEquals(sy, by, 1e-8, "expired incoming Y batch Y must match split");

		// Case 6 (Astra P2 + Opus P3): 16-report (TAIL_SIZE) vs 17-report (overflow) boundaries.
		for (int count : new int[]{16, 17}) {
			int[][] steadyDeltas = new int[count][2];
			int[][] reversedDeltas = new int[count][2];
			for (int i = 0; i < count; i++) {
				steadyDeltas[i][0] = 1;
				reversedDeltas[i][0] = (i == 0) ? -1 : 1;
			}
			var rSteady = new RawMouseResampler();
			var rRev = new RawMouseResampler();
			t = 0L;
			double tx = 0.0, rx = 0.0;
			for (int i = 0; i < 8; i++) {
				t += p;
				rSteady.add(1, 0, 1, t); rSteady.sample(t); tx += rSteady.dx();
				rRev.add(1, 0, 1, t); rRev.sample(t); rx += rRev.dx();
			}
			java.nio.ByteBuffer rawSteady = packRawMouseBatch(steadyDeltas);
			Win32RawMouseParser.parseBuffer(rawSteady, rawSteady.capacity(), count, br, true);
			rSteady.add(br, t + count * p);
			rSteady.sample(t + count * p);
			tx += rSteady.dx();
			assertTrue(tx < 8.0 + count - 1e-6, "steady " + count + "-report burst should continue smoothly: tx=" + tx);

			java.nio.ByteBuffer rawRev = packRawMouseBatch(reversedDeltas);
			Win32RawMouseParser.parseBuffer(rawRev, rawRev.capacity(), count, br, true);
			rRev.add(br, t + count * p);
			rRev.sample(t + count * p);
			rx += rRev.dx();
			assertEquals(8.0 + (count - 2), rx, 1e-8, "leading reversal in " + count + "-report burst must flush immediately");
		}
	}
}
