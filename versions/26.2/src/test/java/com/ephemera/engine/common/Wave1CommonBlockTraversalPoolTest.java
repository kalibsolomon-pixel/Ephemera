package com.ephemera.engine.common;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link BlockTraversalSetPool} frame bookkeeping: exception paths must release the
 * borrowed set (the mixin wraps every traversal in try/finally), arbitrarily deep nesting must
 * work (the previous 64-bit borrow mask corrupted state past 64 levels), and nested borrows must
 * hand out fresh sets without disturbing the outer owner's release.
 */
class Wave1CommonBlockTraversalPoolTest {
	/** A borrowed set is the same instance until its owning frame releases it. */
	private static boolean isReleased(LongOpenHashSet borrowed) {
		BlockTraversalSetPool.enterFrame();
		try {
			return BlockTraversalSetPool.borrow() == borrowed;
		} finally {
			BlockTraversalSetPool.exitFrame();
		}
	}

	@Test
	void releasedBorrowIsReusedAndCleared() {
		BlockTraversalSetPool.enterFrame();
		LongOpenHashSet set = BlockTraversalSetPool.borrow();
		set.add(1L);
		set.add(2L);
		BlockTraversalSetPool.exitFrame();
		assertTrue(isReleased(set), "set must be reusable after its owning frame exits");
		assertTrue(set.isEmpty(), "released set must be cleared for the next borrower");
	}

	@Test
	void exceptionInOwningFrameReleasesTheSet() {
		BlockTraversalSetPool.enterFrame();
		LongOpenHashSet set = BlockTraversalSetPool.borrow();
		set.add(42L);
		try {
			try {
				throw new IllegalStateException("visitor.visit blew up");
			} finally {
				BlockTraversalSetPool.exitFrame();
			}
		} catch (IllegalStateException expected) {
			// expected
		}
		assertTrue(isReleased(set), "exception unwinding must not leak inUse=true");
		assertTrue(set.isEmpty(), "recovered set must be cleared");
	}

	@Test
	void deepNestingBeyondOldBorrowMaskWidth() {
		int frames = 5000;
		for (int i = 0; i < frames; i++) {
			BlockTraversalSetPool.enterFrame();
		}
		LongOpenHashSet set = BlockTraversalSetPool.borrow();
		set.add(7L);
		for (int i = 0; i < frames; i++) {
			BlockTraversalSetPool.exitFrame();
		}
		assertTrue(isReleased(set), "borrow past 64 nested frames must still release cleanly");
		assertTrue(set.isEmpty());
	}

	@Test
	void nestedBorrowReturnsFreshSetAndOuterFrameKeepsOwnership() {
		BlockTraversalSetPool.enterFrame();
		LongOpenHashSet outer = BlockTraversalSetPool.borrow();
		BlockTraversalSetPool.enterFrame();
		LongOpenHashSet inner = BlockTraversalSetPool.borrow();
		assertNotSame(outer, inner, "nested borrow while in use must allocate a fresh set");
		BlockTraversalSetPool.exitFrame();
		assertNotSame(outer, BlockTraversalSetPool.borrow(), "inner frame must not release the outer set");
		BlockTraversalSetPool.exitFrame();
		assertTrue(isReleased(outer), "outer owner must release at its own depth");
	}

	@Test
	void exceptionInNestedFrameDoesNotDisturbOuterOwner() {
		BlockTraversalSetPool.enterFrame();
		LongOpenHashSet outer = BlockTraversalSetPool.borrow();
		try {
			try {
				BlockTraversalSetPool.enterFrame();
				try {
					throw new IllegalStateException("nested visitor failure");
				} finally {
					BlockTraversalSetPool.exitFrame();
				}
			} finally {
				BlockTraversalSetPool.exitFrame();
			}
		} catch (IllegalStateException expected) {
			// expected
		}
		assertTrue(isReleased(outer), "outer set must survive a nested exception");
		assertTrue(outer.isEmpty());
	}

	@Test
	void balancedEmptyFramesDoNotDriftState() {
		for (int i = 0; i < 100; i++) {
			BlockTraversalSetPool.enterFrame();
			BlockTraversalSetPool.exitFrame();
		}
		BlockTraversalSetPool.enterFrame();
		LongOpenHashSet set = BlockTraversalSetPool.borrow();
		BlockTraversalSetPool.exitFrame();
		assertTrue(isReleased(set), "empty enter/exit pairs must leave the pool usable");
	}

	@Test
	void oversizedReleasedSetIsCleared() {
		BlockTraversalSetPool.enterFrame();
		LongOpenHashSet set = BlockTraversalSetPool.borrow();
		for (long v = 0; v < 1024; v++) {
			set.add(v);
		}
		assertEquals(1024, set.size());
		BlockTraversalSetPool.exitFrame();
		assertTrue(isReleased(set));
		assertTrue(set.isEmpty(), "oversized set must not retain entries across traversals");
	}
}
