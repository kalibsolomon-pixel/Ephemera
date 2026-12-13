package com.ephemera.render.pacing;

import com.ephemera.core.pacing.SubMsTimerMath.VsyncDeltaQuantizer;
import com.ephemera.core.platform.RawMouseResampler;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class VsyncMouseTimingTest {
	@Test
	void lockedVsyncKeepsSteadyTurnsAlignedWithTheWorld() throws ReflectiveOperationException {
		var runtime = EphemeraPacerRuntime.class;
		var active = runtime.getDeclaredField("vsyncQuantizeActive");
		var clock = runtime.getDeclaredField("VSYNC_QUANTIZER");
		var refresh = runtime.getDeclaredField("lastRefreshHz");
		active.setAccessible(true);
		clock.setAccessible(true);
		refresh.setAccessible(true);
		boolean wasActive = active.getBoolean(null);
		int oldRate = refresh.getInt(null);
		var q = (VsyncDeltaQuantizer) clock.get(null);
		try {
			active.setBoolean(null, true);
			refresh.setInt(null, 240);
			for (int hz : new int[]{1000, 2000, 4000, 8000}) {
				q.reset();
				EphemeraPacerRuntime.clearVisualClock();
				var mouse = new RawMouseResampler();
				long packetPeriod = 1_000_000_000L / hz;
				long base = 1_000_000_000L, packet = base + packetPeriod, previous = base;
				double travel = 0;
				int sent = 0;
				for (int i = 1; i <= 240; i++) {
					long present = base + Math.round(i * 1e9 / 240);
					q.observePresent(present, 240);
					long wall = present + (i % 12 == 0 ? 150_000 : 0);
					double elapsed = EphemeraPacerRuntime.quantizeGameElapsedMs((wall - previous) * 1e-6);
					EphemeraPacerRuntime.advanceVisualClock(wall, elapsed, true);
					previous = wall;
					long now = wall + (i % 12 == 0 ? 200_000 : 0);
					while (packet <= now) {
						mouse.add(1, -2, 1, packet);
						packet += packetPeriod;
						sent++;
					}
					long deadline = EphemeraPacerRuntime.mouseFrameDeadlineNs();
					if (!q.isFixedRefreshLocked()) assertEquals(0, deadline);
					mouse.sample(now, deadline);
					travel += mouse.dx();
					assertTrue(travel <= sent + 1e-8);
					if (i > 30) assertEquals(elapsed * 1e6, mouse.dx() * packetPeriod, 40_000,
						hz + " Hz, frame " + i);
				}
				mouse.sample(packet + 1_000_000);
				assertEquals(sent, travel + mouse.dx(), 1e-8);
				EphemeraPacerRuntime.clearVisualClock();
				assertEquals(0, EphemeraPacerRuntime.mouseFrameDeadlineNs());
				EphemeraPacerRuntime.advanceVisualClock(previous + 1, 1, true);
				assertEquals(0, EphemeraPacerRuntime.mouseFrameDeadlineNs());
				EphemeraPacerRuntime.advanceVisualClock(previous + 2, 1, true);
				assertNotEquals(0, EphemeraPacerRuntime.mouseFrameDeadlineNs());
				EphemeraPacerRuntime.advanceVisualClock(previous + 3, 1, false);
				assertEquals(0, EphemeraPacerRuntime.mouseFrameDeadlineNs());
			}
		} finally {
			active.setBoolean(null, wasActive);
			refresh.setInt(null, oldRate);
			q.reset();
			EphemeraPacerRuntime.clearVisualClock();
		}
	}
}
