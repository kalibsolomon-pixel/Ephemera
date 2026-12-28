package com.ephemera.mixin.client.backend;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class StagedVertexBufferRetention263Test {
	private static final int PAGE = 256 * 1024;

	private static final class Buffer implements GpuBuffer {
		final long bytes;
		boolean closed;

		Buffer(int pages) {
			this.bytes = (long) pages * PAGE;
		}

		@Override public long size() { return bytes; }
		@Override public int usage() { return USAGE_MAP_WRITE; }
		@Override public boolean isClosed() { return closed; }
		@Override public void close() { assertFalse(closed); closed = true; }
		@Override public GpuBufferSlice.MappedView map(long offset, long length, boolean read, boolean write) {
			throw new AssertionError("Idle buffers must never be mapped");
		}
	}

	@Test
	void completedStagingBurstsStayWarmWithoutGrowingPastTheSmallPoolLimit() {
		var pool = new StagedVertexBufferPoolMixin() {};
		List<GpuBuffer> idle = new ArrayList<>();
		for (int i = 0; i < 8; i++) idle.add(new Buffer(1));
		for (int frame = 1; frame <= 100; frame++) {
			pool.ephemera$trimIdleBuffers(idle, frame);
			assertEquals(8, idle.size(), "Next staging burst would allocate on the render thread");
		}
		idle.add(new Buffer(1));
		pool.ephemera$trimIdleBuffers(idle, 101L);
		assertEquals(8, idle.size());
		assertTrue(idle.stream().noneMatch(GpuBuffer::isClosed));
	}

	@Test
	void recyclingASmallBurstKeepsCapacityForTheNextLargeDraw() {
		var pool = new StagedVertexBufferPoolMixin() {};
		Buffer large = new Buffer(4);
		List<GpuBuffer> idle = new ArrayList<>(List.of(large));
		pool.ephemera$trimIdleBuffers(idle, 1L);
		for (int i = 0; i < 4; i++) idle.add(new Buffer(2));
		pool.ephemera$trimIdleBuffers(idle, 2L);
		assertEquals(4, idle.size());
		assertFalse(large.closed, "Next 1 MiB draw would need a driver allocation");
		assertTrue(idle.contains(large));
		pool.ephemera$trimIdleBuffers(idle, 10_000_000_001L);
		assertTrue(large.closed);
		assertEquals(3, idle.size());
	}

	@Test
	void bytePressureAndIncompatibleSizesStillEvictOldest() {
		for (int pages : new int[]{5, 64}) {
			var pool = new StagedVertexBufferPoolMixin() {};
			Buffer large = new Buffer(pages);
			List<GpuBuffer> idle = new ArrayList<>(List.of(large));
			pool.ephemera$trimIdleBuffers(idle, 1L);
			for (int i = 0; i < 4; i++) idle.add(new Buffer(1));
			pool.ephemera$trimIdleBuffers(idle, 2L);
			assertTrue(large.closed);
			assertEquals(4, idle.size());
			assertTrue(idle.stream().noneMatch(GpuBuffer::isClosed));
		}
	}

	@Test
	void smallerReplacementBreaksEqualSizeTiesByOldestAge() {
		var pool = new StagedVertexBufferPoolMixin() {};
		Buffer large = new Buffer(4);
		Buffer olderSmall = new Buffer(2);
		Buffer newerSmall1 = new Buffer(2);
		Buffer newerSmall2 = new Buffer(2);
		Buffer newerSmall3 = new Buffer(2);
		List<GpuBuffer> idle = new ArrayList<>(List.of(large));
		pool.ephemera$trimIdleBuffers(idle, 1L);
		idle.add(olderSmall);
		pool.ephemera$trimIdleBuffers(idle, 2L);
		idle.addAll(List.of(newerSmall1, newerSmall2, newerSmall3));
		pool.ephemera$trimIdleBuffers(idle, 3L);
		assertEquals(4, idle.size());
		assertFalse(large.closed);
		assertTrue(olderSmall.closed);
		assertFalse(newerSmall1.closed);
	}

	@Test
	void mixedSizeEvictionDropsOldLargeBufferToPreserveEightSmallBuffers() {
		var pool = new StagedVertexBufferPoolMixin() {};
		Buffer oldLarge = new Buffer(4);
		List<GpuBuffer> idle = new ArrayList<>(List.of(oldLarge));
		pool.ephemera$trimIdleBuffers(idle, 1L);
		List<Buffer> smalls = new ArrayList<>();
		for (int i = 0; i < 8; i++) {
			Buffer b = new Buffer(1);
			smalls.add(b);
			idle.add(b);
		}
		pool.ephemera$trimIdleBuffers(idle, 2L);
		assertTrue(oldLarge.closed, "Old 1 MiB buffer must drop so all 8 small buffers stay within the 2 MiB reserve");
		assertEquals(8, idle.size());
		assertTrue(smalls.stream().noneMatch(b -> b.closed));
	}

	@Test
	void mixedSizeEvictionPreservesLargeBufferWhenFiveSmallBuffersStillExceedReserve() {
		var pool = new StagedVertexBufferPoolMixin() {};
		Buffer oldLarge = new Buffer(4);
		List<GpuBuffer> idle = new ArrayList<>(List.of(oldLarge));
		pool.ephemera$trimIdleBuffers(idle, 1L);
		for (int i = 0; i < 5; i++) idle.add(new Buffer(2));
		pool.ephemera$trimIdleBuffers(idle, 2L);
		assertFalse(oldLarge.closed, "Five 512 KiB buffers cannot fit in 2 MiB anyway, so keep the reusable 1 MiB buffer");
		assertEquals(4, idle.size());
	}

	@Test
	void twoLargeAndFourSmallBuffersDropOldestLargeToPreserveFiveWithinReserve() {
		var pool = new StagedVertexBufferPoolMixin() {};
		Buffer oldLarge = new Buffer(4);
		Buffer newLarge = new Buffer(4);
		List<GpuBuffer> idle = new ArrayList<>(List.of(oldLarge));
		pool.ephemera$trimIdleBuffers(idle, 1L);
		List<Buffer> smalls = new ArrayList<>();
		idle.add(newLarge);
		for (int i = 0; i < 4; i++) {
			Buffer b = new Buffer(1);
			smalls.add(b);
			idle.add(b);
		}
		pool.ephemera$trimIdleBuffers(idle, 2L);
		assertTrue(oldLarge.closed, "Dropping the oldest 1 MiB buffer preserves 5 buffers within exactly 2 MiB");
		assertFalse(newLarge.closed);
		assertEquals(5, idle.size());
		assertTrue(smalls.stream().noneMatch(b -> b.closed));
	}
}
