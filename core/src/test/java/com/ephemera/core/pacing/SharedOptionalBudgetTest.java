package com.ephemera.core.pacing;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SharedOptionalBudgetTest {
	private static FrameBudgetPacer warmed(long work) {
		var frame = new FrameBudgetPacer();
		for (long i = 1; i <= 10; i++) {
			frame.beginFrameWork(i * 10_000_000L);
			frame.endFrameWork(i * 10_000_000L + work);
		}
		frame.beginFrameWork(110_000_000L);
		return frame;
	}

	@Test void packetTaskLightAndUploadsShareOneAllowance() {
		var frame = warmed(1_000_000);
		frame.beginOptionalWork(0, true);
		assertEquals(400_000, frame.remainingOptionalNs());
		frame.chargeOptional(60_000);
		frame.chargeOptional(30_000);
		frame.chargeOptional(10_000);
		frame.recordStreamingWork(120_000);
		assertEquals(180_000, frame.remainingOptionalNs());
		frame.recordStreamingWork(190_000);
		assertEquals(0, frame.remainingOptionalNs());
		frame.beginFrameWork(120_000_000L);
		frame.beginOptionalWork(1, true);
		assertEquals(250_000, frame.remainingOptionalNs());
	}

	@Test void floorsRecoveryAndEligibility() {
		var frame = warmed(100_000);
		frame.beginOptionalWork(1, true);
		assertEquals(100_000, frame.remainingOptionalNs());
		frame.beginOptionalWork(0, true);
		assertEquals(150_000, frame.remainingOptionalNs());
		frame.beginOptionalWork(2, true);
		assertFalse(frame.sharingOptionalWork());
		frame.beginOptionalWork(0, false);
		assertFalse(frame.sharingOptionalWork());
		var slow = warmed(5_000_000);
		slow.beginOptionalWork(1, true);
		assertEquals(Long.MAX_VALUE, slow.remainingOptionalNs());
	}
}
