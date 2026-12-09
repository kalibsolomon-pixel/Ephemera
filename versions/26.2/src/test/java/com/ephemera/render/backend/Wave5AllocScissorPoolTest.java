package com.ephemera.render.backend;

import com.mojang.blaze3d.systems.ScissorState;
import org.junit.jupiter.api.Test;

import java.util.IdentityHashMap;
import java.util.Set;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Covers the Wave 5B {@link GlRenderPassPool} {@code ScissorState} pool: released states are
 * disabled and reused by identity, and a recycled state takes every field from
 * {@code setFrom(defaultScissorState)} exactly as the {@code GlRenderPass} constructor applies it.
 */
final class Wave5AllocScissorPoolTest {
	@Test
	void releasedStateIsDisabledAndReused() {
		ScissorState state = GlRenderPassPool.acquireScissorState();
		state.enable(1, 2, 3, 4);
		GlRenderPassPool.releaseScissorState(state);
		assertFalse(state.enabled());

		ScissorState again = GlRenderPassPool.acquireScissorState();
		assertSame(state, again);

		ScissorState defaults = new ScissorState();
		defaults.enable(10, 20, 30, 40);
		again.setFrom(defaults);
		assertTrue(again.enabled());
		assertEquals(10, again.x());
		assertEquals(20, again.y());
		assertEquals(30, again.width());
		assertEquals(40, again.height());
		GlRenderPassPool.releaseScissorState(again);
	}

	@Test
	void poolNeverHandsOutTheSameStateTwiceAndIsBounded() {
		Set<ScissorState> live = Collections.newSetFromMap(new IdentityHashMap<>());
		ScissorState[] acquired = new ScissorState[8];
		for (int i = 0; i < acquired.length; i++) {
			acquired[i] = GlRenderPassPool.acquireScissorState();
			assertTrue(live.add(acquired[i]), "a pooled ScissorState must not back two live passes");
		}
		for (ScissorState state : acquired) {
			GlRenderPassPool.releaseScissorState(state);
		}
		Set<ScissorState> reused = Collections.newSetFromMap(new IdentityHashMap<>());
		for (int i = 0; i < acquired.length; i++) {
			ScissorState state = GlRenderPassPool.acquireScissorState();
			assertTrue(reused.add(state));
		}
		long recycled = reused.stream().filter(live::contains).count();
		assertTrue(recycled <= 4, "the pool retains at most MAX_POOL states, got " + recycled);
		for (ScissorState state : reused) {
			GlRenderPassPool.releaseScissorState(state);
		}
		GlRenderPassPool.releaseScissorState(null);
	}
}
