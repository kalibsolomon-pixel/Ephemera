package com.ephemera.mixin.client.terrain;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import net.minecraft.client.renderer.culling.Frustum;
import org.joml.FrustumIntersection;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;

final class WaveLFrustumReuseTest {
	@Test
	void recalculateMatchesFreshFrustumBitForBitWithoutReallocatingViewVector() throws Exception {
		FrustumFastMixin mixin = new FrustumFastMixin() {};
		Field intersectionField = FrustumFastMixin.class.getDeclaredField("intersection");
		Field matrixField = FrustumFastMixin.class.getDeclaredField("matrix");
		Field viewVectorField = FrustumFastMixin.class.getDeclaredField("viewVector");
		Field camXField = FrustumFastMixin.class.getDeclaredField("camX");
		Field camYField = FrustumFastMixin.class.getDeclaredField("camY");
		Field camZField = FrustumFastMixin.class.getDeclaredField("camZ");
		intersectionField.setAccessible(true);
		matrixField.setAccessible(true);
		viewVectorField.setAccessible(true);
		camXField.setAccessible(true);
		camYField.setAccessible(true);
		camZField.setAccessible(true);

		Matrix4f matrix = new Matrix4f();
		FrustumIntersection intersection = new FrustumIntersection();
		intersectionField.set(mixin, intersection);
		matrixField.set(mixin, matrix);
		Vector4f initialViewVec = new Vector4f();
		viewVectorField.set(mixin, initialViewVec);

		Field vanillaMatrixField = Frustum.class.getDeclaredField("matrix");
		Field vanillaViewVecField = Frustum.class.getDeclaredField("viewVector");
		vanillaMatrixField.setAccessible(true);
		vanillaViewVecField.setAccessible(true);

		Matrix4f proj = new Matrix4f().perspective((float) Math.toRadians(90.0), 16f / 9f, 0.05f, 256.0f);
		for (int frame = 0; frame < 5; frame++) {
			Matrix4f mv = new Matrix4f()
				.rotateX(0.15f * frame - 0.3f)
				.rotateY(0.4f * frame)
				.rotateZ(0.05f * frame);
			double cx = 100.25 + frame * 3.5;
			double cy = 64.5 - frame * 1.25;
			double cz = -42.75 + frame * 2.0;

			mixin.ephemera$recalculate(mv, proj);
			camXField.setDouble(mixin, cx);
			camYField.setDouble(mixin, cy);
			camZField.setDouble(mixin, cz);

			// View vector instance must be mutated in place, never reallocated.
			assertSame(initialViewVec, viewVectorField.get(mixin));

			Frustum fresh = new Frustum(mv, proj);
			fresh.prepare(cx, cy, cz);

			assertEquals(vanillaMatrixField.get(fresh), matrixField.get(mixin));
			assertEquals(vanillaViewVecField.get(fresh), viewVectorField.get(mixin));

			// Verify cube/point tests agree with JOML intersection across sample boxes.
			for (int i = -2; i <= 2; i++) {
				double bx = cx + i * 12.0;
				double by = cy + (i % 2) * 4.0;
				double bz = cz - 18.0 + i * 6.0;
				int expected = fresh.cubeInFrustum(
					new net.minecraft.world.level.levelgen.structure.BoundingBox(
						(int) bx, (int) by, (int) bz, (int) bx + 4, (int) by + 4, (int) bz + 4));
				int actual = mixin.cubeInFrustum(
					(int) bx, (int) by, (int) bz, (int) bx + 5, (int) by + 5, (int) bz + 5);
				assertEquals(expected, actual);
				assertEquals(fresh.pointInFrustum(bx, by, bz), mixin.pointInFrustum(bx, by, bz));
			}
		}
	}

	@Test
	void copyViewVectorOnSetCopiesByValueWithoutAliasing() throws Exception {
		FrustumFastMixin mixin = new FrustumFastMixin() {};
		Field viewVectorField = FrustumFastMixin.class.getDeclaredField("viewVector");
		viewVectorField.setAccessible(true);
		Method copyMethod = FrustumFastMixin.class.getDeclaredMethod(
			"ephemera$copyViewVectorOnSet", Frustum.class, Vector4f.class);
		copyMethod.setAccessible(true);

		Vector4f source = new Vector4f(1.0f, 2.0f, 3.0f, 4.0f);

		// Null target (new Frustum(other) copy constructor path): allocates distinct copy.
		copyMethod.invoke(mixin, null, source);
		Vector4f allocated = (Vector4f) viewVectorField.get(mixin);
		assertNotNull(allocated);
		assertNotSame(source, allocated);
		assertEquals(source, allocated);

		// Existing target (CameraRenderState.cullFrustum.set(...) path): copies in-place.
		source.set(-5.0f, 6.5f, -7.25f, 8.0f);
		copyMethod.invoke(mixin, null, source);
		Vector4f reused = (Vector4f) viewVectorField.get(mixin);
		assertSame(allocated, reused);
		assertEquals(source, reused);

		// Mutating source later must not leak into target.
		source.set(99.0f, 99.0f, 99.0f, 99.0f);
		assertEquals(new Vector4f(-5.0f, 6.5f, -7.25f, 8.0f), reused);
	}
}
