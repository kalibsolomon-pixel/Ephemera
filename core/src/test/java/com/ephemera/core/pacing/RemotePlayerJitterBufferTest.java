package com.ephemera.core.pacing;

import java.util.Random;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class RemotePlayerJitterBufferTest {
	@Test
	void slashesStrafeAndKnockbackJerkUnderTickBoundaryJitter() {
		// Reproduces 10 Hz player updates (updateInterval=2) + off-cadence 1-tick knockback impulses
		// arriving right on the 50 ms client tick boundary with +/- 4 ms network jitter.
		Random rng = new Random(42L);
		int totalTicks = 400; // 20 seconds of combat strafing + knockback
		double[] trueX = new double[totalTicks];
		double pos = 0.0;
		double vel = 0.28;
		for (int t = 0; t < totalTicks; t++) {
			if (t > 0 && t % 30 == 0) {
				vel = -vel; // 1.5 s strafe reversal
			}
			// Inject knockback burst every 55 ticks
			if (t % 55 == 20) {
				vel += (vel >= 0 ? -0.42 : 0.42);
			} else {
				vel += ((vel >= 0 ? 0.28 : -0.28) - vel) * 0.25;
			}
			pos += vel;
			trueX[t] = pos;
		}

		// Simulate packets sent every 2 ticks + extra needsSync packet on knockback ticks
		long baseNs = 1_000_000_000L;
		RemotePlayerJitterBuffer buf = new RemotePlayerJitterBuffer();
		double vanillaX = trueX[0];
		double vanillaTargetX = trueX[0];
		int vanillaSteps = 0;

		double[] bufPos = new double[totalTicks];
		double[] vanPos = new double[totalTicks];
		double bufX = trueX[0];

		// Pre-generate packet arrival times hovering right around the 50 ms client tick boundary
		long[] pktArrival = new long[totalTicks];
		boolean[] hasPkt = new boolean[totalTicks];
		for (int t = 0; t < totalTicks; t++) {
			boolean knockbackTick = (t % 55 == 20);
			if (t % 2 == 0 || knockbackTick) {
				hasPkt[t] = true;
				long jitterNs = Math.round((rng.nextDouble() * 8.0 - 4.0) * 1_000_000L);
				pktArrival[t] = baseNs + t * 50_000_000L + jitterNs;
			}
		}

		int nextPkt = 0;
		double maxReceived = trueX[0];
		double minReceived = trueX[0];
		for (int t = 0; t < totalTicks; t++) {
			long tickNs = baseNs + t * 50_000_000L;
			// Deliver all packets whose arrival <= tickNs
			while (nextPkt < totalTicks) {
				if (!hasPkt[nextPkt]) {
					nextPkt++;
					continue;
				}
				if (pktArrival[nextPkt] > tickNs) {
					break;
				}
				double px = trueX[nextPkt];
				maxReceived = Math.max(maxReceived, px);
				minReceived = Math.min(minReceived, px);
				buf.push(pktArrival[nextPkt], px, 0.0, 0.0, 0f, 0f, bufX, 0.0, 0.0, 0f, 0f);
				vanillaTargetX = px;
				vanillaSteps = 3;
				nextPkt++;
			}

			if (buf.isActive()) {
				buf.sample(tickNs);
				bufX = buf.sampledX();
				// Must never extrapolate outside received envelope
				assertTrue(bufX >= minReceived - 1e-9 && bufX <= maxReceived + 1e-9,
					"Buffer extrapolated outside received bounds at tick " + t);
			}
			if (vanillaSteps > 0) {
				vanillaX += (vanillaTargetX - vanillaX) / (double) vanillaSteps;
				vanillaSteps--;
			}
			bufPos[t] = bufX;
			vanPos[t] = vanillaX;
		}

		double bufJerk = meanAbsSecondDiff(bufPos, 40, totalTicks - 5);
		double vanJerk = meanAbsSecondDiff(vanPos, 40, totalTicks - 5);
		assertTrue(bufJerk < vanJerk * 0.60,
			String.format("Expected jitter buffer to cut mean jerk by >40%% (buf=%.5f vs vanilla=%.5f)", bufJerk, vanJerk));
		assertTrue(buf.currentDelayNs() <= 165_000_000L, "Delay exceeded 165 ms: " + buf.currentDelayNs());
	}

	@Test
	void snapsOnTeleportAndHandlesSameTickDuplicatesAndWrapAngles() {
		RemotePlayerJitterBuffer buf = new RemotePlayerJitterBuffer();
		long t0 = 10_000_000_000L;
		assertTrue(buf.push(t0, 1.0, 64.0, 0.0, 175.0f, 0.0f, 0.0, 64.0, 0.0, 175.0f, 0.0f));
		// Same-tick update replaces newest entry without glitching
		assertTrue(buf.push(t0 + 2_000_000L, 1.2, 64.0, 0.0, 175.0f, 0.0f, 0.0, 64.0, 0.0, 175.0f, 0.0f));
		// Next packet wraps yaw across +/-180 deg boundary
		assertTrue(buf.push(t0 + 100_000_000L, 2.2, 64.0, 0.0, -175.0f, 10.0f, 1.2, 64.0, 0.0, 175.0f, 0.0f));

		assertTrue(buf.sample(t0 + 50_000_000L + buf.currentDelayNs()));
		assertEquals(1.7, buf.sampledX(), 0.05);
		// Shortest-arc wrap between +175 and -175 passes through +/-180, not 0
		assertTrue(Math.abs(buf.sampledYRot()) > 170.0f, "Expected shortest-arc yaw wrap, got " + buf.sampledYRot());

		// Teleport > 8 blocks resets buffer and returns false so vanilla snaps immediately
		assertFalse(buf.push(t0 + 200_000_000L, 50.0, 64.0, 0.0, 0.0f, 0.0f, 2.2, 64.0, 0.0, 180.0f, 0.0f));
		assertFalse(buf.isActive());
	}

	private static double meanAbsSecondDiff(double[] arr, int from, int to) {
		double sum = 0.0;
		int n = 0;
		for (int i = from + 1; i < to - 1; i++) {
			double d2 = (arr[i + 1] - arr[i]) - (arr[i] - arr[i - 1]);
			sum += Math.abs(d2);
			n++;
		}
		return sum / Math.max(1, n);
	}
}
