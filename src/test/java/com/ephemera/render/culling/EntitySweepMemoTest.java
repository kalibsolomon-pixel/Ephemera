package com.ephemera.render.culling;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class EntitySweepMemoTest {
	@Test
	void hiddenNeedsTheSameTickTerrainBlockCameraCellAndCoveredEnvelope() {
		EntitySweepMemo memo = new EntitySweepMemo();
		memo.put(10, 20, 30, -1, 2, 3, 4, 5, 6, 7, 8, 9, true);
		assertTrue(memo.matches(10, 20, 30, -1, 2, 3));
		assertFalse(memo.matches(11, 20, 30, -1, 2, 3));
		assertFalse(memo.matches(10, 21, 30, -1, 2, 3));
		assertFalse(memo.matches(10, 20, 31, -1, 2, 3));
		assertFalse(memo.matches(10, 20, 30, 0, 2, 3));
		assertFalse(memo.visible());
		assertTrue(memo.covers(4, 5, 6, 7, 8, 9));
		assertTrue(memo.covers(5, 6, 6, 7, 7, 8));
		assertFalse(memo.covers(3, 5, 6, 7, 8, 9));
		assertFalse(memo.covers(4, 5, 6, 7, 9, 9));
		memo.put(11, 20, 30, -1, 2, 3, 4, 5, 6, 7, 8, 9, false);
		assertTrue(memo.visible());
		assertFalse(memo.covers(4, 5, 6, 7, 8, 9));
	}
}
