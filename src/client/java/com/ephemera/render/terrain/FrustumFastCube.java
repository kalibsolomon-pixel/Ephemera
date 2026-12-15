package com.ephemera.render.terrain;

import org.joml.Matrix4f;
import org.joml.Matrix4fc;

/**
 * Fast 1-pass sphere-cube frustum intersection exposed by {@code FrustumFastMixin}.
 */
public interface FrustumFastCube {
	/**
	 * True when the axis-aligned cube {@code [cx - radius, cx + radius]^3} intersects or lies
	 * inside all 6 frustum planes. Algebraically identical to testing the p-vertex of the cube
	 * against all 6 Gribb-Hartmann planes.
	 */
	boolean ephemera$intersectsCube(double cx, double cy, double cz, double radius);

	/**
	 * Zero-allocation 6-plane p-vertex frustum visibility check for an axis-aligned bounding box
	 * specified by primitive coordinates.
	 */
	boolean ephemera$isVisible(double minX, double minY, double minZ, double maxX, double maxY, double maxZ);

	/**
	 * Snapshots this frustum's own origin ({@code camX, camY, camZ}) into {@code camOut3[0..2]}
	 * and its 6 Gribb-Hartmann planes (near, -X, +X, -Y, +Y, +Z, each as {@code x, y, z, w, abs})
	 * into {@code planesOut30[0..29]} so tight loops can evaluate {@code intersectsCube} in registers.
	 */
	void ephemera$copyPlanes(double[] camOut3, float[] planesOut30);

	/**
	 * Recomputes this frustum in-place from {@code modelView} and {@code projection}, updating
	 * the clip matrix, {@code FrustumIntersection}, {@code viewVector}, and cached planes with
	 * zero allocations.
	 */
	void ephemera$recalculate(Matrix4fc modelView, Matrix4f projection);
}
