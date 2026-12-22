package com.ephemera.render.terrain;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class TerrainTopologyTest {
	@Test
	void steadyPlanRejectsResizeReloadAndSameSizeFrontierReplacement() {
		var visibility = new RegionalPlanVisibility();
		Object atlas = new Object();
		assertFalse(visibility.updateTarget(atlas, 1920, 1080, 17));
		assertTrue(visibility.updateTarget(atlas, 1920, 1080, 17));
		assertFalse(visibility.updateTarget(atlas, 1920, 1080, 18));
		assertFalse(visibility.updateTarget(atlas, 1920, 1200, 18));
		assertFalse(visibility.updateTarget(atlas, 1600, 1200, 18));
		assertFalse(visibility.updateTarget(new Object(), 1600, 1200, 18));
		visibility.clear();
		assertFalse(visibility.updateTarget(atlas, 1600, 1200, 18));
	}

	@Test
	void replacingMeshesWithTheSameMembershipLeavesVisibleSectionsReusable() {
		long epoch = TerrainTopology.blockEntityMeshes();
		for (boolean present : new boolean[]{true, false}) {
			boolean tracked = TerrainTopology.beginBlockEntityPublish(present, present);
			try {
				assertEquals(0, TerrainTopology.blockEntityPublishInFlight());
			} finally {
				TerrainTopology.endBlockEntityPublish(tracked);
			}
			assertEquals(epoch, TerrainTopology.blockEntityMeshes());
		}
	}

	@Test
	void overlappingAdditionAndRemovalKeepTheCacheInvalidUntilBothHavePublished() {
		long epoch = TerrainTopology.blockEntityMeshes();
		boolean addition = TerrainTopology.beginBlockEntityPublish(false, true);
		try {
			boolean removal = TerrainTopology.beginBlockEntityPublish(true, false);
			try {
				assertEquals(2, TerrainTopology.blockEntityPublishInFlight());
				assertEquals(epoch, TerrainTopology.blockEntityMeshes());
			} finally {
				TerrainTopology.endBlockEntityPublish(removal);
			}
			assertEquals(1, TerrainTopology.blockEntityPublishInFlight());
			assertEquals(epoch + 1, TerrainTopology.blockEntityMeshes());
		} finally {
			TerrainTopology.endBlockEntityPublish(addition);
		}
		assertEquals(0, TerrainTopology.blockEntityPublishInFlight());
		assertEquals(epoch + 2, TerrainTopology.blockEntityMeshes());
	}

	@Test void translucentResortOnlyInvalidatesTheIndexPlanUntilMembershipChanges() {
		long opaque = TerrainTopology.topology(), indices = TerrainTopology.indexReplace();
		TerrainTopology.allocationChanged(true, 7, 7);
		assertEquals(indices + 1, TerrainTopology.indexReplace());
		assertEquals(opaque, TerrainTopology.topology());
		TerrainTopology.allocationChanged(true, 7, 3);
		TerrainTopology.allocationChanged(true, 3, 7);
		TerrainTopology.allocationChanged(false, 7, 7);
		assertEquals(opaque + 3, TerrainTopology.topology());
		assertEquals(indices + 1, TerrainTopology.indexReplace());
	}

	@Test void loadedAndExpectedEpochsAdvanceIndependently() {
		long loaded = TerrainTopology.loadedChunksEpoch();
		long expected = TerrainTopology.expectedChunksEpoch();
		TerrainTopology.bumpLoadedChunks();
		assertEquals(loaded + 1, TerrainTopology.loadedChunksEpoch());
		assertEquals(expected, TerrainTopology.expectedChunksEpoch());
		TerrainTopology.bumpExpectedChunks();
		assertEquals(expected + 1, TerrainTopology.expectedChunksEpoch());
	}
}
