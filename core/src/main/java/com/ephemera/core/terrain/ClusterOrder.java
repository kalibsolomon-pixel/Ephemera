package com.ephemera.core.terrain;

import java.util.Arrays;

/**
 * Flatten the camera-ordered octree into 4x4x4 runs. Child weights reproduce
 * Octree.AxisSorting, including its strict comparisons when distances tie.
 * No tree nodes survive construction and rotation doesn't change this order.
 */
public final class ClusterOrder {
	private final int width, height, minY;
	public final int[] x, y, z, slots, position;
	private int cx, cy, cz, count;
	private RotatingGridMath.WindowState window;

	public ClusterOrder(int width, int height, int minY) {
		this.width = width;
		this.height = height;
		this.minY = minY;
		int across = (width + 3) / 4;
		int capacity = across * across * ((height + 6) / 4);
		x = new int[capacity];
		y = new int[capacity];
		z = new int[capacity];
		slots = new int[capacity * 64];
		position = new int[width * width * height];
	}

	public int size() { return count; }

	public void rebuild(RotatingGridMath.WindowState w, int cameraY) {
		Arrays.fill(position, -1);
		window = w;
		cx = w.minX() + width / 2;
		cy = cameraY;
		cz = w.minZ() + width / 2;
		count = 0;
		int side = Math.max(4, Integer.highestOneBit(width - 1) << 1);
		int rootY = side >= height ? minY : cameraY - width / 2;
		// A camera high above or below a tall world seeds the nearest boundary.
		rootY = Math.clamp(rootY, minY - side + 1, minY + height - 1);
		visit(w.minX(), rootY, w.minZ(), side, 0);
	}

	private void visit(int ox, int oy, int oz, int side, int at) {
		if (side >= 4) {
			if (ox >= window.minX() + width || oz >= window.minZ() + width
					|| oy >= minY + height || oy + side <= minY) return;
			if (side == 4) {
				at = count << 6;
				x[count] = ox;
				y[count] = oy;
				z[count++] = oz;
			}
		} else if (side == 1) {
			int slot = FlatVisibilityMath.slot(ox, oy, oz, width, height, minY, window);
			slots[at] = slot;
			if (slot >= 0) position[slot] = at;
			return;
		}
		int half = side >> 1;
		int dx = 2 * (cx - ox) + 1 - side;
		int dy = 2 * (cy - oy) + 1 - side;
		int dz = 2 * (cz - oz) + 1 - side;
		int a = Math.abs(dx), b = Math.abs(dy), c = Math.abs(dz);
		int wx, wy, wz;
		if (a > b && a > c) {
			wx = 4;
			wy = b > c ? 2 : 1;
			wz = 3 - wy;
		} else if (b > a && b > c) {
			wy = 4;
			wx = a > c ? 2 : 1;
			wz = 3 - wx;
		} else {
			wz = 4;
			wx = a > b ? 2 : 1;
			wy = 3 - wx;
		}
		int near = (dx >= 0 ? wx : 0) | (dy >= 0 ? wy : 0) | (dz >= 0 ? wz : 0);
		for (int i = 0; i < 8; i++) {
			int child = near ^ i;
			visit(ox + ((child & wx) != 0 ? half : 0),
				oy + ((child & wy) != 0 ? half : 0),
				oz + ((child & wz) != 0 ? half : 0), half, at + i * half * half * half);
		}
	}
}
