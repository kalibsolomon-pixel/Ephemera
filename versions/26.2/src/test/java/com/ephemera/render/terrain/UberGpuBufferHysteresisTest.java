package com.ephemera.render.terrain;

import com.mojang.blaze3d.vertex.TlsfAllocator;
import com.mojang.blaze3d.vertex.UberGpuBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static com.ephemera.render.terrain.UberGpuBufferHysteresis.*;
import static org.junit.jupiter.api.Assertions.*;

class UberGpuBufferHysteresisTest {
	private static final String WATER = "UberBuffer translucent";
	private static final String CUTOUT = "UberBuffer cutout";

	private static boolean check(TlsfAllocator allocator, boolean cutout, long now) {
		return expired(allocator, cutout ? CUTOUT : "UberBuffer solid", 1, now, () -> fail("unexpected budget query"));
	}

	private static TlsfAllocator allocator() {
		return new TlsfAllocator(new TlsfAllocator.Heap(65536L));
	}

	@AfterEach void reset() { UberGpuBufferHysteresis.clear(); }

	@Test void lastTranslucentPairSurvivesRecordedGaps() {
		var vertices = allocator();
		var indices = allocator();
		long now = 0;
		for (long gap : new long[] {34, 23, 17}) {
			assertFalse(expired(vertices, WATER, 1, now, () -> true));
			assertFalse(expired(indices, WATER, 1, now, () -> true));
			now += gap * 1_000_000_000L;
			assertFalse(hasExpiredFreeHeaps(now), "unneeded reallocation after " + gap + " seconds");
			assertFalse(shouldCloseHeap(vertices, false, WATER, 1));
			assertFalse(shouldCloseHeap(indices, false, WATER, 1));
		}
	}

	@Test void onlyLastTranslucentHeapWithAvailableBudgetGetsExtendedDeadline() {
		var heap = allocator();
		assertFalse(expired(heap, WATER, 2, 0, () -> fail("extra heap")));
		assertFalse(expired(heap, WATER, 1, HEAP_RETENTION_NS, () -> true));
		assertFalse(hasExpiredFreeHeaps(TRANSLUCENT_RETENTION_NS - 1));
		assertTrue(hasExpiredFreeHeaps(TRANSLUCENT_RETENTION_NS));
		assertTrue(expired(heap, WATER, 1, TRANSLUCENT_RETENTION_NS, () -> fail("duplicate query")));
		assertFalse(expired(heap, WATER, 1, 0, () -> false));
		assertTrue(expired(heap, WATER, 1, HEAP_RETENTION_NS, () -> fail("duplicate query")));
		assertFalse(expired(heap, WATER, 1, 0, () -> true));
		assertTrue(expired(heap, WATER, 2, HEAP_RETENTION_NS, () -> fail("extra heap")));
		assertFalse(hasExpiredFreeHeaps(TRANSLUCENT_RETENTION_NS));
	}

	@Test void heapBudgetHonorsBothPhysicalAndReportedLimits() {
		long gib = 1L << 30;
		assertTrue(TranslucentHeapBudget.hasHeadroom(8 * gib, 6 * gib, 5 * gib));
		assertFalse(TranslucentHeapBudget.hasHeadroom(8 * gib, 6 * gib, 5 * gib + 1));
		assertFalse(TranslucentHeapBudget.hasHeadroom(6 * gib, 8 * gib, 6 * gib));
		assertFalse(TranslucentHeapBudget.hasHeadroom(4 * gib, 4 * gib, gib));
		assertFalse(TranslucentHeapBudget.hasHeadroom(8 * gib, 0, 0));
	}

	@Test void vanillaBufferNameSelectsOnlyTheLastCutoutHeap() throws ReflectiveOperationException {
		var name = UberGpuBuffer.class.getDeclaredField("name");
		name.setAccessible(true);
		var buffer = new UberGpuBuffer<>("cutout", 32, 65536, 32, null);
		String actualName = (String) name.get(buffer);
		assertEquals(WATER, name.get(new UberGpuBuffer<>("translucent", 32, 65536, 32, null)));
		assertTrue(isLastCutout(actualName, 1));
		assertFalse(isLastCutout(actualName, 2));
		assertFalse(isLastCutout("UberBuffer solid", 1));
	}

	@Test void lastCutoutSurvivesFlightGapWithoutForcingQuietUploads() {
		var last = allocator();
		var extra = allocator();
		assertFalse(check(last, true, 0));
		assertFalse(check(extra, false, 1));
		assertFalse(hasExpiredFreeHeaps(HEAP_RETENTION_NS));
		assertTrue(hasExpiredFreeHeaps(HEAP_RETENTION_NS + 1));
		assertTrue(check(extra, false, HEAP_RETENTION_NS + 1));
		assertFalse(hasExpiredFreeHeaps(9_000_000_000L));
		assertFalse(check(last, true, 9_000_000_000L));
		assertTrue(hasExpiredFreeHeaps(CUTOUT_RETENTION_NS));
		assertTrue(check(last, true, CUTOUT_RETENTION_NS));
		assertFalse(hasExpiredFreeHeaps(CUTOUT_RETENTION_NS));
	}

	@Test void survivingHeapGetsLongerDeadlineFromOriginalIdleStart() {
		var a = allocator();
		var b = allocator();
		assertFalse(check(a, false, 0));
		assertFalse(check(b, false, 0));
		assertTrue(check(a, false, HEAP_RETENTION_NS));
		assertFalse(check(b, true, HEAP_RETENTION_NS + 1));
		assertFalse(hasExpiredFreeHeaps(CUTOUT_RETENTION_NS - 1));
		assertTrue(check(b, true, CUTOUT_RETENTION_NS));
		assertFalse(check(b, true, 0));
		assertTrue(check(b, false, HEAP_RETENTION_NS));
	}

	@Test void reuseAndDisposalCancelDeadlinesEvenAcrossClockWrap() {
		var first = allocator();
		var second = allocator();
		long t = Long.MAX_VALUE - 100;
		assertFalse(check(first, false, t));
		assertFalse(check(second, false, t));
		assertFalse(shouldCloseHeap(first, false, CUTOUT, 1));
		assertTrue(hasExpiredFreeHeaps(t + HEAP_RETENTION_NS));
		assertTrue(check(second, false, t + HEAP_RETENTION_NS));
		assertFalse(hasExpiredFreeHeaps(t + HEAP_RETENTION_NS));
		assertFalse(check(first, true, t + HEAP_RETENTION_NS));
		UberGpuBufferHysteresis.clear();
		assertFalse(hasExpiredFreeHeaps(t + HEAP_RETENTION_NS + CUTOUT_RETENTION_NS));
	}
}
