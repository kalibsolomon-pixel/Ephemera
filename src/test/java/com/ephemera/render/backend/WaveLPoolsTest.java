package com.ephemera.render.backend;

import static org.junit.jupiter.api.Assertions.*;

import it.unimi.dsi.fastutil.ints.Int2ObjectAVLTreeMap;
import it.unimi.dsi.fastutil.objects.ObjectCollection;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import it.unimi.dsi.fastutil.objects.ReferenceArrayList;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.LinkedList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

final class WaveLPoolsTest {
	@Test
	void uploadBurstsKeepABoundedReserveThatCanShrinkDuringNormalPlay() {
		assertEquals(16, TransientRetireSupport.warmBlockLimit(512 * 1024));
		assertEquals(16, TransientRetireSupport.warmBlockLimit(64 * 1024));
		assertEquals(8, TransientRetireSupport.warmBlockLimit(1024 * 1024));
		assertEquals(2, TransientRetireSupport.warmBlockLimit(8 * 1024 * 1024));
		assertFalse(TransientRetireSupport.hasIdleBlocks(2, true));
		assertTrue(TransientRetireSupport.hasIdleBlocks(3, true));
		assertTrue(TransientRetireSupport.hasIdleBlocks(1, false));
		assertFalse(TransientRetireSupport.hasIdleBlocks(0, false));
	}

	@Test
	void singleByteBufferListSupportsRepeatedIterationAndClearsRef() {
		SingleByteBufferList list = new SingleByteBufferList();
		ByteBuffer buf = ByteBuffer.allocate(16);
		list.setRef(buf);

		assertEquals(1, list.size());
		assertSame(buf, list.get(0));
		assertThrows(IndexOutOfBoundsException.class, () -> list.get(1));

		// VulkanTransientMemory.upload iterates the list twice (size sum + copy).
		for (int pass = 0; pass < 2; pass++) {
			var it = list.iterator();
			assertTrue(it.hasNext());
			assertSame(buf, it.next());
			assertFalse(it.hasNext());
			assertThrows(NoSuchElementException.class, it::next);
		}

		list.clearRef();
		assertNull(list.get(0));
	}

	@Test
	void singletonObjectCollectionHandlesEmptySingleNestedAndMultiOrderMaps() {
		Int2ObjectAVLTreeMap<String> map = new Int2ObjectAVLTreeMap<>();
		assertTrue(SingletonObjectCollection.valuesForTest(map).isEmpty());

		map.put(0, "order0");
		ObjectCollection<String> c1 = SingletonObjectCollection.valuesForTest(map);
		map.put(0, "order0-b");
		ObjectCollection<String> c2 = SingletonObjectCollection.valuesForTest(map);
		assertNotSame(c1, c2);

		ObjectIterator<String> it1 = c1.iterator();
		assertTrue(it1.hasNext());
		assertEquals("order0", it1.next());
		assertFalse(it1.hasNext());
		assertThrows(NoSuchElementException.class, it1::next);

		ObjectIterator<String> it2 = c2.iterator();
		assertTrue(it2.hasNext());
		assertEquals("order0-b", it2.next());
		assertFalse(it2.hasNext());

		map.put(1, "order1");
		ObjectCollection<String> multi = SingletonObjectCollection.valuesForTest(map);
		assertEquals(2, multi.size());
		assertEquals(List.of("order0-b", "order1"), new ArrayList<>(multi));
	}

	@Test
	void transientRetireTaskArmsClearsFiresOnceAndRecycles() {
		@SuppressWarnings("unchecked")
		TransientRetireSupport.RetireTask<String>[] pool = new TransientRetireSupport.RetireTask[2];
		int[] count = new int[1];
		AtomicInteger calls = new AtomicInteger();
		List<String> retiredUsed = new ArrayList<>();
		List<String> retiredSpecial = new ArrayList<>();

		TransientRetireSupport.RetireTask<String> task = new TransientRetireSupport.RetireTask<>(
			(u, s) -> {
				calls.incrementAndGet();
				retiredUsed.addAll(u);
				retiredSpecial.addAll(s);
			},
			pool,
			count
		);

		ReferenceArrayList<String> srcUsed = new ReferenceArrayList<>(List.of("b1", "b2"));
		ReferenceArrayList<String> srcSpecial = new ReferenceArrayList<>(List.of("s1"));
		task.armFrom(srcUsed, srcSpecial);

		assertTrue(srcUsed.isEmpty());
		assertTrue(srcSpecial.isEmpty());
		assertEquals(0, count[0]);

		task.run();
		assertEquals(1, calls.get());
		assertEquals(List.of("b1", "b2"), retiredUsed);
		assertEquals(List.of("s1"), retiredSpecial);
		assertTrue(task.used.isEmpty());
		assertTrue(task.special.isEmpty());
		assertEquals(1, count[0]);
		assertSame(task, pool[0]);

		// Idempotent against accidental double-run.
		task.run();
		assertEquals(1, calls.get());
		assertEquals(1, count[0]);
	}

	@Test
	void frameGraphPoolBorrowsClearsBoundsAndGuardsThreads() throws Exception {
		FrameGraphPool.bindRenderThreadForTest(Thread.currentThread());
		FrameGraphPool.resetForTest();
		try {
			BitSet bs = FrameGraphPool.borrowBitSet();
			bs.set(3);
			bs.set(17);
			FrameGraphPool.recycleBitSet(bs);
			assertEquals(1, FrameGraphPool.pooledBitSetCount());
			BitSet reusedBs = FrameGraphPool.borrowBitSet();
			assertSame(bs, reusedBs);
			assertTrue(reusedBs.isEmpty());

			// Oversized BitSet (>1024 bits) is cleared and dropped instead of pinned.
			BitSet huge = new BitSet(2048);
			huge.set(2000);
			FrameGraphPool.recycleBitSet(huge);
			assertTrue(huge.isEmpty());
			assertEquals(0, FrameGraphPool.pooledBitSetCount());

			ArrayList<String> list = FrameGraphPool.borrowList();
			list.add("pass0");
			FrameGraphPool.recycleList(list);
			assertEquals(1, FrameGraphPool.pooledListCount());
			ArrayList<String> reusedList = FrameGraphPool.borrowList();
			assertSame(list, reusedList);
			assertTrue(reusedList.isEmpty());

			// Subclasses and non-ArrayLists are ignored.
			FrameGraphPool.recycleList(new LinkedList<>(List.of("x")));
			assertEquals(0, FrameGraphPool.pooledListCount());

			// Off-thread calls never mutate the render-thread pool.
			FrameGraphPool.recycleList(list);
			Thread other = new Thread(() -> {
				assertNotSame(list, FrameGraphPool.borrowList());
				FrameGraphPool.recycleBitSet(new BitSet());
			});
			other.start();
			other.join();
			assertEquals(1, FrameGraphPool.pooledListCount());
			assertEquals(0, FrameGraphPool.pooledBitSetCount());
		} finally {
			FrameGraphPool.resetForTest();
			FrameGraphPool.bindRenderThreadForTest(null);
		}
	}
}
