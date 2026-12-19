package com.ephemera.core.terrain;

import java.util.HashSet;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class UploadPriorityTest {
	private static final long NOW = 1_000_000_000L;

	@Test
	void frontAndTravelDirectionWinAtEqualDistance() {
		var p = new UploadPriority();
		p.begin(1, NOW, 0, 0, 0, 1, 0, 0, 0, 0, 3);
		assertTrue(p.score(1, 32, 0, 0, NOW) < p.score(2, -32, 0, 0, NOW));
		assertTrue(p.score(3, 0, 0, 32, NOW) < p.score(4, 0, 0, -32, NOW));
		assertTrue(p.score(5, 8, 0, 0, NOW) < p.score(6, 96, 0, 0, NOW));
	}

	@Test
	void recentEditWinsUntilOlderWorkMustRun() {
		var p = new UploadPriority();
		p.edited(77, NOW);
		p.begin(1, NOW, 0, 0, 0, 1, 0, 0, 0, 0, 0);
		double edit = p.score(77, 96, 0, 0, NOW);
		assertTrue(edit < p.score(0, 8, 0, 0, NOW));
		assertTrue(p.score(9, 512, 0, 0, NOW - 100_000_000) < edit);
		assertTrue(p.unknownScore(NOW - 100_000_000) < edit);
		p.finish();
		long later = NOW + 300_000_000L;
		p.begin(1, later, 0, 0, 0, 1, 0, 0, 0, 0, 0);
		assertTrue(p.score(77, 96, 0, 0, later) > p.score(0, 8, 0, 0, later));
	}

	@Test
	void fastMovementCannotPushTheUploadFocusMoreThanTwoSectionsAway() {
		var p = new UploadPriority();
		p.begin(1, NOW, 0, 0, 0, 0, 0, 1, 300, 0, 400);
		// A 3:4 velocity projects to (19.2, 0, 25.6) even after a large correction.
		assertEquals(0.0, p.score(1, 19.2, 0, 25.6, NOW), 1e-9);
		assertTrue(p.score(2, 0, 0, 0, NOW) < p.score(3, 300, 0, 400, NOW));
	}

	@Test
	void continuousEditsCannotStarveAnOlderUploadEvenWithoutCoordinates() {
		var p = new UploadPriority();
		for (int ms = 0; ms <= 100; ms += 5) {
			long now = NOW + ms * 1_000_000L;
			p.edited(7, now);
			p.begin(1, now, 0, 0, 0, 1, 0, 0, 0, 0, 0);
			assertNull(p.offer("waiting", p.unknownScore(NOW)));
			assertEquals(ms < 100 ? "waiting" : "edit", p.offer("edit", p.score(7, 8, 0, 0, now)));
			p.finish();
		}
	}

	@Test
	void clearingTheWorldForgetsEditsAtMatchingCoordinates() {
		var p = new UploadPriority();
		p.edited(7, NOW);
		p.clearEdits();
		p.begin(1, NOW, 0, 0, 0, 1, 0, 0, 0, 0, 0);
		assertTrue(p.score(7, 128, 0, 0, NOW) > p.score(8, 8, 0, 0, NOW));
	}

	@Test
	void exactlyTheOverflowIsReturnedAcrossRepeatedUnorderedBatches() {
		var p = new UploadPriority();
		var random = new Random(912);
		for (int limit : new int[]{1, 6, 24, 64, 3}) {
			p.begin(limit, NOW, 0, 0, 0, 1, 0, 0, 0, 0, 0);
			var shuffled = IntStream.range(0, 128).boxed().collect(Collectors.toCollection(java.util.ArrayList::new));
			java.util.Collections.shuffle(shuffled, random);
			Set<Object> rejected = new HashSet<>();
			for (int key : shuffled) {
				Object overflow = p.offer(key, key);
				if (overflow != null) assertTrue(rejected.add(overflow));
			}
			assertEquals(IntStream.range(limit, 128).boxed().collect(Collectors.toSet()), rejected);
			p.finish();
		}
	}
}
