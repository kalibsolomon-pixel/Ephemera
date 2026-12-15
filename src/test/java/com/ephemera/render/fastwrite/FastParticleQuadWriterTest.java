package com.ephemera.render.fastwrite;

import java.nio.ByteBuffer;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

import static org.junit.jupiter.api.Assertions.*;

final class FastParticleQuadWriterTest {
	@Test
	void writeQuadMatchesJomlQuaternionTransformAcrossCorners() {
		int stride = FastVertexLayout.PARTICLE.stride;
		ByteBuffer buf = MemoryUtil.memAlloc(stride * 4);
		try {
			long addr = MemoryUtil.memAddress(buf);
			float x = 1.5f, y = -2.25f, z = 4.75f;
			// Intentionally non-unit quaternion to verify normalization parity with Quaternionf.transform.
			float qx = 0.4f, qy = -0.8f, qz = 0.2f, qw = 1.2f;
			float size = 0.35f;
			float u0 = 0.125f, u1 = 0.25f, v0 = 0.5f, v1 = 0.75f;
			int color = 0xCC336699;
			int light = 0x00F000A0;

			FastParticleQuadWriter.writeQuad(addr, stride, x, y, z, qx, qy, qz, qw, size, u0, u1, v0, v1, color, light);

			Quaternionf q = new Quaternionf(qx, qy, qz, qw);
			float[][] corners = {
				{1f, -1f, u1, v1},
				{1f, 1f, u1, v0},
				{-1f, 1f, u0, v0},
				{-1f, -1f, u0, v1}
			};
			int expectedColor = FastVertexBuffer.packColor(color);
			int expectedLight = FastVertexBuffer.packUv(light);
			for (int i = 0; i < 4; i++) {
				Vector3f expected = new Vector3f(corners[i][0], corners[i][1], 0f).rotate(q).mul(size).add(x, y, z);
				long vAddr = addr + (long) i * stride;
				assertEquals(expected.x, MemoryUtil.memGetFloat(vAddr), 1e-5f, "x corner " + i);
				assertEquals(expected.y, MemoryUtil.memGetFloat(vAddr + 4), 1e-5f, "y corner " + i);
				assertEquals(expected.z, MemoryUtil.memGetFloat(vAddr + 8), 1e-5f, "z corner " + i);
				assertEquals(corners[i][2], MemoryUtil.memGetFloat(vAddr + 12), "u corner " + i);
				assertEquals(corners[i][3], MemoryUtil.memGetFloat(vAddr + 16), "v corner " + i);
				assertEquals(expectedColor, MemoryUtil.memGetInt(vAddr + 20), "color corner " + i);
				assertEquals(expectedLight, MemoryUtil.memGetInt(vAddr + 24), "light corner " + i);
			}
		} finally {
			MemoryUtil.memFree(buf);
		}
	}

	@Test
	void writeBatchHandlesEmptyAndRejectsOverflowOrUnsupportedConsumers() {
		assertTrue(FastParticleQuadWriter.writeBatch(null, new float[0], new int[0], 0));
		assertFalse(FastParticleQuadWriter.writeBatch(null, new float[12], new int[2], 1));
		assertFalse(FastParticleQuadWriter.writeBatch(null, new float[0], new int[0], (FastVertexBuffer.MAX_VERTICES >>> 2) + 1));
	}
}
