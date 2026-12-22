package com.ephemera.render.fastwrite;

import com.ephemera.core.render.ParticleSnapshotLayout;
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

	/**
	 * The GPU snapshot path rebuilds each quad in the vertex shader. Its CPU reference must produce
	 * the quad this writer produces from the CPU path's inputs: camera rotation, the vanilla
	 * rotateZ by the interpolated roll only when roll != 0, and the interpolated center.
	 */
	@Test
	void snapshotShaderReferenceMatchesTheCpuQuadForZeroAndNonZeroRoll() {
		int stride = FastVertexLayout.PARTICLE.stride;
		ByteBuffer buf = MemoryUtil.memAlloc(stride * 4);
		try {
			long addr = MemoryUtil.memAddress(buf);
			Quaternionf camera = new Quaternionf().rotationYXZ(0.7f, -0.3f, 0.05f);
			float[] cam = {camera.x, camera.y, camera.z, camera.w};
			float[] rel = {1f, 2f, 3f, 1.5f, 2.25f, 2.5f};
			float[] offset = {0.25f, -0.5f, 0.125f};
			float[] uv = {0.125f, 0.25f, 0.5f, 0.75f};
			float t = 0.35f, size = 0.2f, oRoll = 0.2f;
			float[] out = new float[5];
			for (float roll : new float[] {0f, 0.6f, -2.5f}) {
				Quaternionf q = new Quaternionf(camera);
				if (roll != 0f) {
					q.rotateZ(oRoll + t * (roll - oRoll));
				}
				float cx = rel[0] + (rel[3] - rel[0]) * t + offset[0];
				float cy = rel[1] + (rel[4] - rel[1]) * t + offset[1];
				float cz = rel[2] + (rel[5] - rel[2]) * t + offset[2];
				FastParticleQuadWriter.writeQuad(addr, stride, cx, cy, cz, q.x, q.y, q.z, q.w, size, uv[0], uv[1], uv[2], uv[3], -1, 0);
				for (int corner = 0; corner < 4; corner++) {
					ParticleSnapshotLayout.corner(rel, oRoll, roll, size, uv, offset, cam, t, corner, out);
					long v = addr + (long) corner * stride;
					assertEquals(MemoryUtil.memGetFloat(v), out[0], 1e-6f, "x corner " + corner + " roll " + roll);
					assertEquals(MemoryUtil.memGetFloat(v + 4), out[1], 1e-6f, "y corner " + corner + " roll " + roll);
					assertEquals(MemoryUtil.memGetFloat(v + 8), out[2], 1e-6f, "z corner " + corner + " roll " + roll);
					assertEquals(MemoryUtil.memGetFloat(v + 12), out[3], "u corner " + corner);
					assertEquals(MemoryUtil.memGetFloat(v + 16), out[4], "v corner " + corner);
				}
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
