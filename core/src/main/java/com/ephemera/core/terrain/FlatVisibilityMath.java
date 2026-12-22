package com.ephemera.core.terrain;

import java.util.Arrays;

/** One reusable BFS buffer. Direction ordinals are -Y,+Y,-Z,+Z,-X,+X. */
public final class FlatVisibilityMath {
	private static final int NOT_WAITING = -2;
	private final int[] distance, queue, next, heads, tails;
	private final byte[] incoming, paths;
	private int head, tail;

	public FlatVisibilityMath(int sections, int columns) {
		distance = new int[sections];
		queue = new int[sections];
		next = new int[sections];
		heads = new int[columns];
		tails = new int[columns];
		incoming = new byte[sections];
		paths = new byte[sections];
		reset();
	}

	public void reset() {
		Arrays.fill(distance, 0);
		Arrays.fill(heads, -1);
		Arrays.fill(next, NOT_WAITING);
		head = tail = 0;
	}

	/** A previously visited node gains another source, but retains its first path. */
	public void discover(int slot, int source, int path, int step) {
		if (distance[slot] == 0) {
			distance[slot] = step + 1;
			incoming[slot] = (byte) source;
			paths[slot] = (byte) path;
			queue[tail++] = slot;
		} else {
			incoming[slot] |= (byte) source;
		}
	}

	public boolean seen(int slot) { return slot >= 0 && distance[slot] != 0; }
	public int step(int slot) { return distance[slot] - 1; }
	public int incoming(int slot) { return incoming[slot]; }
	public int path(int slot) { return paths[slot]; }

	/** Called once per distinct, already visited slot before expanding an incremental batch. */
	public void revisit(int slot) {
		if (seen(slot)) queue[tail++] = slot;
	}

	public int poll() {
		if (head < tail) return queue[head++];
		head = tail = 0;
		return -1;
	}

	/** Returns true only when the column first enters the frontier. */
	public boolean defer(int column, int slot) {
		if (next[slot] != NOT_WAITING) return false;
		int old = heads[column];
		next[slot] = -1;
		if (old < 0) heads[column] = slot;
		else next[tails[column]] = slot;
		tails[column] = slot;
		return old < 0;
	}

	public int takeWaiting(int column) {
		int slot = heads[column];
		if (slot >= 0) {
			heads[column] = next[slot];
			next[slot] = NOT_WAITING;
		}
		return slot;
	}

	public static int slot(int x, int y, int z, int width, int height, int minY, RotatingGridMath.WindowState w) {
		int dx = x - w.minX(), dz = z - w.minZ(), dy = y - minY;
		if ((dx | dz | dy) < 0 || dx >= width || dz >= width || dy >= height) return -1;
		int gx = w.baseXMod() + dx, gz = w.baseZMod() + dz;
		if (gx >= width) gx -= width;
		if (gz >= width) gz -= width;
		return (gz * height + dy) * width + gx;
	}

	public static boolean near(int section, int cameraSection) {
		// Strict 32-block expansion of [origin, origin+16] against the camera section center.
		return Math.abs(section - cameraSection) <= 2;
	}

	public static boolean advanced(int dx, int dy, int dz) {
		return Math.abs(dx) > 3 || Math.abs(dy) > 3 || Math.abs(dz) > 3;
	}

	public static int corner(int section, int cameraSection, boolean alongAxis) {
		int origin = section << 4;
		return origin + ((alongAxis == (cameraSection >= section)) ? 16 : 0);
	}

	/** First sort by horizontal distance, then preserve the vanilla X-major seed order. */
	public static long seedKey(int x, int z, int blockX, int blockZ, int order) {
		long dx = (x << 4) + 8 - blockX, dz = (z << 4) + 8 - blockZ;
		return ((dx * dx + dz * dz) << 32) | (order & 0xffffffffL);
	}
}
