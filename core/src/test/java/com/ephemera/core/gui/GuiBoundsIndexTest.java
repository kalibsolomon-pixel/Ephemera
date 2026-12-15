package com.ephemera.core.gui;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class GuiBoundsIndexTest {
	/** Vanilla ScreenRectangle: right = x + width, bottom = y + height; a.intersects(b). */
	private static boolean vanillaIntersects(int[] a, int[] b) {
		return a[0] < b[2] && a[2] > b[0] && a[1] < b[3] && a[3] > b[1];
	}

	private static int[] rect(int x, int y, int width, int height) {
		return new int[] {x, y, x + width, y + height};
	}

	private static boolean naive(List<int[]> rects, int[] query) {
		for (int[] r : rects) {
			if (vanillaIntersects(r, query)) {
				return true;
			}
		}
		return false;
	}

	@Test
	void emptyIndexNeverIntersects() {
		GuiBoundsIndex index = new GuiBoundsIndex();
		assertFalse(index.intersectsAny(Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE));
	}

	@Test
	void touchingEdgesDoNotIntersect() {
		GuiBoundsIndex index = new GuiBoundsIndex();
		index.add(10, 10, 20, 20);
		assertFalse(index.intersectsAny(20, 10, 30, 20));
		assertFalse(index.intersectsAny(0, 10, 10, 20));
		assertFalse(index.intersectsAny(10, 20, 20, 30));
		assertFalse(index.intersectsAny(10, 0, 20, 10));
		assertTrue(index.intersectsAny(19, 19, 30, 30));
	}

	@Test
	void unionBoxRejectDoesNotHideGapHits() {
		GuiBoundsIndex index = new GuiBoundsIndex();
		index.add(0, 0, 10, 10);
		index.add(100, 100, 110, 110);
		// inside the union box but between the two members
		assertFalse(index.intersectsAny(40, 40, 60, 60));
		assertTrue(index.intersectsAny(5, 5, 6, 6));
		assertTrue(index.intersectsAny(105, 105, 120, 120));
	}

	@Test
	void degenerateAndNegativeSizedRectanglesMatchVanilla() {
		GuiBoundsIndex index = new GuiBoundsIndex();
		List<int[]> reference = new ArrayList<>();
		int[][] members = {rect(5, 5, 0, 0), rect(30, 30, 0, 10), rect(50, 50, -10, -10), rect(0, 0, 4, 4)};
		for (int[] m : members) {
			index.add(m[0], m[1], m[2], m[3]);
			reference.add(m);
		}
		for (int x = -5; x < 70; x += 3) {
			for (int y = -5; y < 70; y += 3) {
				for (int size = 0; size < 12; size += 4) {
					int[] q = rect(x, y, size, size);
					assertEquals(naive(reference, q), index.intersectsAny(q[0], q[1], q[2], q[3]),
						"query " + java.util.Arrays.toString(q));
				}
			}
		}
	}

	@Test
	void randomizedParityWithVanillaIntersects() {
		Random random = new Random(0xE9E4E7A1L);
		int mismatches = 0;
		for (int round = 0; round < 400; round++) {
			GuiBoundsIndex index = new GuiBoundsIndex(2);
			List<int[]> reference = new ArrayList<>();
			int members = random.nextInt(40);
			int span = 20 + random.nextInt(2000);
			for (int i = 0; i < members; i++) {
				int[] r = rect(random.nextInt(span) - span / 4, random.nextInt(span) - span / 4,
					random.nextInt(span / 4 + 1), random.nextInt(span / 4 + 1));
				index.add(r[0], r[1], r[2], r[3]);
				reference.add(r);
				if (random.nextInt(4) == 0) {
					// interleave queries with appends
					int[] q = rect(random.nextInt(span) - span / 4, random.nextInt(span) - span / 4,
						random.nextInt(span / 3 + 1), random.nextInt(span / 3 + 1));
					if (naive(reference, q) != index.intersectsAny(q[0], q[1], q[2], q[3])) {
						mismatches++;
					}
				}
			}
			for (int i = 0; i < 100; i++) {
				int[] q = rect(random.nextInt(span * 2) - span, random.nextInt(span * 2) - span,
					random.nextInt(span / 2 + 1), random.nextInt(span / 2 + 1));
				if (naive(reference, q) != index.intersectsAny(q[0], q[1], q[2], q[3])) {
					mismatches++;
				}
			}
			assertEquals(members, index.size());
		}
		assertEquals(0, mismatches);
	}

	@Test
	void extremeCoordinatesDoNotOverflowComparisons() {
		GuiBoundsIndex index = new GuiBoundsIndex();
		index.add(Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE + 10, Integer.MIN_VALUE + 10);
		index.add(Integer.MAX_VALUE - 10, Integer.MAX_VALUE - 10, Integer.MAX_VALUE, Integer.MAX_VALUE);
		assertTrue(index.intersectsAny(Integer.MIN_VALUE, Integer.MIN_VALUE, 0, 0));
		assertTrue(index.intersectsAny(Integer.MAX_VALUE - 5, Integer.MAX_VALUE - 5, Integer.MAX_VALUE, Integer.MAX_VALUE));
		assertFalse(index.intersectsAny(-100, -100, 100, 100));
	}

	@Test
	void clearResetsUnionBox() {
		GuiBoundsIndex index = new GuiBoundsIndex();
		index.add(0, 0, 1000, 1000);
		index.clear();
		assertEquals(0, index.size());
		assertFalse(index.intersectsAny(10, 10, 20, 20));
		index.add(500, 500, 510, 510);
		assertFalse(index.intersectsAny(10, 10, 20, 20));
		assertTrue(index.intersectsAny(505, 505, 506, 506));
	}

	@Test
	void singleMemberIsAnExactHitAfterTheUnionTest() {
		Random random = new Random(11);
		for (int round = 0; round < 2000; round++) {
			int[] member = rect(random.nextInt(200) - 100, random.nextInt(200) - 100, random.nextInt(60) - 10, random.nextInt(60) - 10);
			GuiBoundsIndex index = new GuiBoundsIndex(1);
			index.add(member[0], member[1], member[2], member[3]);
			int[] q = rect(random.nextInt(260) - 130, random.nextInt(260) - 130, random.nextInt(60) - 5, random.nextInt(60) - 5);
			assertEquals(vanillaIntersects(member, q), index.intersectsAny(q[0], q[1], q[2], q[3]),
				"member " + java.util.Arrays.toString(member) + " query " + java.util.Arrays.toString(q));
		}
	}

	@Test
	void reuseAcrossManyClearCyclesStaysExact() {
		Random random = new Random(99);
		GuiBoundsIndex index = new GuiBoundsIndex(2);
		for (int frame = 0; frame < 300; frame++) {
			index.clear();
			List<int[]> reference = new ArrayList<>();
			int members = random.nextInt(30);
			for (int i = 0; i < members; i++) {
				int[] r = rect(random.nextInt(800), random.nextInt(500), random.nextInt(120), random.nextInt(60));
				index.add(r[0], r[1], r[2], r[3]);
				reference.add(r);
			}
			assertEquals(members, index.size());
			for (int i = 0; i < 40; i++) {
				int[] q = rect(random.nextInt(900) - 50, random.nextInt(600) - 50, random.nextInt(100), random.nextInt(100));
				assertEquals(naive(reference, q), index.intersectsAny(q[0], q[1], q[2], q[3]));
			}
		}
	}

	@Test
	void growsPastInitialCapacity() {
		GuiBoundsIndex index = new GuiBoundsIndex(1);
		for (int i = 0; i < 1000; i++) {
			index.add(i * 10, 0, i * 10 + 5, 5);
		}
		assertEquals(1000, index.size());
		assertTrue(index.intersectsAny(9993, 0, 9996, 1));
		assertFalse(index.intersectsAny(5, 0, 10, 5));
	}

	@Test
	void multiBlockClusteredHudAndClearCyclesMatchVanilla() {
		Random random = new Random(0xB10C85L);
		GuiBoundsIndex index = new GuiBoundsIndex(4);
		// Exercise transitions across block boundaries (<=8, 9, 16, 17, 64, 220) with clear/reuse and degenerate rects
		int[] sizes = {7, 8, 9, 15, 16, 17, 3, 64, 65, 220, 10, 0, 1, 9};
		for (int count : sizes) {
			index.clear();
			List<int[]> reference = new ArrayList<>(count);
			for (int i = 0; i < count; i++) {
				// 4 spatially separated HUD clusters (hotbar, scoreboard, top-left, top-right) + occasional degenerate rect
				int cluster = (i / 8) % 4;
				int baseX = (cluster & 1) * 900;
				int baseY = ((cluster >>> 1) & 1) * 500;
				int w = (i % 19 == 0) ? -4 : (i % 17 == 0 ? 0 : 10 + random.nextInt(40));
				int h = (i % 23 == 0) ? -4 : 8 + random.nextInt(20);
				int[] r = rect(baseX + random.nextInt(120), baseY + random.nextInt(80), w, h);
				index.add(r[0], r[1], r[2], r[3]);
				reference.add(r);
			}
			assertEquals(count, index.size());
			for (int qIdx = 0; qIdx < 120; qIdx++) {
				int[] q = rect(random.nextInt(1200) - 50, random.nextInt(700) - 50,
					random.nextInt(80) - 5, random.nextInt(80) - 5);
				assertEquals(naive(reference, q), index.intersectsAny(q[0], q[1], q[2], q[3]),
					"count=" + count + " query=" + java.util.Arrays.toString(q));
			}
		}
	}

	@Test
	void disjoint54SlotContainerGridMatchesVanillaWithTileMask() {
		// 9x6 double chest grid (54 slots, 16x16 icons on an 18x18 stride) exercises the 256-bit
		// 16x16-pixel coarse tile occupancy mask built once size > 8.
		GuiBoundsIndex index = new GuiBoundsIndex();
		List<int[]> reference = new ArrayList<>(54);
		int originX = 120;
		int originY = 60;
		for (int row = 0; row < 6; row++) {
			for (int col = 0; col < 9; col++) {
				int x = originX + col * 18;
				int y = originY + row * 18;
				int[] slot = rect(x, y, 16, 16);
				assertFalse(index.intersectsAny(slot[0], slot[1], slot[2], slot[3]),
					"disjoint slot (" + col + "," + row + ") must not intersect prior slots");
				index.add(slot[0], slot[1], slot[2], slot[3]);
				reference.add(slot);
			}
		}
		assertEquals(54, index.size());
		// Verify hits on every slot and misses in the 2px gutters between slots.
		for (int row = 0; row < 6; row++) {
			for (int col = 0; col < 9; col++) {
				int x = originX + col * 18;
				int y = originY + row * 18;
				assertTrue(index.intersectsAny(x + 2, y + 2, x + 14, y + 14));
				assertFalse(index.intersectsAny(x + 16, y, x + 18, y + 16));
			}
		}
		// Adversarial: add a negative/degenerate rect into the populated index and re-verify parity.
		int[] degen = rect(originX + 40, originY + 40, -8, -8);
		index.add(degen[0], degen[1], degen[2], degen[3]);
		reference.add(degen);
		for (int x = originX - 20; x <= originX + 180; x += 7) {
			for (int y = originY - 20; y <= originY + 130; y += 7) {
				int[] q = rect(x, y, 16, 16);
				assertEquals(naive(reference, q), index.intersectsAny(q[0], q[1], q[2], q[3]));
			}
		}
	}

	@Test
	void toroidalTileMaskStaysExactAtHigh1440pAndNegativeCoordinates() {
		// Reproduces a 1440p GUI where top-left HUD elements sit at (0,0) while a 54-slot chest
		// sits past x=330, y=170 (beyond a single 256px window) plus negative/wide wrapping rects.
		GuiBoundsIndex index = new GuiBoundsIndex();
		List<int[]> reference = new ArrayList<>();
		int[][] anchors = {
			rect(0, 0, 16, 16),
			rect(-32, -20, 20, 18),
			rect(800, 440, 48, 24),
			rect(248, 248, 20, 20), // straddles 256px wrap boundary
		};
		for (int[] a : anchors) {
			index.add(a[0], a[1], a[2], a[3]);
			reference.add(a);
		}
		for (int row = 0; row < 6; row++) {
			for (int col = 0; col < 9; col++) {
				int[] slot = rect(330 + col * 18, 170 + row * 18, 16, 16);
				assertFalse(index.intersectsAny(slot[0], slot[1], slot[2], slot[3]));
				index.add(slot[0], slot[1], slot[2], slot[3]);
				reference.add(slot);
			}
		}
		Random rng = new Random(0x70801DAL);
		for (int i = 0; i < 400; i++) {
			int[] q = rect(rng.nextInt(1000) - 60, rng.nextInt(600) - 40, rng.nextInt(320) - 4, rng.nextInt(320) - 4);
			assertEquals(naive(reference, q), index.intersectsAny(q[0], q[1], q[2], q[3]),
				"query=" + java.util.Arrays.toString(q));
		}
		// Extreme integer-range coordinates must never overflow tile span calculations.
		index.add(Integer.MIN_VALUE + 10, Integer.MIN_VALUE + 10, Integer.MAX_VALUE - 10, Integer.MAX_VALUE - 10);
		assertTrue(index.intersectsAny(350, 200, 366, 216));
	}

	@Test
	void mruLastHitMatchesBackgroundPanelAndClearsCleanly() {
		GuiBoundsIndex index = new GuiBoundsIndex();
		// Large background panel at index 0 followed by 20 small HUD elements
		index.add(100, 50, 400, 300);
		for (int i = 0; i < 20; i++) {
			index.add(i * 10, 0, i * 10 + 8, 8);
		}
		// Repeated queries over the background panel exercise the MRU last-hit cache
		for (int col = 0; col < 9; col++) {
			assertTrue(index.intersectsAny(120 + col * 18, 80, 136 + col * 18, 96));
		}
		assertFalse(index.intersectsAny(450, 50, 480, 80));
		assertTrue(index.intersectsAny(52, 2, 56, 6));
		// Clearing must drop the cached hit rect so stale background bounds cannot leak
		index.clear();
		index.add(0, 0, 10, 10);
		index.add(20, 0, 30, 10);
		assertFalse(index.intersectsAny(150, 100, 166, 116));
		assertTrue(index.intersectsAny(22, 2, 26, 6));
	}

	@Test
	void indexedRectListDirectBoundsAddMatchesSinkAdd() {
		IndexedRectList<int[]> list = new IndexedRectList<>((r, idx) -> {
			if (r != null) idx.add(r[0], r[1], r[2], r[3]);
		});
		int[] a = rect(10, 10, 20, 20);
		int[] b = rect(100, 100, 16, 16);
		assertTrue(list.addWithBounds(a, a[0], a[1], a[2], a[3]));
		assertTrue(list.addNoBounds(null));
		assertTrue(list.addWithBounds(b, b[0], b[1], b[2], b[3]));
		assertEquals(3, list.size());
		assertTrue(list.intersectsAny(15, 15, 25, 25));
		assertTrue(list.intersectsAny(105, 105, 110, 110));
		assertFalse(list.intersectsAny(50, 50, 60, 60));
	}
}
