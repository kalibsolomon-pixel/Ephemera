package com.ephemera.core.terrain;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Random;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Meshlet bounds computed from the packed vertices must cover both the drawn and the original positions. */
final class MeshletBakerFusedAabbTest {
	@Test
	void boundsAreConservativeAndAtMostOneStepWiderThanFromFloats() {
		Random random = new Random(0x5EC7105L);
		for (int trial = 0; trial < 200; trial++) {
			int quads = 1 + random.nextInt(150);
			float subX = random.nextInt(64) * 16f, subY = random.nextInt(16) * 16f, subZ = random.nextInt(64) * 16f;
			ByteBuffer vertices = randomQuads(random, quads, subX, subY, subZ);
			BakedSectionMeshlets baked = new MeshletBaker().bake(0, 0, 0, subX, subY, subZ,
				vertices, quads * 4, null, null, 0, null);
			assertNotNull(baked, "trial " + trial);
			assertEquals((quads + 31) / 32, baked.solidMeshletCount);
			for (int m = 0; m < baked.solidMeshletCount; m++) {
				int w0 = baked.meshletWords[m * 4];
				int w1 = baked.meshletWords[m * 4 + 1];
				int w2 = baked.meshletWords[m * 4 + 2];
				int w3 = baked.meshletWords[m * 4 + 3];
				int count = w1 & 63;
				assertEquals(m * 32, w0);
				assertEquals((DirectionalFaceMask.UNASSIGNED << 6) | Math.min(32, quads - m * 32), w1);
				assertEquals(0, w3 >>> 16, "layer index");
				int[] fused = {w2 & 255, (w2 >>> 8) & 255, (w2 >>> 16) & 255, w2 >>> 24, w3 & 255, (w3 >>> 8) & 255};
				int[] legacy = legacyBounds(vertices, w0, count, subX, subY, subZ);
				for (int axis = 0; axis < 3; axis++) {
					assertTrue(fused[axis] <= legacy[axis] && legacy[axis] - fused[axis] <= 1,
						"min axis " + axis + " trial " + trial);
					assertTrue(fused[axis + 3] >= legacy[axis + 3] && fused[axis + 3] - legacy[axis + 3] <= 1,
						"max axis " + axis + " trial " + trial);
				}
				for (int v = 0; v < count * 4; v++) {
					int word = (w0 * 4 + v) * 4;
					float[] drawn = {(short) baked.quadWords[word] * MeshletBaker.INV_POS_SCALE,
						(baked.quadWords[word] >> 16) * MeshletBaker.INV_POS_SCALE,
						(short) baked.quadWords[word + 1] * MeshletBaker.INV_POS_SCALE};
					for (int axis = 0; axis < 3; axis++) {
						assertTrue(drawn[axis] >= decode(fused[axis]) && drawn[axis] <= decode(fused[axis + 3]),
							"drawn vertex outside its meshlet box, trial " + trial);
					}
				}
			}
		}
	}

	@Test
	void boundsClampToTheQuantizedRange() {
		assertEquals(0, MeshletBaker.aabbFloor(Math.round(MeshletBaker.AABB_MIN * MeshletBaker.POS_SCALE)));
		assertEquals(255, MeshletBaker.aabbCeil(Math.round(MeshletBaker.AABB_MAX * MeshletBaker.POS_SCALE)));
	}

	private static float decode(int b) {
		return MeshletBaker.AABB_MIN + b / MeshletBaker.AABB_SCALE;
	}

	/** The bounds as computed before fusion, from the original floats. */
	private static int[] legacyBounds(ByteBuffer vertices, int firstQuad, int count, float subX, float subY, float subZ) {
		float minX = Float.POSITIVE_INFINITY, minY = Float.POSITIVE_INFINITY, minZ = Float.POSITIVE_INFINITY;
		float maxX = Float.NEGATIVE_INFINITY, maxY = Float.NEGATIVE_INFINITY, maxZ = Float.NEGATIVE_INFINITY;
		for (int v = 0, off = firstQuad * 4 * MeshletBaker.BLOCK_STRIDE; v < count * 4; v++, off += MeshletBaker.BLOCK_STRIDE) {
			float x = vertices.getFloat(off) - subX;
			float y = vertices.getFloat(off + 4) - subY;
			float z = vertices.getFloat(off + 8) - subZ;
			minX = Math.min(minX, x);
			minY = Math.min(minY, y);
			minZ = Math.min(minZ, z);
			maxX = Math.max(maxX, x);
			maxY = Math.max(maxY, y);
			maxZ = Math.max(maxZ, z);
		}
		return new int[] {
			clamp((int) Math.floor((minX - MeshletBaker.AABB_MIN) * MeshletBaker.AABB_SCALE)),
			clamp((int) Math.floor((minY - MeshletBaker.AABB_MIN) * MeshletBaker.AABB_SCALE)),
			clamp((int) Math.floor((minZ - MeshletBaker.AABB_MIN) * MeshletBaker.AABB_SCALE)),
			clamp((int) Math.ceil((maxX - MeshletBaker.AABB_MIN) * MeshletBaker.AABB_SCALE)),
			clamp((int) Math.ceil((maxY - MeshletBaker.AABB_MIN) * MeshletBaker.AABB_SCALE)),
			clamp((int) Math.ceil((maxZ - MeshletBaker.AABB_MIN) * MeshletBaker.AABB_SCALE))
		};
	}

	private static int clamp(int v) {
		return Math.max(0, Math.min(255, v));
	}

	/** Random positions inside [-1, 18] once rebased, mostly off the 1/1024 grid. */
	static ByteBuffer randomQuads(Random random, int quads, float subX, float subY, float subZ) {
		ByteBuffer buf = ByteBuffer.allocate(quads * 4 * MeshletBaker.BLOCK_STRIDE).order(ByteOrder.nativeOrder());
		for (int i = 0; i < quads * 4; i++) {
			buf.putFloat(subX + grid(random)).putFloat(subY + grid(random)).putFloat(subZ + grid(random));
			buf.putInt(random.nextInt());
			buf.putFloat(random.nextInt(65530) / MeshletBaker.UV_SCALE).putFloat(random.nextInt(65530) / MeshletBaker.UV_SCALE);
			buf.putInt(random.nextInt(256) | (random.nextInt(256) << 16));
		}
		return buf.flip();
	}

	private static float grid(Random random) {
		return random.nextBoolean() ? (random.nextInt(19 * 1024) - 1024) / 1024f : random.nextFloat() * 19f - 1f;
	}
}
