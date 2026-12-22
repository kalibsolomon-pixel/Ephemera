package com.ephemera.core.render;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
		int[] counts = new int[2];
		List<Integer> gpu = new ArrayList<>();
		List<Integer> cpu = new ArrayList<>();
		for (int i = 0; i < queue.length; i++) {
			int[] p = queue[i];
			if (p[2] == 0) {
				continue;
			}
			if (SheetCaps.admit(counts, p[0], max)) {
				(split && p[1] == 1 ? gpu : cpu).add(i);
			}
		}
		List<Integer> all = new ArrayList<>(gpu);
		all.addAll(cpu);
		all.sort(Integer::compare);
		return all;
	}

	@Test
	void unknownSheetsAndDisabledCapsAlwaysAdmit() {
		int[] counts = new int[1];
		for (int i = 0; i < 10; i++) {
			assertTrue(SheetCaps.admit(counts, -1, 1));
			assertTrue(SheetCaps.admit(counts, 0, 0));
		}
	}
}
