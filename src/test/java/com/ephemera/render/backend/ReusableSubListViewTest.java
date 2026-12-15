package com.ephemera.render.backend;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import org.junit.jupiter.api.Test;

final class ReusableSubListViewTest {
	@Test
	void slicesRandomAccessListsReusesIteratorAndIsolatesFourSlots() throws Exception {
		ReusableSubListView.bindRenderThreadForTest(Thread.currentThread());
		ReusableSubListView.resetForTest();
		try {
			List<String> backing = new ArrayList<>(List.of("a", "b", "c", "d", "e", "f"));
			List<String> v0 = ReusableSubListView.view(backing, 1, 4);
			assertEquals(List.of("b", "c", "d"), v0);
			assertEquals(3, v0.size());
			assertFalse(v0.isEmpty());
			assertEquals("c", v0.get(1));
			assertThrows(IndexOutOfBoundsException.class, () -> v0.get(3));

			// Embedded iterator is reused once previous traversal completes, while nested iteration gets a fresh one.
			Iterator<String> it1 = v0.iterator();
			assertEquals("b", it1.next());
			Iterator<String> nested = v0.iterator();
			assertNotSame(it1, nested);
			assertEquals("b", nested.next());
			assertEquals("c", it1.next());
			assertEquals("d", it1.next());
			assertFalse(it1.hasNext());
			Iterator<String> it2 = v0.iterator();
			assertSame(it1, it2);
			assertEquals(List.of("b", "c", "d"), new ArrayList<>(v0));

			// 4-slot ring keeps up to 4 concurrent slices distinct before wrapping.
			List<String> v1 = ReusableSubListView.view(backing, 0, 2);
			List<String> v2 = ReusableSubListView.view(backing, 2, 5);
			List<String> v3 = ReusableSubListView.view(backing, 4, 6);
			assertEquals(List.of("b", "c", "d"), v0);
			assertEquals(List.of("a", "b"), v1);
			assertEquals(List.of("c", "d", "e"), v2);
			assertEquals(List.of("e", "f"), v3);

			// Non-RandomAccess falls back to standard subList.
			List<String> linked = new LinkedList<>(backing);
			List<String> linkedSlice = ReusableSubListView.view(linked, 1, 3);
			assertFalse(linkedSlice instanceof ReusableSubListView<?>);
			assertEquals(List.of("b", "c"), linkedSlice);

			// Off-thread falls back to standard subList.
			List<String>[] off = new List[1];
			Thread t = new Thread(() -> off[0] = ReusableSubListView.view(backing, 1, 3));
			t.start();
			t.join();
			assertFalse(off[0] instanceof ReusableSubListView<?>);
			assertEquals(List.of("b", "c"), off[0]);

			ReusableSubListView.clearRing();
			assertTrue(v0.isEmpty());
		} finally {
			ReusableSubListView.resetForTest();
			ReusableSubListView.bindRenderThreadForTest(null);
		}
	}
}
