package com.ephemera.core.terrain;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class StagingUploadBudgetTest {
	private static final int CAPACITY = 98 * 1024 * 1024;

	@Test
	void pressureStaysBoundedUntilAnActualFailedAppend() {
		for (boolean capped : new boolean[]{true, false}) {
			for (int base : new int[]{1, 3, 6, 12, 24}) {
				int previous = base;
				for (int percent = 0; percent <= 100; percent++) {
					int offset = (int) ((long) CAPACITY * percent / 100);
					int allowed = StagingUploadBudget.limit(base, capped, offset, CAPACITY, false);
					if (percent < 6) assertEquals(base, allowed);
					assertTrue(allowed >= previous && allowed <= (capped ? 48 : 112));
					previous = allowed;
				}
				assertEquals(Integer.MAX_VALUE, StagingUploadBudget.limit(base, capped, 0, CAPACITY, true));
				assertEquals(Integer.MAX_VALUE, StagingUploadBudget.limit(base, capped, CAPACITY, CAPACITY, true));
			}
		}
	}

	@Test
	void largeFlightBurstCanRetireAllHandlesInBoundedPasses() {
		// A captured flight reached 756 queued uploads at 66% occupancy.
		int pending = 756;
		int offset = (int) (CAPACITY * 66L / 100);
		int passes = 0;
		while (pending > 0 && passes < 32) {
			int limit = StagingUploadBudget.limit(1, true, offset, CAPACITY, false);
			assertEquals(32, limit);
			pending -= Math.min(limit, pending);
			passes++;
		}
		assertEquals(0, pending);
		assertEquals(24, passes);
		assertEquals(1, StagingUploadBudget.limit(1, true, 0, CAPACITY, false));
	}

	@Test
	void sustainedFlightDoesNotBuildUpToAnUnboundedFlushOnBusyFrames() {
		// A handle holds its place until the last queued upload finishes.
		// Model a burst of six 100 KiB meshes/frame with no spare draw time.
		int offset = 0, pending = 0, sent = 0;
		for (int frame = 0; frame < 240; frame++) {
			int arrivals = frame < 180 ? 6 : 0;
			pending += arrivals;
			offset += arrivals * 100 * 1024;
			int allowance = StagingUploadBudget.limit(1, true, offset, CAPACITY, false);
			assertTrue(allowance <= 24, "emergency flush at frame " + frame + " with " + pending + " pending");
			int uploaded = Math.min(allowance, pending);
			sent += uploaded;
			pending -= uploaded;
			if (pending == 0) offset = 0;
		}
		assertEquals(180 * 6, sent);
	}
}
