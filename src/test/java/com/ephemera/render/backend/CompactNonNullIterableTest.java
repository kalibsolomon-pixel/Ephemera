package com.ephemera.render.backend;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CompactNonNullIterableTest {

	@Test
	void compactsNonNullEntriesAndReusesIteratorSequentially() {
		CompactNonNullIterable<String> iterable = new CompactNonNullIterable<>();
		iterable.rebuild(new String[] {null, "a", null, "b", "c", null});

		Iterator<String> first = iterable.iterator();
		List<String> seen1 = new ArrayList<>();
		first.forEachRemaining(seen1::add);
		assertEquals(List.of("a", "b", "c"), seen1);

		Iterator<String> second = iterable.iterator();
		assertSame(first, second, "Sequential owner-thread iteration must reuse iterator");
		List<String> seen2 = new ArrayList<>();
		second.forEachRemaining(seen2::add);
		assertEquals(List.of("a", "b", "c"), seen2);
		assertThrows(NoSuchElementException.class, second::next);
	}

	@Test
	void nestedIterationAndRebuildRemainIsolated() {
		CompactNonNullIterable<String> iterable = new CompactNonNullIterable<>();
		iterable.rebuild(new String[] {"x", null, "y"});

		Iterator<String> outer = iterable.iterator();
		assertEquals("x", outer.next());

		// Nested traversal falls back to a fresh iterator without disturbing outer.
		Iterator<String> inner = iterable.iterator();
		assertNotSame(outer, inner);
		List<String> innerSeen = new ArrayList<>();
		inner.forEachRemaining(innerSeen::add);
		assertEquals(List.of("x", "y"), innerSeen);

		// Rebuilding installs a new snapshot; outer finishes cleanly over old snapshot.
		iterable.rebuild(new String[] {"z"});
		assertEquals("y", outer.next());
		assertFalse(outer.hasNext());

		// Next owner-thread iteration reuses the pooled iterator over the new snapshot.
		Iterator<String> after = iterable.iterator();
		assertSame(outer, after);
		List<String> seenAfter = new ArrayList<>();
		after.forEachRemaining(seenAfter::add);
		assertEquals(List.of("z"), seenAfter);
	}

	@Test
	void offThreadIterationUsesFreshIterator() throws InterruptedException {
		CompactNonNullIterable<String> iterable = new CompactNonNullIterable<>();
		iterable.rebuild(new String[] {"a", "b"});
		Iterator<String> ownerIter = iterable.iterator();
		ownerIter.forEachRemaining(s -> {});

		AtomicReference<Iterator<String>> otherIter = new AtomicReference<>();
		AtomicReference<List<String>> otherSeen = new AtomicReference<>();
		Thread t = new Thread(() -> {
			Iterator<String> it = iterable.iterator();
			otherIter.set(it);
			List<String> list = new ArrayList<>();
			it.forEachRemaining(list::add);
			otherSeen.set(list);
		});
		t.start();
		t.join(5000);

		assertNotSame(ownerIter, otherIter.get());
		assertEquals(List.of("a", "b"), otherSeen.get());
	}
}
