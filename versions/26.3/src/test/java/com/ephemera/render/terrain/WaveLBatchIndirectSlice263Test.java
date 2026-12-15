package com.ephemera.render.terrain;

import static org.junit.jupiter.api.Assertions.*;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import org.junit.jupiter.api.Test;

final class WaveLBatchIndirectSlice263Test {
	private static final class FakeGpuBuffer implements GpuBuffer {
		private final long size;
		boolean closed;
		int sliceCalls;

		FakeGpuBuffer(long size) {
			this.size = size;
		}

		@Override
		public long size() {
			return size;
		}

		@Override
		public int usage() {
			return USAGE_INDIRECT_PARAMETERS;
		}

		@Override
		public boolean isClosed() {
			return closed;
		}

		@Override
		public void close() {
			closed = true;
		}

		@Override
		public GpuBufferSlice slice(long offset, long length) {
			sliceCalls++;
			return GpuBuffer.super.slice(offset, length);
		}

		@Override
		public GpuBufferSlice.MappedView map(long offset, long length, boolean read, boolean write) {
			throw new UnsupportedOperationException();
		}
	}

	@Test
	void cachesIndirectSlicesAcrossThreeBufferRingAndEvictsClosedBuffers() {
		RegionalChunkBatchPlan.Batch batch = new RegionalChunkBatchPlan.Batch();
		FakeGpuBuffer b0 = new FakeGpuBuffer(4096);
		FakeGpuBuffer b1 = new FakeGpuBuffer(4096);
		FakeGpuBuffer b2 = new FakeGpuBuffer(4096);

		GpuBufferSlice s0 = batch.findOrCreateIndirectSlice(b0, 0, 200);
		GpuBufferSlice s1 = batch.findOrCreateIndirectSlice(b1, 0, 200);
		GpuBufferSlice s2 = batch.findOrCreateIndirectSlice(b2, 0, 200);
		assertEquals(1, b0.sliceCalls);
		assertEquals(1, b1.sliceCalls);
		assertEquals(1, b2.sliceCalls);

		for (int frame = 0; frame < 6; frame++) {
			assertSame(s0, batch.findOrCreateIndirectSlice(b0, 0, 200));
			assertSame(s1, batch.findOrCreateIndirectSlice(b1, 0, 200));
			assertSame(s2, batch.findOrCreateIndirectSlice(b2, 0, 200));
		}
		assertEquals(1, b0.sliceCalls);
		assertEquals(1, b1.sliceCalls);
		assertEquals(1, b2.sliceCalls);

		GpuBufferSlice s1Updated = batch.findOrCreateIndirectSlice(b1, 40, 240);
		assertNotSame(s1, s1Updated);
		assertEquals(40, s1Updated.offset());
		assertEquals(240, s1Updated.length());
		assertSame(s0, batch.findOrCreateIndirectSlice(b0, 0, 200));
		assertSame(s2, batch.findOrCreateIndirectSlice(b2, 0, 200));
		assertSame(s1Updated, batch.findOrCreateIndirectSlice(b1, 40, 240));
		assertEquals(1, b0.sliceCalls);
		assertEquals(2, b1.sliceCalls);
		assertEquals(1, b2.sliceCalls);

		b0.close();
		FakeGpuBuffer b3 = new FakeGpuBuffer(4096);
		GpuBufferSlice s3 = batch.findOrCreateIndirectSlice(b3, 0, 200);
		assertSame(b3, s3.buffer());
		for (GpuBufferSlice slot : batch.indirectSlices) {
			if (slot != null) {
				assertNotSame(b0, slot.buffer());
			}
		}

		batch.clearIndirectCache();
		for (GpuBufferSlice slot : batch.indirectSlices) {
			assertNull(slot);
		}
	}
}
