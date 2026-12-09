package com.ephemera.render.terrain;

import com.ephemera.core.terrain.BakedSectionMeshlets;
import com.ephemera.core.terrain.MeshletBaker;
import java.nio.ByteBuffer;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class Wave1BackendMeshletOwnershipTest {
	@Test
	void uploadAndCloseTransferOwnershipOnlyOnce() throws Exception {
		MeshletBaker baker = new MeshletBaker();
		ByteBuffer vertices = ByteBuffer.allocate(4 * MeshletBaker.BLOCK_STRIDE);
		try (var thread = Executors.newSingleThreadExecutor()) {
			for (int i = 0; i < 64; i++) {
				BakedSectionMeshlets baked = baker.bakePooled(0, 0, 0, 0, 0, 0,
					vertices, 4, null, null, 0, null);
				assertNotNull(baked);
				SectionLayout layout = new SectionLayout(0, 0, 0, false, null, baked);
				CyclicBarrier start = new CyclicBarrier(2);
				var close = thread.submit(() -> {
					start.await(5, TimeUnit.SECONDS);
					return layout.releaseCpuMeshlets();
				});

				start.await(5, TimeUnit.SECONDS);
				BakedSectionMeshlets claimed = layout.claimCpuMeshlets();
				long closedBytes = close.get(5, TimeUnit.SECONDS);
				if (claimed != null) {
					assertSame(baked, claimed);
					assertEquals(0L, closedBytes);
					assertTrue(SectionLayout.recycleCpuMeshlets(claimed) > 0L);
				} else {
					assertTrue(closedBytes > 0L);
				}
				assertFalse(layout.hasCpuMeshlets());
				assertNull(layout.claimCpuMeshlets());
				assertEquals(0L, layout.releaseCpuMeshlets());
			}
		}
	}
}
