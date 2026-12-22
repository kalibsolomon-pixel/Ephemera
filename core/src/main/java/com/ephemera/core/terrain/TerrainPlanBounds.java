package com.ephemera.core.terrain;

/**
 * Render-thread bounds for reusing a terrain plan. Fog tests use the same
 * expanded boxes as the indexed path. Record which fog term rejected each
 * section so a camera move cannot bring omitted geometry back into view.
 */
public final class TerrainPlanBounds {
	public static final double MOVE_PADDING = 0.25;
	public static final double FOG_PADDING = 1.0 + MOVE_PADDING;
	private double x, y, z;
	private double rd, env, rdSq, envSq;
	private double horizontalSq, vertical, sphericalSq;
	private boolean directional;
	private int culled;

	public void begin(double x, double y, double z, boolean fog, float environmentalEnd, float renderDistanceEnd) {
		this.x = x;
		this.y = y;
		this.z = z;
		env = fog && environmentalEnd < Float.MAX_VALUE ? Math.max(0, environmentalEnd) : Double.POSITIVE_INFINITY;
		rd = fog && renderDistanceEnd < Float.MAX_VALUE ? Math.max(0, renderDistanceEnd) : Double.POSITIVE_INFINITY;
		envSq = env * env;
		rdSq = rd * rd;
		horizontalSq = vertical = sphericalSq = Double.POSITIVE_INFINITY;
		culled = 0;
	}

	public boolean fogEnabled() {
		return Double.isFinite(rd) || Double.isFinite(env);
	}

	private static double distance(int origin, double camera) {
		return Math.max(0.0, Math.abs((origin + 8.0) - camera) - (8.0 + FOG_PADDING));
	}

	public boolean cull(int ox, int oy, int oz) {
		double dx = distance(ox, x), dz = distance(oz, z);
		double h = dx * dx + dz * dz;
		if (h >= rdSq) {
			horizontalSq = Math.min(horizontalSq, h);
		} else {
			double dy = distance(oy, y);
			if (dy >= rd) {
				vertical = Math.min(vertical, dy);
			} else {
				double s = h + dy * dy;
				if (!(s >= envSq)) return false;
				sphericalSq = Math.min(sphericalSq, s);
			}
		}
		culled++;
		return true;
	}

	public int culled() {
		return culled;
	}

	/** Finalize once per build, keeping square roots out of both hot loops. */
	public void finish(boolean usedCpuDirectionalCulling) {
		directional = usedCpuDirectionalCulling;
		if (directional || culled == 0) return;
		horizontalSq = clearanceSquared(horizontalSq, rd);
		sphericalSq = clearanceSquared(sphericalSq, env);
		if (Double.isFinite(vertical)) vertical = Math.max(0.0, vertical - rd - 1e-6);
	}

	private static double clearanceSquared(double nearestSq, double end) {
		if (!Double.isFinite(nearestSq)) return Double.POSITIVE_INFINITY;
		double margin = Math.max(0.0, Math.sqrt(nearestSq) - end - 1e-6);
		return margin * margin;
	}

	/** The caller checks fog parameters, visibility membership and mesh epochs separately. */
	public boolean allows(double cameraX, double cameraY, double cameraZ) {
		if (!directional && culled == 0) return true;
		// The expanded box already accounts for the first quarter block on
		// each axis. Any remaining displacement can reduce a distance by at
		// most its length in the corresponding metric (triangle inequality).
		double dx = Math.abs(cameraX - x) - MOVE_PADDING;
		double dy = Math.abs(cameraY - y) - MOVE_PADDING;
		double dz = Math.abs(cameraZ - z) - MOVE_PADDING;
		if (dx <= 0 && dy <= 0 && dz <= 0) return true;
		if (directional) return false;
		dx = Math.max(0, dx);
		dy = Math.max(0, dy);
		dz = Math.max(0, dz);
		double h = dx * dx + dz * dz;
		return h <= horizontalSq && dy <= vertical && h + dy * dy <= sphericalSq;
	}
}
