package com.ephemera.render.terrain.vulkan;

import com.ephemera.core.terrain.MeshletBaker;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class VulkanMeshArenaTest {
	private static final long MIB = 1L << 20;

	private static long bytes(int distance, boolean discrete, long available, long limit) {
		return (long) VulkanMeshArena.worldQuadCapacity(distance, discrete, available, limit) * MeshletBaker.BYTES_PER_QUAD;
	}

	@Test
	void reserveCoversBothGrowthStepsAtHighRenderDistance() {
		assertEquals(256 * MIB, bytes(20, true, 4096 * MIB, 256 * MIB));
		assertEquals(256 * MIB, bytes(32, true, 8192 * MIB, 512 * MIB));
	}

	@Test
	void keepTheSmallPoolWithLimitedMemoryOrShortViews() {
		assertEquals(64 * MIB, bytes(16, true, 8192 * MIB, 512 * MIB));
		assertEquals(64 * MIB, bytes(20, false, 8192 * MIB, 512 * MIB));
		assertEquals(64 * MIB, bytes(20, true, 4096 * MIB - 1, 512 * MIB));
		assertEquals(64 * MIB, bytes(20, true, 8192 * MIB, 128 * MIB));
		assertEquals(64 * MIB, bytes(32, true, 0, 0));
	}
}
