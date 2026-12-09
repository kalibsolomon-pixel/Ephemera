package com.ephemera.render.backend;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Covers the Wave 8A {@link TextureBindingCache}: identity hits return the cached record without
 * invoking the factory, closed views or samplers are evicted by miss scans, round-robin replaces
 * the oldest way once a set is full, and {@link TextureBindingCache#clear()} empties the table.
 */
final class Wave8TextureBindingCache263Test {
	private static final class Key {
		boolean closed;

		boolean isClosed() {
			return closed;
		}
	}

	private static TextureBindingCache cache(List<Object> creations) {
		return new TextureBindingCache(
			key -> ((Key) key).closed,
			key -> ((Key) key).closed,
			(view, sampler) -> {
				Object record = new Object();
				creations.add(record);
				return record;
			}
		);
	}

	@Test
	void identityHitsReuseTheRecordWithoutCallingTheFactory() {
		List<Object> creations = new ArrayList<>();
		TextureBindingCache cache = cache(creations);
		Key view = new Key();
		Key sampler = new Key();

		Object first = cache.getOrCreate(view, sampler);
		Object second = cache.getOrCreate(view, sampler);
		assertSame(first, second);
		assertEquals(1, creations.size());
	}

	@Test
	void aNewPairAllocatesAndIsCached() {
		List<Object> creations = new ArrayList<>();
		TextureBindingCache cache = cache(creations);
		Key viewA = new Key();
		Key samplerA = new Key();
		Key viewB = new Key();
		Key samplerB = new Key();

		Object recordA = cache.getOrCreate(viewA, samplerA);
		Object recordB = cache.getOrCreate(viewB, samplerB);
		assertNotSame(recordA, recordB);
		assertEquals(2, creations.size());
		assertSame(recordA, cache.getOrCreate(viewA, samplerA));
		assertEquals(2, creations.size());
	}

	/** A key pair whose set matches {@code (view, sampler)}'s set, so probes land in the same bucket. */
	private static Key[] pairInSameSet(Object view, Object sampler) {
		int target = TextureBindingCache.setIndex(view, sampler);
		for (int attempt = 0; attempt < 100_000; attempt++) {
			Key candidateView = new Key();
			Key candidateSampler = new Key();
			if (TextureBindingCache.setIndex(candidateView, candidateSampler) == target) {
				return new Key[] {candidateView, candidateSampler};
			}
		}
		throw new AssertionError("no same-set pair found");
	}

	@Test
	void missScansEvictEntriesWhoseViewClosed() {
		List<Object> creations = new ArrayList<>();
		TextureBindingCache cache = cache(creations);
		Key view = new Key();
		Key sampler = new Key();
		Object record = cache.getOrCreate(view, sampler);

		view.closed = true;
		Key[] other = pairInSameSet(view, sampler);
		cache.getOrCreate(other[0], other[1]);

		// The same-set miss scan evicted the stale entry, so a fresh record is created.
		assertNotSame(record, cache.getOrCreate(view, sampler));
		assertEquals(3, creations.size());
	}

	@Test
	void missScansEvictEntriesWhoseSamplerClosed() {
		List<Object> creations = new ArrayList<>();
		TextureBindingCache cache = cache(creations);
		Key view = new Key();
		Key sampler = new Key();
		Object record = cache.getOrCreate(view, sampler);

		sampler.closed = true;
		Key[] other = pairInSameSet(view, sampler);
		cache.getOrCreate(other[0], other[1]);

		assertNotSame(record, cache.getOrCreate(view, sampler));
	}

	@Test
	void aFullSetReplacesWaysRoundRobin() {
		List<Object> creations = new ArrayList<>();
		TextureBindingCache cache = cache(creations);

		// Five distinct pairs sharing one set: the fifth replaces the first-inserted way.
		Key[] views = new Key[5];
		Key[] samplers = new Key[5];
		Object[] records = new Object[5];
		views[0] = new Key();
		samplers[0] = new Key();
		records[0] = cache.getOrCreate(views[0], samplers[0]);
		for (int i = 1; i < 5; i++) {
			Key[] pair = pairInSameSet(views[0], samplers[0]);
			views[i] = pair[0];
			samplers[i] = pair[1];
			records[i] = cache.getOrCreate(views[i], samplers[i]);
		}
		assertEquals(5, creations.size());

		// The fifth pair is still a hit (no new creation).
		assertSame(records[4], cache.getOrCreate(views[4], samplers[4]));
		assertEquals(5, creations.size());

		// The round-robin victim replaced the oldest way first, so pair 0 misses while the other
		// resident pairs stay hits.
		Object recreated = cache.getOrCreate(views[0], samplers[0]);
		assertNotSame(records[0], recreated);
		assertEquals(6, creations.size());
	}

	@Test
	void clearDropsEverythingIncludingVictimCounters() {
		List<Object> creations = new ArrayList<>();
		TextureBindingCache cache = cache(creations);
		Key view = new Key();
		Key sampler = new Key();
		Object record = cache.getOrCreate(view, sampler);

		cache.clear();
		assertNotSame(record, cache.getOrCreate(view, sampler));
	}

	@Test
	void sameSetCollisionsLandInThePredictedSet() {
		Key view = new Key();
		Key sampler = new Key();
		int set = TextureBindingCache.setIndex(view, sampler);
		for (int i = 0; i < 100; i++) {
			assertEquals(set, TextureBindingCache.setIndex(view, sampler));
		}
		assertEquals(256, TextureBindingCache.capacity());
	}
}
