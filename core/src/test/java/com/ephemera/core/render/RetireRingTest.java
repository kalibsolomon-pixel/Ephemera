package com.ephemera.core.render;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class RetireRingTest {
	@Test
	void retiresOnlyAfterTheDeepestWaitHasPassed() {
		RetireRing ring = new RetireRing();
		List<Long> retired = new ArrayList<>();
		for (long submit = 0; submit < 20; submit++) {
			long finished = submit;
			long completed = SubmitDepth.retireIndex(submit + 1, SubmitDepth.MAX);
			ring.push(() -> retired.add(finished));
			for (long done : retired) {
				assertTrue(done <= completed, "submit " + done + " retired while only " + completed + " had completed");
			}
		}
		assertEquals(20 - SubmitDepth.MAX, retired.size());
	}

	@Test
	void drainRunsTheRestOnceInOrder() {
		RetireRing ring = new RetireRing();
		List<Integer> retired = new ArrayList<>();
		for (int i = 0; i < 4; i++) {
			int id = i;
			ring.push(() -> retired.add(id));
		}
		ring.drain();
		ring.drain();
		assertEquals(List.of(0, 1, 2, 3), retired);
	}
}
