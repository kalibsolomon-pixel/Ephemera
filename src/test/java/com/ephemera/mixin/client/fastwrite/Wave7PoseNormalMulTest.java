package com.ephemera.mixin.client.fastwrite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.vertex.PoseStack;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.SplittableRandom;
import org.joml.Matrix3f;
import org.joml.Matrix3fc;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Quaternionf;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Covers the Wave 7A {@link PoseStackPoseFastMixin} copy-free normal multiply: for randomized
 * orthonormal transforms (rotations, axis reflections, compositions, with translations) the
 * redirected pair must leave {@code normal} bit-identical to vanilla's
 * {@code normal.mul(new Matrix3f(m))}, and the foreign-mixin gate must restore the real copy.
 */
final class Wave7PoseNormalMulTest {
	private static final int SAMPLES = 20_000;

	private PoseStackPoseFastMixin mixin;
	private int previousGate;

	@BeforeEach
	void createMixin() throws Exception {
		mixin = new PoseStackPoseFastMixin() {};
		previousGate = gateField().getInt(null);
		gateField().setInt(null, 1); // pretend the foreign-mixin scan already passed
	}

	@AfterEach
	void restoreGate() throws Exception {
		gateField().setInt(null, previousGate);
	}

	private static Field gateField() throws Exception {
		Field f = PoseStackPoseFastMixin.class.getDeclaredField("ephemera$fastGate");
		f.setAccessible(true);
		return f;
	}

	private Matrix3f skipCopy(Matrix4fc m) throws Exception {
		Method handler = PoseStackPoseFastMixin.class.getDeclaredMethod("ephemera$skipUpper3x3Copy", Matrix4fc.class);
		handler.setAccessible(true);
		return (Matrix3f) handler.invoke(mixin, m);
	}

	private Matrix3f mulRedirect(Matrix3f normal, Matrix3fc right, Matrix4fc m) throws Exception {
		Method handler = PoseStackPoseFastMixin.class.getDeclaredMethod(
			"ephemera$mulUpper3x3", Matrix3f.class, Matrix3fc.class, Matrix4fc.class);
		handler.setAccessible(true);
		return (Matrix3f) handler.invoke(mixin, normal, right, m);
	}

	/** Runs the two redirected instructions exactly as the patched {@code mulPose} does. */
	private Matrix3f patchedMul(Matrix3f normal, Matrix4fc m) throws Exception {
		return mulRedirect(normal, skipCopy(m), m);
	}

	private static Quaternionf randomRotation(SplittableRandom rnd) {
		return new Quaternionf(
			(float) rnd.nextDouble(-1, 1), (float) rnd.nextDouble(-1, 1),
			(float) rnd.nextDouble(-1, 1), (float) rnd.nextDouble(-1, 1)).normalize();
	}

	private static Matrix4f randomOrthonormal(SplittableRandom rnd) {
		Matrix4f m = new Matrix4f().rotation(randomRotation(rnd));
		switch (rnd.nextInt(4)) {
			case 0 -> { } // pure rotation
			case 1 -> m.scale(rnd.nextBoolean() ? -1 : 1, rnd.nextBoolean() ? -1 : 1, -1); // reflection
			case 2 -> m.rotate(randomRotation(rnd)).rotate(randomRotation(rnd)); // composed rotations
			default -> m.scale(-1, 1, 1).rotate(randomRotation(rnd)); // reflection composed with rotation
		}
		if (rnd.nextBoolean()) {
			m.translateLocal((float) rnd.nextDouble(-64, 64), (float) rnd.nextDouble(-64, 64), (float) rnd.nextDouble(-64, 64));
		}
		return m;
	}

	private static Matrix3f randomNormal(SplittableRandom rnd) {
		return switch (rnd.nextInt(3)) {
			case 0 -> new Matrix3f();
			case 1 -> new Matrix3f().rotation(randomRotation(rnd));
			// Non-orthonormal normals arise after non-uniform scales; stress every rounding path.
			default -> new Matrix3f(
				(float) rnd.nextDouble(-3, 3), (float) rnd.nextDouble(-3, 3), (float) rnd.nextDouble(-3, 3),
				(float) rnd.nextDouble(-3, 3), (float) rnd.nextDouble(-3, 3), (float) rnd.nextDouble(-3, 3),
				(float) rnd.nextDouble(-3, 3), (float) rnd.nextDouble(-3, 3), (float) rnd.nextDouble(-3, 3));
		};
	}

	private static void assertBitIdentical(Matrix3fc expected, Matrix3fc actual, String context) {
		float[] e = expected.get(new float[9]);
		float[] a = actual.get(new float[9]);
		for (int i = 0; i < 9; i++) {
			assertEquals(Float.floatToRawIntBits(e[i]), Float.floatToRawIntBits(a[i]),
				context + ": element " + i + " expected " + e[i] + " but was " + a[i]);
		}
	}

	@Test
	void randomizedOrthonormalTransformsAreBitIdentical() throws Exception {
		SplittableRandom rnd = new SplittableRandom(0x5eed7a11L);
		for (int i = 0; i < SAMPLES; i++) {
			Matrix4f m = randomOrthonormal(rnd);
			Matrix3f start = randomNormal(rnd);
			Matrix3f expected = new Matrix3f(start).mul(new Matrix3f(m));
			Matrix3f actual = new Matrix3f(start);
			assertSame(actual, patchedMul(actual, m), "the redirect must return the receiver like Matrix3f.mul");
			assertBitIdentical(expected, actual, "sample " + i);
		}
	}

	@Test
	void matchesVanillaPoseMulPoseOnTheOrthonormalBranch() throws Exception {
		SplittableRandom rnd = new SplittableRandom(0x0a7e5L);
		for (int i = 0; i < 2_000; i++) {
			// rotation() tags the matrix orthonormal, so vanilla takes the new Matrix3f(m) branch.
			Matrix4f m = new Matrix4f().rotation(randomRotation(rnd))
				.translateLocal((float) rnd.nextDouble(-8, 8), 0.5f, (float) rnd.nextDouble(-8, 8));
			assertTrue((m.properties() & Matrix4fc.PROPERTY_ORTHONORMAL) != 0);

			PoseStack.Pose vanilla = new PoseStack().last();
			vanilla.rotate(randomRotation(rnd));
			Matrix3f before = new Matrix3f(vanilla.normal());
			vanilla.mulPose(m); // unpatched in unit tests: this is MC's own code path

			Matrix3f actual = new Matrix3f(before);
			patchedMul(actual, m);
			assertBitIdentical(vanilla.normal(), actual, "pose sample " + i);
		}
	}

	@Test
	void foreignMixinGateKeepsTheRealCopy() throws Exception {
		Matrix4f m = new Matrix4f().rotationXYZ(0.3f, -1.1f, 2.0f);
		Matrix3f marker = skipCopy(m);
		assertSame(marker, skipCopy(new Matrix4f().rotationY(0.7f)), "the fast path lends one shared marker");

		gateField().setInt(null, 0); // foreign mixins merged into PoseStack.Pose
		Matrix3f copy = skipCopy(m);
		assertNotSame(marker, copy, "foreign-mixin installs must get a real upper-3x3 copy");
		assertBitIdentical(new Matrix3f(m), copy, "vanilla copy");

		Matrix3f start = new Matrix3f().rotationZ(0.4f);
		Matrix3f expected = new Matrix3f(start).mul(new Matrix3f(m));
		Matrix3f actual = new Matrix3f(start);
		mulRedirect(actual, copy, m);
		assertBitIdentical(expected, actual, "non-marker operands take vanilla Matrix3f.mul");
		assertBitIdentical(new Matrix3f(), marker, "the shared marker is never written");
	}
}
