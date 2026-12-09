package com.ephemera.core.terrain;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

final class Wave6TerrainFusedBakeTest {
	private static final int STRIDE = MeshletBaker.BLOCK_STRIDE;
	private static final int QUAD_BYTES = STRIDE * MeshletBaker.VERTICES_PER_QUAD;
	private static final int PREFIX = 9;
	private static final int SUFFIX = 13;

	private final SectionVertexBaker separateVertices = new SectionVertexBaker();
	private final SectionVertexBaker fusedVertices = new SectionVertexBaker();
	private final MeshletBaker separateMeshlets = new MeshletBaker();
	private final MeshletBaker fusedMeshlets = new MeshletBaker();

	@Test
	void matchesTwoPassBytesForEveryRegionOffsetAndDirectionalBucket() {
		ByteBuffer solid = layer(2, 3);
		ByteBuffer cutout = layer(3, 7);
		for (int x = 0; x < RegionKey.BLOCK_WIDTH; x += 16) {
			for (int y = 0; y < RegionKey.BLOCK_HEIGHT; y += 16) {
				for (int z = 0; z < RegionKey.BLOCK_WIDTH; z += 16) {
					assertBake(solid, cutout, x, y, z, true, 3, false);
				}
			}
		}
	}

	@Test
	void packsFromBakerScratchAfterIndexedBytesAreWritten() {
		ByteBuffer vertices = layer(33, 4);
		int count = vertexCount(vertices);
		QuadBuckets buckets = fusedVertices.bake(vertices, count, STRIDE, 240, 112, 16, true, true);
		assertNotNull(buckets);
		for (int bucket = 0; bucket < DirectionalFaceMask.BUCKET_COUNT; bucket++) {
			assertEquals(33, buckets.count(bucket));
		}
		BakedSectionMeshlets expected = separateMeshlets.bake(240, 112, 16, 240, 112, 16,
			vertices, count, buckets, null, 0, null);
		assertNotNull(expected);
		assertEquals(2 * DirectionalFaceMask.BUCKET_COUNT, expected.solidMeshletCount);

		// A second buffer read would see the invalid UV and reject this layer.
		vertices.putFloat(PREFIX + 16, Float.NaN);
		fusedMeshlets.beginSection();
		fusedMeshlets.bakeLayer(vertices, count, buckets, 0, 240, 112, 16, fusedVertices);
		BakedSectionMeshlets actual = fusedMeshlets.finishPooled(240, 112, 16);
		try {
			assertNotNull(actual);
			assertArrayEquals(expected.quadWords, Arrays.copyOf(actual.quadWords, actual.quadWordCount()));
			assertArrayEquals(expected.meshletWords, Arrays.copyOf(actual.meshletWords, actual.meshletWordCount()));
		} finally {
			MeshletBaker.recycle(actual);
		}
	}

	@Test
	void matchesMeshletBoundariesGrowthAndUnsortedPaths() {
		// CUTOUT is larger, forcing both shared scratch arrays to grow after SOLID was packed.
		ByteBuffer solid = layer(33, 2);
		ByteBuffer cutout = layer(65, 11);
		assertBake(solid, cutout, 240, 112, 224, true, 3, true);
		assertBake(solid, cutout, 240, 112, 224, false, 3, false);
		assertBake(solid, cutout, 0, 0, 0, false, 3, true);
		assertBake(solid, null, 0, 0, 0, true, BakedSectionMeshlets.LAYER_SOLID_BIT, true);
		assertBake(null, cutout, 16, 0, 32, true, BakedSectionMeshlets.LAYER_CUTOUT_BIT, false);
	}

	@Test
	void preservesIndexedBytesAndCompactsTheRemainingLayerOnRejection() {
		ByteBuffer valid = layer(35, 7);
		ByteBuffer badUv = layer(3, 2);
		badUv.putFloat(PREFIX + badUv.remaining() - STRIDE + 16, Float.NaN);
		ByteBuffer badLight = layer(2, 9);
		badLight.putInt(PREFIX + 24, 256);
		ByteBuffer badPosition = layer(4, 4);
		badPosition.putFloat(PREFIX, 100f);

		assertBake(badUv, valid, 240, 112, 240, true, BakedSectionMeshlets.LAYER_CUTOUT_BIT, true);
		assertBake(valid, badLight, 240, 112, 240, true, BakedSectionMeshlets.LAYER_SOLID_BIT, false);
		assertBake(badPosition, badUv, 16, 0, 48, false, 0, true);
		assertBake(valid, valid, 0, 0, 0, true, 3, false);
	}

	private void assertBake(ByteBuffer solid, ByteBuffer cutout, int dx, int dy, int dz, boolean reorder,
							int expectedLayerMask, boolean direct) {
		ByteBuffer expectedSolid = copy(solid, direct);
		ByteBuffer expectedCutout = copy(cutout, direct);
		ByteBuffer actualSolid = copy(solid, direct);
		ByteBuffer actualCutout = copy(cutout, direct);
		QuadBuckets expectedSolidBuckets = bakeVertices(separateVertices, expectedSolid, dx, dy, dz, reorder, false);
		QuadBuckets expectedCutoutBuckets = bakeVertices(separateVertices, expectedCutout, dx, dy, dz, reorder, false);

		int sx = dx - RegionKey.BLOCK_WIDTH, sy = dy - RegionKey.BLOCK_HEIGHT, sz = dz + RegionKey.BLOCK_WIDTH;
		BakedSectionMeshlets expected = separateMeshlets.bake(sx, sy, sz, dx, dy, dz,
			expectedSolid, vertexCount(expectedSolid), expectedSolidBuckets,
			expectedCutout, vertexCount(expectedCutout), expectedCutoutBuckets);

		fusedMeshlets.beginSection();
		QuadBuckets actualSolidBuckets = bakeLayer(actualSolid, dx, dy, dz, reorder, 0);
		QuadBuckets actualCutoutBuckets = bakeLayer(actualCutout, dx, dy, dz, reorder, 1);
		BakedSectionMeshlets actual = fusedMeshlets.finishPooled(sx, sy, sz);
		try {
			assertLayer(expectedSolid, actualSolid, expectedSolidBuckets, actualSolidBuckets);
			assertLayer(expectedCutout, actualCutout, expectedCutoutBuckets, actualCutoutBuckets);
			if (expectedLayerMask == 0) {
				assertNull(expected);
				assertNull(actual);
				return;
			}
			assertNotNull(expected);
			assertNotNull(actual);
			assertEquals(expectedLayerMask, actual.layerMask);
			assertEquals(expected.layerMask, actual.layerMask);
			assertEquals(expected.sectionX, actual.sectionX);
			assertEquals(expected.sectionY, actual.sectionY);
			assertEquals(expected.sectionZ, actual.sectionZ);
			assertEquals(expected.quadCount, actual.quadCount);
			assertEquals(expected.solidMeshletCount, actual.solidMeshletCount);
			assertEquals(expected.cutoutMeshletCount, actual.cutoutMeshletCount);
			assertArrayEquals(expected.quadWords, Arrays.copyOf(actual.quadWords, actual.quadWordCount()));
			assertArrayEquals(expected.meshletWords, Arrays.copyOf(actual.meshletWords, actual.meshletWordCount()));
			assertPlaneBits(expected.planes, actual.planes);
		} finally {
			MeshletBaker.recycle(actual);
		}
	}

	private QuadBuckets bakeLayer(ByteBuffer vertices, int dx, int dy, int dz, boolean reorder, int layerIndex) {
		QuadBuckets buckets = bakeVertices(fusedVertices, vertices, dx, dy, dz, reorder, true);
		if (vertices != null) {
			fusedMeshlets.bakeLayer(vertices, vertexCount(vertices), buckets, layerIndex, dx, dy, dz, fusedVertices);
		}
		return buckets;
	}

	private static QuadBuckets bakeVertices(SectionVertexBaker baker, ByteBuffer vertices, int dx, int dy, int dz,
											boolean reorder, boolean retainBytes) {
		return vertices == null ? null : baker.bake(vertices, vertexCount(vertices), STRIDE, dx, dy, dz, reorder, retainBytes);
	}

	private static void assertLayer(ByteBuffer expected, ByteBuffer actual, QuadBuckets expectedBuckets, QuadBuckets actualBuckets) {
		if (expected != null) {
			assertEquals(PREFIX, expected.position());
			assertEquals(expected.position(), actual.position());
			assertEquals(expected.limit(), actual.limit());
			assertEquals(expected.duplicate().clear(), actual.duplicate().clear());
		}
		if (expectedBuckets == null) {
			assertNull(actualBuckets);
		} else {
			assertNotNull(actualBuckets);
			assertArrayEquals(expectedBuckets.offsets(), actualBuckets.offsets());
			assertPlaneBits(expectedBuckets.planes(), actualBuckets.planes());
		}
	}

	private static void assertPlaneBits(float[] expected, float[] actual) {
		assertEquals(expected.length, actual.length);
		for (int i = 0; i < expected.length; i++) {
			assertEquals(Float.floatToRawIntBits(expected[i]), Float.floatToRawIntBits(actual[i]));
		}
	}

	private static int vertexCount(ByteBuffer buffer) {
		return buffer == null ? 0 : buffer.remaining() / STRIDE;
	}

	private static ByteBuffer copy(ByteBuffer source, boolean direct) {
		if (source == null) {
			return null;
		}
		ByteBuffer target = direct ? ByteBuffer.allocateDirect(source.capacity()) : ByteBuffer.allocate(source.capacity());
		target.put(source.duplicate().clear());
		// Position data uses native order regardless of the ByteBuffer's configured order.
		return target.position(source.position()).limit(source.limit());
	}

	private static ByteBuffer layer(int quadsPerBucket, int seed) {
		int bucketCount = DirectionalFaceMask.BUCKET_COUNT;
		ByteBuffer buffer = ByteBuffer.allocate(PREFIX + quadsPerBucket * bucketCount * QUAD_BYTES + SUFFIX)
			.order(ByteOrder.nativeOrder());
		for (int p = 0; p < buffer.capacity(); p++) {
			buffer.put(p, (byte) (p ^ 0x5a));
		}
		buffer.position(PREFIX);
		float[] coords = new float[3];
		for (int q = 0; q < quadsPerBucket; q++) {
			for (int n = 0; n < bucketCount; n++) {
				int face = (n + q + seed) % bucketCount;
				int axis = face % 3;
				int u = (axis + 1) % 3;
				int v = (axis + 2) % 3;
				for (int vertex = 0; vertex < 4; vertex++) {
					int corner = face < 3 ? vertex : (4 - vertex) % 4;
					// Near a packed-position rounding boundary, with some negative coordinates.
					coords[axis] = (q % 17) - 1f + 0.000487f;
					coords[u] = (q + seed) % 15 + (corner == 1 || corner == 2 ? 1f : 0f);
					coords[v] = q % 15 + (corner >= 2 ? 1f : 0f);
					if (face == 6 && corner == 2) {
						coords[axis] += 0.5f; // Nonplanar quad lands in UNASSIGNED.
					}
					buffer.putFloat(coords[0]).putFloat(coords[1]).putFloat(coords[2]);
					buffer.putInt(seed * 31 + q * 7 + face + (vertex << 24));
					buffer.putFloat((q * 31 + vertex) / 32768f).putFloat((face * 11 + seed) / 32768f);
					buffer.putInt(((q * 3) & 255) << 16 | ((face * 17 + vertex) & 255));
				}
			}
		}
		return buffer.limit(buffer.position()).position(PREFIX);
	}
}
