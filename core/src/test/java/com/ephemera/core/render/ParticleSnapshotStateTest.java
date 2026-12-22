package com.ephemera.core.render;

import com.ephemera.core.render.ParticleSnapshotState.Mode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ParticleSnapshotStateTest {
	private static final long MS = 1_000_000L;

	@Test
	void tickFrameKeepsTheCpuPathThenBuildsThenReuses() {
		ParticleSnapshotState state = new ParticleSnapshotState();
		assertEquals(Mode.CPU, state.begin(1L, 1L, 0L, true), "first frame after a tick");
		assertEquals(Mode.BUILD, state.begin(1L, 1L, 2 * MS, true), "first non-tick frame");
		state.built(1L, 1L, 2 * MS);
		for (int frame = 0; frame < 100; frame++) {
			assertEquals(Mode.REUSE, state.begin(1L, 1L, (3 + frame) * MS, true));
		}
		assertEquals(Mode.CPU, state.begin(2L, 1L, 50 * MS, true), "next tick runs on the CPU again");
		assertFalse(state.valid());
		assertEquals(Mode.BUILD, state.begin(2L, 1L, 51 * MS, true));
	}

	@Test
	void aSpreadTickBuildsAtOnce() {
		ParticleSnapshotState state = new ParticleSnapshotState();
		assertEquals(Mode.BUILD, state.begin(1L, 1L, 0L, true, true));
		state.built(1L, 1L, 0L);
		assertEquals(Mode.REUSE, state.begin(1L, 1L, MS, true, true));
		assertEquals(Mode.CPU, state.begin(2L, 1L, 2 * MS, true, false), "the next tick kept its particles");
	}

	@Test
	void lightOrWorldInvalidationRebuildsWithinTheSameTick() {
		ParticleSnapshotState state = new ParticleSnapshotState();
		state.begin(4L, 7L, 0L, true);
		state.begin(4L, 7L, MS, true);
		state.built(4L, 7L, MS);
		assertEquals(Mode.REUSE, state.begin(4L, 7L, 2 * MS, true));
		assertEquals(Mode.BUILD, state.begin(4L, 8L, 3 * MS, true), "light generation changed");
		state.built(4L, 8L, 3 * MS);
		state.invalidate();
		assertEquals(Mode.BUILD, state.begin(4L, 8L, 4 * MS, true), "group mutation or failed build");
	}

	@Test
	void pausedGameReusesTheSnapshotButRefreshesItEverySecond() {
		ParticleSnapshotState state = new ParticleSnapshotState();
		state.begin(9L, 1L, 0L, true);
		state.begin(9L, 1L, MS, true);
		state.built(9L, 1L, MS);
		// Repeated frames with the same revision and partial tick.
		for (int frame = 0; frame < 500; frame++) {
			assertEquals(Mode.REUSE, state.begin(9L, 1L, MS + frame * MS, true));
		}
		assertEquals(Mode.BUILD, state.begin(9L, 1L, MS + ParticleSnapshotState.MAX_AGE_NS, true));
	}

	@Test
	void disablingDropsTheSnapshot() {
		ParticleSnapshotState state = new ParticleSnapshotState();
		state.begin(3L, 1L, 0L, true);
		state.begin(3L, 1L, MS, true);
		state.built(3L, 1L, MS);
		assertTrue(state.valid());
		assertEquals(Mode.CPU, state.begin(3L, 1L, 2 * MS, false));
		assertFalse(state.valid());
		assertEquals(Mode.BUILD, state.begin(3L, 1L, 3 * MS, true), "re-enabled mid-tick: build, never reuse stale data");
	}
}
