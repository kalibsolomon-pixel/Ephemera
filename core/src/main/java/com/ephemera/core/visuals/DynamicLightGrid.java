package com.ephemera.core.visuals;

import java.util.Arrays;

/**
 * Allocation-free spatial hash of dynamic light emitters. Emitters are bucketed into
 * {@value #CELL_SIZE}-block cells; a query visits only the cells its maximum reach touches.
 * Light levels are vanilla-scale (0..15) floats so callers can feed smooth-lighting coords.
 */
public final class DynamicLightGrid {
	public static final int MAX_LEVEL = 15;
	private static final int CELL_SIZE = 16;
	private static final int CELL_SHIFT = 4;
	/** Below this emitter count a flat linear scan avoids 27 spatial-hash lookups per query. */
	private static final int LINEAR_SCAN_THRESHOLD = 16;
	/** For unusually large displacements, scanning all emitters costs less than probing empty cells. */
	private static final double MAX_HASH_PAD = 2 * CELL_SIZE;

	private final int capacity;
	private final double[] xs;
	private final double[] ys;
	private final double[] zs;
	private final double[] vxs;
	private final double[] vys;
	private final double[] vzs;
	private final float[] levels;
	/** Highest level each emitter reaches before the next rebuild; fades only rise toward it. */
	private final float[] peaks;
	private final double[] reachSqs;
	private final double[] distSqs;
	private final int[] next;
	private int count;
	private boolean spatialDirty;
	private boolean hasMotion;
	private double maxDistSq;
	private int maxDistIdx;
	private double minX, minY, minZ;
	private double maxX, maxY, maxZ;
	private double maxVelPad;
	private float maxReach;

	private final long[] cellKeys;
	private final int[] cellHeads;
	private final int tableMask;

	public DynamicLightGrid(int capacity) {
		this.capacity = Math.max(1, capacity);
		this.xs = new double[this.capacity];
		this.ys = new double[this.capacity];
		this.zs = new double[this.capacity];
		this.vxs = new double[this.capacity];
		this.vys = new double[this.capacity];
		this.vzs = new double[this.capacity];
		this.levels = new float[this.capacity];
		this.peaks = new float[this.capacity];
		this.reachSqs = new double[this.capacity];
		this.distSqs = new double[this.capacity];
		this.next = new int[this.capacity];
		int table = Integer.highestOneBit(Math.max(4, this.capacity * 2 - 1)) << 1;
		this.cellKeys = new long[table];
		this.cellHeads = new int[table];
		this.tableMask = table - 1;
		clear();
	}

	public void clear() {
		count = 0;
		spatialDirty = false;
		hasMotion = false;
		maxDistSq = -1.0;
		maxDistIdx = -1;
		minX = Double.POSITIVE_INFINITY;
		minY = Double.POSITIVE_INFINITY;
		minZ = Double.POSITIVE_INFINITY;
		maxX = Double.NEGATIVE_INFINITY;
		maxY = Double.NEGATIVE_INFINITY;
		maxZ = Double.NEGATIVE_INFINITY;
		maxVelPad = 0.0;
		maxReach = 0.0f;
		Arrays.fill(cellHeads, -1);
	}

	public int size() {
		return count;
	}

	/**
	 * Conservative test whether any emitter could light a point on the segment {@code a -> b} at
	 * any partial tick before the grid changes again: each emitter's whole per-tick motion, grown
	 * by the highest level it reaches, is compared with the segment's bounding box. Never returns
	 * {@code false} for a point {@link #lightAt} could light. Allocation-free.
	 */
	public boolean mayReachSegment(double ax, double ay, double az, double bx, double by, double bz) {
		int n = count;
		if (n == 0) {
			return false;
		}
		double sMinX = Math.min(ax, bx), sMaxX = Math.max(ax, bx);
		double sMinY = Math.min(ay, by), sMaxY = Math.max(ay, by);
		double sMinZ = Math.min(az, bz), sMaxZ = Math.max(az, bz);
		for (int e = 0; e < n; e++) {
			double reach = peaks[e];
			double x0 = xs[e], x1 = x0 + vxs[e];
			if (Math.max(x0, x1) + reach <= sMinX || Math.min(x0, x1) - reach >= sMaxX) continue;
			double y0 = ys[e], y1 = y0 + vys[e];
			if (Math.max(y0, y1) + reach <= sMinY || Math.min(y0, y1) - reach >= sMaxY) continue;
			double z0 = zs[e], z1 = z0 + vzs[e];
			if (Math.max(z0, z1) + reach <= sMinZ || Math.min(z0, z1) - reach >= sMaxZ) continue;
			return true;
		}
		return false;
	}

	public boolean isEmpty() {
		return count == 0;
	}

	/** Adds a stationary emitter. Levels outside (0..15] are clamped or ignored; a full grid drops the emitter. */
	public boolean add(double x, double y, double z, int level) {
		return add(x, y, z, (float) level);
	}

	/** Adds a stationary emitter with fractional light level (0..15] for smooth temporal fades. */
	public boolean add(double x, double y, double z, float level) {
		if (!Float.isFinite(level) || level <= 0.001f || count >= capacity) {
			return false;
		}
		int idx = count++;
		float clamped = Math.min(level, (float) MAX_LEVEL);
		xs[idx] = x;
		ys[idx] = y;
		zs[idx] = z;
		vxs[idx] = 0.0;
		vys[idx] = 0.0;
		vzs[idx] = 0.0;
		levels[idx] = clamped;
		peaks[idx] = clamped;
		reachSqs[idx] = (double) clamped * clamped;
		distSqs[idx] = 0.0;
		expandBounds(x, y, z, 0.0, 0.0, 0.0, clamped);

		if (!spatialDirty) {
			linkIntoSpatialHash(idx, x, y, z);
		}
		return true;
	}

	/** Distance-prioritized insert for a stationary emitter. */
	public boolean addPrioritized(double x, double y, double z, int level, double distSq) {
		return addPrioritized(x, y, z, 0.0, 0.0, 0.0, (float) level, distSq);
	}

	/** Distance-prioritized insert with integer level and per-tick motion. */
	public boolean addPrioritized(double xOld, double yOld, double zOld, double vx, double vy, double vz,
			int level, double distSq) {
		return addPrioritized(xOld, yOld, zOld, vx, vy, vz, (float) level, distSq);
	}

	/**
	 * Distance-prioritized insert with fractional light level (0..15] and per-tick motion
	 * ({@code xOld + vx * partialTick}). When the grid is full in crowded multiplayer hubs
	 * (> {@code capacity} emitters), evicts the farthest tracked emitter if {@code distSq} is
	 * strictly closer so lights near the player/camera never silently vanish behind far-away emitters.
	 */
	public boolean addPrioritized(double xOld, double yOld, double zOld, double vx, double vy, double vz,
			float level, double distSq) {
		return insert(xOld, yOld, zOld, vx, vy, vz, level, distSq) >= 0;
	}

	/** Returns the retained slot, or -1 if rejected. A closer light can reuse a slot on overflow. */
	public int insert(double xOld, double yOld, double zOld, double vx, double vy, double vz,
			float level, double distSq) {
		if (!Float.isFinite(level) || level <= 0.001f) return -1;
		boolean replace = count == capacity;
		if (replace && (maxDistIdx < 0 || distSq >= maxDistSq)) return -1;
		int idx = replace ? maxDistIdx : count++;
		float clamped = Math.min(level, (float) MAX_LEVEL);
		xs[idx] = xOld;
		ys[idx] = yOld;
		zs[idx] = zOld;
		vxs[idx] = vx;
		vys[idx] = vy;
		vzs[idx] = vz;
		levels[idx] = clamped;
		peaks[idx] = clamped;
		reachSqs[idx] = (double) clamped * clamped;
		distSqs[idx] = distSq;
		if (replace) {
			spatialDirty = true;
			maxDistSq = -1.0;
			for (int i = 0; i < count; i++) {
				if (distSqs[i] > maxDistSq) {
					maxDistSq = distSqs[i];
					maxDistIdx = i;
				}
			}
		} else {
			if (distSq > maxDistSq) {
				maxDistSq = distSq;
				maxDistIdx = idx;
			}
			if (!spatialDirty) {
				expandBounds(xOld, yOld, zOld, vx, vy, vz, clamped);
				linkIntoSpatialHash(idx, xOld + vx, yOld + vy, zOld + vz);
			}
		}
		return idx;
	}

	/** Brightness changes do not move the emitter between cells. Keep bounds conservative. */
	void updateLevel(int idx, float level) {
		if (level > levels[idx] && !spatialDirty) {
			expandBounds(xs[idx], ys[idx], zs[idx], vxs[idx], vys[idx], vzs[idx], level);
		}
		levels[idx] = level;
		if (level > peaks[idx]) {
			peaks[idx] = level;
		}
		reachSqs[idx] = (double) level * level;
	}

	/** Advance a retained emitter to the next tick without rescanning for light sources. */
	public void updateMotion(int idx, double x, double y, double z, double vx, double vy, double vz) {
		if (idx < 0 || idx >= count) throw new IndexOutOfBoundsException(idx);
		if (xs[idx] == x && ys[idx] == y && zs[idx] == z
				&& vxs[idx] == vx && vys[idx] == vy && vzs[idx] == vz) return;
		xs[idx] = x;
		ys[idx] = y;
		zs[idx] = z;
		vxs[idx] = vx;
		vys[idx] = vy;
		vzs[idx] = vz;
		spatialDirty = true;
	}

	private void expandBounds(double xOld, double yOld, double zOld, double vx, double vy, double vz, float reach) {
		maxReach = Math.max(maxReach, reach);
		double x1 = xOld + vx;
		double y1 = yOld + vy;
		double z1 = zOld + vz;
		double loX = Math.min(xOld, x1);
		double hiX = Math.max(xOld, x1);
		double loY = Math.min(yOld, y1);
		double hiY = Math.max(yOld, y1);
		double loZ = Math.min(zOld, z1);
		double hiZ = Math.max(zOld, z1);
		minX = Math.min(minX, loX - reach);
		maxX = Math.max(maxX, hiX + reach);
		minY = Math.min(minY, loY - reach);
		maxY = Math.max(maxY, hiY + reach);
		minZ = Math.min(minZ, loZ - reach);
		maxZ = Math.max(maxZ, hiZ + reach);
		if (vx != 0.0 || vy != 0.0 || vz != 0.0) {
			hasMotion = true;
			double pad = Math.max(Math.abs(vx), Math.max(Math.abs(vy), Math.abs(vz)));
			if (pad > maxVelPad) {
				maxVelPad = pad;
			}
		}
	}

	private void ensureSpatialHashBuilt() {
		if (!spatialDirty) {
			return;
		}
		Arrays.fill(cellHeads, -1);
		minX = Double.POSITIVE_INFINITY;
		minY = Double.POSITIVE_INFINITY;
		minZ = Double.POSITIVE_INFINITY;
		maxX = Double.NEGATIVE_INFINITY;
		maxY = Double.NEGATIVE_INFINITY;
		maxZ = Double.NEGATIVE_INFINITY;
		hasMotion = false;
		maxVelPad = 0.0;
		maxReach = 0.0f;
		for (int i = 0; i < count; i++) {
			double xo = xs[i], yo = ys[i], zo = zs[i];
			double vx = vxs[i], vy = vys[i], vz = vzs[i];
			expandBounds(xo, yo, zo, vx, vy, vz, levels[i]);
			linkIntoSpatialHash(i, xo + vx, yo + vy, zo + vz);
		}
		spatialDirty = false;
	}

	private void linkIntoSpatialHash(int idx, double x, double y, double z) {
		long key = cellKey(cell(x), cell(y), cell(z));
		int slot = findSlot(key, true);
		next[idx] = cellHeads[slot];
		cellHeads[slot] = idx;
	}

	/** Strongest dynamic light level (0..15, fractional) reaching the point at tick end (partialTick = 1). */
	public float lightAt(double x, double y, double z) {
		return lightAt(x, y, z, 1.0f);
	}

	/**
	 * Strongest dynamic light level (0..15, fractional) reaching the point at {@code partialTick}
	 * in {@code [0, 1]}, smoothly interpolating moving emitters along their per-tick motion vector.
	 */
	public float lightAt(double x, double y, double z, float partialTick) {
		int n = count;
		if (n == 0) {
			return 0.0f;
		}
		if (spatialDirty) {
			ensureSpatialHashBuilt();
		}
		// O(1) AABB reject: skips almost all queries when emitters are clustered away from the entity.
		if (x < minX || x > maxX
				|| y < minY || y > maxY
				|| z < minZ || z > maxZ) {
			return 0.0f;
		}
		double pt = hasMotion ? Math.max(0.0, Math.min(1.0, partialTick)) : 1.0;
		// Fast linear scan for small emitter counts avoids up to 27 cell hashes per entity.
		// The hash stores end positions, so only the remaining fraction of motion needs padding.
		double pad = maxReach + maxVelPad * (1.0 - pt);
		if (n <= LINEAR_SCAN_THRESHOLD || pad > MAX_HASH_PAD) {
			float best = 0.0f;
			for (int e = 0; e < n; e++) {
				double dx = (hasMotion ? xs[e] + vxs[e] * pt : xs[e]) - x;
				double dy = (hasMotion ? ys[e] + vys[e] * pt : ys[e]) - y;
				double dz = (hasMotion ? zs[e] + vzs[e] * pt : zs[e]) - z;
				double d2 = dx * dx + dy * dy + dz * dz;
				if (d2 < reachSqs[e]) {
					float v = falloffInRange(d2, levels[e]);
					if (v > best) {
						best = v;
					}
				}
			}
			return best;
		}

		int minCx = cell(x - pad);
		int maxCx = cell(x + pad);
		int minCy = cell(y - pad);
		int maxCy = cell(y + pad);
		int minCz = cell(z - pad);
		int maxCz = cell(z + pad);

		float best = 0.0f;
		for (int cx = minCx; cx <= maxCx; cx++) {
			for (int cy = minCy; cy <= maxCy; cy++) {
				for (int cz = minCz; cz <= maxCz; cz++) {
					int slot = findSlot(cellKey(cx, cy, cz), false);
					if (slot < 0) {
						continue;
					}
					for (int e = cellHeads[slot]; e >= 0; e = next[e]) {
						double dx = (hasMotion ? xs[e] + vxs[e] * pt : xs[e]) - x;
						double dy = (hasMotion ? ys[e] + vys[e] * pt : ys[e]) - y;
						double dz = (hasMotion ? zs[e] + vzs[e] * pt : zs[e]) - z;
						double d2 = dx * dx + dy * dy + dz * dz;
						if (d2 < reachSqs[e]) {
							float v = falloffInRange(d2, levels[e]);
							if (v > best) {
								best = v;
							}
						}
					}
				}
			}
		}
		return best;
	}

	private static float falloffInRange(double distanceSq, float level) {
		double t = 1.0 - Math.sqrt(distanceSq) / level;
		return (float) (level * t * t);
	}

	/**
	 * Smooth quadratic falloff: an emitter of level L reaches L blocks and contributes
	 * {@code L * (1 - d / L)^2}, so it peaks at L on the emitter and fades with zero slope at the edge.
	 */
	public static float falloff(double distanceSq, int level) {
		return falloff(distanceSq, (float) level);
	}

	/** Smooth quadratic falloff for fractional faded light levels {@code (0..15]}. */
	public static float falloff(double distanceSq, float level) {
		if (!(level > 0.0f)) {
			return 0.0f;
		}
		double reachSq = (double) level * level;
		if (distanceSq >= reachSq) {
			return 0.0f;
		}
		double t = 1.0 - Math.sqrt(distanceSq) / level;
		return (float) (level * t * t);
	}

	private int findSlot(long key, boolean insert) {
		int slot = mix(key) & tableMask;
		while (true) {
			if (cellHeads[slot] < 0) {
				if (!insert) {
					return -1;
				}
				cellKeys[slot] = key;
				return slot;
			}
			if (cellKeys[slot] == key) {
				return slot;
			}
			slot = (slot + 1) & tableMask;
		}
	}

	private static int cell(double v) {
		return (int) Math.floor(v) >> CELL_SHIFT;
	}

	private static long cellKey(int cx, int cy, int cz) {
		return ((long) cx & 0x1FFFFFL) | (((long) cz & 0x1FFFFFL) << 21) | (((long) cy & 0x3FFFFL) << 42);
	}

	private static int mix(long key) {
		key ^= key >>> 33;
		key *= 0xff51afd7ed558ccdL;
		key ^= key >>> 33;
		return (int) key;
	}
}
