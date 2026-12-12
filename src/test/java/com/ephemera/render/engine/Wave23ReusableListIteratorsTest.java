package com.ephemera.render.engine;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Wave23ReusableListIteratorsTest {
	@BeforeEach
	void bind() {
		ReusableListIterators.bindCurrentThreadForTest();
	}

	@AfterEach
	void cleanup() {
		ReusableListIterators.resetFrame();
	}

	@Test
	void emptyListReturnsSharedEmptyIteratorWithoutUsingPool() {
		Iterator<String> it = ReusableListIterators.acquire(List.of());
		assertSame(Collections.emptyIterator(), it);
		assertEquals(0, ReusableListIterators.activeCountForTest());
	}

	@Test
	void reusesPoolSlotsAcrossSequentialAndNestedIterations() {
		List<String> outer = List.of("a", "b");
		List<String> inner = List.of("1", "2", "3");

		List<String> visited = new ArrayList<>();
		Iterator<String> outerIt = ReusableListIterators.acquire(outer);
		assertEquals(1, ReusableListIterators.activeCountForTest());
		while (outerIt.hasNext()) {
			String o = outerIt.next();
			Iterator<String> innerIt = ReusableListIterators.acquire(inner);
			assertEquals(2, ReusableListIterators.activeCountForTest());
			while (innerIt.hasNext()) {
				visited.add(o + innerIt.next());
			}
			assertEquals(1, ReusableListIterators.activeCountForTest());
		}
		assertEquals(0, ReusableListIterators.activeCountForTest());
		assertEquals(List.of("a1", "a2", "a3", "b1", "b2", "b3"), visited);

		Iterator<String> reused = ReusableListIterators.acquire(outer);
		assertSame(outerIt, reused);
		while (reused.hasNext()) {
			reused.next();
		}
		assertThrows(NoSuchElementException.class, reused::next);
	}

	@Test
	void fallsBackGracefullyBeyondPoolDepthAndForNonRandomAccess() {
		List<Integer> list = List.of(1, 2);
		List<Iterator<Integer>> active = new ArrayList<>();
		for (int i = 0; i < 8; i++) {
			active.add(ReusableListIterators.acquire(list));
		}
		assertEquals(8, ReusableListIterators.activeCountForTest());

		Iterator<Integer> overflow = ReusableListIterators.acquire(list);
		assertEquals(8, ReusableListIterators.activeCountForTest());
		assertFalse(active.contains(overflow));
		assertTrue(overflow.hasNext());
		assertEquals(1, overflow.next());

		ReusableListIterators.resetFrame();
		assertEquals(0, ReusableListIterators.activeCountForTest());

		LinkedList<String> linked = new LinkedList<>(List.of("x", "y"));
		Iterator<String> linkedIt = ReusableListIterators.acquire(linked);
		assertEquals(0, ReusableListIterators.activeCountForTest());
		assertEquals("x", linkedIt.next());
	}

	@Test
	void offThreadFallsBackToStandardIterator() throws InterruptedException {
		List<String> list = List.of("z");
		Iterator<String> renderIt = ReusableListIterators.acquire(list);
		while (renderIt.hasNext()) {
			renderIt.next();
		}
		AtomicReference<Iterator<String>> otherIt = new AtomicReference<>();
		Thread t = new Thread(() -> otherIt.set(ReusableListIterators.acquire(list)));
		t.start();
		t.join();
		assertNotSame(renderIt, otherIt.get());
		assertEquals(0, ReusableListIterators.activeCountForTest());
		assertEquals("z", otherIt.get().next());
	}
}
