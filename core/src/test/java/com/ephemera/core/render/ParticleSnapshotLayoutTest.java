package com.ephemera.core.render;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ParticleSnapshotLayoutTest {
	@Test
	void largeWorldCoordinatesKeepSubMillimetrePrecisionThroughTheAnchor() {
		double camX = 29_999_871.62, camY = 201.25, camZ = -29_999_903.11;
		double ax = ParticleSnapshotLayout.anchor(camX);
		double ay = ParticleSnapshotLayout.anchor(camY);
		double az = ParticleSnapshotLayout.anchor(camZ);
		double px = camX + 37.123456, py = camY - 3.5, pz = camZ + 11.987654;
		float[] rel = {
			ParticleSnapshotLayout.relative(px, ax), ParticleSnapshotLayout.relative(py, ay), ParticleSnapshotLayout.relative(pz, az),
			ParticleSnapshotLayout.relative(px, ax), ParticleSnapshotLayout.relative(py, ay), ParticleSnapshotLayout.relative(pz, az)
		};
		float[] offset = {(float) (ax - camX), (float) (ay - camY), (float) (az - camZ)};
		float[] out = new float[5];
		ParticleSnapshotLayout.corner(rel, 0f, 0f, 0f, new float[] {0f, 1f, 0f, 1f}, offset, new float[] {0f, 0f, 0f, 1f}, 0.5f, 0, out);
		// The CPU path writes (float) (x - camX); a raw float world coordinate would be off by metres.
		assertEquals((float) (px - camX), out[0], 1e-5f);
		assertEquals((float) (py - camY), out[1], 1e-5f);
		assertEquals((float) (pz - camZ), out[2], 1e-5f);
		assertTrue(Math.abs((float) px - px) > 0.05, "float world coordinates would have lost precision");
	}

	@Test
	void interpolatesPositionsWithThePartialTick() {
		float[] rel = {1f, 2f, 3f, 2f, 4f, 7f};
		float[] out = new float[5];
		ParticleSnapshotLayout.corner(rel, 0f, 0f, 0f, new float[] {0f, 1f, 0f, 1f}, new float[3], new float[] {0f, 0f, 0f, 1f}, 0.25f, 0, out);
		assertEquals(1.25f, out[0]);
		assertEquals(2.5f, out[1]);
		assertEquals(4f, out[2]);
	}

	@Test
	void cornersAndUvsFollowTheVanillaQuadOrder() {
		float[] rel = new float[6];
		float[] uv = {0.1f, 0.2f, 0.3f, 0.4f};
		float[] identity = {0f, 0f, 0f, 1f};
		float[][] expected = {{1f, -1f, 0.2f, 0.4f}, {1f, 1f, 0.2f, 0.3f}, {-1f, 1f, 0.1f, 0.3f}, {-1f, -1f, 0.1f, 0.4f}};
		float[] out = new float[5];
		for (int corner = 0; corner < 4; corner++) {
			ParticleSnapshotLayout.corner(rel, 0f, 0f, 1f, uv, new float[3], identity, 0f, corner, out);
			assertEquals(expected[corner][0], out[0], "x " + corner);
			assertEquals(expected[corner][1], out[1], "y " + corner);
			assertEquals(0f, out[2], "z " + corner);
			assertEquals(expected[corner][2], out[3], "u " + corner);
			assertEquals(expected[corner][3], out[4], "v " + corner);
		}
	}

	@Test
	void zeroRollIgnoresThePreviousRollLikeVanilla() {
		float[] rel = new float[6];
		float[] uv = {0f, 1f, 0f, 1f};
		float[] identity = {0f, 0f, 0f, 1f};
		float[] a = new float[5];
		float[] b = new float[5];
		ParticleSnapshotLayout.corner(rel, 1.3f, 0f, 1f, uv, new float[3], identity, 0.5f, 0, a);
		ParticleSnapshotLayout.corner(rel, 0f, 0f, 1f, uv, new float[3], identity, 0.5f, 0, b);
		assertEquals(b[0], a[0]);
		assertEquals(b[1], a[1]);
		// Non-zero roll rotates by the interpolated angle: a quarter turn maps (+1,-1) to (+1,+1).
		ParticleSnapshotLayout.corner(rel, 0f, (float) Math.PI, 1f, uv, new float[3], identity, 0.5f, 0, a);
		assertEquals(1f, a[0], 1e-6f);
		assertEquals(1f, a[1], 1e-6f);
	}

	@Test
	void flameTermsMatchTheVanillaFormulas() {
		int packed = ParticleSnapshotLayout.packTerms(3, 7, 20);
		assertEquals(3, packed & 3);
		assertEquals(7, (packed >>> 2) & ParticleSnapshotLayout.MAX_TERM_AGE);
		assertEquals(20, packed >>> 17);
		float f = (7 + 0.5f) / 20;
		assertEquals(0.2f * (1.0F - f * f * 0.5F), ParticleSnapshotLayout.flameSize(0.2f, 7, 20, 0.5f));
		int base = 0x00A00030;
		int block = Math.min((base & 255) + (int) (f * 240.0F), 240);
		assertEquals(block | (0xA0 << 16), ParticleSnapshotLayout.flameLight(base, 7, 20, 0.5f));
		assertEquals(240 | (0xA0 << 16), ParticleSnapshotLayout.flameLight(base, 30, 20, 0f), "emission clamps at full");
	}

	@Test
	void largeTickStepsKeepTheCpuPath() {
		assertTrue(ParticleSnapshotLayout.smallStep(0, 0, 0, 1, -1, 0.5));
		assertFalse(ParticleSnapshotLayout.smallStep(0, 0, 0, 1.01, 0, 0));
	}
}
