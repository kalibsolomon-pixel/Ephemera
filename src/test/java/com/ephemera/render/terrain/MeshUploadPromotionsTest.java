package com.ephemera.render.terrain;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MeshUploadPromotionsTest {
	@Test
	void staleLastEntryStillPromotesAnEarlierDistantUpload() {
		var batch = new MeshUploadPromotions();
		batch.record(3, false, 100);
		batch.record(0, false, 101); // remaining cache closed
		assertFalse(batch.due(102));
		assertTrue(batch.due(108)); // no further uploads
		batch.reset();
		assertFalse(batch.due(109));
	}

	@Test
	void nearAndFullBatchesPromoteOnceWithoutWaitingForTheQueue() {
		var batch = new MeshUploadPromotions();
		batch.record(30, false, 10);
		assertFalse(batch.due(10));
		batch.record(1, true, 11);
		assertTrue(batch.due(11));
		batch.reset();
		batch.record(31, false, 12);
		assertFalse(batch.due(12));
		batch.record(1, false, 13);
		assertTrue(batch.due(13));
	}

	@Test
	void planReplacementDoesNotCarryOverAlreadyDrawnSections() {
		var batch = new MeshUploadPromotions();
		batch.record(31, false, 10);
		batch.reset();
		batch.record(1, false, 14);
		assertFalse(batch.due(18));
		assertTrue(batch.due(22));
	}

	@Test
	void isolatedDistantUploadsCoalesceWithoutPushingBackTheDeadline() {
		var batch = new MeshUploadPromotions();
		for (int i = 0; i < 8; i++) {
			batch.record(1, false, 100 + i);
			assertFalse(batch.due(100 + i));
		}
		assertTrue(batch.due(108));
	}
}
