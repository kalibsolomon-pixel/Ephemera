package com.ephemera.mixin.client.terrain;

import com.ephemera.render.terrain.FrustumFastCube;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.world.phys.AABB;
import org.joml.FrustumIntersection;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector4f;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Caches the 6 Gribb-Hartmann frustum plane equations directly in primitive fields on {@link Frustum}
 * and accelerates:
 * <ul>
 *   <li>{@link #isVisible(AABB)}: tests only the 6 p-vertices (half the dot products of vanilla's
 *       {@code intersectAab}, which needlessly also tests all 6 n-vertices).</li>
 *   <li>{@link #cubeInFrustum}: inline FMA plane tests that skip remaining n-vertex checks as soon
 *       as the box is known not to be fully inside, matching JOML's exact {@code -2 / -1 / 0..5}
 *       return codes.</li>
 *   <li>{@link #pointInFrustum}: inline FMA 6-plane test with zero indirection.</li>
 *   <li>{@link #ephemera$intersectsCube}: 1-pass branchless 6-FMA cube-vs-frustum test using
 *       precomputed {@code |a| + |b| + |c|} plane L1 norms.</li>
 * </ul>
 */
@Mixin(Frustum.class)
abstract class FrustumFastMixin implements FrustumFastCube {
	@Shadow @Final private FrustumIntersection intersection;
	@Shadow @Final private Matrix4f matrix;
	@Shadow private Vector4f viewVector;
	@Shadow private double camX;
	@Shadow private double camY;
	@Shadow private double camZ;

	@Unique private float ep$nxX, ep$nxY, ep$nxZ, ep$nxW, ep$nxAbs;
	@Unique private float ep$pxX, ep$pxY, ep$pxZ, ep$pxW, ep$pxAbs;
	@Unique private float ep$nyX, ep$nyY, ep$nyZ, ep$nyW, ep$nyAbs;
	@Unique private float ep$pyX, ep$pyY, ep$pyZ, ep$pyW, ep$pyAbs;
	@Unique private float ep$nzX, ep$nzY, ep$nzZ, ep$nzW, ep$nzAbs;
	@Unique private float ep$pzX, ep$pzY, ep$pzZ, ep$pzW, ep$pzAbs;
	@Unique private boolean ep$finite;

	@Inject(method = "offsetToFullyIncludeCameraCube", at = @At("HEAD"), cancellable = true)
	private void ephemera$guardDegenerateFrustumOffset(int step, CallbackInfoReturnable<Frustum> cir) {
		// On OpenGL window minimize (0x0 viewport), projection has aspect 0/0 = NaN so vanilla's
		// while (intersectAab(...) != -2) loop never terminates. Exit immediately on non-finite planes.
		Vector4f v = this.viewVector;
		if (!this.ep$finite || v == null
			|| !Float.isFinite(v.x()) || !Float.isFinite(v.y()) || !Float.isFinite(v.z())
			|| (v.x() == 0f && v.y() == 0f && v.z() == 0f)) {
			cir.setReturnValue((Frustum) (Object) this);
		}
	}

	@Inject(method = "calculateFrustum", at = @At("TAIL"))
	private void ephemera$extractPlanesOnCalc(Matrix4fc modelView, Matrix4f projection, CallbackInfo ci) {
		ephemera$extractPlanes(this.matrix);
	}

	/**
	 * Vanilla {@code Frustum.set} shallow-copies the {@code viewVector} reference. Copy the
	 * vector's components by value (allocating only for a freshly constructed copy whose field
	 * starts {@code null}) so reusing the camera's {@code cullFrustum} in-place never aliases
	 * {@code CameraRenderState.cullFrustum} or async {@code SectionOcclusionGraph} snapshots.
	 */
	@Redirect(
		method = "set",
		at = @At(
			value = "FIELD",
			target = "Lnet/minecraft/client/renderer/culling/Frustum;viewVector:Lorg/joml/Vector4f;",
			opcode = Opcodes.PUTFIELD
		)
	)
	private void ephemera$copyViewVectorOnSet(Frustum self, Vector4f src) {
		if (src == null) {
			this.viewVector = null;
		} else if (this.viewVector == null) {
			this.viewVector = new Vector4f(src);
		} else {
			this.viewVector.set(src);
		}
	}

	@Inject(method = "set", at = @At("TAIL"))
	private void ephemera$extractPlanesOnSet(Frustum other, CallbackInfo ci) {
		ephemera$extractPlanes(this.matrix);
	}

	@Override
	public void ephemera$recalculate(Matrix4fc modelView, Matrix4f projection) {
		projection.mul(modelView, this.matrix);
		this.intersection.set(this.matrix);
		Vector4f v = this.viewVector;
		if (v == null) {
			v = new Vector4f();
			this.viewVector = v;
		}
		v.set(0.0F, 0.0F, 1.0F, 0.0F);
		this.matrix.transformTranspose(v);
		ephemera$extractPlanes(this.matrix);
	}

	@Unique
	private void ephemera$extractPlanes(Matrix4f m) {
		float m03 = m.m03(), m13 = m.m13(), m23 = m.m23(), m33 = m.m33();
		float m00 = m.m00(), m10 = m.m10(), m20 = m.m20(), m30 = m.m30();
		float m01 = m.m01(), m11 = m.m11(), m21 = m.m21(), m31 = m.m31();
		float m02 = m.m02(), m12 = m.m12(), m22 = m.m22(), m32 = m.m32();
		this.ep$nxX = m03 + m00; this.ep$nxY = m13 + m10; this.ep$nxZ = m23 + m20; this.ep$nxW = m33 + m30;
		this.ep$nxAbs = Math.abs(this.ep$nxX) + Math.abs(this.ep$nxY) + Math.abs(this.ep$nxZ);
		this.ep$pxX = m03 - m00; this.ep$pxY = m13 - m10; this.ep$pxZ = m23 - m20; this.ep$pxW = m33 - m30;
		this.ep$pxAbs = Math.abs(this.ep$pxX) + Math.abs(this.ep$pxY) + Math.abs(this.ep$pxZ);
		this.ep$nyX = m03 + m01; this.ep$nyY = m13 + m11; this.ep$nyZ = m23 + m21; this.ep$nyW = m33 + m31;
		this.ep$nyAbs = Math.abs(this.ep$nyX) + Math.abs(this.ep$nyY) + Math.abs(this.ep$nyZ);
		this.ep$pyX = m03 - m01; this.ep$pyY = m13 - m11; this.ep$pyZ = m23 - m21; this.ep$pyW = m33 - m31;
		this.ep$pyAbs = Math.abs(this.ep$pyX) + Math.abs(this.ep$pyY) + Math.abs(this.ep$pyZ);
		this.ep$nzX = m03 + m02; this.ep$nzY = m13 + m12; this.ep$nzZ = m23 + m22; this.ep$nzW = m33 + m32;
		this.ep$nzAbs = Math.abs(this.ep$nzX) + Math.abs(this.ep$nzY) + Math.abs(this.ep$nzZ);
		this.ep$pzX = m03 - m02; this.ep$pzY = m13 - m12; this.ep$pzZ = m23 - m22; this.ep$pzW = m33 - m32;
		this.ep$pzAbs = Math.abs(this.ep$pzX) + Math.abs(this.ep$pzY) + Math.abs(this.ep$pzZ);
		this.ep$finite = Float.isFinite(this.ep$nxAbs) && Float.isFinite(this.ep$pxAbs)
			&& Float.isFinite(this.ep$nyAbs) && Float.isFinite(this.ep$pyAbs)
			&& Float.isFinite(this.ep$nzAbs) && Float.isFinite(this.ep$pzAbs)
			&& Float.isFinite(this.ep$nxW) && Float.isFinite(this.ep$pxW)
			&& Float.isFinite(this.ep$nyW) && Float.isFinite(this.ep$pyW)
			&& Float.isFinite(this.ep$nzW) && Float.isFinite(this.ep$pzW);
	}

	@Override
	public boolean ephemera$intersectsCube(double cx, double cy, double cz, double radius) {
		float fx = (float) (cx - this.camX);
		float fy = (float) (cy - this.camY);
		float fz = (float) (cz - this.camZ);
		float fr = (float) radius;
		// Test near plane first to reject behind-camera boxes immediately; balanced inline FP ops
		// avoid blowing C2's inlining budget on 24 non-intrinsic org.joml.Math.fma wrapper calls.
		return (ep$nzX * fx + ep$nzY * fy) + ((ep$nzZ * fz + ep$nzAbs * fr) + ep$nzW) >= 0f
			&& (ep$nxX * fx + ep$nxY * fy) + ((ep$nxZ * fz + ep$nxAbs * fr) + ep$nxW) >= 0f
			&& (ep$pxX * fx + ep$pxY * fy) + ((ep$pxZ * fz + ep$pxAbs * fr) + ep$pxW) >= 0f
			&& (ep$nyX * fx + ep$nyY * fy) + ((ep$nyZ * fz + ep$nyAbs * fr) + ep$nyW) >= 0f
			&& (ep$pyX * fx + ep$pyY * fy) + ((ep$pyZ * fz + ep$pyAbs * fr) + ep$pyW) >= 0f
			&& (ep$pzX * fx + ep$pzY * fy) + ((ep$pzZ * fz + ep$pzAbs * fr) + ep$pzW) >= 0f;
	}

	@Override
	public void ephemera$copyPlanes(double[] camOut3, float[] planesOut30) {
		camOut3[0] = this.camX;
		camOut3[1] = this.camY;
		camOut3[2] = this.camZ;
		planesOut30[0] = this.ep$nzX;  planesOut30[1] = this.ep$nzY;  planesOut30[2] = this.ep$nzZ;  planesOut30[3] = this.ep$nzW;  planesOut30[4] = this.ep$nzAbs;
		planesOut30[5] = this.ep$nxX;  planesOut30[6] = this.ep$nxY;  planesOut30[7] = this.ep$nxZ;  planesOut30[8] = this.ep$nxW;  planesOut30[9] = this.ep$nxAbs;
		planesOut30[10] = this.ep$pxX; planesOut30[11] = this.ep$pxY; planesOut30[12] = this.ep$pxZ; planesOut30[13] = this.ep$pxW; planesOut30[14] = this.ep$pxAbs;
		planesOut30[15] = this.ep$nyX; planesOut30[16] = this.ep$nyY; planesOut30[17] = this.ep$nyZ; planesOut30[18] = this.ep$nyW; planesOut30[19] = this.ep$nyAbs;
		planesOut30[20] = this.ep$pyX; planesOut30[21] = this.ep$pyY; planesOut30[22] = this.ep$pyZ; planesOut30[23] = this.ep$pyW; planesOut30[24] = this.ep$pyAbs;
		planesOut30[25] = this.ep$pzX; planesOut30[26] = this.ep$pzY; planesOut30[27] = this.ep$pzZ; planesOut30[28] = this.ep$pzW; planesOut30[29] = this.ep$pzAbs;
	}

	@Override
	public boolean ephemera$isVisible(double x0, double y0, double z0, double x1, double y1, double z1) {
		float minX = (float) (x0 - this.camX);
		float minY = (float) (y0 - this.camY);
		float minZ = (float) (z0 - this.camZ);
		float maxX = (float) (x1 - this.camX);
		float maxY = (float) (y1 - this.camY);
		float maxZ = (float) (z1 - this.camZ);
		return (ep$nzX * (ep$nzX < 0f ? minX : maxX) + ep$nzY * (ep$nzY < 0f ? minY : maxY)) + (ep$nzZ * (ep$nzZ < 0f ? minZ : maxZ) + ep$nzW) >= 0f
			&& (ep$nxX * (ep$nxX < 0f ? minX : maxX) + ep$nxY * (ep$nxY < 0f ? minY : maxY)) + (ep$nxZ * (ep$nxZ < 0f ? minZ : maxZ) + ep$nxW) >= 0f
			&& (ep$pxX * (ep$pxX < 0f ? minX : maxX) + ep$pxY * (ep$pxY < 0f ? minY : maxY)) + (ep$pxZ * (ep$pxZ < 0f ? minZ : maxZ) + ep$pxW) >= 0f
			&& (ep$nyX * (ep$nyX < 0f ? minX : maxX) + ep$nyY * (ep$nyY < 0f ? minY : maxY)) + (ep$nyZ * (ep$nyZ < 0f ? minZ : maxZ) + ep$nyW) >= 0f
			&& (ep$pyX * (ep$pyX < 0f ? minX : maxX) + ep$pyY * (ep$pyY < 0f ? minY : maxY)) + (ep$pyZ * (ep$pyZ < 0f ? minZ : maxZ) + ep$pyW) >= 0f
			&& (ep$pzX * (ep$pzX < 0f ? minX : maxX) + ep$pzY * (ep$pzY < 0f ? minY : maxY)) + (ep$pzZ * (ep$pzZ < 0f ? minZ : maxZ) + ep$pzW) >= 0f;
	}

	/**
	 * @author Ephemera
	 * @reason 6-plane p-vertex-only test (skips the 6 n-vertex tests vanilla does via intersectAab).
	 */
	@Overwrite
	public boolean isVisible(AABB box) {
		return ephemera$isVisible(box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ);
	}

	/**
	 * @author Ephemera
	 * @reason Inline 6-plane AABB classification with lazy n-vertex checks (exact JOML return codes).
	 */
	@Overwrite
	public int cubeInFrustum(double x0, double y0, double z0, double x1, double y1, double z1) {
		float minX = (float) (x0 - this.camX);
		float minY = (float) (y0 - this.camY);
		float minZ = (float) (z0 - this.camZ);
		float maxX = (float) (x1 - this.camX);
		float maxY = (float) (y1 - this.camY);
		float maxZ = (float) (z1 - this.camZ);

		// Plane 0: -X (left) — use !(>= 0f) so NaN planes return 0 (outside), matching JOML.
		if (!((ep$nxX * (ep$nxX < 0f ? minX : maxX) + ep$nxY * (ep$nxY < 0f ? minY : maxY)) + (ep$nxZ * (ep$nxZ < 0f ? minZ : maxZ) + ep$nxW) >= 0f)) {
			return 0;
		}
		boolean inside = (ep$nxX * (ep$nxX < 0f ? maxX : minX) + ep$nxY * (ep$nxY < 0f ? maxY : minY)) + (ep$nxZ * (ep$nxZ < 0f ? maxZ : minZ) + ep$nxW) >= 0f;

		// Plane 1: +X (right)
		if (!((ep$pxX * (ep$pxX < 0f ? minX : maxX) + ep$pxY * (ep$pxY < 0f ? minY : maxY)) + (ep$pxZ * (ep$pxZ < 0f ? minZ : maxZ) + ep$pxW) >= 0f)) {
			return 1;
		}
		if (inside) {
			inside = (ep$pxX * (ep$pxX < 0f ? maxX : minX) + ep$pxY * (ep$pxY < 0f ? maxY : minY)) + (ep$pxZ * (ep$pxZ < 0f ? maxZ : minZ) + ep$pxW) >= 0f;
		}

		// Plane 2: -Y (bottom)
		if (!((ep$nyX * (ep$nyX < 0f ? minX : maxX) + ep$nyY * (ep$nyY < 0f ? minY : maxY)) + (ep$nyZ * (ep$nyZ < 0f ? minZ : maxZ) + ep$nyW) >= 0f)) {
			return 2;
		}
		if (inside) {
			inside = (ep$nyX * (ep$nyX < 0f ? maxX : minX) + ep$nyY * (ep$nyY < 0f ? maxY : minY)) + (ep$nyZ * (ep$nyZ < 0f ? maxZ : minZ) + ep$nyW) >= 0f;
		}

		// Plane 3: +Y (top)
		if (!((ep$pyX * (ep$pyX < 0f ? minX : maxX) + ep$pyY * (ep$pyY < 0f ? minY : maxY)) + (ep$pyZ * (ep$pyZ < 0f ? minZ : maxZ) + ep$pyW) >= 0f)) {
			return 3;
		}
		if (inside) {
			inside = (ep$pyX * (ep$pyX < 0f ? maxX : minX) + ep$pyY * (ep$pyY < 0f ? maxY : minY)) + (ep$pyZ * (ep$pyZ < 0f ? maxZ : minZ) + ep$pyW) >= 0f;
		}

		// Plane 4: -Z (near)
		if (!((ep$nzX * (ep$nzX < 0f ? minX : maxX) + ep$nzY * (ep$nzY < 0f ? minY : maxY)) + (ep$nzZ * (ep$nzZ < 0f ? minZ : maxZ) + ep$nzW) >= 0f)) {
			return 4;
		}
		if (inside) {
			inside = (ep$nzX * (ep$nzX < 0f ? maxX : minX) + ep$nzY * (ep$nzY < 0f ? maxY : minY)) + (ep$nzZ * (ep$nzZ < 0f ? maxZ : minZ) + ep$nzW) >= 0f;
		}

		// Plane 5: +Z (far)
		if (!((ep$pzX * (ep$pzX < 0f ? minX : maxX) + ep$pzY * (ep$pzY < 0f ? minY : maxY)) + (ep$pzZ * (ep$pzZ < 0f ? minZ : maxZ) + ep$pzW) >= 0f)) {
			return 5;
		}
		if (inside) {
			inside = (ep$pzX * (ep$pzX < 0f ? maxX : minX) + ep$pzY * (ep$pzY < 0f ? maxY : minY)) + (ep$pzZ * (ep$pzZ < 0f ? maxZ : minZ) + ep$pzW) >= 0f;
		}
		return inside ? -2 : -1;
	}

	/**
	 * @author Ephemera
	 * @reason Inline 6-plane point test.
	 */
	@Overwrite
	public boolean pointInFrustum(double x, double y, double z) {
		float fx = (float) (x - this.camX);
		float fy = (float) (y - this.camY);
		float fz = (float) (z - this.camZ);
		return (ep$nzX * fx + ep$nzY * fy) + (ep$nzZ * fz + ep$nzW) >= 0f
			&& (ep$nxX * fx + ep$nxY * fy) + (ep$nxZ * fz + ep$nxW) >= 0f
			&& (ep$pxX * fx + ep$pxY * fy) + (ep$pxZ * fz + ep$pxW) >= 0f
			&& (ep$nyX * fx + ep$nyY * fy) + (ep$nyZ * fz + ep$nyW) >= 0f
			&& (ep$pyX * fx + ep$pyY * fy) + (ep$pyZ * fz + ep$pyW) >= 0f
			&& (ep$pzX * fx + ep$pzY * fy) + (ep$pzZ * fz + ep$pzW) >= 0f;
	}
}
