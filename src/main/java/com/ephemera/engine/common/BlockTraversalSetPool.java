package com.ephemera.engine.common;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

/**
 * Re-entrancy-safe, zero-allocation ThreadLocal pool of tiny {@link LongOpenHashSet} instances for
 * {@code BlockGetter.forEachBlockIntersectedBetween} (~84 MB on Server thread in mob/survival ticks).
 *
 * <p>Call nesting is tracked with an {@code int} depth and the depth at which the pooled set was
 * borrowed ({@code ownerDepth}), so arbitrarily deep nesting works: only the frame that actually
 * borrowed the set releases it, and an exception escaping any frame still unwinds every enclosing
 * {@code exitFrame} via the caller's {@code finally}, so {@code inUse} can never leak {@code true}
 * (the previous 64-bit borrow bitmask silently corrupted state once recursion passed 64 levels).
 */
public final class BlockTraversalSetPool {
	private static final int MAX_RETAINED_SIZE = 256;

	private static final class Slot {
		final LongOpenHashSet set = new LongOpenHashSet(16);
		boolean inUse;
		int depth;
		int ownerDepth = -1;
	}

	private static final ThreadLocal<Slot> SLOT = ThreadLocal.withInitial(Slot::new);

	private BlockTraversalSetPool() {}

	public static void enterFrame() {
		SLOT.get().depth++;
	}

	public static LongOpenHashSet borrow() {
		Slot s = SLOT.get();
		if (!s.inUse) {
			s.inUse = true;
			s.ownerDepth = s.depth;
			s.set.clear();
			return s.set;
		}
		return new LongOpenHashSet(16);
	}

	public static void exitFrame() {
		Slot s = SLOT.get();
		if (s.ownerDepth == s.depth) {
			if (s.set.size() > MAX_RETAINED_SIZE) {
				s.set.clear();
				s.set.trim(16);
			} else {
				s.set.clear();
			}
			s.inUse = false;
			s.ownerDepth = -1;
		}
		if (s.depth > 0) {
			s.depth--;
		}
	}
}
