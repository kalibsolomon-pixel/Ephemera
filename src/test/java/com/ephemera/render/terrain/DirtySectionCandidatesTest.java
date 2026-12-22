package com.ephemera.render.terrain;

import com.ephemera.core.terrain.RotatingGridMath.WindowState;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class DirtySectionCandidatesTest {
	private final WindowState window = new WindowState(-20, -20, 21, 21);
	private final Object[] visible = {new Object(), new Object(), new Object()};
	private final DirtySectionCandidates<Object> cache =
		new DirtySectionCandidates<>(item -> item == visible[2] ? 65 : item == visible[0] ? 63 : 1);
	private final ObjectArrayList<Object> out = new ObjectArrayList<>();

	private void save() {
		out.add(visible[2]);
		out.add(visible[0]);
		cache.save(visible, 3, window, 10, 42, out);
		out.clear();
	}

	@Test
	void clearsPruneThePreviousSubsetInOrderAndNeverMutateLiveIteration() {
		save();
		assertTrue(cache.restore(visible, 3, window, 10, 42, out));
		long[] bits = {Long.MIN_VALUE, 0};
		cache.cleared(bits);
		assertEquals(2, out.size());
		out.clear();
		assertTrue(cache.restore(visible, 3, window, 10, 42, out));
		assertEquals(1, out.size());
		assertSame(visible[0], out.get(0));
		out.clear();
		bits[0] = 0;
		cache.cleared(bits);
		assertTrue(cache.restore(visible, 3, window, 10, 42, out));
		assertTrue(out.isEmpty());
		assertFalse(cache.restore(visible, 3, window, 10, 43, out));
	}

	@Test
	void invalidationDiscardsPendingClearsBeforeSlotsCanBeReused() {
		save();
		cache.cleared(new long[2]);
		assertFalse(cache.restore(visible, 3, window, 11, 42, out));
		save();
		assertTrue(cache.restore(visible, 3, window, 10, 42, out));
		assertEquals(2, out.size());
	}

	@Test
	void scratchCanBeClearedAndReusedWithoutChangingOrder() {
		save();
		for (int i = 0; i < 3; i++) {
			assertTrue(cache.restore(visible, 3, window, 10, 42, out));
			assertEquals(2, out.size());
			assertSame(visible[2], out.get(0));
			assertSame(visible[0], out.get(1));
			out.clear();
		}
		cache.invalidate();
		assertFalse(cache.restore(visible, 3, window, 10, 42, out));
	}

	@Test
	void invalidatesOnRefillEvenIfTheArrayAndSizeAreUnchanged() {
		save();
		assertFalse(cache.restore(visible, 3, window, 11, 42, out));
		save();
		assertFalse(cache.restore(visible.clone(), 3, window, 10, 42, out));
		save();
		assertFalse(cache.restore(visible, 2, window, 10, 42, out));
		save();
		assertFalse(cache.restore(visible, 3, new WindowState(21, -20, 21, 21), 10, 42, out));
		save();
		assertFalse(cache.restore(visible, 3, window, 10, 43, out));
		assertTrue(out.isEmpty());
	}

	@Test
	void missingVisibilityHookAndEmptyResultsCannotAuthorizeReuse() {
		out.add(visible[1]);
		cache.save(visible, 3, window, 0, 42, out);
		out.clear();
		assertFalse(cache.restore(visible, 3, window, 0, 42, out));
		save();
		cache.save(visible, 3, window, 10, 42, out);
		assertFalse(cache.restore(visible, 3, window, 10, 42, out));
	}
}
