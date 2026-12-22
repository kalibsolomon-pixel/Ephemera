package com.ephemera.core.terrain;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class ClusterVisibilityTest {
	@Test
	void rotatedAndClippedClustersCoverEachReachableSlotOnce() {
		for (int width : new int[]{5, 9, 17, 41, 65}) {
			int height = 24, minY = -4;
			var order = new ClusterOrder(width, height, minY);
			for (int cy : new int[]{-100, -5, -4, 7, 19, 20, 100}) {
				int x0 = cy - 83, z0 = -cy + 5;
				var window = new RotatingGridMath.WindowState(x0, z0, Math.floorMod(x0, width), Math.floorMod(z0, width));
				order.rebuild(window, cy);
				boolean[] used = new boolean[width * width * height];
				for (int i = 0; i < order.size() * 64; i++) {
					int slot = order.slots[i];
					if (slot < 0) continue;
					assertFalse(used[slot]);
					used[slot] = true;
					assertEquals(i, order.position[slot]);
					int x = RotatingGridMath.worldCoordForSlot(slot % width, x0, window.baseXMod(), width);
					int y = minY + (slot / width) % height;
					int z = RotatingGridMath.worldCoordForSlot(slot / (width * height), z0, window.baseZMod(), width);
					assertTrue(x >= order.x[i / 64] && x < order.x[i / 64] + 4);
					assertTrue(y >= order.y[i / 64] && y < order.y[i / 64] + 4);
					assertTrue(z >= order.z[i / 64] && z < order.z[i / 64] + 4);
				}
				for (int slot = 0; slot < used.length; slot++) {
					int y = minY + (slot / width) % height;
					if (Math.abs(y - cy) <= width / 2 || y == Math.clamp(cy, minY, minY + height - 1)) assertTrue(used[slot]);
					if (!used[slot]) assertEquals(-1, order.position[slot]);
				}
			}
		}
	}

	@Test
	void traversalStartsAtCameraAndUsesVanillaTieBreaks() {
		var order = new ClusterOrder(9, 8, 0);
		var window = new RotatingGridMath.WindowState(0, 0, 0, 0);
		order.rebuild(window, 4);
		// All three distances tie. ZYX makes X the low bit and Z the high bit.
		for (int i = 0; i < 8; i++) {
			int x = 4 + (i & 1), y = 4 + (i >> 1 & 1), z = 4 + (i >> 2 & 1);
			assertEquals((z * 8 + y) * 9 + x, order.slots[i]);
		}
		int[] first = Arrays.copyOf(order.slots, order.size() * 64);
		order.rebuild(window, 4);
		assertArrayEquals(first, Arrays.copyOf(order.slots, order.size() * 64));
	}

	@Test
	void nearbyMatchesStrictExpandedLeafBoxAtAllOffsets() {
		for (int camera = -20; camera < 20; camera++) {
			for (int section = -20; section < 20; section++) {
				int center = camera * 16 + 8, min = section * 16;
				assertEquals(center > min - 32 && center < min + 16 + 32, FlatVisibilityMath.near(section, camera));
			}
		}
	}
}
