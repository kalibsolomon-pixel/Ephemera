package com.ephemera.core.render;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class SheetCapsTest {
	/**
	 * A queue mixing snapshot (GPU) and CPU-only particles on two sheets. Each particle that passed
	 * culling is admitted in queue order, so the admitted set is the same as the all-CPU path's.
	 */
	@Test
	void mixedCpuAndGpuParticlesShareOneCapInQueueOrder() {
		// {sheet, gpu ? 1 : 0, visible ? 1 : 0}
		int[][] queue = {
			{0, 1, 1}, {0, 0, 1}, {1, 1, 1}, {0, 1, 0}, {0, 1, 1}, {1, 0, 1}, {0, 0, 1}, {0, 1, 1}, {1, 1, 1}
		};
		int max = 3;
		List<Integer> mixed = admitted(queue, max, true);
		List<Integer> cpuOnly = admitted(queue, max, false);
		assertEquals(cpuOnly, mixed);
		assertEquals(List.of(0, 1, 2, 4, 5, 8), mixed, "sheet 0 stops after three visible particles");
	}

	private static List<Integer> admitted(int[][] queue, int max, boolean split) {
		SheetCaps caps = new SheetCaps();
		caps.beginFrame(max);
		Object[] layers = {new Object(), new Object()};
		List<Integer> gpu = new ArrayList<>();
		List<Integer> cpu = new ArrayList<>();
		for (int i = 0; i < queue.length; i++) {
			int[] p = queue[i];
			Object layer = layers[p[0]];
			if ((split && caps.full(layer)) || p[2] == 0) {
				continue;
			}
			if (caps.admit(layer)) {
				(split && p[1] == 1 ? gpu : cpu).add(i);
			}
		}
		List<Integer> all = new ArrayList<>(gpu);
		all.addAll(cpu);
		all.sort(Integer::compare);
		return all;
	}

	@Test
	void fullOnlyAfterVisibleParticlesAndResetsEachFrame() {
		SheetCaps caps = new SheetCaps();
		Object a = new String("same"), b = new String("same");
		caps.beginFrame(2);
		for (int i = 0; i < 100; i++) assertFalse(caps.full(new Object()));
		assertTrue(caps.admit(a));
		assertFalse(caps.hasFullSheet());
		assertTrue(caps.admit(a));
		assertTrue(caps.full(a));
		assertFalse(caps.full(b), "layers use identity");
		assertFalse(caps.admit(a));
		assertTrue(caps.admit(b));
		caps.beginFrame(1);
		assertFalse(caps.hasFullSheet());
		assertTrue(caps.admit(a));
		assertTrue(caps.full(a));
		caps.clear();
		assertFalse(caps.full(a));
	}

	@Test
	void unknownSheetsAndDisabledCapsAlwaysAdmit() {
		SheetCaps caps = new SheetCaps();
		caps.beginFrame(1);
		for (int i = 0; i < 64; i++) {
			Object layer = new Object();
			assertTrue(caps.admit(layer));
			assertTrue(caps.full(layer));
			assertFalse(caps.admit(layer));
		}
		Object extra = new Object();
		for (int i = 0; i < 100; i++) assertTrue(caps.admit(extra));
		assertFalse(caps.full(extra));
		caps.beginFrame(0);
		for (int i = 0; i < 100; i++) assertTrue(caps.admit(extra));
		assertFalse(caps.hasFullSheet());
	}
}
