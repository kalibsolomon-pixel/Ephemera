package com.ephemera.mixin.client.fastwrite;

import com.ephemera.mixin.ClientMixinIntrospection;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.vertex.PoseStack;
import org.joml.Math;
import org.joml.Matrix3f;
import org.joml.Matrix3fc;
import org.joml.Matrix4fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Removes the {@code new Matrix3f(m)} copy in the orthonormal branch of
 * {@code PoseStack.Pose.mulPose(Matrix4fc)} (identical in MC 26.2 and 26.3), which allocates on
 * every model-part, item and block-entity transform: the copy is replaced by a shared marker and
 * {@code normal.mul(copy)} by JOML's exact {@code Matrix3f.mul(Matrix3fc, Matrix3f)} arithmetic
 * read straight from {@code m}'s upper 3x3, so results are bit-identical.
 *
 * <p>{@code mulPose} also runs on section-compile workers, so no mutable scratch is shared: the
 * marker is never written and only compared by identity. Foreign mixins on {@code PoseStack.Pose}
 * keep the vanilla copy.
 */
@Mixin(PoseStack.Pose.class)
abstract class PoseStackPoseFastMixin {
	private static final String MUL_POSE = "mulPose(Lorg/joml/Matrix4fc;)V";

	@Unique private static final Matrix3f EPHEMERA$UPPER_3X3_MARKER = new Matrix3f();
	@Unique private static int ephemera$fastGate = -1; // -1 = unknown, 1 = allowed, 0 = foreign mixins

	@Unique
	private static boolean ephemera$fastAllowed() {
		int gate = ephemera$fastGate;
		if (gate < 0) {
			gate = ClientMixinIntrospection.hasForeignMethodHooks(PoseStack.Pose.class) ? 0 : 1;
			ephemera$fastGate = gate;
		}
		return gate == 1;
	}

	@Redirect(
		method = MUL_POSE,
		at = @At(value = "NEW", target = "(Lorg/joml/Matrix4fc;)Lorg/joml/Matrix3f;"),
		require = 1
	)
	private Matrix3f ephemera$skipUpper3x3Copy(Matrix4fc m) {
		return ephemera$fastAllowed() ? EPHEMERA$UPPER_3X3_MARKER : new Matrix3f(m);
	}

	@Redirect(
		method = MUL_POSE,
		at = @At(value = "INVOKE", target = "Lorg/joml/Matrix3f;mul(Lorg/joml/Matrix3fc;)Lorg/joml/Matrix3f;"),
		require = 1
	)
	private Matrix3f ephemera$mulUpper3x3(Matrix3f normal, Matrix3fc right, @Local(argsOnly = true) Matrix4fc m) {
		if (right != EPHEMERA$UPPER_3X3_MARKER) {
			return normal.mul(right);
		}
		ephemera$mulUpper3x3InPlace(normal, m);
		return normal;
	}

	/**
	 * {@code normal.mul(new Matrix3f(m))} without the copy: the same {@link Math#fma} nesting and
	 * operand order as JOML 1.10.8/1.10.9 {@code Matrix3f.mul(Matrix3fc, Matrix3f)}, with the right
	 * operand read from {@code m.m00()..m.m22()} exactly as {@code Matrix3f.set(Matrix4fc)} copies it.
	 */
	@Unique
	private static void ephemera$mulUpper3x3InPlace(Matrix3f n, Matrix4fc m) {
		float r00 = m.m00(), r01 = m.m01(), r02 = m.m02();
		float r10 = m.m10(), r11 = m.m11(), r12 = m.m12();
		float r20 = m.m20(), r21 = m.m21(), r22 = m.m22();
		float n00 = n.m00, n01 = n.m01, n02 = n.m02;
		float n10 = n.m10, n11 = n.m11, n12 = n.m12;
		float n20 = n.m20, n21 = n.m21, n22 = n.m22;
		n.set(
			Math.fma(n00, r00, Math.fma(n10, r01, n20 * r02)),
			Math.fma(n01, r00, Math.fma(n11, r01, n21 * r02)),
			Math.fma(n02, r00, Math.fma(n12, r01, n22 * r02)),
			Math.fma(n00, r10, Math.fma(n10, r11, n20 * r12)),
			Math.fma(n01, r10, Math.fma(n11, r11, n21 * r12)),
			Math.fma(n02, r10, Math.fma(n12, r11, n22 * r12)),
			Math.fma(n00, r20, Math.fma(n10, r21, n20 * r22)),
			Math.fma(n01, r20, Math.fma(n11, r21, n21 * r22)),
			Math.fma(n02, r20, Math.fma(n12, r21, n22 * r22)));
	}
}
