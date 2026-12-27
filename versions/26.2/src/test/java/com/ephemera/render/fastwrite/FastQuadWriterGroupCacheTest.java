package com.ephemera.render.fastwrite;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.joml.Matrix4f;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

final class FastQuadWriterGroupCacheTest {
	@AfterEach
	void tearDown() {
		FastQuadWriter.resetGroupCachePolicyForTest();
	}

	@Test
	void movingGroupSuppressesThrashingThenPrimePeriodicProbeRecoversOnStaticTransition() {
		FastQuadWriter.resetGroupCachePolicyForTest();
		FastQuadWriter.setInItemGroupForTest(true);

		// First 4 grouped misses admit normally so small static groups populate immediately.
		for (int i = 0; i < 4; i++) {
			assertTrue(FastQuadWriter.recordGroupedBaseMissAndShouldAdmit(), "initial miss " + i + " should admit");
		}
		assertTrue(FastQuadWriter.allowsGroupedFoilAdmission());

		// Next 60 misses suppress redundant memCopy writebacks while items keep moving.
		for (int i = 0; i < 60; i++) {
			assertFalse(FastQuadWriter.recordGroupedBaseMissAndShouldAdmit(), "moving miss " + i + " should be suppressed");
			assertFalse(FastQuadWriter.allowsGroupedFoilAdmission());
		}

		// 61st saturated miss (prime period) triggers a bounded periodic probe admission, avoiding
		// power-of-two lockstep with repeating 2/4/8/16-item groups.
		assertTrue(FastQuadWriter.recordGroupedBaseMissAndShouldAdmit(), "61st saturated miss must trigger periodic probe");

		// If items are still moving, another 60 misses stay suppressed before the next probe.
		for (int i = 0; i < 60; i++) {
			assertFalse(FastQuadWriter.recordGroupedBaseMissAndShouldAdmit(), "continued motion miss " + i + " should stay suppressed");
		}
		assertTrue(FastQuadWriter.recordGroupedBaseMissAndShouldAdmit(), "next periodic probe must fire");

		// Transition to static: once the probed entry hits on the next frame, normal admission resumes immediately.
		FastQuadWriter.recordGroupedBaseHit();
		assertTrue(FastQuadWriter.allowsGroupedFoilAdmission());
		for (int i = 0; i < 4; i++) {
			assertTrue(FastQuadWriter.recordGroupedBaseMissAndShouldAdmit(), "post-recovery static miss " + i + " should admit");
		}
	}

	@Test
	void ungroupedSingleItemAlwaysAdmitsWithoutResettingGroupSaturation() {
		FastQuadWriter.resetGroupCachePolicyForTest();
		FastQuadWriter.setInItemGroupForTest(true);
		for (int i = 0; i < 5; i++) {
			FastQuadWriter.recordGroupedBaseMissAndShouldAdmit();
		}
		assertFalse(FastQuadWriter.allowsGroupedFoilAdmission());

		// First-person hand (ungrouped) hits and misses must not clear multi-item saturation.
		FastQuadWriter.setInItemGroupForTest(false);
		assertTrue(FastQuadWriter.recordGroupedBaseMissAndShouldAdmit());
		FastQuadWriter.recordGroupedBaseHit();
		assertTrue(FastQuadWriter.allowsGroupedFoilAdmission());

		FastQuadWriter.setInItemGroupForTest(true);
		assertFalse(FastQuadWriter.allowsGroupedFoilAdmission(), "ungrouped hit must not reset grouped miss saturation");
	}

	@Test
	void foilPosTexComputeMatchesGroupedXyzAndBaseCopyBitForBitAcrossMatrices() {
		int totalQuads = 6;
		int start = 2;
		int end = 5;
		int count = end - start;
		float[] xyz = new float[totalQuads * 12];
		long[] packedUvs = new long[totalQuads * 4];
		for (int q = 0; q < totalQuads; q++) {
			for (int v = 0; v < 4; v++) {
				int idx = q * 12 + v * 3;
				xyz[idx] = -0.375f + 0.19f * q + 0.25f * v;
				xyz[idx + 1] = 0.125f - 0.13f * q + 0.31f * v;
				xyz[idx + 2] = 0.625f + 0.07f * q - 0.17f * v;
				float u = (q * 4 + v) * 0.03125f;
				float vv = 1.0f - (q * 4 + v) * 0.015625f;
				packedUvs[q * 4 + v] = (Integer.toUnsignedLong(Float.floatToRawIntBits(u)) << 32)
					| Integer.toUnsignedLong(Float.floatToRawIntBits(vv));
			}
		}

		Matrix4f[] matrices = {
			new Matrix4f(),
			new Matrix4f().translation(1.75f, -2.125f, 4.375f),
			new Matrix4f().translation(-3.25f, 5.5f, 1.125f).rotateXYZ(0.73f, -1.19f, 0.41f).scale(0.85f, 1.15f, 0.92f)
		};

		int posTexStride = 20;
		int entityStride = 36;
		int posTexBytes = count * 4 * posTexStride;
		int xyzBytes = count * 4 * 12;
		int entityBytes = count * 4 * entityStride;

		long entityBuf = MemoryUtil.nmemAlloc(entityBytes);
		long xyzBuf = MemoryUtil.nmemAlloc(xyzBytes);
		long outGroup = MemoryUtil.nmemAlloc(posTexBytes);
		long outBase = MemoryUtil.nmemAlloc(posTexBytes);
		long outCompute = MemoryUtil.nmemAlloc(posTexBytes);
		try {
			byte[] groupBytes = new byte[posTexBytes];
			byte[] baseBytes = new byte[posTexBytes];
			byte[] computeBytes = new byte[posTexBytes];
			for (Matrix4f mat : matrices) {
				long entityEnd = FastQuadWriter.writeBasePosAndSaveXyzForTest(
					entityBuf, entityStride, xyzBuf, mat, xyz, packedUvs, start, end);
				assertEquals(entityBuf + entityBytes, entityEnd);

				long gEnd = FastQuadWriter.writeFoilPosTexFromBaseForTest(
					outGroup, posTexStride, xyzBuf, 12, packedUvs, start, end);
				long bEnd = FastQuadWriter.writeFoilPosTexFromBaseForTest(
					outBase, posTexStride, entityBuf, entityStride, packedUvs, start, end);
				long cEnd = FastQuadWriter.writeFoilPosTexComputeForTest(
					outCompute, posTexStride, mat, xyz, packedUvs, start, end);

				assertEquals(outGroup + posTexBytes, gEnd);
				assertEquals(outBase + posTexBytes, bEnd);
				assertEquals(outCompute + posTexBytes, cEnd);

				for (int i = 0; i < posTexBytes; i++) {
					groupBytes[i] = MemoryUtil.memGetByte(outGroup + i);
					baseBytes[i] = MemoryUtil.memGetByte(outBase + i);
					computeBytes[i] = MemoryUtil.memGetByte(outCompute + i);
				}
				assertArrayEquals(groupBytes, computeBytes, "Recomputed foil POSITION_TEX must match grouped XYZ bit-for-bit");
				assertArrayEquals(baseBytes, computeBytes, "Recomputed foil POSITION_TEX must match entity-base copy bit-for-bit");
			}
		} finally {
			MemoryUtil.nmemFree(entityBuf);
			MemoryUtil.nmemFree(xyzBuf);
			MemoryUtil.nmemFree(outGroup);
			MemoryUtil.nmemFree(outBase);
			MemoryUtil.nmemFree(outCompute);
		}
	}
}
