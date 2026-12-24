package com.ephemera.render.culling;

/**
 * Per-entity front cache for the shared, direct-mapped sweep table. A visible result can
 * conservatively skip culling for the tick. Hiding still requires the complete proof, including
 * the quarter-block camera cell and outward-rounded swept bounds, after live exclusions.
 */
public final class EntitySweepMemo {
	private long tick = Long.MIN_VALUE, terrain, block;
	private int cx, cy, cz, ax, ay, az, bx, by, bz;
	private double ex, ey, ez, ox, oy, oz;
	private float bbW, bbH;
	private boolean hidden, exactValid, shadowsOn;

	boolean matches(long tick, long terrain, long block, int cx, int cy, int cz) {
		return this.tick == tick && this.terrain == terrain && this.block == block
			&& this.cx == cx && this.cy == cy && this.cz == cz;
	}

	boolean visible() { return !hidden; }

	boolean matchesExactHidden(double ex, double ey, double ez, double ox, double oy, double oz,
			float bbW, float bbH, boolean shadowsOn) {
		return hidden && exactValid && this.shadowsOn == shadowsOn
			&& this.bbW == bbW && this.bbH == bbH
			&& this.ex == ex && this.ey == ey && this.ez == ez
			&& this.ox == ox && this.oy == oy && this.oz == oz;
	}

	boolean covers(int ax, int ay, int az, int bx, int by, int bz) {
		return hidden && ax >= this.ax && ay >= this.ay && az >= this.az
			&& bx <= this.bx && by <= this.by && bz <= this.bz;
	}

	void put(long tick, long terrain, long block, int cx, int cy, int cz,
			int ax, int ay, int az, int bx, int by, int bz, boolean hidden) {
		this.tick = tick;
		this.terrain = terrain;
		this.block = block;
		this.cx = cx; this.cy = cy; this.cz = cz;
		this.ax = ax; this.ay = ay; this.az = az;
		this.bx = bx; this.by = by; this.bz = bz;
		this.hidden = hidden;
		this.exactValid = false;
	}

	void stampExact(double ex, double ey, double ez, double ox, double oy, double oz,
			float bbW, float bbH, boolean shadowsOn) {
		this.ex = ex; this.ey = ey; this.ez = ez;
		this.ox = ox; this.oy = oy; this.oz = oz;
		this.bbW = bbW; this.bbH = bbH;
		this.shadowsOn = shadowsOn;
		this.exactValid = true;
	}
}
