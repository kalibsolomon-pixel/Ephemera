package com.ephemera.engine.common;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

final class GizmosTemporaryCollectionPoolTest {
	@Test
	void poolsUpToFourPerThreadAndIsolatesThreads() throws Exception {
		GizmosTemporaryCollectionPool.clearCurrentThreadForTest();
		try {
			assertNull(GizmosTemporaryCollectionPool.poll());
			Object a = new Object(), b = new Object(), c = new Object(), d = new Object(), e = new Object();
			assertTrue(GizmosTemporaryCollectionPool.offer(a));
			assertTrue(GizmosTemporaryCollectionPool.offer(b));
			assertTrue(GizmosTemporaryCollectionPool.offer(c));
			assertTrue(GizmosTemporaryCollectionPool.offer(d));
			assertFalse(GizmosTemporaryCollectionPool.offer(e));
			assertEquals(4, GizmosTemporaryCollectionPool.pooledCountForTest());

			assertSame(d, GizmosTemporaryCollectionPool.poll());
			assertSame(c, GizmosTemporaryCollectionPool.poll());

			Object[] otherPoll = new Object[1];
			Thread t = new Thread(() -> {
				otherPoll[0] = GizmosTemporaryCollectionPool.poll();
				GizmosTemporaryCollectionPool.clearCurrentThreadForTest();
			});
			t.start();
			t.join();
			assertNull(otherPoll[0]);

			assertSame(b, GizmosTemporaryCollectionPool.poll());
			assertSame(a, GizmosTemporaryCollectionPool.poll());
			assertNull(GizmosTemporaryCollectionPool.poll());
		} finally {
			GizmosTemporaryCollectionPool.clearCurrentThreadForTest();
		}
	}
}
