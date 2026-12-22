package com.ephemera.core.terrain;

import java.util.Arrays;

/** Reusable top-K selection for staged terrain meshes. Lower scores win. */
public final class UploadPriority {
	private static final long STARVATION_NS = 100_000_000L;
	private static final long EDIT_NS = 250_000_000L;
	private static final int EDITS = 32;
	private final long[] edited = new long[EDITS];
	private final long[] times = new long[EDITS];
	private int cursor, count;
	private double x, y, z, fx, fy, fz;
	private long now;
	private Object[] keys = new Object[32];
	private double[] scores = new double[32];
	private int size, limit;

	public void edited(long section, long nowNs) {
		edited[cursor] = section;
		times[cursor] = nowNs;
		cursor = (cursor + 1) % EDITS;
		count = Math.min(count + 1, EDITS);
	}

	public void copyEditsFrom(UploadPriority source) {
		cursor = source.cursor;
		count = source.count;
		System.arraycopy(source.edited, 0, edited, 0, edited.length);
		System.arraycopy(source.times, 0, times, 0, times.length);
	}

	public void clearEdits() {
		count = cursor = 0;
	}

	public void begin(int capacity, long nowNs, double cx, double cy, double cz,
					  double forwardX, double forwardY, double forwardZ, double vx, double vy, double vz) {
		if (capacity <= 0) throw new IllegalArgumentException("Empty upload budget");
		if (capacity > keys.length) {
			keys = new Object[capacity];
			scores = new double[capacity];
		}
		limit = capacity;
		now = nowNs;
		// Look five simulation ticks ahead, capped at two sections even after a teleport.
		double lead = Math.min(5, 32 / Math.max(1, Math.sqrt(vx * vx + vy * vy + vz * vz)));
		x = cx + vx * lead;
		y = cy + vy * lead;
		z = cz + vz * lead;
		fx = forwardX;
		fy = forwardY;
		fz = forwardZ;
		while (count > 0 && now - times[(cursor + EDITS - count) % EDITS] > EDIT_NS) count--;
	}

	/** After a bounded wait, use oldest-first even during continuous nearby edits. */
	public double score(long section, double centerX, double centerY, double centerZ, long sinceNs) {
		long age = Math.max(0, now - sinceNs);
		if (age >= STARVATION_NS) return -age;
		for (int i = 1; i <= count; i++) {
			if (edited[(cursor + EDITS - i) % EDITS] == section) return -1_000_000 - age * 0.001;
		}
		double dx = centerX - x, dy = centerY - y, dz = centerZ - z;
		double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
		double forward = dx * fx + dy * fy + dz * fz;
		return distance - 0.4 * forward - age * 0.000001;
	}

	public double unknownScore(long sinceNs) {
		long age = Math.max(0, now - sinceNs);
		return age >= STARVATION_NS ? -age : 64 - age * 0.000001;
	}

	/** Budgets are small (normally 1-24). Reject most candidates with one comparison. */
	public Object offer(Object key, double score) {
		if (size == limit && score >= scores[size - 1]) return key;
		Object rejected = size == limit ? keys[--size] : null;
		int at = size;
		while (at > 0 && score < scores[at - 1]) at--;
		if (at < size) {
			System.arraycopy(keys, at, keys, at + 1, size - at);
			System.arraycopy(scores, at, scores, at + 1, size - at);
		}
		keys[at] = key;
		scores[at] = score;
		size++;
		return rejected;
	}

	public int size() {
		return size;
	}

	public Object rankedKey(int rank) {
		if (rank < 0 || rank >= size) throw new IndexOutOfBoundsException(rank);
		return keys[rank];
	}

	public void finish() {
		Arrays.fill(keys, 0, size, null);
		size = 0;
	}
}
