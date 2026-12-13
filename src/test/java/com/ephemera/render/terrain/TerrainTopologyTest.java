package com.ephemera.render.terrain;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class TerrainTopologyTest {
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
}
