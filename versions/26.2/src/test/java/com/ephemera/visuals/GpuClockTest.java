package com.ephemera.visuals;

import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class GpuClockTest {
	@Test
	void samplesSkyAndClearAsWellAsTheScreenCopy() {
		assertTrue(GpuClock.SECTIONS.containsAll(Set.of("clear", "sky", "present", "swapchainBlit")));
	}

	@Test
	void vulkanMergesOnlyConsecutiveClearAndSkyIntervals() {
		String[] labels = {"clear + setup", "solidTerrain"};
		assertFalse(GpuClock.mergeSky(labels, 0));
		assertFalse(GpuClock.mergeSky(labels, 2));
		assertTrue(GpuClock.mergeSky(labels, 1));
		assertEquals("clear + sky", labels[0]);
		assertFalse(GpuClock.mergeSky(labels, 1));
	}

	@Test
	void resumesTheNearestTimedAncestorAcrossUntimedGroups() {
		String[] stack = {"render", "executeFrameGraph", "main", "solidTerrain"};
		assertEquals("executeFrameGraph", PerformanceRecorder.timedParent(stack, 3));
		assertEquals("other", PerformanceRecorder.timedParent(stack, 1));
		assertEquals("other", PerformanceRecorder.timedParent(stack, 0));
	}

	@Test
	void timestampPoolFitsTheFrameIncludingRepeatedGuiAndFinalCopy() {
		// Start and end, both edges of each timed section, and an extra GUI pass.
		assertTrue(GpuClock.NOTES >= 2 + 2 * (GpuClock.SECTIONS.size() + 1));
	}
}
