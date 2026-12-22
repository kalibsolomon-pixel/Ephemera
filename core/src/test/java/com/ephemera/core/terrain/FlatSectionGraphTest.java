package com.ephemera.core.terrain;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class FlatSectionGraphTest {
	@Test
	void bfsMergesSourcesButPreservesFirstPathAndDistance() {
		var graph = new FlatVisibilityMath(5, 2);
		graph.discover(3, 0, 0, 0);
		graph.discover(1, 4, 4, 1);
		graph.discover(2, 16, 16, 1);
		graph.discover(1, 16, 20, 2);
		assertEquals(3, graph.poll());
		assertEquals(1, graph.poll());
		assertEquals(2, graph.poll());
		assertEquals(-1, graph.poll());
		assertEquals(20, graph.incoming(1));
		assertEquals(4, graph.path(1));
		assertEquals(1, graph.step(1));
		graph.revisit(4);
		graph.revisit(1);
		graph.discover(0, 2, 6, 2);
		assertEquals(1, graph.poll());
		assertEquals(0, graph.poll());
		assertEquals(-1, graph.poll());
	}

	@Test
	void deferredColumnsResumeFifoExactlyOnceIncludingSlotZero() {
		var graph = new FlatVisibilityMath(6, 2);
		assertTrue(graph.defer(1, 0));
		assertFalse(graph.defer(1, 4));
		assertFalse(graph.defer(1, 0));
		assertTrue(graph.defer(0, 3));
		assertEquals(0, graph.takeWaiting(1));
		assertEquals(3, graph.takeWaiting(0));
		assertEquals(4, graph.takeWaiting(1));
		assertEquals(-1, graph.takeWaiting(1));
		assertTrue(graph.defer(1, 4));
		graph.discover(4, 32, 32, 7);
		graph.reset();
		assertEquals(-1, graph.takeWaiting(1));
		assertFalse(graph.seen(4));
		assertFalse(graph.seen(-1));
		assertEquals(-1, graph.poll());
		assertTrue(graph.defer(1, 4));
		graph.discover(4, 1, 1, 0);
		assertEquals(1, graph.incoming(4));
	}

	@Test
	void floodFillsRepeatedlyAtCapacityWithoutRevisitingCycles() {
		int width = 41, size = width * width;
		var graph = new FlatVisibilityMath(size, width);
		for (int run = 0; run < 20; run++) {
			graph.reset();
			graph.discover(0, 0, 0, 0);
			int count = 0;
			for (int slot; (slot = graph.poll()) >= 0;) {
				int x = slot % width, y = slot / width;
				assertEquals(x + y, graph.step(slot));
				count++;
				if (x > 0) graph.discover(slot - 1, 16, 0, x + y + 1);
				if (x + 1 < width) graph.discover(slot + 1, 32, 0, x + y + 1);
				if (y > 0) graph.discover(slot - width, 1, 0, x + y + 1);
				if (y + 1 < width) graph.discover(slot + width, 2, 0, x + y + 1);
			}
			assertEquals(size, count);
			for (int i = 0; i < size; i++) graph.revisit(i);
			for (int i = 0; i < size; i++) assertEquals(i, graph.poll());
			assertEquals(-1, graph.poll());
		}
	}

	@Test
	void windowLookupMatchesModuloIncludingNegativeEdgesAndTeleports() {
		Random random = new Random(43532);
		for (int width : new int[]{5, 17, 41, 65}) {
			for (int n = 0; n < 10000; n++) {
				int x0 = random.nextInt(4000000) - 2000000, z0 = random.nextInt(4000000) - 2000000;
				var window = new RotatingGridMath.WindowState(x0, z0, Math.floorMod(x0, width), Math.floorMod(z0, width));
				int x = x0 + random.nextInt(width + 2) - 1, z = z0 + random.nextInt(width + 2) - 1;
				int y = random.nextInt(26) - 5;
				int expected = x < x0 || x >= x0 + width || z < z0 || z >= z0 + width || y < -4 || y >= 20
					? -1 : (Math.floorMod(z, width) * 24 + y + 4) * width + Math.floorMod(x, width);
				assertEquals(expected, FlatVisibilityMath.slot(x, y, z, width, 24, -4, window));
			}
		}
	}

	@Test
	void boundarySeedsUseBlockDistanceThenStableXMajorOrder() {
		long[] seeds = { FlatVisibilityMath.seedKey(0, 1, 8, 8, 4),
			FlatVisibilityMath.seedKey(1, 0, 8, 8, 6),
			FlatVisibilityMath.seedKey(-1, 0, 8, 8, 1),
			FlatVisibilityMath.seedKey(0, 0, 8, 8, 3) };
		Arrays.sort(seeds);
		assertArrayEquals(new int[]{3, 1, 4, 6}, Arrays.stream(seeds).mapToInt(seed -> (int) seed).toArray());
	}

	@Test
	void advancedMarchUsesTheNearFaceAndFarPerpendicularCorners() {
		assertFalse(FlatVisibilityMath.advanced(-3, 3, -3));
		assertTrue(FlatVisibilityMath.advanced(-4, 0, 0));
		assertTrue(FlatVisibilityMath.advanced(0, 4, 0));
		assertTrue(FlatVisibilityMath.advanced(0, 0, -4));
		for (int camera = -5; camera <= 5; camera++) {
			for (int section = -5; section <= 5; section++) {
				int origin = section * 16, center = camera * 16 + 8;
				assertEquals(origin + (center > origin ? 16 : 0), FlatVisibilityMath.corner(section, camera, true));
				assertEquals(origin + (center < origin ? 16 : 0), FlatVisibilityMath.corner(section, camera, false));
			}
		}
	}
}
