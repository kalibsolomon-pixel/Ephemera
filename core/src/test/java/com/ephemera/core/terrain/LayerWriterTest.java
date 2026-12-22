package com.ephemera.core.terrain;

import java.nio.ByteBuffer;
import java.util.Random;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Streaming a layer vertex by vertex must produce the same payload as baking the 28-byte buffer. */
final class LayerWriterTest {
	@Test
	void streamedLayersMatchBufferedBake() {
		Random random = new Random(0x1A7E5L);
		for (int trial = 0; trial < 100; trial++) {
			int solid = random.nextInt(90);
			int cutout = random.nextInt(90);
			ByteBuffer solidVerts = MeshletBakerFusedAabbTest.randomQuads(random, solid, 0, 0, 0);
			ByteBuffer cutoutVerts = MeshletBakerFusedAabbTest.randomQuads(random, cutout, 0, 0, 0);
			QuadBuckets solidBuckets = trial % 2 == 0 ? buckets(random, solid) : null;
			QuadBuckets cutoutBuckets = trial % 3 == 0 ? buckets(random, cutout) : null;

			MeshletBaker buffered = new MeshletBaker();
			buffered.beginSection();
			buffered.bakeLayer(solidVerts, solid * 4, solidBuckets, 0, 0, 0, 0, null);
			buffered.bakeLayer(cutoutVerts, cutout * 4, cutoutBuckets, 1, 0, 0, 0, null);
			BakedSectionMeshlets expected = buffered.finishPooled(16, 32, 48);

			MeshletBaker streamed = new MeshletBaker();
			streamed.beginSection();
			assertEquals(stream(streamed, solidVerts, solid, solidBuckets, 0), expected == null ? 0 : expected.solidMeshletCount);
			assertEquals(stream(streamed, cutoutVerts, cutout, cutoutBuckets, 1), expected == null ? 0 : expected.cutoutMeshletCount);
			BakedSectionMeshlets actual = streamed.finishPooled(16, 32, 48);
			assertSame(expected == null, actual == null, "trial " + trial);
			if (expected != null) {
				assertPayloadEquals(expected, actual);
				MeshletBaker.recycle(expected);
				MeshletBaker.recycle(actual);
			}
		}
	}

	@Test
	void rejectedOrIncompleteLayerIsDroppedWithoutDisturbingTheOther() {
		Random random = new Random(7);
		ByteBuffer solidVerts = MeshletBakerFusedAabbTest.randomQuads(random, 10, 0, 0, 0);
		ByteBuffer cutoutVerts = MeshletBakerFusedAabbTest.randomQuads(random, 5, 0, 0, 0);
		MeshletBaker streamed = new MeshletBaker();
		streamed.beginSection();
		MeshletBaker.LayerWriter writer = streamed.beginLayer(0, 10, null);
		for (int v = 0; v < 40; v++) {
			put(writer, solidVerts, v, v == 17 ? 40f : Float.NaN);
		}
		assertEquals(0, writer.endLayer(), "out-of-range vertex drops the layer");
		writer = streamed.beginLayer(1, 5, null);
		for (int v = 0; v < 19; v++) {
			put(writer, cutoutVerts, v, Float.NaN);
		}
		assertEquals(0, writer.endLayer(), "missing vertex drops the layer");
		assertNull(streamed.finishPooled(0, 0, 0));

		streamed.beginSection();
		assertEquals(0, stream(streamed, solidVerts, 0, null, 0));
		assertEquals(1, stream(streamed, cutoutVerts, 5, null, 1));
		BakedSectionMeshlets actual = streamed.finishPooled(0, 0, 0);
		assertNotNull(actual);
		assertEquals(BakedSectionMeshlets.LAYER_CUTOUT_BIT, actual.layerMask);
		assertEquals(5, actual.quadCount);
		assertEquals(0, actual.meshletWords[0], "first cutout quad starts the section");
		MeshletBaker.recycle(actual);
	}

	private static int stream(MeshletBaker baker, ByteBuffer verts, int quads, QuadBuckets buckets, int layer) {
		MeshletBaker.LayerWriter writer = baker.beginLayer(layer, quads, buckets);
		for (int v = 0; v < quads * 4; v++) {
			put(writer, verts, v, Float.NaN);
		}
		return writer.endLayer();
	}

	private static void put(MeshletBaker.LayerWriter writer, ByteBuffer verts, int vertex, float overrideX) {
		int off = vertex * MeshletBaker.BLOCK_STRIDE;
		int light = verts.getInt(off + 24);
		writer.putVertex(Float.isNaN(overrideX) ? verts.getFloat(off) : overrideX, verts.getFloat(off + 4),
			verts.getFloat(off + 8), verts.getInt(off + 12), verts.getFloat(off + 16), verts.getFloat(off + 20),
			light & 0xFFFF, light >>> 16);
	}

	/** Splits {@code quads} into the seven buckets in order, as a sorted layer would be. */
	private static QuadBuckets buckets(Random random, int quads) {
		int[] counts = new int[DirectionalFaceMask.BUCKET_COUNT];
		for (int q = 0; q < quads; q++) {
			counts[random.nextInt(counts.length)]++;
		}
		float[] planes = new float[DirectionalFaceMask.FACING_COUNT];
		for (int b = 0; b < planes.length; b++) {
			planes[b] = random.nextFloat() * 16f;
		}
		return QuadBuckets.of(counts, planes);
	}

	private static void assertPayloadEquals(BakedSectionMeshlets expected, BakedSectionMeshlets actual) {
		assertEquals(expected.layerMask, actual.layerMask);
		assertEquals(expected.quadCount, actual.quadCount);
		assertEquals(expected.solidMeshletCount, actual.solidMeshletCount);
		assertEquals(expected.cutoutMeshletCount, actual.cutoutMeshletCount);
		for (int i = 0; i < expected.quadWordCount(); i++) {
			assertEquals(expected.quadWords[i], actual.quadWords[i], "quad word " + i);
		}
		for (int i = 0; i < expected.meshletWordCount(); i++) {
			assertEquals(expected.meshletWords[i], actual.meshletWords[i], "meshlet word " + i);
		}
		assertArrayEquals(expected.planes, actual.planes);
	}
}
