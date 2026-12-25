package com.ephemera.engine.chunk;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ChunkLoadingTest {
	@Test
	void theLimitFollowsTheProcessorButNeverGoesBelowVanilla() {
		assertEquals(4, ChunkLoadParallelism.limit(4, 1000, 2));
		assertEquals(4, ChunkLoadParallelism.limit(4, 1000, 4));
		assertEquals(12, ChunkLoadParallelism.limit(4, 1000, 12));
		assertEquals(32, ChunkLoadParallelism.limit(4, 1000, 128));
	}

	@Test
	void aSmallHeapHoldsFewerUnfinishedChunks() {
		assertEquals(16, ChunkLoadParallelism.processors(28, 2048L << 20));
		assertEquals(28, ChunkLoadParallelism.processors(28, 4096L << 20));
	}

	@Test
	void crossingAChunkBorderKeepsTheVanillaLimit() {
		assertEquals(4, ChunkLoadParallelism.limit(4, 2 * 20 + 1, 28));
		assertEquals(4, ChunkLoadParallelism.limit(4, 2 * 32 + 1, 28));
		assertEquals(16, ChunkLoadParallelism.limit(4, 256, 28));
	}

	@Test
	void onlyAChunkThatReadingDidNotChangeCountsAsSaved() {
		Object[] none = {null, null};
		assertTrue(ChunkResave.upToDate(false, true, true, true, true, true, none));
		assertFalse(ChunkResave.upToDate(true, true, true, true, true, true, none));
		assertFalse(ChunkResave.upToDate(false, false, true, true, true, true, none));
		assertFalse(ChunkResave.upToDate(false, true, false, true, true, true, none));
		assertFalse(ChunkResave.upToDate(false, true, true, false, true, true, none));
		assertFalse(ChunkResave.upToDate(false, true, true, true, false, true, none));
		assertFalse(ChunkResave.upToDate(false, true, true, true, true, false, none));
		assertFalse(ChunkResave.upToDate(false, true, true, true, true, true, new Object[] {null, "water"}));
	}

	@Test
	void disablingAnyChunkResaveCompanionBlocksSkippingSaves() {
		assertTrue(ChunkResave.companionsApplied(name -> true));
		boolean sawInhabited = false;
		for (String missing : ChunkResave.REQUIRED_MIXINS) {
			if ("ChunkInhabitedTimeMixin".equals(missing)) {
				sawInhabited = true;
			}
			assertFalse(
				ChunkResave.companionsApplied(name -> !name.equals(missing)),
				"ChunkResave must stand down when companion mixin " + missing + " is absent"
			);
		}
		assertTrue(sawInhabited, "ChunkInhabitedTimeMixin must be required for chunk resave skipping");
	}
}
