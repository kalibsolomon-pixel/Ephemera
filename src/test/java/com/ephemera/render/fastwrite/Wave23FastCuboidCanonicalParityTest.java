package com.ephemera.render.fastwrite;

import com.ephemera.core.render.VertexPacking;
import java.nio.ByteBuffer;
import java.util.EnumSet;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.core.Direction;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

import static java.lang.Float.floatToRawIntBits;
import static org.joml.Math.fma;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class Wave23FastCuboidCanonicalParityTest {
	@Test
	void detectsCanonicalUnmirroredMirroredAndNonCanonicalCubes() {
		ModelPart.Cube unmirrored = new ModelPart.Cube(
			4, 8, -2.0f, -3.0f, -4.0f, 4.0f, 6.0f, 8.0f,
			0.25f, 0.25f, 0.25f, false, 64.0f, 64.0f, EnumSet.allOf(Direction.class));
		CompiledCuboid compiledUnmirrored = CompiledCuboid.compile(unmirrored.polygons);
		assertNotNull(compiledUnmirrored);
		assertEquals(CompiledCuboid.CANONICAL_UNMIRRORED_6, compiledUnmirrored.canonicalKind);

		ModelPart.Cube mirrored = new ModelPart.Cube(
			4, 8, -2.0f, -3.0f, -4.0f, 4.0f, 6.0f, 8.0f,
			0.25f, 0.25f, 0.25f, true, 64.0f, 64.0f, EnumSet.allOf(Direction.class));
		CompiledCuboid compiledMirrored = CompiledCuboid.compile(mirrored.polygons);
		assertNotNull(compiledMirrored);
		assertEquals(CompiledCuboid.CANONICAL_MIRRORED_6, compiledMirrored.canonicalKind);

		ModelPart.Cube partial = new ModelPart.Cube(
			0, 0, 0.0f, 0.0f, 0.0f, 4.0f, 4.0f, 4.0f,
			0.0f, 0.0f, 0.0f, false, 64.0f, 64.0f, EnumSet.of(Direction.NORTH, Direction.SOUTH));
		CompiledCuboid compiledPartial = CompiledCuboid.compile(partial.polygons);
		assertNotNull(compiledPartial);
		assertEquals(CompiledCuboid.CANONICAL_NONE, compiledPartial.canonicalKind);

		ModelPart.Cube zeroThick = new ModelPart.Cube(
			0, 0, 0.0f, 0.0f, 0.0f, 0.0f, 4.0f, 4.0f,
			0.0f, 0.0f, 0.0f, false, 64.0f, 64.0f, EnumSet.allOf(Direction.class));
		CompiledCuboid compiledZero = CompiledCuboid.compile(zeroThick.polygons);
		assertNotNull(compiledZero);
		assertEquals(CompiledCuboid.CANONICAL_NONE, compiledZero.canonicalKind);
	}

	@Test
	void canonicalEmittersMatchGeneralLoopBitForBit() {
		verifyCubeParity(false);
		verifyCubeParity(true);
	}

	@Test
	void packedUvsRemappedMatchesFmaBitForBitAndCachesMru() {
		ModelPart.Cube cube = new ModelPart.Cube(
			0, 0, -4.0f, 0.0f, -4.0f, 8.0f, 8.0f, 8.0f,
			0.0f, 0.0f, 0.0f, false, 64.0f, 64.0f, EnumSet.allOf(Direction.class));
		CompiledCuboid c = CompiledCuboid.compile(cube.polygons);
		assertNotNull(c);

		float u0 = 0.125f, du = 0.25f, v0 = 0.0625f, dv = 0.5f;
		long[] remappedA = c.packedUvsRemapped(u0, du, v0, dv);
		assertEquals(c.packedUvs.length, remappedA.length);
		for (int i = 0; i < remappedA.length; i++) {
			float expectedU = fma(c.uvs[i * 2], du, u0);
			float expectedV = fma(c.uvs[i * 2 + 1], dv, v0);
			long expectedPacked = (floatToRawIntBits(expectedU) & 0xFFFFFFFFL)
				| ((long) floatToRawIntBits(expectedV) << 32);
			assertEquals(expectedPacked, remappedA[i], "Packed remapped UV mismatch at vertex " + i);
		}
		// Slot 0 MRU hit returns exact cached array.
		org.junit.jupiter.api.Assertions.assertSame(remappedA, c.packedUvsRemapped(u0, du, v0, dv));
		// Second distinct sprite populates slot 0 and keeps first in slot 1 (e.g. normal vs ender chest).
		long[] remappedB = c.packedUvsRemapped(0.5f, 0.125f, 0.25f, 0.25f);
		org.junit.jupiter.api.Assertions.assertNotSame(remappedA, remappedB);
		org.junit.jupiter.api.Assertions.assertSame(remappedA, c.packedUvsRemapped(u0, du, v0, dv));
		org.junit.jupiter.api.Assertions.assertSame(remappedB, c.packedUvsRemapped(0.5f, 0.125f, 0.25f, 0.25f));
		// Signed zero vs +0.0f distinguishes raw float bits cleanly.
		long[] negZero = c.packedUvsRemapped(-0.0f, du, v0, dv);
		org.junit.jupiter.api.Assertions.assertNotSame(remappedA, negZero);
	}

	private static void verifyCubeParity(boolean mirror) {
		ModelPart.Cube cube = new ModelPart.Cube(
			12, 16, -3.5f, -5.0f, -2.25f, 7.0f, 10.0f, 4.5f,
			0.5f, 0.25f, 0.125f, mirror, 64.0f, 32.0f, EnumSet.allOf(Direction.class));
		CompiledCuboid c = CompiledCuboid.compile(cube.polygons);
		assertNotNull(c);
		assertEquals(mirror ? CompiledCuboid.CANONICAL_MIRRORED_6 : CompiledCuboid.CANONICAL_UNMIRRORED_6, c.canonicalKind);

		Matrix4f m = new Matrix4f()
			.translate(1.25f, -2.5f, 3.75f)
			.rotateXYZ(0.35f, -0.75f, 0.2f)
			.scale(0.95f, 1.05f, 0.85f);
		Matrix3f nm = new Matrix3f();
		m.normal(nm);

		float cx0 = fma(m.m00(), c.x0, fma(m.m10(), c.y0, fma(m.m20(), c.z0, m.m30())));
		float cy0 = fma(m.m01(), c.x0, fma(m.m11(), c.y0, fma(m.m21(), c.z0, m.m31())));
		float cz0 = fma(m.m02(), c.x0, fma(m.m12(), c.y0, fma(m.m22(), c.z0, m.m32())));
		float exX = m.m00() * c.dx, exY = m.m01() * c.dx, exZ = m.m02() * c.dx;
		float eyX = m.m10() * c.dy, eyY = m.m11() * c.dy, eyZ = m.m12() * c.dy;
		float ezX = m.m20() * c.dz, ezY = m.m21() * c.dz, ezZ = m.m22() * c.dz;

		int color = 0xCC9966FF;
		int overlay = 0x000A0003;
		int light = 0x00F000E0;
		long colorHi = ((long) FastVertexBuffer.packColor(color)) << 32;
		long overlayAndLight = (FastVertexBuffer.packUv(overlay) & 0xFFFFFFFFL)
			| ((long) FastVertexBuffer.packUv(light) << 32);

		int[] normals = new int[6];
		Vector3f tmp = new Vector3f();
		normals[CompiledCuboid.POS_X] = packNormalized(nm.m00(), nm.m01(), nm.m02(), tmp);
		normals[CompiledCuboid.NEG_X] = FastVertexTransforms.negatePackedNormal(normals[CompiledCuboid.POS_X]);
		normals[CompiledCuboid.POS_Y] = packNormalized(nm.m10(), nm.m11(), nm.m12(), tmp);
		normals[CompiledCuboid.NEG_Y] = FastVertexTransforms.negatePackedNormal(normals[CompiledCuboid.POS_Y]);
		normals[CompiledCuboid.POS_Z] = packNormalized(nm.m20(), nm.m21(), nm.m22(), tmp);
		normals[CompiledCuboid.NEG_Z] = FastVertexTransforms.negatePackedNormal(normals[CompiledCuboid.POS_Z]);

		int totalBytes = 24 * 36;
		ByteBuffer expected = MemoryUtil.memAlloc(totalBytes);
		ByteBuffer actual = MemoryUtil.memAlloc(totalBytes);
		try {
			long expAddr = MemoryUtil.memAddress(expected);
			long actAddr = MemoryUtil.memAddress(actual);
			// Reference general corner-table emission.
			float p1x = cx0 + exX, p1y = cy0 + exY, p1z = cz0 + exZ;
			float p2x = cx0 + eyX, p2y = cy0 + eyY, p2z = cz0 + eyZ;
			float p3x = p1x + eyX, p3y = p1y + eyY, p3z = p1z + eyZ;
			long[] pxy = {
				packPair(cx0, cy0), packPair(p1x, p1y), packPair(p2x, p2y), packPair(p3x, p3y),
				packPair(cx0 + ezX, cy0 + ezY), packPair(p1x + ezX, p1y + ezY),
				packPair(p2x + ezX, p2y + ezY), packPair(p3x + ezX, p3y + ezY)
			};
			long[] pzc = {
				packZColor(cz0, colorHi), packZColor(p1z, colorHi), packZColor(p2z, colorHi), packZColor(p3z, colorHi),
				packZColor(cz0 + ezZ, colorHi), packZColor(p1z + ezZ, colorHi),
				packZColor(p2z + ezZ, colorHi), packZColor(p3z + ezZ, colorHi)
			};
			long writeAddr = expAddr;
			for (int f = 0, puvOff = 0; f < 6; f++, puvOff += 4) {
				int normal = normals[c.normalCodes[f]];
				int pack = c.cornerPacks[f];
				for (int corner = 0; corner < 4; corner++, writeAddr += 36L) {
					int idx = (pack >>> (corner * 4)) & 7;
					FastVertexBuffer.vertexEntityPacked(writeAddr, pxy[idx], pzc[idx], c.packedUvs[puvOff + corner], overlayAndLight, normal);
				}
			}

			if (mirror) {
				FastCuboidWriter.emitCanonicalMirrored6Entity(actAddr, c.packedUvs, cx0, cy0, cz0,
					exX, exY, exZ, eyX, eyY, eyZ, ezX, ezY, ezZ, colorHi, overlayAndLight,
					normals[CompiledCuboid.POS_X], normals[CompiledCuboid.NEG_X],
					normals[CompiledCuboid.POS_Y], normals[CompiledCuboid.NEG_Y],
					normals[CompiledCuboid.POS_Z], normals[CompiledCuboid.NEG_Z]);
			} else {
				FastCuboidWriter.emitCanonicalUnmirrored6Entity(actAddr, c.packedUvs, cx0, cy0, cz0,
					exX, exY, exZ, eyX, eyY, eyZ, ezX, ezY, ezZ, colorHi, overlayAndLight,
					normals[CompiledCuboid.POS_X], normals[CompiledCuboid.NEG_X],
					normals[CompiledCuboid.POS_Y], normals[CompiledCuboid.NEG_Y],
					normals[CompiledCuboid.POS_Z], normals[CompiledCuboid.NEG_Z]);
			}

			for (int i = 0; i < totalBytes; i++) {
				assertEquals(expected.get(i), actual.get(i), "Byte mismatch at offset " + i + " (mirror=" + mirror + ")");
			}
		} finally {
			MemoryUtil.memFree(expected);
			MemoryUtil.memFree(actual);
		}
	}

	private static long packPair(float a, float b) {
		return (floatToRawIntBits(a) & 0xFFFFFFFFL) | (((long) floatToRawIntBits(b)) << 32);
	}

	private static long packZColor(float z, long colorHi) {
		return (floatToRawIntBits(z) & 0xFFFFFFFFL) | colorHi;
	}

	private static int packNormalized(float nx, float ny, float nz, Vector3f tmp) {
		tmp.set(nx, ny, nz).normalize();
		return VertexPacking.normal(tmp.x, tmp.y, tmp.z);
	}
}
